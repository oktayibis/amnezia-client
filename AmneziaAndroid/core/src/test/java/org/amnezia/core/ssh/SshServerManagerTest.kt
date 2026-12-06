package org.amnezia.core.ssh

import kotlinx.coroutines.test.runTest
import org.amnezia.core.models.ProtocolType
import org.amnezia.core.parsers.AmneziaUrlDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshServerManagerTest {

    private val sampleWg0Conf = """
        [Interface]
        PrivateKey = JXi9jw8SSoFKSsIKPVtKNcXT3odWNvLDiAI5tqU/fd4=
        Address = 10.8.1.0/24
        ListenPort = 49691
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
        HeaderProtectionKey = x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk=
        RekeyAfterTime = 100-120
        RekeyTimeout = 3-7
        RejectAfterTime = 150-180
        KeepaliveTimeout = 5-15
        MaxHandshakeAttempts = 15-20
        RandomTrailers = on
        DisableCookies = on

        [Peer]
        PublicKey = IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=
        PresharedKey = 9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=
        AllowedIPs = 10.8.1.2/32

        [Peer]
        PublicKey = HngO/50yaei3oa3z0RPGA7aNeyM9gc6M75UX5hNf0lU=
        PresharedKey = 9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=
        AllowedIPs = 10.8.1.3/32
    """.trimIndent()

    private val sampleClientsTable = """
        [
          {
            "clientId": "IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=",
            "userData": {
              "clientName": "Oktay iPhone",
              "creationDate": "Thu Nov 26 20:00:00 2026"
            }
          },
          {
            "clientId": "HngO/50yaei3oa3z0RPGA7aNeyM9gc6M75UX5hNf0lU=",
            "userData": {
              "clientName": "Philips Android TV",
              "creationDate": "Thu Nov 26 21:00:00 2026"
            }
          }
        ]
    """.trimIndent()

    private val sampleAwgDump = """
        JXi9jw8SSoFKSsIKPVtKNcXT3odWNvLDiAI5tqU/fd4=	LH3KenRsV9hD0klYtiDtIh8EXip5URjU0URUrUEivxs=	49691	off
        IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=	9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=	203.0.113.5:54321	10.8.1.2/32	1795729700	12500000	5900000	25
        HngO/50yaei3oa3z0RPGA7aNeyM9gc6M75UX5hNf0lU=	9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=	(none)	10.8.1.3/32	0	0	0	25
    """.trimIndent()

    @Test
    fun allocatesNextAvailableIpInSubnet() {
        val nextIp = SshServerManager.allocateNextClientIp(sampleWg0Conf, "10.8.1.0")
        assertEquals("10.8.1.4", nextIp)
    }

    @Test
    fun parsesUsersMergingClientsTableWgConfAndRuntimeDump() {
        val users = SshServerManager.parseUsers(sampleClientsTable, sampleWg0Conf, sampleAwgDump)
        assertEquals(2, users.size)

        val first = users[0]
        assertEquals("Oktay iPhone", first.clientName)
        assertEquals("10.8.1.2/32", first.clientIp)
        assertEquals(1795729700L, first.latestHandshakeEpochSec)
        assertEquals(12_500_000L, first.bytesRx)
        assertEquals(5_900_000L, first.bytesTx)
        assertEquals("203.0.113.5:54321", first.endpoint)

        val second = users[1]
        assertEquals("Philips Android TV", second.clientName)
        assertEquals("10.8.1.3/32", second.clientIp)
        assertEquals(0L, second.latestHandshakeEpochSec)
    }

    @Test
    fun createUserAndRevokeUserEndToEndWithMockSsh() = runTest {
        var currentWgConf = sampleWg0Conf
        var currentClientsTable = sampleClientsTable
        val executedCommands = mutableListOf<String>()

        val mockExecutor = SshExecutor { cmd ->
            executedCommands.add(cmd)
            val output = buildString {
                if (cmd.contains("DOCKER_INSTALLED=1")) {
                    appendLine("DOCKER_INSTALLED=1")
                    appendLine("CONTAINER_NAME=amnezia-awg2")
                    appendLine("CONTAINER_STATUS=Up 3 hours")
                    appendLine("CONTAINER_STATE=running")
                }
                if (cmd.contains("---WG_CONF_BEGIN---")) {
                    appendLine("---WG_CONF_BEGIN---")
                    appendLine(currentWgConf)
                    appendLine("---WG_CONF_END---")
                }
                if (cmd.contains("---PUBKEY_BEGIN---")) {
                    appendLine("---PUBKEY_BEGIN---")
                    appendLine("LH3KenRsV9hD0klYtiDtIh8EXip5URjU0URUrUEivxs=")
                    appendLine("---PUBKEY_END---")
                }
                if (cmd.contains("---PSK_BEGIN---")) {
                    appendLine("---PSK_BEGIN---")
                    appendLine("9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=")
                    appendLine("---PSK_END---")
                }
                if (cmd.contains("---CLIENTS_BEGIN---")) {
                    appendLine("---CLIENTS_BEGIN---")
                    appendLine(currentClientsTable)
                    appendLine("---CLIENTS_END---")
                }
            }
            SshCommandResult(exitCode = 0, stdout = output, stderr = "")
        }

        val manager = SshServerManager(mockExecutor, "94.138.209.154")
        val status = manager.inspectServer()
        assertTrue(status.dockerInstalled)
        assertEquals("amnezia-awg2", status.containerName)
        assertTrue(status.containerRunning)
        assertEquals("3.1", status.protocolVersion)
        assertEquals(49691, status.serverPort)
        assertEquals(2, status.clientCount)

        // Create a new user
        val created = manager.createUser(
            clientName = "MacBook Pro",
            serverDescription = "Server 1"
        )
        assertEquals("MacBook Pro", created.user.clientName)
        assertEquals("10.8.1.4/32", created.user.clientIp)
        assertTrue(created.vpnUrl.startsWith("vpn://"))

        // Decode the generated vpn:// URL using AmneziaUrlDecoder to verify 100% AWG 3.1 compatibility
        val decodedProfile = AmneziaUrlDecoder.decode(created.vpnUrl)
        assertEquals(ProtocolType.AMNEZIA_WG, decodedProfile.protocolType)
        assertEquals("94.138.209.154", decodedProfile.host)
        assertEquals(49691, decodedProfile.port)
        assertEquals("10.8.1.4/32", decodedProfile.clientIp)
        assertEquals("LH3KenRsV9hD0klYtiDtIh8EXip5URjU0URUrUEivxs=", decodedProfile.publicKey)
        assertEquals("9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=", decodedProfile.presharedKey)
        assertEquals("25-35", decodedProfile.persistentKeepalive)
        assertNotNull(decodedProfile.awg3)
        assertEquals("x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk=", decodedProfile.awg3!!["HeaderProtectionKey"])
        assertEquals("100-120", decodedProfile.awg3!!["RekeyAfterTime"])
        assertEquals("on", decodedProfile.awg3!!["RandomTrailers"])
        assertEquals("on", decodedProfile.awg3!!["DisableCookies"])

        // amnezia-awg2 keeps its config in awg0.conf (interface awg0), like the official app's server scripts
        val createCmd = executedCommands.last()
        assertTrue(createCmd.contains("chmod 600 /opt/amnezia/awg/awg0.conf /opt/amnezia/awg/clientsTable"))
        assertTrue(createCmd.contains("awg set awg0 peer"))
        assertFalse(createCmd.contains("/opt/amnezia/awg/wg0.conf"))
        assertTrue(createCmd.contains("docker restart \"amnezia-awg2\""))

        // Revoke user and verify script
        manager.revokeUser(created.user.clientId, containerName = "amnezia-awg2")
        val revokeCmd = executedCommands.last()
        assertTrue(revokeCmd.contains("chmod 600 /opt/amnezia/awg/awg0.conf /opt/amnezia/awg/clientsTable"))
        assertTrue(revokeCmd.contains("awg set awg0 peer \"${created.user.clientId}\" remove"))
        assertTrue(revokeCmd.contains("docker restart \"amnezia-awg2\""))

        // Test peer removal helper
        val withNewPeer = SshServerManager.appendPeerToWgConf(
            sampleWg0Conf,
            created.user.clientId,
            "9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=",
            "10.8.1.4"
        )
        assertTrue(withNewPeer.contains(created.user.clientId))
        val afterRemoval = SshServerManager.removePeerFromWgConf(withNewPeer, created.user.clientId)
        assertFalse(afterRemoval.contains(created.user.clientId))
        assertTrue(afterRemoval.contains("10.8.1.2/32"))
        assertTrue(afterRemoval.contains("10.8.1.3/32"))
    }

    @Test
    fun upgradesLegacyWgConfToAwg31AndExecutesUpdateActions() = runTest {
        val legacyWgConf = """
            [Interface]
            PrivateKey = JXi9jw8SSoFKSsIKPVtKNcXT3odWNvLDiAI5tqU/fd4=
            Address = 10.8.1.0/24
            ListenPort = 49691
            Jc = 4
            Jmin = 10
            Jmax = 50
            S1 = 15
            S2 = 30
            H1 = 111
            H2 = 222
            H3 = 333
            H4 = 444

            [Peer]
            PublicKey = IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=
            AllowedIPs = 10.8.1.2/32
        """.trimIndent()

        val upgraded = SshServerManager.upgradeWgConfToAwg31(legacyWgConf) {
            "x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk="
        }
        val iface = SshServerManager.parseWgInterfaceSection(upgraded)
        // Preserves existing custom Jc=4, S1=15, H1=111
        assertEquals("4", iface["Jc"])
        assertEquals("15", iface["S1"])
        assertEquals("111", iface["H1"])
        // Injects missing AWG 2.0/3.1 fields
        assertEquals("12", iface["S3"])
        assertEquals("12", iface["S4"])
        assertEquals("x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk=", iface["HeaderProtectionKey"])
        assertEquals("100-120", iface["RekeyAfterTime"])
        assertEquals("3-7", iface["RekeyTimeout"])
        assertEquals("150-180", iface["RejectAfterTime"])
        assertEquals("5-15", iface["KeepaliveTimeout"])
        assertEquals("15-20", iface["MaxHandshakeAttempts"])
        assertEquals("on", iface["RandomTrailers"])
        assertEquals("on", iface["DisableCookies"])
        // Preserves existing peers
        assertEquals(1, SshServerManager.parseWgPeersSection(upgraded).size)

        val mockExecutor = SshExecutor { cmd ->
            val out = buildString {
                appendLine("OS_NAME=Ubuntu 24.04 LTS")
                appendLine("UPTIME=up 14 days")
                appendLine("CPU_LOAD=0.12 0.08 0.05")
                appendLine("MEM_USAGE=410/1980 MB (21%)")
                appendLine("DISK_USAGE=6.2G/25G (25%)")
                appendLine("REBOOT_REQUIRED=1")
                appendLine("DOCKER_INSTALLED=1")
                appendLine("CONTAINER_NAME=amnezia-awg2")
                appendLine("CONTAINER_STATUS=Up 2 hours")
                appendLine("CONTAINER_STATE=running")
                appendLine("AWG_VERSION=amneziawg-go v3.1")
                if (cmd.contains("---WG_CONF_BEGIN---")) {
                    appendLine("---WG_CONF_BEGIN---")
                    appendLine(upgraded)
                    appendLine("---WG_CONF_END---")
                }
            }
            SshCommandResult(0, out, "")
        }

        val manager = SshServerManager(mockExecutor, "94.138.209.154")
        val status = manager.inspectServer()
        assertEquals("Ubuntu 24.04 LTS", status.osName)
        assertEquals("410/1980 MB (21%)", status.memoryUsageText)
        assertEquals("amneziawg-go v3.1", status.awgBinaryVersion)
        assertTrue(status.rebootRequired)

        val amneziaUpdate = manager.updateAmneziaContainer()
        assertTrue(amneziaUpdate.success)
        assertNotNull(amneziaUpdate.updatedStatus)

        val osUpdate = manager.updateServerOs()
        assertTrue(osUpdate.success)

        val logsOut = manager.fetchContainerLogs()
        assertTrue(logsOut.success)

        val rebootOut = manager.rebootServer()
        assertTrue(rebootOut.success)
    }

    @Test
    fun serverConfigFollowsTheContainerLayout() {
        // What is on disk wins: a stray wg0.conf next to awg0.conf must not be picked.
        assertEquals("awg0", SshServerManager.interfaceFor("amnezia-awg2", "awg0"))
        assertEquals("wg0", SshServerManager.interfaceFor("amnezia-awg", "wg0"))
        // Nothing on disk yet: fall back to the official layout of each container.
        assertEquals("awg0", SshServerManager.interfaceFor("amnezia-awg2", ""))
        assertEquals("wg0", SshServerManager.interfaceFor("amnezia-awg", ""))
        assertEquals("/opt/amnezia/awg/awg0.conf", SshServerManager.configPathFor("awg0"))
    }

    @Test
    fun createUserFailsInsteadOfIssuingAKeyWithoutTheServerConfig() = runTest {
        val executor = SshExecutor { cmd ->
            val out = buildString {
                if (cmd.contains("DOCKER_INSTALLED=1")) {
                    appendLine("DOCKER_INSTALLED=1")
                    appendLine("CONTAINER_NAME=amnezia-awg2")
                    appendLine("CONTAINER_STATE=running")
                }
                if (cmd.contains("---WG_CONF_BEGIN---")) {
                    appendLine("---WG_CONF_BEGIN---")
                    appendLine("---WG_CONF_END---")
                }
                if (cmd.contains("---CLIENTS_BEGIN---")) {
                    appendLine("---CLIENTS_BEGIN---")
                    appendLine("[]")
                    appendLine("---CLIENTS_END---")
                }
            }
            SshCommandResult(exitCode = 0, stdout = out, stderr = "")
        }
        val manager = SshServerManager(executor, "203.0.113.1")
        val error = runCatching { manager.createUser(clientName = "Phone") }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }

    @Test
    fun containerUpdateNeverRewritesTheServerConfig() = runTest {
        val commands = mutableListOf<String>()
        val executor = SshExecutor { cmd ->
            commands.add(cmd)
            val out = if (cmd.contains("DOCKER_INSTALLED=1")) {
                "DOCKER_INSTALLED=1\nCONTAINER_NAME=amnezia-awg2\nCONTAINER_STATE=running\n"
            } else ""
            SshCommandResult(exitCode = 0, stdout = out, stderr = "")
        }
        SshServerManager(executor, "203.0.113.1").updateAmneziaContainer()
        assertTrue(commands.none { it.contains("base64 -d >") && it.contains(".conf") })
    }
}
