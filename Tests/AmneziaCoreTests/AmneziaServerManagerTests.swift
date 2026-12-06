import XCTest
@testable import AmneziaCore

private final class MockSshExecutor: SshCommandExecutor, @unchecked Sendable {
    var wg0Conf: String
    var clientsTable: String
    var serverPubKey: String
    var pskKey: String
    var dumpOutput: String
    var executedCommands: [String] = []

    init(
        wg0Conf: String,
        clientsTable: String = "[]",
        serverPubKey: String = "LH3KenRsV9hD0klYtiDtIh8EXip5URjU0URUrUEivxs=",
        pskKey: String = "9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=",
        dumpOutput: String = ""
    ) {
        self.wg0Conf = wg0Conf
        self.clientsTable = clientsTable
        self.serverPubKey = serverPubKey
        self.pskKey = pskKey
        self.dumpOutput = dumpOutput
    }

    func execute(_ command: String) async throws -> SshCommandOutput {
        executedCommands.append(command)

        if command.contains("DOCKER_OK") {
            let out = """
            OS:Ubuntu 24.04 LTS
            UPTIME:up 14 days
            DOCKER:1
            CONTAINER:amnezia-awg2|running
            """
            return SshCommandOutput(stdout: out)
        }

        // Check if writing updated base64 server config (awg0.conf in amnezia-awg2) and clientsTable
        if command.contains("base64 -d > /opt/amnezia/awg/awg0.conf") {
            let lines = command.components(separatedBy: .newlines)
            for line in lines {
                if line.contains("base64 -d > /opt/amnezia/awg/awg0.conf"),
                   let firstQuote = line.firstIndex(of: "\""),
                   let secondQuote = line[line.index(after: firstQuote)...].firstIndex(of: "\"") {
                    let b64 = String(line[line.index(after: firstQuote)..<secondQuote])
                    if let d = Data(base64Encoded: b64), let s = String(data: d, encoding: .utf8) {
                        self.wg0Conf = s
                    }
                }
                if line.contains("base64 -d > /opt/amnezia/awg/clientsTable"),
                   let firstQuote = line.firstIndex(of: "\""),
                   let secondQuote = line[line.index(after: firstQuote)...].firstIndex(of: "\"") {
                    let b64 = String(line[line.index(after: firstQuote)..<secondQuote])
                    if let d = Data(base64Encoded: b64), let s = String(data: d, encoding: .utf8) {
                        self.clientsTable = s
                    }
                }
            }
            return SshCommandOutput(stdout: "OK")
        }

        if command.contains("---CLIENTS_TABLE---") && command.contains("---DUMP---") {
            let out = """
            ---CLIENTS_TABLE---
            \(clientsTable)
            ---WG0---
            \(wg0Conf)
            ---DUMP---
            \(dumpOutput)
            """
            return SshCommandOutput(stdout: out)
        }

        if command.contains("---CLIENTS_TABLE---") && command.contains("---PUB---") {
            let out = """
            ---CLIENTS_TABLE---
            \(clientsTable)
            ---WG0---
            \(wg0Conf)
            ---PUB---
            \(serverPubKey)
            ---PSK---
            \(pskKey)
            """
            return SshCommandOutput(stdout: out)
        }

        if command.contains("---CLIENTS_TABLE---") {
            let out = """
            ---CLIENTS_TABLE---
            \(clientsTable)
            ---WG0---
            \(wg0Conf)
            """
            return SshCommandOutput(stdout: out)
        }

        if command.contains("---WG0---") {
            let out = """
            ---WG0---
            \(wg0Conf)
            ---PUB---
            \(serverPubKey)
            ---PSK---
            \(pskKey)
            """
            return SshCommandOutput(stdout: out)
        }

        return SshCommandOutput(stdout: "")
    }
}

final class AmneziaServerManagerTests: XCTestCase {

    private let sampleServerWg0 = """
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
    AllowedIPs = 10.8.1.1/32
    """

    private let sampleClientsTable = """
    [
      {
        "clientId": "IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=",
        "userData": {
          "clientName": "Oktay Mac",
          "creationDate": "Thu Nov 26 21:00:00 2026"
        }
      }
    ]
    """

    func testInspectServerAndListClients() async throws {
        let dump = """
        JXi9jw8SSoFKSsIKPVtKNcXT3odWNvLDiAI5tqU/fd4=\tLH3KenRsV9hD0klYtiDtIh8EXip5URjU0URUrUEivxs=\t49691\toff
        IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=\t9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=\t198.51.100.42:54321\t10.8.1.1/32\t1700000000\t1048576\t524288\t25
        """
        let mock = MockSshExecutor(
            wg0Conf: sampleServerWg0,
            clientsTable: sampleClientsTable,
            dumpOutput: dump
        )
        let manager = AmneziaServerManager(host: "94.138.209.154", executor: mock)

        let status = try await manager.inspectServer()
        XCTAssertEqual(status.host, "94.138.209.154")
        XCTAssertEqual(status.osDescription, "Ubuntu 24.04 LTS")
        XCTAssertTrue(status.isDockerInstalled)
        XCTAssertEqual(status.activeContainerName, "amnezia-awg2")
        XCTAssertTrue(status.isContainerRunning)
        XCTAssertEqual(status.serverPort, 49691)
        XCTAssertEqual(status.subnetAddress, "10.8.1.0")
        XCTAssertEqual(status.clientCount, 1)
        XCTAssertEqual(status.awgParameters.awg3?["HeaderProtectionKey"], "x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk=")
        XCTAssertEqual(status.awgParameters.awg3?["DisableCookies"], "on")

        let clients = try await manager.listClients(containerName: "amnezia-awg2")
        XCTAssertEqual(clients.count, 1)
        XCTAssertEqual(clients[0].clientName, "Oktay Mac")
        XCTAssertEqual(clients[0].ipAddress, "10.8.1.1/32")
        XCTAssertEqual(clients[0].rxBytes, 1_048_576)
        XCTAssertEqual(clients[0].txBytes, 524_288)
        XCTAssertNotNil(clients[0].latestHandshake)
    }

    func testCreateAndRevokeUserLifecycle() async throws {
        let mock = MockSshExecutor(
            wg0Conf: sampleServerWg0,
            clientsTable: sampleClientsTable
        )
        let manager = AmneziaServerManager(host: "94.138.209.154", executor: mock)

        // 1. Create a new user "Oktay iPhone"
        let bundle = try await manager.createClient(
            clientName: "Oktay iPhone",
            containerName: "amnezia-awg2"
        )

        // Since 10.8.1.0 is interface and 10.8.1.1 is used by existing peer, next IP must be 10.8.1.2
        XCTAssertEqual(bundle.client.clientName, "Oktay iPhone")
        XCTAssertEqual(bundle.client.ipAddress, "10.8.1.2/32")
        XCTAssertTrue(bundle.vpnUrl.hasPrefix("vpn://"))

        // Verify the generated vpn:// URL decodes cleanly with all AmneziaWG 3.1 parameters
        let decodedProfile = try AmneziaUrlDecoder.decode(bundle.vpnUrl)
        XCTAssertEqual(decodedProfile.name, "Oktay iPhone")
        XCTAssertEqual(decodedProfile.protocolType, .amneziaWg)
        XCTAssertEqual(decodedProfile.endpointHost, "94.138.209.154")
        XCTAssertEqual(decodedProfile.endpointPort, 49691)
        XCTAssertEqual(decodedProfile.clientAddresses, ["10.8.1.2/32"])
        XCTAssertEqual(decodedProfile.persistentKeepaliveRange, "25-35")
        XCTAssertEqual(decodedProfile.awgParameters?.awg3?["HeaderProtectionKey"], "x2f0gx6tPJDppc9cqzaRQpLpKaUXevMRwnnheLGu8Yk=")
        XCTAssertEqual(decodedProfile.awgParameters?.awg3?["RekeyAfterTime"], "100-120")
        XCTAssertEqual(decodedProfile.awgParameters?.awg3?["RandomTrailers"], "on")
        XCTAssertEqual(decodedProfile.awgParameters?.awg3?["DisableCookies"], "on")

        // Verify the server config and clientsTable now contain 2 users
        let allClients = try await manager.listClients(containerName: "amnezia-awg2")
        XCTAssertEqual(allClients.count, 2)
        XCTAssertTrue(allClients.contains(where: { $0.clientName == "Oktay iPhone" && $0.ipAddress == "10.8.1.2/32" }))
        XCTAssertTrue(mock.executedCommands.contains(where: {
            $0.contains("chmod 600 /opt/amnezia/awg/awg0.conf") &&
            $0.contains("awg set awg0 peer") &&
            $0.contains("docker restart amnezia-awg2")
        }))

        // 2. Revoke the newly created user
        try await manager.revokeClient(clientId: bundle.client.clientId, containerName: "amnezia-awg2")
        let remainingClients = try await manager.listClients(containerName: "amnezia-awg2")
        XCTAssertEqual(remainingClients.count, 1)
        XCTAssertEqual(remainingClients.first?.clientName, "Oktay Mac")
        XCTAssertTrue(mock.executedCommands.contains(where: {
            $0.contains("awg set awg0 peer \"\(bundle.client.clientId)\" remove") &&
            $0.contains("docker restart amnezia-awg2")
        }))
    }

    func testOpenSshEd25519KeyGenerationAndParsingRoundtrip() throws {
        let generated = OpenSshEd25519KeyParser.generateOpenSshEd25519KeyPair(comment: "test@awgconnect")
        XCTAssertTrue(generated.privateKeyPem.contains("-----BEGIN OPENSSH PRIVATE KEY-----"))
        XCTAssertTrue(generated.authorizedKey.hasPrefix("ssh-ed25519 "))

        let parsedKey = try OpenSshEd25519KeyParser.parse(pem: generated.privateKeyPem)
        let message = Data("amnezia-ssh-auth-challenge".utf8)
        let signature = try parsedKey.signature(for: message)
        XCTAssertTrue(parsedKey.publicKey.isValidSignature(signature, for: message))
    }

    func testUpgradeWg0ConfToAwg31PreservesExistingPeersAndAddsAwg3Keys() throws {
        let legacyAwg2Wg0 = """
        [Interface]
        PrivateKey = JXi9jw8SSoFKSsIKPVtKNcXT3odWNvLDiAI5tqU/fd4=
        Address = 10.8.1.0/24
        ListenPort = 49691
        Jc = 4
        Jmin = 40
        Jmax = 70
        S1 = 15
        S2 = 30
        H1 = 1
        H2 = 2
        H3 = 3
        H4 = 4

        [Peer]
        PublicKey = IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=
        PresharedKey = 9ovb6UNG06KlYy3j7vKLeCoCdCGKJ6GgHxDjlkvryng=
        AllowedIPs = 10.8.1.5/32
        """

        let upgraded = AmneziaServerManager.upgradeWg0ConfToAwg31IfNeeded(legacyAwg2Wg0)
        let parsed = AmneziaServerManager.parseServerWg0Conf(upgraded)

        XCTAssertEqual(parsed.peers.count, 1)
        XCTAssertEqual(parsed.peers.first?.publicKey, "IsVcXM2lQnViDj628hidiItJE1J9wtXDd68T6LlCqwU=")
        XCTAssertEqual(parsed.peers.first?.allowedIps, "10.8.1.5/32")
        XCTAssertNotNil(parsed.awgParameters.awg3?["HeaderProtectionKey"])
        XCTAssertEqual(parsed.awgParameters.awg3?["RekeyAfterTime"], "100-120")
        XCTAssertEqual(parsed.awgParameters.awg3?["RekeyTimeout"], "3-7")
        XCTAssertEqual(parsed.awgParameters.awg3?["RejectAfterTime"], "150-180")
        XCTAssertEqual(parsed.awgParameters.awg3?["KeepaliveTimeout"], "5-15")
        XCTAssertEqual(parsed.awgParameters.awg3?["MaxHandshakeAttempts"], "15-20")
        XCTAssertEqual(parsed.awgParameters.awg3?["RandomTrailers"], "on")
        XCTAssertEqual(parsed.awgParameters.awg3?["DisableCookies"], "on")

        // Second pass is idempotent
        let secondPass = AmneziaServerManager.upgradeWg0ConfToAwg31IfNeeded(upgraded)
        XCTAssertEqual(secondPass, upgraded)
    }

    func testUpdateAmneziaContainerAndUpdateServerPackages() async throws {
        let mock = MockSshExecutor(
            wg0Conf: sampleServerWg0,
            clientsTable: sampleClientsTable
        )
        let manager = AmneziaServerManager(host: "94.138.209.154", executor: mock)

        let amneziaReport = try await manager.updateAmneziaContainer(containerName: "amnezia-awg2")
        XCTAssertTrue(amneziaReport.succeeded)
        XCTAssertEqual(amneziaReport.title, "AmneziaWG Updated")

        let osReport = try await manager.updateServerPackages()
        XCTAssertTrue(osReport.succeeded)
        XCTAssertEqual(osReport.title, "Server OS Updated")

        let logsReport = try await manager.fetchServerLogs(containerName: "amnezia-awg2")
        XCTAssertTrue(logsReport.succeeded)

        // The update must never rewrite the server config: that would break every issued key.
        XCTAssertFalse(mock.executedCommands.contains(where: { $0.contains("base64 -d >") && $0.contains(".conf") }))
    }

    func testServerConfigFollowsTheContainerLayout() {
        // What is on disk wins: a stray wg0.conf next to awg0.conf must not be picked.
        XCTAssertEqual(AmneziaServerManager.interface(forContainer: "amnezia-awg2", detected: "awg0"), "awg0")
        XCTAssertEqual(AmneziaServerManager.interface(forContainer: "amnezia-awg", detected: "wg0"), "wg0")
        // Nothing on disk yet: the official layout of each container.
        XCTAssertEqual(AmneziaServerManager.interface(forContainer: "amnezia-awg2", detected: ""), "awg0")
        XCTAssertEqual(AmneziaServerManager.interface(forContainer: "amnezia-awg", detected: ""), "wg0")
        XCTAssertEqual(AmneziaServerManager.configPath(forInterface: "awg0"), "/opt/amnezia/awg/awg0.conf")
    }

    func testCreateClientFailsInsteadOfIssuingAKeyWithoutTheServerConfig() async throws {
        let mock = MockSshExecutor(wg0Conf: "", clientsTable: "[]")
        let manager = AmneziaServerManager(host: "203.0.113.1", executor: mock)
        do {
            _ = try await manager.createClient(clientName: "Phone", containerName: "amnezia-awg2")
            XCTFail("createClient must fail when the server config cannot be read")
        } catch {
            XCTAssertFalse(mock.executedCommands.contains(where: { $0.contains("base64 -d >") }))
        }
    }
}
