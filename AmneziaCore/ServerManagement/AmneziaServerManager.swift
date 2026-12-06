import Foundation
import CryptoKit

public enum AmneziaServerManagerError: Error, LocalizedError {
    case containerNotInstalled
    case containerNotRunning(String)
    case serverKeysMissing(String)
    case ipExhausted(String)
    case clientNotFound(String)
    case remoteCommandFailed(String)

    public var errorDescription: String? {
        switch self {
        case .containerNotInstalled:
            return "AmneziaWG container (amnezia-awg2) is not installed on this server yet."
        case .containerNotRunning(let name):
            return "Container '\(name)' is stopped. Start or restart the container first."
        case .serverKeysMissing(let detail):
            return "Server cryptographic keys or server config missing: \(detail)"
        case .ipExhausted(let subnet):
            return "No free client IP addresses left in subnet \(subnet)/24"
        case .clientNotFound(let id):
            return "Client '\(id)' was not found in the server config"
        case .remoteCommandFailed(let msg):
            return "Remote SSH operation failed: \(msg)"
        }
    }
}

/// Manages an AmneziaWG 3.1 (`amnezia-awg2` / `amnezia-awg`) Linux VPS over SSH:
/// - Server inspection (`docker ps`, server config, server keys, AWG 3.1 parameters). The server config is
///   `/opt/amnezia/awg/awg0.conf` (interface `awg0`) in `amnezia-awg2` and `wg0.conf` (`wg0`) in legacy `amnezia-awg`.
/// - 1-click AmneziaWG 3.1 Docker installation / provisioning, start, restart, stop
/// - User / Client management (`clientsTable` + server config + `awg show <iface> dump` live stats,
///   creating new users with Curve25519 keypair + next `/32` IP + live `awg syncconf` + `vpn://` 3.1 bundle,
///   and revoking users).
public final class AmneziaServerManager: Sendable {
    public let host: String
    public let executor: SshCommandExecutor

    public init(host: String, executor: SshCommandExecutor) {
        self.host = host
        self.executor = executor
    }

    public convenience init(credentials: SshCredentials, timeout: TimeInterval = 20) {
        self.init(host: credentials.host, executor: NativeSshSession(credentials: credentials, timeout: timeout))
    }

    // MARK: - 1. Inspect Server Status

    public func inspectServer() async throws -> AmneziaServerStatus {
        let script = """
        OS_DESC=$( (grep '^PRETTY_NAME=' /etc/os-release 2>/dev/null | cut -d= -f2- | tr -d '"') || uname -sr )
        UPTIME_STR=$(uptime -p 2>/dev/null || uptime | awk -F'up ' '{print $2}' | cut -d, -f1)
        MEM_STR=$(free -m 2>/dev/null | awk '/^Mem:/ {printf "%d/%d MB (%d%%)", $3, $2, ($2>0 ? $3*100/$2 : 0)}')
        DISK_STR=$(df -h / 2>/dev/null | awk 'NR==2 {printf "%s/%s (%s)", $3, $2, $5}')
        CPU_STR=$(cat /proc/loadavg 2>/dev/null | awk '{print $1, $2, $3}')
        if [ -f /var/run/reboot-required ]; then REBOOT_REQ=1; else REBOOT_REQ=0; fi
        if command -v docker >/dev/null 2>&1; then
            DOCKER_OK=1
        else
            DOCKER_OK=0
        fi
        echo "OS:$OS_DESC"
        echo "UPTIME:$UPTIME_STR"
        echo "MEM:$MEM_STR"
        echo "DISK:$DISK_STR"
        echo "CPU:$CPU_STR"
        echo "REBOOT:$REBOOT_REQ"
        echo "DOCKER:$DOCKER_OK"
        if [ "$DOCKER_OK" = "1" ]; then
            docker ps -a --format 'CONTAINER:{{.Names}}|{{.State}}' 2>/dev/null | grep -E '^CONTAINER:amnezia-awg2?\\|' || true
        fi
        """
        let out = try await executor.execute(script)
        var osDesc = "Linux"
        var uptime = ""
        var memUsage = ""
        var diskUsage = ""
        var cpuLoad = ""
        var rebootRequired = false
        var dockerInstalled = false
        var containers = [(name: String, running: Bool)]()

        for line in out.stdout.split(whereSeparator: \.isNewline) {
            if line.hasPrefix("OS:") {
                osDesc = String(line.dropFirst(3)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("UPTIME:") {
                uptime = String(line.dropFirst(7)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("MEM:") {
                memUsage = String(line.dropFirst(4)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("DISK:") {
                diskUsage = String(line.dropFirst(5)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("CPU:") {
                cpuLoad = String(line.dropFirst(4)).trimmingCharacters(in: .whitespaces)
            } else if line.hasPrefix("REBOOT:") {
                rebootRequired = line.dropFirst(7).trimmingCharacters(in: .whitespaces) == "1"
            } else if line.hasPrefix("DOCKER:") {
                dockerInstalled = line.dropFirst(7).trimmingCharacters(in: .whitespaces) == "1"
            } else if line.hasPrefix("CONTAINER:") {
                let parts = line.dropFirst(10).split(separator: "|")
                if parts.count >= 2 {
                    let name = String(parts[0])
                    let state = String(parts[1]).lowercased()
                    containers.append((name, state == "running"))
                }
            }
        }

        // Prefer amnezia-awg2 over amnezia-awg
        let chosen = containers.first(where: { $0.name == "amnezia-awg2" })
            ?? containers.first(where: { $0.name == "amnezia-awg" })

        var status = AmneziaServerStatus(
            host: host,
            osDescription: osDesc,
            uptime: uptime,
            isDockerInstalled: dockerInstalled,
            activeContainerName: chosen?.name,
            isContainerRunning: chosen?.running ?? false,
            memoryUsage: memUsage,
            diskUsage: diskUsage,
            cpuLoad: cpuLoad,
            isRebootRequired: rebootRequired
        )

        guard let container = chosen?.name, chosen?.running == true else {
            return status
        }

        let detailsScript = """
        docker exec \(container) sh -c '
        echo "---WG0---"
        cat /opt/amnezia/awg/awg0.conf 2>/dev/null || cat /opt/amnezia/awg/wg0.conf 2>/dev/null || true
        echo "---PUB---"
        cat /opt/amnezia/awg/wireguard_server_public_key.key 2>/dev/null || true
        echo "---PSK---"
        cat /opt/amnezia/awg/wireguard_psk.key 2>/dev/null || true
        echo "---VER---"
        (amneziawg-go --version 2>/dev/null || awg --version 2>/dev/null || wg --version 2>/dev/null || echo "") | head -n1
        '
        """
        let detailsOut = try await executor.execute(detailsScript)
        let parsed = Self.parseContainerConfigOutput(detailsOut.stdout)
        let sections = Self.splitMarkerSections(detailsOut.stdout)
        let rawVer = (sections["VER"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        status.serverPort = parsed.listenPort
        status.subnetAddress = parsed.subnetAddress
        status.serverPublicKey = parsed.serverPublicKey
        status.presharedKey = parsed.presharedKey
        status.awgParameters = parsed.awgParameters
        status.clientCount = parsed.peers.count
        status.awgVersion = rawVer.isEmpty ? (parsed.awgParameters.awg3 != nil ? "AWG 3.1" : "AWG 2.0") : rawVer
        return status
    }

    // MARK: - 2. List Users / Clients

    public func listClients(containerName: String? = nil) async throws -> [AmneziaRemoteClient] {
        let container = try await resolveRunningContainer(preferred: containerName)
        let script = """
        docker exec \(container) sh -c '
        echo "---CLIENTS_TABLE---"
        cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"
        echo "---WG0---"
        cat /opt/amnezia/awg/awg0.conf 2>/dev/null || cat /opt/amnezia/awg/wg0.conf 2>/dev/null || true
        echo "---DUMP---"
        (awg show awg0 dump || awg show wg0 dump || wg show wg0 dump) 2>/dev/null || true
        '
        """
        let out = try await executor.execute(script)
        return Self.parseClientsListOutput(out.stdout)
    }

    // MARK: - 3. Create New User ("User Oluşturma")

    public func createClient(
        clientName: String,
        containerName: String? = nil,
        serverDescription: String? = nil,
        primaryDns: String = "1.1.1.1",
        secondaryDns: String = "1.0.0.1"
    ) async throws -> CreatedClientBundle {
        let trimmedName = clientName.trimmingCharacters(in: .whitespacesAndNewlines)
        let finalClientName = trimmedName.isEmpty ? "Client" : trimmedName
        let container = try await resolveRunningContainer(preferred: containerName)
        let iface = try await resolveInterface(container: container)
        let conf = Self.configPath(forInterface: iface)

        // Fetch the live server config, clientsTable, server pubkey, psk
        let readScript = """
        docker exec \(container) sh -c '
        echo "---CLIENTS_TABLE---"
        cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"
        echo "---WG0---"
        cat \(conf) 2>/dev/null || true
        echo "---PUB---"
        cat /opt/amnezia/awg/wireguard_server_public_key.key 2>/dev/null || true
        echo "---PSK---"
        cat /opt/amnezia/awg/wireguard_psk.key 2>/dev/null || true
        '
        """
        let readOut = try await executor.execute(readScript)
        let sections = Self.splitMarkerSections(readOut.stdout)
        let wg0Conf = sections["WG0"] ?? ""
        let clientsTableRaw = sections["CLIENTS_TABLE"] ?? "[]"
        var serverPubKey = (sections["PUB"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var pskKey = (sections["PSK"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        // Without the live server config the key would miss the obfuscation settings and the server
        // would never see the peer: fail instead of handing out a config that cannot connect.
        let confLower = wg0Conf.lowercased()
        guard readOut.isSuccess, confLower.contains("[interface]"), confLower.contains("listenport") else {
            throw AmneziaServerManagerError.serverKeysMissing("Could not read \(conf) from \(container), nothing was changed")
        }

        let parsedWg0 = Self.parseServerWg0Conf(wg0Conf)
        if serverPubKey.isEmpty, let privB64 = parsedWg0.interfacePrivateKey,
           let privData = Data(base64Encoded: privB64),
           let privKey = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: privData) {
            serverPubKey = privKey.publicKey.rawRepresentation.base64EncodedString()
        }
        if pskKey.isEmpty {
            pskKey = parsedWg0.peers.first?.presharedKey ?? WireGuardKeyGenerator.generateSymmetricKeyBase64()
        }

        guard !serverPubKey.isEmpty else {
            throw AmneziaServerManagerError.serverKeysMissing("Could not read server public key from /opt/amnezia/awg/")
        }

        // Generate fresh client Curve25519 keypair
        let clientKeys = WireGuardKeyGenerator.generateKeyPair()

        // Allocate next free IP in server subnet
        let clientIp = try Self.allocateNextClientIp(
            subnetAddress: parsedWg0.subnetAddress,
            serverInterfaceIp: parsedWg0.interfaceIp,
            existingPeers: parsedWg0.peers
        )

        let dateFormatter = DateFormatter()
        dateFormatter.locale = Locale(identifier: "en_US_POSIX")
        dateFormatter.dateFormat = "EEE MMM d HH:mm:ss yyyy"
        let creationDate = dateFormatter.string(from: Date())

        // Build updated server config and clientsTable
        let updatedWg0 = Self.appendPeerToWg0Conf(
            wg0Conf,
            clientPublicKey: clientKeys.publicKeyBase64,
            presharedKey: pskKey,
            clientIpCidr: "\(clientIp)/32"
        )
        let updatedClientsTable = try Self.appendClientToClientsTable(
            clientsTableRaw,
            clientId: clientKeys.publicKeyBase64,
            clientName: finalClientName,
            creationDate: creationDate
        )

        // Write updated files via base64, enforce chmod 600, and live-sync wg0 (falling back to container restart if awg set/syncconf fails)
        let wg0B64 = Data(updatedWg0.utf8).base64EncodedString()
        let tableB64 = Data(updatedClientsTable.utf8).base64EncodedString()

        let applyScript = """
        docker exec \(container) sh -c '
        set -e
        echo "\(wg0B64)" | base64 -d > \(conf).tmp && mv \(conf).tmp \(conf)
        chmod 600 \(conf)
        echo "\(tableB64)" | base64 -d > /opt/amnezia/awg/clientsTable
        chmod 600 /opt/amnezia/awg/clientsTable
        if [ ! -s /opt/amnezia/awg/wireguard_psk.key ]; then
            echo "\(pskKey)" > /opt/amnezia/awg/wireguard_psk.key
            chmod 600 /opt/amnezia/awg/wireguard_psk.key
        fi
        ' && (
            docker exec \(container) sh -c '
            if command -v awg >/dev/null 2>&1; then
                awg set \(iface) peer "\(clientKeys.publicKeyBase64)" preshared-key /opt/amnezia/awg/wireguard_psk.key allowed-ips "\(clientIp)/32" 2>/dev/null
            elif command -v wg >/dev/null 2>&1; then
                wg set \(iface) peer "\(clientKeys.publicKeyBase64)" preshared-key /opt/amnezia/awg/wireguard_psk.key allowed-ips "\(clientIp)/32" 2>/dev/null
            else
                exit 1
            fi
            ' || docker restart \(container) >/dev/null 2>&1 || true
        )
        """
        let applyOut = try await executor.execute(applyScript)
        if !applyOut.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(applyOut.stderr.isEmpty ? applyOut.stdout : applyOut.stderr)
        }

        // Build full AmneziaWG 3.1 vpn:// payload and ServerProfile matching amnezia_config_31.vpn
        let bundle = try Self.buildClientBundle(
            clientName: finalClientName,
            creationDate: creationDate,
            clientPrivateKey: clientKeys.privateKeyBase64,
            clientPublicKey: clientKeys.publicKeyBase64,
            clientIp: clientIp,
            serverHost: host,
            serverPort: parsedWg0.listenPort,
            serverPublicKey: serverPubKey,
            presharedKey: pskKey,
            subnetAddress: parsedWg0.subnetAddress,
            awgParameters: parsedWg0.awgParameters,
            containerName: container,
            serverDescription: serverDescription ?? finalClientName,
            primaryDns: primaryDns,
            secondaryDns: secondaryDns
        )
        return bundle
    }

    // MARK: - 4. Revoke / Delete User

    public func revokeClient(clientId: String, containerName: String? = nil) async throws {
        let container = try await resolveRunningContainer(preferred: containerName)
        let iface = try await resolveInterface(container: container)
        let conf = Self.configPath(forInterface: iface)
        let readScript = """
        docker exec \(container) sh -c '
        echo "---CLIENTS_TABLE---"
        cat /opt/amnezia/awg/clientsTable 2>/dev/null || echo "[]"
        echo "---WG0---"
        cat \(conf) 2>/dev/null || true
        '
        """
        let readOut = try await executor.execute(readScript)
        let sections = Self.splitMarkerSections(readOut.stdout)
        let wg0Conf = sections["WG0"] ?? ""
        let clientsTableRaw = sections["CLIENTS_TABLE"] ?? "[]"
        // Never write back a config we failed to read: that would remove every user from the server.
        guard readOut.isSuccess, wg0Conf.lowercased().contains("[interface]") else {
            throw AmneziaServerManagerError.serverKeysMissing("Could not read \(conf) from \(container), nothing was changed")
        }

        let updatedWg0 = Self.removePeerFromWg0Conf(wg0Conf, clientPublicKey: clientId)
        let updatedTable = Self.removeClientFromClientsTable(clientsTableRaw, clientId: clientId)

        let wg0B64 = Data(updatedWg0.utf8).base64EncodedString()
        let tableB64 = Data(updatedTable.utf8).base64EncodedString()

        let applyScript = """
        docker exec \(container) sh -c '
        set -e
        echo "\(wg0B64)" | base64 -d > \(conf).tmp && mv \(conf).tmp \(conf)
        chmod 600 \(conf)
        echo "\(tableB64)" | base64 -d > /opt/amnezia/awg/clientsTable
        chmod 600 /opt/amnezia/awg/clientsTable
        ' && (
            docker exec \(container) sh -c '
            if command -v awg >/dev/null 2>&1; then
                awg set \(iface) peer "\(clientId)" remove 2>/dev/null
            elif command -v wg >/dev/null 2>&1; then
                wg set \(iface) peer "\(clientId)" remove 2>/dev/null
            else
                exit 1
            fi
            ' || docker restart \(container) >/dev/null 2>&1 || true
        )
        """
        let applyOut = try await executor.execute(applyScript)
        if !applyOut.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(applyOut.stderr.isEmpty ? applyOut.stdout : applyOut.stderr)
        }
    }

    // MARK: - 5. Container Lifecycle & 1-Click AmneziaWG 3.1 Provisioning

    public func restartContainer(containerName: String? = nil) async throws {
        let name = containerName ?? "amnezia-awg2"
        let out = try await executor.execute("docker restart \(name) || docker start \(name)")
        if !out.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(out.stderr.isEmpty ? out.stdout : out.stderr)
        }
    }

    public func stopContainer(containerName: String? = nil) async throws {
        let name = containerName ?? "amnezia-awg2"
        let out = try await executor.execute("docker stop \(name)")
        if !out.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(out.stderr.isEmpty ? out.stdout : out.stderr)
        }
    }

    // MARK: - 6. Update AmneziaWG Container & Upgrade Config to AWG 3.1

    /// Updates the AmneziaWG container (`amnezia-awg2` / `amnezia-awg`) while preserving all existing users,
    /// keys, and `clientsTable`: updates packages inside the container (and rebuilds
    /// `/opt/amnezia/amnezia-awg2/Dockerfile` if present), restores `/opt/amnezia/awg/`, and restarts the container.
    ///
    /// The server config is left untouched. Adding obfuscation settings to it would break every existing
    /// client key (including ones issued by the official Amnezia app), which lack them.
    public func updateAmneziaContainer(containerName: String? = nil) async throws -> ServerMaintenanceReport {
        let container = try await resolveRunningContainer(preferred: containerName)

        let updateScript = """
        set -e
        BACKUP_DIR="/tmp/amnezia_awg_backup_$$"
        mkdir -p "$BACKUP_DIR"
        docker cp "\(container):/opt/amnezia/awg/." "$BACKUP_DIR/"

        echo "=== Updating container packages ==="
        docker exec "\(container)" sh -c '
        if command -v apk >/dev/null 2>&1; then
            apk update && apk upgrade || true
        elif command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y && apt-get upgrade -y || true
        fi
        '

        if [ -f "/opt/amnezia/\(container)/Dockerfile" ]; then
            echo "=== Rebuilding Docker image for \(container) ==="
            docker build --pull -t "\(container)" "/opt/amnezia/\(container)" || true
        fi

        docker cp "$BACKUP_DIR/." "\(container):/opt/amnezia/awg/"
        rm -rf "$BACKUP_DIR"

        echo "=== Reloading AmneziaWG 3.1 interface ==="
        docker restart "\(container)" >/dev/null
        sleep 1
        docker exec "\(container)" sh -c '(amneziawg-go --version 2>/dev/null || awg --version 2>/dev/null || wg --version 2>/dev/null || echo "AmneziaWG 3.1 active") | head -n1'
        echo "AMNEZIA_UPDATE_OK"
        """

        let out = try await executor.execute(updateScript)
        let logText = [out.stdout, out.stderr]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n")

        if !out.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(logText.isEmpty ? "Amnezia update failed" : logText)
        }

        return ServerMaintenanceReport(
            title: "AmneziaWG Updated",
            summary: "Container '\(container)' updated and restarted with all existing users preserved.",
            logOutput: logText,
            isRebootRequired: false,
            succeeded: true
        )
    }

    /// Ensures all AmneziaWG 3.1 interface parameters exist in `wg0.conf` while keeping existing keys and `[Peer]` blocks intact.
    public static func upgradeWg0ConfToAwg31IfNeeded(_ wg0Conf: String) -> String {
        guard wg0Conf.lowercased().contains("[interface]") else { return wg0Conf }
        let parsed = parseServerWg0Conf(wg0Conf)
        var existingAwg3 = parsed.awgParameters.awg3 ?? [:]

        let defaults: [(String, String)] = [
            ("HeaderProtectionKey", existingAwg3["HeaderProtectionKey"] ?? WireGuardKeyGenerator.generateSymmetricKeyBase64()),
            ("RekeyAfterTime", "100-120"),
            ("RekeyTimeout", "3-7"),
            ("RejectAfterTime", "150-180"),
            ("KeepaliveTimeout", "5-15"),
            ("MaxHandshakeAttempts", "15-20"),
            ("RandomTrailers", "on"),
            ("DisableCookies", "on")
        ]

        var missingLines = [String]()
        for (key, defaultVal) in defaults where existingAwg3[key] == nil {
            existingAwg3[key] = defaultVal
            missingLines.append("\(key) = \(defaultVal)")
        }

        guard !missingLines.isEmpty else { return wg0Conf }

        // Insert missing AWG 3.1 keys at the end of the [Interface] section (before the first [Peer] section)
        let lines = wg0Conf.components(separatedBy: .newlines)
        var resultLines = [String]()
        var inserted = false

        for line in lines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if !inserted && trimmed == "[peer]" {
                if let last = resultLines.last, !last.trimmingCharacters(in: .whitespaces).isEmpty {
                    resultLines.append(contentsOf: missingLines)
                } else {
                    if !resultLines.isEmpty { resultLines.removeLast() }
                    resultLines.append(contentsOf: missingLines)
                    resultLines.append("")
                }
                inserted = true
            }
            resultLines.append(line)
        }

        if !inserted {
            resultLines.append(contentsOf: missingLines)
        }
        return resultLines.joined(separator: "\n")
    }

    // MARK: - 7. Update Server OS & Packages

    /// Runs non-interactive Linux OS & Docker package updates (`apt-get`, `dnf`, `yum`, or `apk`) and checks if a reboot is needed.
    public func updateServerPackages() async throws -> ServerMaintenanceReport {
        let script = """
        set -e
        echo "=== Starting Server OS & Security Package Update ==="
        if command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y
            apt-get upgrade -y -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold"
            apt-get autoremove -y
        elif command -v dnf >/dev/null 2>&1; then
            dnf upgrade -y
        elif command -v yum >/dev/null 2>&1; then
            yum update -y
        elif command -v apk >/dev/null 2>&1; then
            apk update && apk upgrade
        else
            echo "Unsupported package manager"
            exit 1
        fi
        if [ -f /var/run/reboot-required ]; then
            echo "REBOOT_REQUIRED:1"
        else
            echo "REBOOT_REQUIRED:0"
        fi
        echo "OS_UPDATE_OK"
        """
        let out = try await executor.execute(script)
        let logText = [out.stdout, out.stderr]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n")

        if !out.isSuccess {
            throw AmneziaServerManagerError.remoteCommandFailed(logText.isEmpty ? "Server OS update failed" : logText)
        }

        let rebootReq = out.stdout.contains("REBOOT_REQUIRED:1")
        let summary = rebootReq
            ? "Server OS packages updated. A system reboot is recommended to apply kernel updates."
            : "Server OS & Docker packages are up to date. No reboot required."

        return ServerMaintenanceReport(
            title: "Server OS Updated",
            summary: summary,
            logOutput: logText,
            isRebootRequired: rebootReq,
            succeeded: true
        )
    }

    // MARK: - 8. Fetch Container Logs / Health & Reboot Server

    public func fetchServerLogs(containerName: String? = nil, tailLines: Int = 40) async throws -> ServerMaintenanceReport {
        let container = containerName ?? "amnezia-awg2"
        let script = """
        echo "=== System Resources ==="
        uptime
        free -h 2>/dev/null || true
        df -h / 2>/dev/null || true
        echo ""
        echo "=== Container \(container) Status & WireGuard Interface ==="
        docker ps -a --filter "name=\(container)" --format "table {{.Names}}\\t{{.Status}}\\t{{.Ports}}" 2>/dev/null || true
        docker exec \(container) sh -c '(awg show || wg show) 2>/dev/null' || true
        echo ""
        echo "=== Recent Container Logs (last \(tailLines) lines) ==="
        docker logs --tail \(tailLines) \(container) 2>&1 || true
        """
        let out = try await executor.execute(script)
        let logText = [out.stdout, out.stderr]
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n")

        return ServerMaintenanceReport(
            title: "Server Health & Container Logs",
            summary: "Collected live system metrics, WireGuard interface state, and container logs.",
            logOutput: logText,
            isRebootRequired: false,
            succeeded: true
        )
    }

    public func rebootServer() async throws {
        _ = try? await executor.execute("nohup sh -c 'sleep 1 && (systemctl reboot || reboot || shutdown -r now)' >/dev/null 2>&1 &")
    }

    /// Provisions or re-initializes the `amnezia-awg2` container with AmneziaWG 3.1 parameters on a Linux VPS.
    public func provisionAmneziaWg31Server(
        port: UInt16 = 49691,
        subnetAddress: String = "10.8.1.0"
    ) async throws -> AmneziaServerStatus {
        let serverKeys = WireGuardKeyGenerator.generateKeyPair()
        let psk = WireGuardKeyGenerator.generateSymmetricKeyBase64()
        let headerProtectionKey = WireGuardKeyGenerator.generateSymmetricKeyBase64()

        let wg0Template = """
        [Interface]
        PrivateKey = \(serverKeys.privateKeyBase64)
        Address = \(subnetAddress)/24
        ListenPort = \(port)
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
        HeaderProtectionKey = \(headerProtectionKey)
        RekeyAfterTime = 100-120
        RekeyTimeout = 3-7
        RejectAfterTime = 150-180
        KeepaliveTimeout = 5-15
        MaxHandshakeAttempts = 15-20
        RandomTrailers = on
        DisableCookies = on
        """
        let wg0B64 = Data(wg0Template.utf8).base64EncodedString()

        let script = """
        set -e
        if ! command -v docker >/dev/null 2>&1; then
            curl -fsSL https://get.docker.com | sh
            systemctl enable --now docker || true
        fi
        sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || true
        mkdir -p /opt/amnezia/amnezia-awg2

        # If amnezia-awg2 container exists, ensure it is running; otherwise create/start it if image is present
        if docker ps -a --format '{{.Names}}' | grep -q '^amnezia-awg2$'; then
            docker start amnezia-awg2 >/dev/null
        elif docker images --format '{{.Repository}}' | grep -q '^amnezia-awg2$'; then
            docker run -d --name amnezia-awg2 --restart always --privileged --cap-add=NET_ADMIN --cap-add=SYS_MODULE --device=/dev/net/tun -p \(port):\(port)/udp amnezia-awg2
        elif docker ps -a --format '{{.Names}}' | grep -q '^amnezia-awg$'; then
            docker start amnezia-awg >/dev/null
        fi

        CONTAINER=$(docker ps --format '{{.Names}}' | grep -E '^amnezia-awg2?$' | head -n1)
        if [ -z "$CONTAINER" ]; then
            echo "NO_AWG_IMAGE"
            exit 2
        fi

        # amnezia-awg2 runs /opt/amnezia/awg/awg0.conf, the legacy amnezia-awg wg0.conf.
        # An existing server (either file present) is never touched: its keys back every issued config.
        if [ "$CONTAINER" = "amnezia-awg2" ]; then CONF=/opt/amnezia/awg/awg0.conf; else CONF=/opt/amnezia/awg/wg0.conf; fi
        docker exec -e CONF="$CONF" "$CONTAINER" sh -c '
        mkdir -p /opt/amnezia/awg
        if [ ! -f /opt/amnezia/awg/awg0.conf ] && [ ! -f /opt/amnezia/awg/wg0.conf ]; then
            echo "\(wg0B64)" | base64 -d > "$CONF"
            chmod 600 "$CONF"
            echo "\(serverKeys.privateKeyBase64)" > /opt/amnezia/awg/wireguard_server_private_key.key
            echo "\(serverKeys.publicKeyBase64)" > /opt/amnezia/awg/wireguard_server_public_key.key
            echo "\(psk)" > /opt/amnezia/awg/wireguard_psk.key
            echo "[]" > /opt/amnezia/awg/clientsTable
            (awg-quick down "$CONF" 2>/dev/null || wg-quick down "$CONF" 2>/dev/null || true)
            (awg-quick up "$CONF" || wg-quick up "$CONF")
        fi
        '
        """
        let out = try await executor.execute(script)
        if !out.isSuccess {
            if out.stdout.contains("NO_AWG_IMAGE") {
                throw AmneziaServerManagerError.remoteCommandFailed("Docker is running, but the 'amnezia-awg2' image is not built on this server yet.")
            }
            throw AmneziaServerManagerError.remoteCommandFailed(out.stderr.isEmpty ? out.stdout : out.stderr)
        }
        return try await inspectServer()
    }

    /// The tunnel interface of `container`: `awg0` (config `/opt/amnezia/awg/awg0.conf`) in the current
    /// `amnezia-awg2` container, `wg0` (`wg0.conf`) in the legacy `amnezia-awg` one. awg0.conf wins when
    /// both exist: older versions of this app wrote a stray wg0.conf into `amnezia-awg2` containers.
    private func resolveInterface(container: String) async throws -> String {
        let out = try await executor.execute(
            "docker exec \(container) sh -c 'if [ -f /opt/amnezia/awg/awg0.conf ]; then echo awg0; elif [ -f /opt/amnezia/awg/wg0.conf ]; then echo wg0; fi'"
        )
        return Self.interface(forContainer: container, detected: out.stdout.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    public static func interface(forContainer container: String, detected: String) -> String {
        if detected == "awg0" || detected == "wg0" { return detected }
        return container == "amnezia-awg" ? "wg0" : "awg0"
    }

    public static func configPath(forInterface iface: String) -> String {
        "/opt/amnezia/awg/\(iface).conf"
    }

    private func resolveRunningContainer(preferred: String?) async throws -> String {
        if let preferred, !preferred.isEmpty { return preferred }
        let status = try await inspectServer()
        guard let name = status.activeContainerName else {
            throw AmneziaServerManagerError.containerNotInstalled
        }
        guard status.isContainerRunning else {
            throw AmneziaServerManagerError.containerNotRunning(name)
        }
        return name
    }

    // MARK: - Pure Parsers & Mutators (Unit-Testable)

    public struct ParsedPeer: Equatable, Sendable {
        public var publicKey: String
        public var presharedKey: String?
        public var allowedIps: String
    }

    public struct ParsedServerWg0: Equatable, Sendable {
        public var interfacePrivateKey: String?
        public var interfaceIp: String
        public var subnetAddress: String
        public var listenPort: UInt16
        public var serverPublicKey: String
        public var presharedKey: String
        public var awgParameters: AwgParameters
        public var peers: [ParsedPeer]
    }

    public static func splitMarkerSections(_ text: String) -> [String: String] {
        var result = [String: String]()
        var currentKey: String?
        var currentLines = [String]()

        for rawLine in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let line = String(rawLine)
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("---") && trimmed.hasSuffix("---") && trimmed.count > 6 {
                if let key = currentKey {
                    result[key] = currentLines.joined(separator: "\n")
                }
                currentKey = String(trimmed.dropFirst(3).dropLast(3))
                currentLines.removeAll()
            } else if currentKey != nil {
                currentLines.append(line)
            }
        }
        if let key = currentKey {
            result[key] = currentLines.joined(separator: "\n")
        }
        return result
    }

    public static func parseContainerConfigOutput(_ output: String) -> ParsedServerWg0 {
        let sections = splitMarkerSections(output)
        let wg0 = sections["WG0"] ?? ""
        var parsed = parseServerWg0Conf(wg0)
        let pub = (sections["PUB"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let psk = (sections["PSK"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !pub.isEmpty { parsed.serverPublicKey = pub }
        if !psk.isEmpty { parsed.presharedKey = psk }
        return parsed
    }

    public static func parseServerWg0Conf(_ conf: String) -> ParsedServerWg0 {
        enum Section { case none, interface, peer }
        var section = Section.none
        var interfaceAttrs = [String: String]()
        var peers = [ParsedPeer]()
        var currentPeer = [String: String]()

        func flushPeer() {
            if let pub = currentPeer["publickey"], !pub.isEmpty {
                peers.append(ParsedPeer(
                    publicKey: pub,
                    presharedKey: currentPeer["presharedkey"],
                    allowedIps: currentPeer["allowedips"] ?? ""
                ))
            }
            currentPeer.removeAll()
        }

        for rawLine in conf.components(separatedBy: .newlines) {
            var line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if let commentIdx = line.firstIndex(of: "#") {
                line = String(line[..<commentIdx]).trimmingCharacters(in: .whitespacesAndNewlines)
            }
            guard !line.isEmpty else { continue }
            let lower = line.lowercased()
            if lower == "[interface]" {
                flushPeer()
                section = .interface
                continue
            } else if lower == "[peer]" {
                flushPeer()
                section = .peer
                continue
            }
            guard let eq = line.firstIndex(of: "=") else { continue }
            let key = line[..<eq].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let val = line[line.index(after: eq)...].trimmingCharacters(in: .whitespacesAndNewlines)
            switch section {
            case .interface:
                interfaceAttrs[key] = val
            case .peer:
                currentPeer[key] = val
            case .none:
                break
            }
        }
        flushPeer()

        let addressRaw = interfaceAttrs["address"]?.components(separatedBy: ",").first?.trimmingCharacters(in: .whitespaces) ?? "10.8.1.0/24"
        let interfaceIp = addressRaw.components(separatedBy: "/").first ?? "10.8.1.0"
        let ipParts = interfaceIp.split(separator: ".")
        let subnetAddress = ipParts.count == 4 ? "\(ipParts[0]).\(ipParts[1]).\(ipParts[2]).0" : "10.8.1.0"
        let listenPort = interfaceAttrs["listenport"].flatMap { UInt16($0) } ?? 49691

        let awg = AwgParameters(
            jc: interfaceAttrs["jc"].flatMap { UInt16($0) },
            jmin: interfaceAttrs["jmin"].flatMap { UInt16($0) },
            jmax: interfaceAttrs["jmax"].flatMap { UInt16($0) },
            s1: interfaceAttrs["s1"].flatMap { UInt16($0) },
            s2: interfaceAttrs["s2"].flatMap { UInt16($0) },
            s3: interfaceAttrs["s3"].flatMap { UInt16($0) },
            s4: interfaceAttrs["s4"].flatMap { UInt16($0) },
            h1: interfaceAttrs["h1"],
            h2: interfaceAttrs["h2"],
            h3: interfaceAttrs["h3"],
            h4: interfaceAttrs["h4"],
            i1: interfaceAttrs["i1"],
            i2: interfaceAttrs["i2"],
            i3: interfaceAttrs["i3"],
            i4: interfaceAttrs["i4"],
            i5: interfaceAttrs["i5"],
            awg3: Dictionary(uniqueKeysWithValues: AwgParameters.awg3Keys.compactMap { k in
                interfaceAttrs[k.lowercased()].map { (k, $0) }
            })
        )

        var derivedPub = ""
        if let privB64 = interfaceAttrs["privatekey"],
           let privData = Data(base64Encoded: privB64),
           let privKey = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: privData) {
            derivedPub = privKey.publicKey.rawRepresentation.base64EncodedString()
        }

        return ParsedServerWg0(
            interfacePrivateKey: interfaceAttrs["privatekey"],
            interfaceIp: interfaceIp,
            subnetAddress: subnetAddress,
            listenPort: listenPort,
            serverPublicKey: derivedPub,
            presharedKey: peers.first?.presharedKey ?? "",
            awgParameters: awg,
            peers: peers
        )
    }

    public static func parseClientsListOutput(_ output: String) -> [AmneziaRemoteClient] {
        let sections = splitMarkerSections(output)
        let tableRaw = sections["CLIENTS_TABLE"] ?? "[]"
        let wg0Raw = sections["WG0"] ?? ""
        let dumpRaw = sections["DUMP"] ?? ""

        // 1. Parse clientsTable JSON
        var tableMeta = [String: (name: String, date: String)]()
        var orderedTableIds = [String]()
        if let data = tableRaw.data(using: .utf8),
           let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] {
            for item in arr {
                guard let clientId = item["clientId"] as? String, !clientId.isEmpty else { continue }
                let userData = item["userData"] as? [String: Any]
                let name = (userData?["clientName"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "Client"
                let date = (userData?["creationDate"] as? String) ?? ""
                tableMeta[clientId] = (name.isEmpty ? "Client" : name, date)
                orderedTableIds.append(clientId)
            }
        }

        // 2. Parse wg0.conf peers
        let parsedWg0 = parseServerWg0Conf(wg0Raw)
        var peerIps = [String: String]()
        for peer in parsedWg0.peers {
            peerIps[peer.publicKey] = peer.allowedIps
        }

        // 3. Parse `awg show wg0 dump`
        struct DumpStats {
            var endpoint: String?
            var allowedIps: String?
            var latestHandshake: Date?
            var rxBytes: UInt64 = 0
            var txBytes: UInt64 = 0
        }
        var dumpMap = [String: DumpStats]()
        for line in dumpRaw.split(whereSeparator: \.isNewline) {
            let cols = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            // Peer dump lines have 8 tab-separated columns
            guard cols.count >= 7 else { continue }
            let pubKey = cols[0]
            let ep = cols[2] == "(none)" ? nil : cols[2]
            let allowed = cols[3]
            let hsEpoch = Int64(cols[4]) ?? 0
            let rx = UInt64(cols[5]) ?? 0
            let tx = UInt64(cols[6]) ?? 0
            dumpMap[pubKey] = DumpStats(
                endpoint: ep,
                allowedIps: allowed,
                latestHandshake: hsEpoch > 0 ? Date(timeIntervalSince1970: TimeInterval(hsEpoch)) : nil,
                rxBytes: rx,
                txBytes: tx
            )
        }

        // 4. Merge all clients preserving order
        var seen = Set<String>()
        var allIds = [String]()
        for id in orderedTableIds where !seen.contains(id) {
            seen.insert(id)
            allIds.append(id)
        }
        for peer in parsedWg0.peers where !seen.contains(peer.publicKey) {
            seen.insert(peer.publicKey)
            allIds.append(peer.publicKey)
        }

        return allIds.map { id in
            let meta = tableMeta[id]
            let dump = dumpMap[id]
            let ip = peerIps[id] ?? dump?.allowedIps ?? ""
            let shortIp = ip.components(separatedBy: "/").first ?? ip
            let defaultName = shortIp.isEmpty ? "Client (\(id.prefix(6)))" : "Client (\(shortIp))"
            return AmneziaRemoteClient(
                clientId: id,
                clientName: meta?.name ?? defaultName,
                ipAddress: ip,
                creationDate: meta?.date ?? "",
                latestHandshake: dump?.latestHandshake,
                rxBytes: dump?.rxBytes ?? 0,
                txBytes: dump?.txBytes ?? 0,
                endpoint: dump?.endpoint
            )
        }
    }

    public static func allocateNextClientIp(
        subnetAddress: String,
        serverInterfaceIp: String,
        existingPeers: [ParsedPeer]
    ) throws -> String {
        let parts = subnetAddress.split(separator: ".")
        let prefix = parts.count >= 3 ? "\(parts[0]).\(parts[1]).\(parts[2])" : "10.8.1"

        var usedOctets = Set<Int>([0, 255])
        if let serverLast = serverInterfaceIp.split(separator: ".").last, let sOctet = Int(serverLast) {
            usedOctets.insert(sOctet)
        }

        for peer in existingPeers {
            for token in peer.allowedIps.components(separatedBy: ",") {
                let ipOnly = token.trimmingCharacters(in: .whitespaces).components(separatedBy: "/").first ?? ""
                let ipOctets = ipOnly.split(separator: ".")
                if ipOctets.count == 4, "\(ipOctets[0]).\(ipOctets[1]).\(ipOctets[2])" == prefix,
                   let last = Int(ipOctets[3]) {
                    usedOctets.insert(last)
                }
            }
        }

        for candidate in 1...254 where !usedOctets.contains(candidate) {
            return "\(prefix).\(candidate)"
        }
        throw AmneziaServerManagerError.ipExhausted("\(prefix).0")
    }

    public static func appendPeerToWg0Conf(
        _ wg0Conf: String,
        clientPublicKey: String,
        presharedKey: String,
        clientIpCidr: String
    ) -> String {
        var base = wg0Conf.trimmingCharacters(in: .whitespacesAndNewlines)
        base += "\n\n[Peer]\n"
        base += "PublicKey = \(clientPublicKey)\n"
        if !presharedKey.isEmpty {
            base += "PresharedKey = \(presharedKey)\n"
        }
        base += "AllowedIPs = \(clientIpCidr)\n"
        return base
    }

    public static func removePeerFromWg0Conf(_ wg0Conf: String, clientPublicKey: String) -> String {
        let lines = wg0Conf.components(separatedBy: .newlines)
        var outputBlocks = [[String]]()
        var currentBlock = [String]()

        for line in lines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if trimmed == "[interface]" || trimmed == "[peer]" {
                if !currentBlock.isEmpty {
                    outputBlocks.append(currentBlock)
                }
                currentBlock = [line]
            } else {
                currentBlock.append(line)
            }
        }
        if !currentBlock.isEmpty {
            outputBlocks.append(currentBlock)
        }

        let filtered = outputBlocks.filter { block in
            let isPeer = block.first?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == "[peer]"
            guard isPeer else { return true }
            let matchesKey = block.contains { raw in
                guard let eq = raw.firstIndex(of: "=") else { return false }
                let k = raw[..<eq].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                let v = raw[raw.index(after: eq)...].trimmingCharacters(in: .whitespacesAndNewlines)
                return k == "publickey" && v == clientPublicKey
            }
            return !matchesKey
        }

        return filtered
            .map { $0.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n\n") + "\n"
    }

    public static func appendClientToClientsTable(
        _ tableJson: String,
        clientId: String,
        clientName: String,
        creationDate: String
    ) throws -> String {
        var array = [[String: Any]]()
        if let data = tableJson.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] {
            array = parsed.filter { ($0["clientId"] as? String) != clientId }
        }
        let entry: [String: Any] = [
            "clientId": clientId,
            "userData": [
                "clientName": clientName,
                "creationDate": creationDate
            ]
        ]
        array.append(entry)
        let outData = try JSONSerialization.data(withJSONObject: array, options: [.prettyPrinted, .sortedKeys])
        return String(data: outData, encoding: .utf8) ?? "[]"
    }

    public static func removeClientFromClientsTable(_ tableJson: String, clientId: String) -> String {
        guard let data = tableJson.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return "[]"
        }
        let filtered = parsed.filter { ($0["clientId"] as? String) != clientId }
        guard let outData = try? JSONSerialization.data(withJSONObject: filtered, options: [.prettyPrinted, .sortedKeys]),
              let str = String(data: outData, encoding: .utf8) else {
            return "[]"
        }
        return str
    }

    public static func buildClientBundle(
        clientName: String,
        creationDate: String,
        clientPrivateKey: String,
        clientPublicKey: String,
        clientIp: String,
        serverHost: String,
        serverPort: UInt16,
        serverPublicKey: String,
        presharedKey: String,
        subnetAddress: String,
        awgParameters: AwgParameters,
        containerName: String = "amnezia-awg2",
        serverDescription: String,
        primaryDns: String = "1.1.1.1",
        secondaryDns: String = "1.0.0.1"
    ) throws -> CreatedClientBundle {
        let isAwg3 = !(awgParameters.awg3?.isEmpty ?? true)
        let keepaliveRange: String? = isAwg3 ? "25-35" : nil
        let keepaliveSingle: UInt16? = isAwg3 ? nil : 25

        var profile = ServerProfile(
            name: serverDescription,
            protocolType: .amneziaWg,
            endpointHost: serverHost,
            endpointPort: serverPort,
            clientPrivateKey: clientPrivateKey,
            serverPublicKey: serverPublicKey,
            presharedKey: presharedKey,
            clientAddresses: ["\(clientIp)/32"],
            dnsServers: [primaryDns, secondaryDns],
            allowedIps: ["0.0.0.0/0", "::/0"],
            mtu: 1376,
            persistentKeepalive: keepaliveSingle,
            persistentKeepaliveRange: keepaliveRange,
            awgParameters: awgParameters
        )

        let wgQuick = WgQuickConfigParser.serialize(profile)

        // Build full Amnezia 3.1 JSON structure matching /Users/oktay/Desktop/amnezia_config_31.vpn
        var lastConfigDict: [String: Any] = [
            "allowed_ips": ["0.0.0.0/0", "::/0"],
            "clientId": clientPublicKey,
            "client_ip": clientIp,
            "client_priv_key": clientPrivateKey,
            "client_pub_key": clientPublicKey,
            "config": wgQuick,
            "hostName": serverHost,
            "mtu": "1376",
            "persistent_keep_alive": keepaliveRange ?? "25",
            "port": Int(serverPort),
            "psk_key": presharedKey,
            "server_pub_key": serverPublicKey
        ]
        for (k, v) in awgParameters.configDictionary {
            lastConfigDict[k] = v
        }
        let lastConfigData = try JSONSerialization.data(withJSONObject: lastConfigDict, options: [.sortedKeys])
        let lastConfigString = String(data: lastConfigData, encoding: .utf8) ?? "{}"

        var awgContainerObj: [String: Any] = [
            "I1": awgParameters.i1 ?? "",
            "I2": awgParameters.i2 ?? "",
            "I3": awgParameters.i3 ?? "",
            "I4": awgParameters.i4 ?? "",
            "I5": awgParameters.i5 ?? "",
            "last_config": lastConfigString,
            "port": "\(serverPort)",
            "subnet_address": subnetAddress,
            "transport_proto": "udp"
        ]
        if isAwg3 {
            awgContainerObj["protocol_version"] = "3.1"
        }
        for (k, v) in awgParameters.configDictionary {
            awgContainerObj[k] = v
        }

        let rootJson: [String: Any] = [
            "containers": [
                [
                    "awg": awgContainerObj,
                    "container": containerName
                ]
            ],
            "defaultContainer": containerName,
            "description": serverDescription,
            "dns1": primaryDns,
            "dns2": secondaryDns,
            "format_version": 1,
            "hostName": serverHost
        ]

        let rootData = try JSONSerialization.data(withJSONObject: rootJson, options: [.prettyPrinted, .sortedKeys])
        let compressed = try ZlibHelper.compressQt(rootData)
        let vpnUrl = "vpn://\(AmneziaUrlDecoder.encodeBase64URL(compressed))"
        profile.rawConfig = vpnUrl

        let remoteClient = AmneziaRemoteClient(
            clientId: clientPublicKey,
            clientName: clientName,
            ipAddress: "\(clientIp)/32",
            creationDate: creationDate
        )

        return CreatedClientBundle(
            client: remoteClient,
            profile: profile,
            vpnUrl: vpnUrl,
            wgQuickConfig: wgQuick
        )
    }
}
