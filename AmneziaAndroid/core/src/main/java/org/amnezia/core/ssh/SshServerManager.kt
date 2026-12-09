package org.amnezia.core.ssh

import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.core.models.ProtocolType
import org.amnezia.core.models.ServerProfile
import org.amnezia.core.parsers.AmneziaUrlDecoder
import org.amnezia.core.parsers.WgQuickConfigParser
import org.amnezia.core.parsers.ZlibHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import org.amnezia.core.parsers.Base64Compat
import java.util.Date
import java.util.Locale

/**
 * Manages an AmneziaWG (`amnezia-awg2` / `amnezia-awg`) server over SSH:
 * - Inspects Docker & container status and parses the server config: `/opt/amnezia/awg/awg0.conf`
 *   (interface `awg0`) in `amnezia-awg2`, `/opt/amnezia/awg/wg0.conf` (interface `wg0`) in legacy `amnezia-awg`
 * - Lists existing users from `/opt/amnezia/awg/clientsTable` merged with the server config and live `awg show <iface> dump`
 * - Creates new users (Curve25519 keypair generation, next free IP allocation, server config & `clientsTable` update,
 *   zero-downtime `awg syncconf`, and full Amnezia 3.1 `vpn://` URL generation)
 * - Revokes/deletes existing users
 * - Starts, restarts, or provisions an `amnezia-awg2` (AWG 3.1) container on a Linux VPS
 */
class SshServerManager(
    private val executor: SshExecutor,
    private val serverHost: String
) {

    constructor(credentials: SshServerCredentials) : this(
        executor = JschSshClient(credentials),
        serverHost = credentials.host.trim()
    )

    suspend fun inspectServer(): RemoteServerStatus {
        val script = """
            export PATH=${'$'}PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            OS_PRETTY=${'$'}( ( . /etc/os-release 2>/dev/null && echo "${'$'}PRETTY_NAME" ) || uname -sr 2>/dev/null || echo "Linux" )
            UPTIME_STR=${'$'}(uptime -p 2>/dev/null || uptime 2>/dev/null | sed 's/.*up /up /' | cut -d',' -f1-2 || echo "")
            CPU_LOAD=${'$'}(cut -d' ' -f1-3 /proc/loadavg 2>/dev/null || echo "")
            MEM_STR=${'$'}(free -m 2>/dev/null | awk 'NR==2{printf "%s/%s MB (%.0f%%)", ${'$'}3,${'$'}2,${'$'}3*100/${'$'}2}' || echo "")
            DISK_STR=${'$'}(df -h / 2>/dev/null | awk 'NR==2{printf "%s/%s (%s)", ${'$'}3,${'$'}2,${'$'}5}' || echo "")
            if [ -f /var/run/reboot-required ]; then REBOOT_REQ=1; else REBOOT_REQ=0; fi
            echo "OS_NAME=${'$'}OS_PRETTY"
            echo "UPTIME=${'$'}UPTIME_STR"
            echo "CPU_LOAD=${'$'}CPU_LOAD"
            echo "MEM_USAGE=${'$'}MEM_STR"
            echo "DISK_USAGE=${'$'}DISK_STR"
            echo "REBOOT_REQUIRED=${'$'}REBOOT_REQ"
            if ! command -v docker >/dev/null 2>&1; then
                echo "DOCKER_INSTALLED=0"
                exit 0
            fi
            echo "DOCKER_INSTALLED=1"
            CLINE=${'$'}(docker ps -a --format '{{.Names}}|{{.Status}}|{{.State}}' | grep -E '^amnezia-awg2?\|' | sort -r | head -n 1)
            if [ -z "${'$'}CLINE" ]; then
                echo "CONTAINER_NONE=1"
                exit 0
            fi
            CNAME=${'$'}(echo "${'$'}CLINE" | cut -d'|' -f1)
            CSTATUS=${'$'}(echo "${'$'}CLINE" | cut -d'|' -f2)
            CSTATE=${'$'}(echo "${'$'}CLINE" | cut -d'|' -f3)
            echo "CONTAINER_NAME=${'$'}CNAME"
            echo "CONTAINER_STATUS=${'$'}CSTATUS"
            echo "CONTAINER_STATE=${'$'}CSTATE"
            if [ "${'$'}CSTATE" = "running" ]; then
                AWG_VER=${'$'}(docker exec "${'$'}CNAME" sh -c '(amneziawg-go --version || awg --version || wg --version) 2>/dev/null | head -n 1' || echo "")
                echo "AWG_VERSION=${'$'}AWG_VER"
                echo "---WG_CONF_BEGIN---"
                docker exec "${'$'}CNAME" sh -c 'cat /opt/amnezia/awg/awg0.conf 2>/dev/null || cat /opt/amnezia/awg/wg0.conf 2>/dev/null || true'
                echo "---WG_CONF_END---"
                echo "---PUBKEY_BEGIN---"
                docker exec "${'$'}CNAME" sh -c 'cat /opt/amnezia/awg/wireguard_server_public_key.key 2>/dev/null || true'
                echo "---PUBKEY_END---"
                echo "---PSK_BEGIN---"
                docker exec "${'$'}CNAME" sh -c 'cat /opt/amnezia/awg/wireguard_psk.key 2>/dev/null || true'
                echo "---PSK_END---"
                echo "---CLIENTS_BEGIN---"
                docker exec "${'$'}CNAME" sh -c 'cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"'
                echo "---CLIENTS_END---"
            fi
        """.trimIndent()

        val result = executor.execute(script)
        if (!result.isSuccess && result.stdout.isEmpty()) {
            throw IllegalStateException(result.stderr.ifEmpty { "Failed to query server over SSH (exit ${result.exitCode})" })
        }

        return parseServerStatus(serverHost, result.stdout)
    }

    suspend fun listUsers(containerName: String? = null): List<RemoteVpnUser> {
        val targetContainer = containerName ?: detectContainerName()
        val script = """
            export PATH=${'$'}PATH:/usr/local/bin:/usr/bin:/bin
            echo "---CLIENTS_BEGIN---"
            docker exec "$targetContainer" sh -c 'cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"'
            echo "---CLIENTS_END---"
            echo "---WG_CONF_BEGIN---"
            docker exec "$targetContainer" sh -c 'cat /opt/amnezia/awg/awg0.conf 2>/dev/null || cat /opt/amnezia/awg/wg0.conf 2>/dev/null || true'
            echo "---WG_CONF_END---"
            echo "---DUMP_BEGIN---"
            docker exec "$targetContainer" sh -c '(awg show awg0 dump || awg show wg0 dump || wg show wg0 dump) 2>/dev/null || true'
            echo "---DUMP_END---"
        """.trimIndent()

        val res = executor.execute(script)
        val clientsJson = extractSection(res.stdout, "---CLIENTS_BEGIN---", "---CLIENTS_END---").ifEmpty { "[]" }
        val wgConf = extractSection(res.stdout, "---WG_CONF_BEGIN---", "---WG_CONF_END---")
        val dump = extractSection(res.stdout, "---DUMP_BEGIN---", "---DUMP_END---")

        return parseUsers(clientsJson, wgConf, dump)
    }

    suspend fun createUser(
        clientName: String,
        serverDescription: String = "Server 1",
        containerName: String? = null,
        keyPairGenerator: () -> Pair<String, String> = ::generateWireGuardKeyPair
    ): CreatedVpnUserResult {
        val trimmedName = clientName.trim()
        require(trimmedName.isNotEmpty()) { "User name cannot be empty" }

        val status = inspectServer()
        val container = containerName ?: status.containerName
            ?: throw IllegalStateException("No AmneziaWG container (amnezia-awg2) found on $serverHost. Install/provision it first.")
        if (!status.containerRunning) {
            throw IllegalStateException("Container $container is not running on $serverHost. Start or restart it first.")
        }

        val iface = resolveInterface(container)
        val conf = configPathFor(iface)
        val readRes = executor.execute(
            """
            echo "---WG_CONF_BEGIN---"
            docker exec "$container" sh -c 'cat $conf 2>/dev/null'
            echo "---WG_CONF_END---"
            echo "---CLIENTS_BEGIN---"
            docker exec "$container" sh -c 'cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"'
            echo "---CLIENTS_END---"
            """.trimIndent()
        )
        val wgConfText = extractSection(readRes.stdout, "---WG_CONF_BEGIN---", "---WG_CONF_END---")
        // Without the live server config the key would miss the obfuscation settings and the
        // server would never see the peer: fail instead of handing out a config that cannot connect.
        check(readRes.isSuccess && wgConfText.contains("[Interface]") && wgConfText.contains("ListenPort", ignoreCase = true)) {
            "Could not read $conf from container $container, nothing was changed."
        }
        val clientsTableJson = extractSection(readRes.stdout, "---CLIENTS_BEGIN---", "---CLIENTS_END---").ifEmpty { "[]" }

        val (clientPrivKey, clientPubKey) = keyPairGenerator()
        val clientIp = allocateNextClientIp(wgConfText, status.subnetAddress)
        val psk = status.presharedKey.ifEmpty {
            generateRandomBase64Key()
        }
        val creationDate = SimpleDateFormat("EEE MMM d HH:mm:ss yyyy", Locale.US).format(Date())

        val updatedWgConf = appendPeerToWgConf(
            wgConfText = wgConfText,
            clientPublicKey = clientPubKey,
            presharedKey = psk,
            clientIp = clientIp
        )
        val updatedClientsTable = appendClientToTable(
            clientsTableJson = clientsTableJson,
            clientId = clientPubKey,
            clientName = trimmedName,
            creationDate = creationDate
        )

        val wgConfB64 = encodeBase64SingleLine(updatedWgConf.toByteArray(Charsets.UTF_8))
        val clientsB64 = encodeBase64SingleLine(updatedClientsTable.toByteArray(Charsets.UTF_8))
        val pskB64 = encodeBase64SingleLine(psk.toByteArray(Charsets.UTF_8))

        val applyScript = """
            set -e
            docker exec "$container" sh -c '
                printf "%s" "$wgConfB64" | base64 -d > $conf.tmp && mv $conf.tmp $conf
                printf "%s" "$clientsB64" | base64 -d > /opt/amnezia/awg/clientsTable.tmp && mv /opt/amnezia/awg/clientsTable.tmp /opt/amnezia/awg/clientsTable
                chmod 600 $conf /opt/amnezia/awg/clientsTable
                if [ ! -s /opt/amnezia/awg/wireguard_psk.key ]; then
                    printf "%s" "$pskB64" | base64 -d > /opt/amnezia/awg/wireguard_psk.key
                    chmod 600 /opt/amnezia/awg/wireguard_psk.key
                fi
            '
            if ! docker exec "$container" sh -c '
                (awg set $iface peer "$clientPubKey" preshared-key /opt/amnezia/awg/wireguard_psk.key allowed-ips "$clientIp/32" 2>/dev/null) ||
                (wg set $iface peer "$clientPubKey" preshared-key /opt/amnezia/awg/wireguard_psk.key allowed-ips "$clientIp/32" 2>/dev/null) ||
                (awg-quick strip $conf > /tmp/$iface.strip 2>/dev/null && awg syncconf $iface /tmp/$iface.strip 2>/dev/null && rm -f /tmp/$iface.strip)
            '; then
                docker restart "$container" >/dev/null 2>&1 || true
            fi
        """.trimIndent()

        val applyRes = executor.execute(applyScript)
        if (!applyRes.isSuccess) {
            throw IllegalStateException("Failed to save new user on server: ${applyRes.stderr.ifEmpty { applyRes.stdout }}")
        }

        val user = RemoteVpnUser(
            clientId = clientPubKey,
            clientName = trimmedName,
            clientIp = "$clientIp/32",
            creationDate = creationDate
        )

        return buildClientConfigResult(
            user = user,
            serverStatus = status,
            clientPrivateKey = clientPrivKey,
            clientPublicKey = clientPubKey,
            presharedKey = psk,
            clientIp = clientIp,
            serverDescription = serverDescription.ifBlank { trimmedName }
        )
    }

    suspend fun revokeUser(clientId: String, containerName: String? = null) {
        val targetId = clientId.trim()
        require(targetId.isNotEmpty()) { "Client ID cannot be empty" }
        val container = containerName ?: detectContainerName()
        val iface = resolveInterface(container)
        val conf = configPathFor(iface)

        val readRes = executor.execute(
            """
            echo "---WG_CONF_BEGIN---"
            docker exec "$container" sh -c 'cat $conf 2>/dev/null'
            echo "---WG_CONF_END---"
            echo "---CLIENTS_BEGIN---"
            docker exec "$container" sh -c 'cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"'
            echo "---CLIENTS_END---"
            """.trimIndent()
        )
        val wgConfText = extractSection(readRes.stdout, "---WG_CONF_BEGIN---", "---WG_CONF_END---")
        val clientsTableJson = extractSection(readRes.stdout, "---CLIENTS_BEGIN---", "---CLIENTS_END---").ifEmpty { "[]" }
        // Never write back a config we failed to read: that would wipe every user on the server.
        check(readRes.isSuccess && wgConfText.contains("[Interface]")) {
            "Could not read the server config, nothing was changed. Try again."
        }

        val updatedWgConf = removePeerFromWgConf(wgConfText, targetId)
        val updatedClientsTable = removeClientFromTable(clientsTableJson, targetId)

        val wgConfB64 = encodeBase64SingleLine(updatedWgConf.toByteArray(Charsets.UTF_8))
        val clientsB64 = encodeBase64SingleLine(updatedClientsTable.toByteArray(Charsets.UTF_8))

        val script = """
            set -e
            docker exec "$container" sh -c '
                printf "%s" "$wgConfB64" | base64 -d > $conf.tmp && mv $conf.tmp $conf
                printf "%s" "$clientsB64" | base64 -d > /opt/amnezia/awg/clientsTable.tmp && mv /opt/amnezia/awg/clientsTable.tmp /opt/amnezia/awg/clientsTable
                chmod 600 $conf /opt/amnezia/awg/clientsTable
            '
            if ! docker exec "$container" sh -c '
                (awg set $iface peer "$targetId" remove 2>/dev/null) ||
                (wg set $iface peer "$targetId" remove 2>/dev/null) ||
                (awg-quick strip $conf > /tmp/$iface.strip 2>/dev/null && awg syncconf $iface /tmp/$iface.strip 2>/dev/null && rm -f /tmp/$iface.strip)
            '; then
                docker restart "$container" >/dev/null 2>&1 || true
            fi
        """.trimIndent()

        val res = executor.execute(script)
        if (!res.isSuccess) {
            throw IllegalStateException("Failed to remove user: ${res.stderr.ifEmpty { res.stdout }}")
        }
    }

    suspend fun restartContainer(containerName: String? = null): RemoteServerStatus {
        val container = containerName ?: detectContainerName()
        val res = executor.execute("docker restart \"$container\"")
        if (!res.isSuccess) {
            throw IllegalStateException("Failed to restart $container: ${res.stderr.ifEmpty { res.stdout }}")
        }
        return inspectServer()
    }

    /**
     * Updates the AmneziaWG container (`amnezia-awg2` / `amnezia-awg`): backs up `/opt/amnezia/awg/`,
     * updates packages inside the container and restarts it.
     *
     * The server config is left untouched. Adding obfuscation settings to it would break every
     * existing client key (including ones issued by the official Amnezia app), which lack them.
     */
    suspend fun updateAmneziaContainer(containerName: String? = null): ServerMaintenanceOutput {
        val status = inspectServer()
        val container = containerName ?: status.containerName
            ?: throw IllegalStateException("No AmneziaWG container found on $serverHost. Install AWG 3.1 first.")

        val updateScript = buildString {
            appendLine("set -e")
            appendLine("export PATH=\$PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            appendLine("echo '[1/3] Backing up /opt/amnezia/awg configs and clientsTable...'")
            appendLine("mkdir -p /opt/amnezia/awg_backup")
            appendLine("docker cp \"$container:/opt/amnezia/awg/.\" /opt/amnezia/awg_backup/ 2>/dev/null || true")
            appendLine("echo '[2/3] Updating container packages & AmneziaWG tools...'")
            appendLine(
                """
                docker exec "$container" sh -c '
                    if command -v apk >/dev/null 2>&1; then
                        apk update && apk upgrade --no-cache
                    elif command -v apt-get >/dev/null 2>&1; then
                        export DEBIAN_FRONTEND=noninteractive
                        apt-get update -y && apt-get upgrade -y
                    fi
                ' 2>&1 || true
                """.trimIndent()
            )
            appendLine("echo '[3/3] Restarting $container and verifying tunnel interface...'")
            appendLine("docker restart \"$container\"")
            appendLine("sleep 1")
            appendLine("docker exec \"$container\" sh -c '(awg show || wg show) 2>/dev/null | head -n 10' || true")
            appendLine("echo 'AmneziaWG update complete!'")
        }

        val res = executor.executeLong(updateScript, LONG_COMMAND_TIMEOUT_MS)
        val newStatus = runCatching { inspectServer() }.getOrNull()
        val combinedLog = listOf(res.stdout, res.stderr).filter { it.isNotBlank() }.joinToString("\n")
        return ServerMaintenanceOutput(
            title = "AmneziaWG Container Update",
            success = res.isSuccess,
            logOutput = combinedLog.ifEmpty { "Container $container updated and restarted." },
            updatedStatus = newStatus
        )
    }

    /**
     * Updates the Linux VPS operating system packages and Docker engine non-interactively.
     */
    suspend fun updateServerOs(): ServerMaintenanceOutput {
        val script = """
            export PATH=${'$'}PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            echo "[1/3] Updating VPS package repositories..."
            if command -v apt-get >/dev/null 2>&1; then
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -y
                echo "[2/3] Upgrading installed system & security packages (apt-get)..."
                apt-get -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" upgrade -y --with-new-pkgs
                echo "[3/3] Cleaning up unused packages..."
                apt-get autoremove -y && apt-get clean
            elif command -v dnf >/dev/null 2>&1; then
                dnf upgrade -y
            elif command -v yum >/dev/null 2>&1; then
                yum update -y
            elif command -v apk >/dev/null 2>&1; then
                apk update && apk upgrade
            else
                echo "No supported package manager (apt/dnf/yum/apk) found."
                exit 1
            fi
            if [ -f /var/run/reboot-required ]; then
                echo "Notice: System reboot is recommended (/var/run/reboot-required)."
            else
                echo "Server OS packages are up to date (no reboot required)."
            fi
        """.trimIndent()

        val res = executor.executeLong(script, LONG_COMMAND_TIMEOUT_MS)
        val newStatus = runCatching { inspectServer() }.getOrNull()
        val combinedLog = listOf(res.stdout, res.stderr).filter { it.isNotBlank() }.joinToString("\n")
        return ServerMaintenanceOutput(
            title = "Server OS Update",
            success = res.isSuccess,
            logOutput = combinedLog.ifEmpty { "Server OS update finished." },
            updatedStatus = newStatus
        )
    }

    /**
     * Fetches recent AmneziaWG container logs, live `awg show` interface diagnostics, and server resource usage.
     */
    suspend fun fetchContainerLogs(containerName: String? = null, tailLines: Int = 35): ServerMaintenanceOutput {
        val container = containerName ?: runCatching { detectContainerName() }.getOrDefault("amnezia-awg2")
        val lines = tailLines.coerceIn(10, 200)
        val script = """
            export PATH=${'$'}PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            echo "=== SERVER HEALTH ==="
            uname -a 2>/dev/null || true
            uptime 2>/dev/null || true
            free -h 2>/dev/null || true
            df -h / 2>/dev/null || true
            echo ""
            echo "=== CONTAINER ($container) LOGS (last $lines lines) ==="
            docker logs --tail $lines "$container" 2>&1 || echo "Container $container logs unavailable"
            echo ""
            echo "=== AWG INTERFACE STATUS ==="
            docker exec "$container" sh -c '(awg show || wg show) 2>/dev/null' || true
        """.trimIndent()

        val res = executor.execute(script)
        val combinedLog = listOf(res.stdout, res.stderr).filter { it.isNotBlank() }.joinToString("\n")
        return ServerMaintenanceOutput(
            title = "Server & Container Logs",
            success = res.isSuccess,
            logOutput = combinedLog.ifEmpty { "No log output available." }
        )
    }

    /**
     * Schedules an immediate background reboot of the remote VPS so the SSH session exits cleanly.
     */
    suspend fun rebootServer(): ServerMaintenanceOutput {
        val script = """
            export PATH=${'$'}PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            echo "Scheduling server reboot on $serverHost..."
            nohup sh -c 'sleep 1 && (systemctl reboot || shutdown -r now || reboot)' >/dev/null 2>&1 &
            echo "Reboot triggered. The server will be back online in ~30-60 seconds."
        """.trimIndent()

        val res = executor.execute(script)
        return ServerMaintenanceOutput(
            title = "Server Reboot",
            success = true,
            logOutput = res.stdout.ifEmpty { "Reboot triggered on $serverHost." }
        )
    }

    /**
     * Provisions or repairs an AmneziaWG 3.1 (`amnezia-awg2`) container on the remote Linux VPS.
     */
    suspend fun provisionAmneziaWg31(
        port: Int = 49691,
        subnetAddress: String = "10.8.1.0"
    ): RemoteServerStatus {
        val (serverPrivKey, serverPubKey) = generateWireGuardKeyPair()
        val psk = generateRandomBase64Key()
        val headerProtectionKey = generateRandomBase64Key()

        val wg0Conf = """
            [Interface]
            PrivateKey = $serverPrivKey
            Address = $subnetAddress/24
            ListenPort = $port
            Jc = 5
            Jmin = 10
            Jmax = 50
            S1 = 12
            S2 = 12
            S3 = 12
            S4 = 12
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4
            HeaderProtectionKey = $headerProtectionKey
            RekeyAfterTime = 100-120
            RekeyTimeout = 3-7
            RejectAfterTime = 150-180
            KeepaliveTimeout = 5-15
            MaxHandshakeAttempts = 15-20
            RandomTrailers = on
            DisableCookies = on
        """.trimIndent() + "\n"

        val wgConfB64 = encodeBase64SingleLine(wg0Conf.toByteArray(Charsets.UTF_8))

        val script = """
            set -e
            export PATH=${'$'}PATH:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            if ! command -v docker >/dev/null 2>&1; then
                curl -fsSL https://get.docker.com | sh
                systemctl enable --now docker || true
            fi
            sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || true
            mkdir -p /opt/amnezia/amnezia-awg2
            if docker ps -a --format '{{.Names}}' | grep -qx 'amnezia-awg2'; then
                docker start amnezia-awg2 >/dev/null 2>&1 || true
                docker exec amnezia-awg2 sh -c '
                    mkdir -p /opt/amnezia/awg
                    if [ ! -s /opt/amnezia/awg/awg0.conf ] && [ ! -s /opt/amnezia/awg/wg0.conf ]; then
                        printf "%s" "$wgConfB64" | base64 -d > /opt/amnezia/awg/awg0.conf
                        chmod 600 /opt/amnezia/awg/awg0.conf
                        printf "%s" "$serverPrivKey" > /opt/amnezia/awg/wireguard_server_private_key.key
                        printf "%s" "$serverPubKey" > /opt/amnezia/awg/wireguard_server_public_key.key
                        printf "%s" "$psk" > /opt/amnezia/awg/wireguard_psk.key
                        echo "[]" > /opt/amnezia/awg/clientsTable
                    fi
                '
                docker restart amnezia-awg2 >/dev/null 2>&1 || true
            elif docker images --format '{{.Repository}}' | grep -qx 'amnezia-awg2'; then
                docker run -d --name amnezia-awg2 --restart always \
                    --cap-add=NET_ADMIN --cap-add=SYS_MODULE \
                    --device=/dev/net/tun:/dev/net/tun \
                    -p $port:$port/udp \
                    amnezia-awg2
                sleep 2
                docker exec amnezia-awg2 sh -c '
                    mkdir -p /opt/amnezia/awg
                    printf "%s" "$wgConfB64" | base64 -d > /opt/amnezia/awg/awg0.conf
                    chmod 600 /opt/amnezia/awg/awg0.conf
                    printf "%s" "$serverPrivKey" > /opt/amnezia/awg/wireguard_server_private_key.key
                    printf "%s" "$serverPubKey" > /opt/amnezia/awg/wireguard_server_public_key.key
                    printf "%s" "$psk" > /opt/amnezia/awg/wireguard_psk.key
                    echo "[]" > /opt/amnezia/awg/clientsTable
                '
                docker restart amnezia-awg2 >/dev/null 2>&1 || true
            else
                echo "amnezia-awg2 image not built yet on host" >&2
                exit 2
            fi
        """.trimIndent()

        val res = executor.executeLong(script, LONG_COMMAND_TIMEOUT_MS)
        if (!res.isSuccess) {
            throw IllegalStateException("Provisioning error: ${res.stderr.ifEmpty { res.stdout }}")
        }
        return inspectServer()
    }

    /**
     * The tunnel interface of [container]: `awg0` (config `/opt/amnezia/awg/awg0.conf`) in the current
     * `amnezia-awg2` container, `wg0` (`wg0.conf`) in the legacy `amnezia-awg` one. awg0.conf wins when
     * both exist: older versions of this app wrote a stray wg0.conf into `amnezia-awg2` containers.
     */
    private suspend fun resolveInterface(container: String): String {
        val res = executor.execute(
            "docker exec \"$container\" sh -c 'if [ -f /opt/amnezia/awg/awg0.conf ]; then echo awg0; " +
                "elif [ -f /opt/amnezia/awg/wg0.conf ]; then echo wg0; fi'"
        )
        return interfaceFor(container, res.stdout.trim())
    }

    private suspend fun detectContainerName(): String {
        val status = inspectServer()
        return status.containerName
            ?: throw IllegalStateException("No AmneziaWG container found on $serverHost")
    }

    companion object {
        internal fun interfaceFor(container: String, detected: String): String = when (detected) {
            "awg0", "wg0" -> detected
            else -> if (container == "amnezia-awg") "wg0" else "awg0"
        }

        internal fun configPathFor(iface: String): String = "/opt/amnezia/awg/$iface.conf"

        /** apt upgrade, the get.docker.com install and container rebuilds can take several minutes. */
        private const val LONG_COMMAND_TIMEOUT_MS = 15 * 60 * 1000L

        fun generateWireGuardKeyPair(): Pair<String, String> {
            val kp = KeyPair()
            return kp.privateKey.toBase64() to kp.publicKey.toBase64()
        }

        fun generateRandomBase64Key(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return Key.fromBytes(bytes).toBase64()
        }

        internal fun extractSection(text: String, beginMarker: String, endMarker: String): String {
            val start = text.indexOf(beginMarker)
            if (start == -1) return ""
            val contentStart = start + beginMarker.length
            val end = text.indexOf(endMarker, contentStart)
            if (end == -1) return ""
            return text.substring(contentStart, end).trim()
        }

        internal fun parseServerStatus(host: String, output: String): RemoteServerStatus {
            val kv = mutableMapOf<String, String>()
            output.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0 && !line.startsWith("---")) {
                    kv[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            val dockerInstalled = kv["DOCKER_INSTALLED"] == "1"
            val containerName = kv["CONTAINER_NAME"]?.ifEmpty { null }
            val containerState = kv["CONTAINER_STATE"].orEmpty()
            val containerStatus = kv["CONTAINER_STATUS"].orEmpty()
            val containerRunning = containerState.equals("running", ignoreCase = true)

            val wgConf = extractSection(output, "---WG_CONF_BEGIN---", "---WG_CONF_END---")
            val pubKeyFile = extractSection(output, "---PUBKEY_BEGIN---", "---PUBKEY_END---").trim()
            val pskFile = extractSection(output, "---PSK_BEGIN---", "---PSK_END---").trim()
            val clientsJson = extractSection(output, "---CLIENTS_BEGIN---", "---CLIENTS_END---").ifEmpty { "[]" }

            val ifaceMap = parseWgInterfaceSection(wgConf)
            val listenPort = ifaceMap["ListenPort"]?.toIntOrNull() ?: 49691
            val rawAddress = ifaceMap["Address"] ?: "10.8.1.0/24"
            val subnetAddress = normalizeSubnetBase(rawAddress)

            val serverPubKey = pubKeyFile.ifEmpty {
                ifaceMap["PrivateKey"]?.let { priv ->
                    runCatching { KeyPair(Key.fromBase64(priv.trim())).publicKey.toBase64() }.getOrDefault("")
                }.orEmpty()
            }
            val psk = pskFile.ifEmpty {
                parseWgPeersSection(wgConf).firstNotNullOfOrNull { it["PresharedKey"] }.orEmpty()
            }

            val hasAwg3 = ServerProfile.AWG3_KEYS.any { ifaceMap.containsKey(it) }
            val hasAwg2 = ifaceMap.containsKey("S3") || ifaceMap.containsKey("S4") ||
                ifaceMap.containsKey("I1") || containerName == "amnezia-awg2"
            val protocolVersion = when {
                hasAwg3 -> "3.1"
                hasAwg2 -> "2.0"
                else -> "1.5"
            }

            val users = parseUsers(clientsJson, wgConf, "")

            return RemoteServerStatus(
                host = host,
                dockerInstalled = dockerInstalled,
                containerName = containerName,
                containerRunning = containerRunning,
                containerStatusText = when {
                    !dockerInstalled -> "Docker not installed"
                    containerName == null -> "AmneziaWG container not installed"
                    else -> containerStatus.ifEmpty { containerState }
                },
                serverPort = listenPort,
                subnetAddress = subnetAddress,
                serverPublicKey = serverPubKey,
                presharedKey = psk,
                protocolVersion = protocolVersion,
                clientCount = users.size,
                interfaceConfig = ifaceMap,
                osName = kv["OS_NAME"].orEmpty(),
                uptimeText = kv["UPTIME"].orEmpty(),
                cpuLoadText = kv["CPU_LOAD"].orEmpty(),
                memoryUsageText = kv["MEM_USAGE"].orEmpty(),
                diskUsageText = kv["DISK_USAGE"].orEmpty(),
                awgBinaryVersion = kv["AWG_VERSION"].orEmpty(),
                rebootRequired = kv["REBOOT_REQUIRED"] == "1"
            )
        }

        /**
         * Upgrades an existing server `wg0.conf` to include all AmneziaWG 3.1 (`amnezia-awg2`)
         * parameters while preserving existing keys, custom obfuscation values, PostUp/PostDown hooks,
         * and all `[Peer]` blocks.
         */
        internal fun upgradeWgConfToAwg31(
            wgConfText: String,
            headerProtectionKeyGenerator: () -> String = ::generateRandomBase64Key
        ): String {
            val existingIface = parseWgInterfaceSection(wgConfText)
            val defaultsToInject = linkedMapOf(
                "Jc" to "5",
                "Jmin" to "10",
                "Jmax" to "50",
                "S1" to "12",
                "S2" to "12",
                "S3" to "12",
                "S4" to "12",
                "H1" to "1",
                "H2" to "2",
                "H3" to "3",
                "H4" to "4",
                "HeaderProtectionKey" to (existingIface["HeaderProtectionKey"] ?: headerProtectionKeyGenerator()),
                "RekeyAfterTime" to "100-120",
                "RekeyTimeout" to "3-7",
                "RejectAfterTime" to "150-180",
                "KeepaliveTimeout" to "5-15",
                "MaxHandshakeAttempts" to "15-20",
                "RandomTrailers" to "on",
                "DisableCookies" to "on"
            )
            val missingEntries = defaultsToInject.filterKeys { key ->
                existingIface.keys.none { it.equals(key, ignoreCase = true) }
            }
            if (missingEntries.isEmpty()) return wgConfText

            val lines = wgConfText.lines()
            val out = StringBuilder()
            var inInterface = false
            var injected = false

            for (line in lines) {
                val trimmed = line.substringBefore('#').trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    if (inInterface && !injected) {
                        missingEntries.forEach { (k, v) -> out.appendLine("$k = $v") }
                        injected = true
                    }
                    inInterface = trimmed.equals("[Interface]", ignoreCase = true)
                }
                out.appendLine(line)
            }
            if (inInterface && !injected) {
                missingEntries.forEach { (k, v) -> out.appendLine("$k = $v") }
            }
            return out.toString().trimEnd() + "\n"
        }

        internal fun parseWgInterfaceSection(wgConf: String): Map<String, String> {
            val canonicalKeys = (
                listOf(
                    "PrivateKey", "Address", "ListenPort", "MTU", "DNS",
                    "Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4",
                    "H1", "H2", "H3", "H4", "I1", "I2", "I3", "I4", "I5"
                ) + ServerProfile.AWG3_KEYS
                ).associateBy { it.lowercase(Locale.ROOT) }

            val result = linkedMapOf<String, String>()
            var inInterface = false
            wgConf.lineSequence().forEach { rawLine ->
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                if (line.startsWith("[") && line.endsWith("]")) {
                    inInterface = line.equals("[Interface]", ignoreCase = true)
                    return@forEach
                }
                if (inInterface) {
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        val rawKey = line.substring(0, eq).trim()
                        val value = line.substring(eq + 1).trim()
                        val key = canonicalKeys[rawKey.lowercase(Locale.ROOT)] ?: rawKey
                        if (value.isNotEmpty()) {
                            result[key] = value
                        }
                    }
                }
            }
            return result
        }

        internal fun parseWgPeersSection(wgConf: String): List<Map<String, String>> {
            val peers = mutableListOf<Map<String, String>>()
            var currentPeer: MutableMap<String, String>? = null
            wgConf.lineSequence().forEach { rawLine ->
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                if (line.startsWith("[") && line.endsWith("]")) {
                    currentPeer?.takeIf { it.isNotEmpty() }?.let { peers.add(it) }
                    currentPeer = if (line.equals("[Peer]", ignoreCase = true)) linkedMapOf() else null
                    return@forEach
                }
                val peer = currentPeer ?: return@forEach
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val key = line.substring(0, eq).trim()
                    val value = line.substring(eq + 1).trim()
                    peer[key] = value
                }
            }
            currentPeer?.takeIf { it.isNotEmpty() }?.let { peers.add(it) }
            return peers
        }

        internal fun parseUsers(
            clientsTableJson: String,
            wgConfText: String,
            awgDumpOutput: String
        ): List<RemoteVpnUser> {
            // 1. Parse clientsTable
            val tableByClientId = linkedMapOf<String, Pair<String, String>>()
            runCatching {
                val arr = JSONArray(clientsTableJson.trim().ifEmpty { "[]" })
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val clientId = obj.optString("clientId", "").trim()
                    if (clientId.isEmpty()) continue
                    val userData = obj.optJSONObject("userData")
                    val clientName = userData?.optString("clientName", "")?.trim().orEmpty()
                        .ifEmpty { obj.optString("clientName", "Client ${i + 1}") }
                    val creationDate = userData?.optString("creationDate", "")?.trim().orEmpty()
                    tableByClientId[clientId] = clientName to creationDate
                }
            }

            // 2. Parse wg0.conf [Peer] blocks
            val peerIpByPubKey = linkedMapOf<String, String>()
            parseWgPeersSection(wgConfText).forEach { peer ->
                val pub = peer["PublicKey"]?.trim().orEmpty()
                val allowed = peer["AllowedIPs"]?.split(",")?.firstOrNull()?.trim().orEmpty()
                if (pub.isNotEmpty()) {
                    peerIpByPubKey[pub] = allowed
                }
            }

            // 3. Parse awg show wg0 dump
            data class RuntimePeerStats(
                val endpoint: String?,
                val allowedIps: String?,
                val handshakeSec: Long,
                val rxBytes: Long,
                val txBytes: Long
            )
            val runtimeByPubKey = mutableMapOf<String, RuntimePeerStats>()
            awgDumpOutput.lineSequence().forEach { line ->
                val parts = line.split('\t')
                // Peer dump lines have 8 columns: public_key, psk, endpoint, allowed_ips, latest_handshake, rx, tx, keepalive
                if (parts.size >= 7) {
                    val pub = parts[0].trim()
                    val endpoint = parts[2].trim().takeIf { it.isNotEmpty() && it != "(none)" }
                    val allowed = parts[3].trim().takeIf { it.isNotEmpty() && it != "(none)" }
                    val handshake = parts[4].trim().toLongOrNull() ?: 0L
                    val rx = parts[5].trim().toLongOrNull() ?: 0L
                    val tx = parts[6].trim().toLongOrNull() ?: 0L
                    runtimeByPubKey[pub] = RuntimePeerStats(endpoint, allowed, handshake, rx, tx)
                }
            }

            val allClientIds = linkedSetOf<String>().apply {
                addAll(tableByClientId.keys)
                addAll(peerIpByPubKey.keys)
            }

            return allClientIds.mapIndexed { idx, clientId ->
                val meta = tableByClientId[clientId]
                val runtime = runtimeByPubKey[clientId]
                val ip = peerIpByPubKey[clientId]
                    ?.ifEmpty { null }
                    ?: runtime?.allowedIps?.split(",")?.firstOrNull()?.trim()
                    ?: "--"
                val name = meta?.first?.ifEmpty { null } ?: "Client ${idx + 1} (${ip.substringBefore('/')})"
                val created = meta?.second.orEmpty()
                RemoteVpnUser(
                    clientId = clientId,
                    clientName = name,
                    clientIp = ip,
                    creationDate = created,
                    latestHandshakeEpochSec = runtime?.handshakeSec ?: 0L,
                    bytesRx = runtime?.rxBytes ?: 0L,
                    bytesTx = runtime?.txBytes ?: 0L,
                    endpoint = runtime?.endpoint
                )
            }
        }

        internal fun allocateNextClientIp(wgConfText: String, subnetAddress: String = "10.8.1.0"): String {
            val baseIp = normalizeSubnetBase(subnetAddress)
            val octets = baseIp.split(".")
            val prefix = if (octets.size == 4) "${octets[0]}.${octets[1]}.${octets[2]}." else "10.8.1."

            val usedLastOctets = mutableSetOf(0, 1, 255)
            // Also reserve whatever IP the server [Interface] Address uses
            val ifaceAddr = parseWgInterfaceSection(wgConfText)["Address"]
            ifaceAddr?.substringBefore('/')?.trim()?.let { addr ->
                if (addr.startsWith(prefix)) {
                    addr.removePrefix(prefix).toIntOrNull()?.let { usedLastOctets.add(it) }
                }
            }

            parseWgPeersSection(wgConfText).forEach { peer ->
                peer["AllowedIPs"]?.split(",")?.forEach { token ->
                    val ip = token.trim().substringBefore('/')
                    if (ip.startsWith(prefix)) {
                        ip.removePrefix(prefix).toIntOrNull()?.let { usedLastOctets.add(it) }
                    }
                }
            }

            val nextOctet = (2..254).firstOrNull { it !in usedLastOctets }
                ?: throw IllegalStateException("No free IPv4 addresses left in subnet ${prefix}0/24")
            return "$prefix$nextOctet"
        }

        internal fun appendPeerToWgConf(
            wgConfText: String,
            clientPublicKey: String,
            presharedKey: String,
            clientIp: String
        ): String {
            val cleanIp = clientIp.substringBefore('/').trim()
            val sb = StringBuilder(wgConfText.trimEnd())
            sb.append("\n\n[Peer]\n")
            sb.append("PublicKey = ${clientPublicKey.trim()}\n")
            if (presharedKey.isNotBlank()) {
                sb.append("PresharedKey = ${presharedKey.trim()}\n")
            }
            sb.append("AllowedIPs = $cleanIp/32\n")
            return sb.toString()
        }

        internal fun removePeerFromWgConf(wgConfText: String, targetPublicKey: String): String {
            val target = targetPublicKey.trim()
            val blocks = mutableListOf<List<String>>()
            var currentBlock = mutableListOf<String>()

            wgConfText.lines().forEach { line ->
                val trimmed = line.substringBefore('#').trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]") && currentBlock.isNotEmpty()) {
                    blocks.add(currentBlock)
                    currentBlock = mutableListOf(line)
                } else {
                    currentBlock.add(line)
                }
            }
            if (currentBlock.isNotEmpty()) {
                blocks.add(currentBlock)
            }

            val keptBlocks = blocks.filterNot { block ->
                val isPeer = block.firstOrNull { it.substringBefore('#').trim().isNotEmpty() }
                    ?.substringBefore('#')?.trim()?.equals("[Peer]", ignoreCase = true) == true
                if (!isPeer) return@filterNot false
                block.any { raw ->
                    val clean = raw.substringBefore('#').trim()
                    val eq = clean.indexOf('=')
                    eq > 0 &&
                        clean.substring(0, eq).trim().equals("PublicKey", ignoreCase = true) &&
                        clean.substring(eq + 1).trim() == target
                }
            }

            return keptBlocks.joinToString("\n") { it.joinToString("\n").trimEnd() }.trimEnd() + "\n"
        }

        internal fun appendClientToTable(
            clientsTableJson: String,
            clientId: String,
            clientName: String,
            creationDate: String
        ): String {
            val arr = runCatching { JSONArray(clientsTableJson.trim().ifEmpty { "[]" }) }
                .getOrElse { JSONArray() }
            val filtered = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("clientId") != clientId) {
                    filtered.put(obj)
                }
            }
            val newEntry = JSONObject().apply {
                put("clientId", clientId)
                put(
                    "userData",
                    JSONObject().apply {
                        put("clientName", clientName)
                        put("creationDate", creationDate)
                    }
                )
            }
            filtered.put(newEntry)
            return filtered.toString(4)
        }

        internal fun removeClientFromTable(clientsTableJson: String, clientId: String): String {
            val arr = runCatching { JSONArray(clientsTableJson.trim().ifEmpty { "[]" }) }
                .getOrElse { JSONArray() }
            val filtered = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("clientId").trim() != clientId.trim()) {
                    filtered.put(obj)
                }
            }
            return filtered.toString(4)
        }

        internal fun buildClientConfigResult(
            user: RemoteVpnUser,
            serverStatus: RemoteServerStatus,
            clientPrivateKey: String,
            clientPublicKey: String,
            presharedKey: String,
            clientIp: String,
            serverDescription: String,
            dns1: String = "1.1.1.1",
            dns2: String = "1.0.0.1"
        ): CreatedVpnUserResult {
            val cleanIp = clientIp.substringBefore('/').trim()
            val iface = serverStatus.interfaceConfig

            val awg3 = ServerProfile.AWG3_KEYS
                .mapNotNull { key -> iface[key]?.let { key to it } }
                .toMap()
                .ifEmpty { null }

            val keepalive = if (awg3 != null) "25-35" else "25"
            val mtu = iface["MTU"]?.toIntOrNull() ?: 1376

            val profile = ServerProfile(
                name = serverDescription,
                protocolType = ProtocolType.AMNEZIA_WG,
                host = serverStatus.host,
                port = serverStatus.serverPort,
                clientIp = "$cleanIp/32",
                dnsServers = listOf(dns1, dns2),
                publicKey = serverStatus.serverPublicKey,
                privateKey = clientPrivateKey,
                presharedKey = presharedKey.ifEmpty { null },
                allowedIps = listOf("0.0.0.0/0", "::/0"),
                jc = iface["Jc"]?.toIntOrNull() ?: 5,
                jmin = iface["Jmin"]?.toIntOrNull() ?: 10,
                jmax = iface["Jmax"]?.toIntOrNull() ?: 50,
                s1 = iface["S1"]?.toIntOrNull() ?: 12,
                s2 = iface["S2"]?.toIntOrNull() ?: 12,
                s3 = iface["S3"]?.toIntOrNull(),
                s4 = iface["S4"]?.toIntOrNull(),
                h1 = iface["H1"] ?: "1",
                h2 = iface["H2"] ?: "2",
                h3 = iface["H3"] ?: "3",
                h4 = iface["H4"] ?: "4",
                i1 = iface["I1"],
                i2 = iface["I2"],
                i3 = iface["I3"],
                i4 = iface["I4"],
                i5 = iface["I5"],
                awg3 = awg3,
                persistentKeepalive = keepalive,
                mtu = mtu
            )

            // Build the exact official Amnezia 3.1 JSON container matching amnezia_config_31.vpn
            val wgQuickTemplate = WgQuickConfigParser.serialize(
                profile.copy(dnsServers = listOf("\$PRIMARY_DNS", "\$SECONDARY_DNS"))
            )
            val lastConfig = JSONObject().apply {
                awg3?.forEach { (k, v) -> put(k, v) }
                profile.h1?.let { put("H1", it) }
                profile.h2?.let { put("H2", it) }
                profile.h3?.let { put("H3", it) }
                profile.h4?.let { put("H4", it) }
                profile.jc?.let { put("Jc", it.toString()) }
                profile.jmax?.let { put("Jmax", it.toString()) }
                profile.jmin?.let { put("Jmin", it.toString()) }
                profile.s1?.let { put("S1", it.toString()) }
                profile.s2?.let { put("S2", it.toString()) }
                profile.s3?.let { put("S3", it.toString()) }
                profile.s4?.let { put("S4", it.toString()) }
                put("allowed_ips", JSONArray().put("0.0.0.0/0").put("::/0"))
                put("clientId", clientPublicKey)
                put("client_ip", cleanIp)
                put("client_priv_key", clientPrivateKey)
                put("client_pub_key", clientPublicKey)
                put("config", wgQuickTemplate)
                put("hostName", serverStatus.host)
                put("mtu", mtu.toString())
                put("persistent_keep_alive", keepalive)
                put("port", serverStatus.serverPort)
                if (presharedKey.isNotEmpty()) {
                    put("psk_key", presharedKey)
                }
                put("server_pub_key", serverStatus.serverPublicKey)
            }

            val containerName = serverStatus.containerName ?: "amnezia-awg2"
            val awgObj = JSONObject().apply {
                awg3?.forEach { (k, v) -> put(k, v) }
                profile.h1?.let { put("H1", it) }
                profile.h2?.let { put("H2", it) }
                profile.h3?.let { put("H3", it) }
                profile.h4?.let { put("H4", it) }
                put("I1", profile.i1.orEmpty())
                put("I2", profile.i2.orEmpty())
                put("I3", profile.i3.orEmpty())
                put("I4", profile.i4.orEmpty())
                put("I5", profile.i5.orEmpty())
                profile.jc?.let { put("Jc", it.toString()) }
                profile.jmax?.let { put("Jmax", it.toString()) }
                profile.jmin?.let { put("Jmin", it.toString()) }
                profile.s1?.let { put("S1", it.toString()) }
                profile.s2?.let { put("S2", it.toString()) }
                profile.s3?.let { put("S3", it.toString()) }
                profile.s4?.let { put("S4", it.toString()) }
                put("last_config", lastConfig.toString())
                put("port", serverStatus.serverPort.toString())
                put("protocol_version", serverStatus.protocolVersion)
                put("subnet_address", serverStatus.subnetAddress)
                put("transport_proto", "udp")
            }

            val rootJson = JSONObject().apply {
                put(
                    "containers",
                    JSONArray().put(
                        JSONObject()
                            .put("awg", awgObj)
                            .put("container", containerName)
                    )
                )
                put("defaultContainer", containerName)
                put("description", serverDescription)
                put("dns1", dns1)
                put("dns2", dns2)
                put("format_version", 1)
                put("hostName", serverStatus.host)
            }

            val rawJsonString = rootJson.toString(2)
            val compressed = ZlibHelper.compressQt(rawJsonString.toByteArray(Charsets.UTF_8))
            val base64Url = Base64Compat.encodeUrlNoPadding(compressed).trim()
            val vpnUrl = "vpn://$base64Url"
            profile.rawConfig = vpnUrl

            return CreatedVpnUserResult(
                user = user,
                profile = profile,
                vpnUrl = vpnUrl,
                rawAmneziaJson = rawJsonString,
                wgQuickConfig = WgQuickConfigParser.serialize(profile)
            )
        }

        private fun normalizeSubnetBase(address: String): String {
            val ip = address.substringBefore('/').trim()
            val parts = ip.split(".")
            return if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}.0" else "10.8.1.0"
        }

        private fun encodeBase64SingleLine(bytes: ByteArray): String {
            return Base64Compat.encode(bytes).replace("\n", "").replace("\r", "")
        }
    }
}
