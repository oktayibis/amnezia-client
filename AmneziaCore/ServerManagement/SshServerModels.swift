import Foundation
import CryptoKit

// MARK: - SSH Server Management Models

public enum SshAuthMethod: Codable, Equatable, Sendable {
    case password(String)
    case privateKey(pem: String, passphrase: String?)

    public var isPassword: Bool {
        if case .password = self { return true }
        return false
    }
}

public struct SshCredentials: Identifiable, Codable, Equatable, Sendable {
    public var id: UUID
    public var label: String
    public var host: String
    public var port: UInt16
    public var username: String
    public var authMethod: SshAuthMethod

    public init(
        id: UUID = UUID(),
        label: String = "",
        host: String,
        port: UInt16 = 22,
        username: String = "root",
        authMethod: SshAuthMethod
    ) {
        self.id = id
        self.label = label.isEmpty ? host : label
        self.host = host
        self.port = port
        self.username = username
        self.authMethod = authMethod
    }
}

public struct SshCommandOutput: Equatable, Sendable {
    public let stdout: String
    public let stderr: String
    public let exitCode: Int32

    public init(stdout: String, stderr: String = "", exitCode: Int32 = 0) {
        self.stdout = stdout
        self.stderr = stderr
        self.exitCode = exitCode
    }

    public var isSuccess: Bool { exitCode == 0 }
}

/// Abstract SSH command executor so both real SSHv2 sessions and unit test mocks share the same logic.
public protocol SshCommandExecutor: Sendable {
    func execute(_ command: String) async throws -> SshCommandOutput
}

/// Live status of an AmneziaWG server inspected over SSH.
public struct AmneziaServerStatus: Equatable, Sendable {
    public var host: String
    public var osDescription: String
    public var uptime: String
    public var isDockerInstalled: Bool
    public var activeContainerName: String? // "amnezia-awg2" or "amnezia-awg"
    public var isContainerRunning: Bool
    public var serverPort: UInt16
    public var subnetAddress: String
    public var serverPublicKey: String
    public var presharedKey: String
    public var awgParameters: AwgParameters
    public var clientCount: Int
    public var awgVersion: String
    public var memoryUsage: String
    public var diskUsage: String
    public var cpuLoad: String
    public var isRebootRequired: Bool

    public init(
        host: String,
        osDescription: String = "Linux",
        uptime: String = "",
        isDockerInstalled: Bool = false,
        activeContainerName: String? = nil,
        isContainerRunning: Bool = false,
        serverPort: UInt16 = 49691,
        subnetAddress: String = "10.8.1.0",
        serverPublicKey: String = "",
        presharedKey: String = "",
        awgParameters: AwgParameters = AwgParameters(),
        clientCount: Int = 0,
        awgVersion: String = "",
        memoryUsage: String = "",
        diskUsage: String = "",
        cpuLoad: String = "",
        isRebootRequired: Bool = false
    ) {
        self.host = host
        self.osDescription = osDescription
        self.uptime = uptime
        self.isDockerInstalled = isDockerInstalled
        self.activeContainerName = activeContainerName
        self.isContainerRunning = isContainerRunning
        self.serverPort = serverPort
        self.subnetAddress = subnetAddress
        self.serverPublicKey = serverPublicKey
        self.presharedKey = presharedKey
        self.awgParameters = awgParameters
        self.clientCount = clientCount
        self.awgVersion = awgVersion
        self.memoryUsage = memoryUsage
        self.diskUsage = diskUsage
        self.cpuLoad = cpuLoad
        self.isRebootRequired = isRebootRequired
    }
}

/// Summary of an Amnezia container update or Server OS update operation over SSH.
public struct ServerMaintenanceReport: Equatable, Sendable {
    public var title: String
    public var summary: String
    public var logOutput: String
    public var isRebootRequired: Bool
    public var succeeded: Bool

    public init(
        title: String,
        summary: String,
        logOutput: String,
        isRebootRequired: Bool = false,
        succeeded: Bool = true
    ) {
        self.title = title
        self.summary = summary
        self.logOutput = logOutput
        self.isRebootRequired = isRebootRequired
        self.succeeded = succeeded
    }
}

/// A VPN user / client entry from `/opt/amnezia/awg/clientsTable` merged with live `awg show wg0 dump` telemetry.
public struct AmneziaRemoteClient: Identifiable, Equatable, Sendable {
    /// WireGuard client public key (Base64) — matches `clientId` in Amnezia `clientsTable`.
    public var id: String { clientId }
    public var clientId: String
    public var clientName: String
    public var ipAddress: String
    public var creationDate: String
    public var latestHandshake: Date?
    public var rxBytes: UInt64
    public var txBytes: UInt64
    public var endpoint: String?

    public init(
        clientId: String,
        clientName: String,
        ipAddress: String,
        creationDate: String = "",
        latestHandshake: Date? = nil,
        rxBytes: UInt64 = 0,
        txBytes: UInt64 = 0,
        endpoint: String? = nil
    ) {
        self.clientId = clientId
        self.clientName = clientName
        self.ipAddress = ipAddress
        self.creationDate = creationDate
        self.latestHandshake = latestHandshake
        self.rxBytes = rxBytes
        self.txBytes = txBytes
        self.endpoint = endpoint
    }

    public var formattedTraffic: String {
        let formatter = ByteCountFormatter()
        formatter.allowedUnits = [.useAll]
        formatter.countStyle = .binary
        let rx = formatter.string(fromByteCount: Int64(rxBytes))
        let tx = formatter.string(fromByteCount: Int64(txBytes))
        return "↓ \(rx) • ↑ \(tx)"
    }

    public var formattedHandshake: String {
        guard let latestHandshake else { return "Never connected" }
        let age = max(0, Int(Date().timeIntervalSince(latestHandshake)))
        if age < 60 { return "Active (\(age)s ago)" }
        if age < 3600 { return "\(age / 60)m ago" }
        if age < 86400 { return "\(age / 3600)h ago" }
        return "\(age / 86400)d ago"
    }
}

/// Returned when a new user is created on the AmneziaWG server over SSH.
public struct CreatedClientBundle: Equatable, Sendable {
    public var client: AmneziaRemoteClient
    public var profile: ServerProfile
    public var vpnUrl: String
    public var wgQuickConfig: String

    public init(
        client: AmneziaRemoteClient,
        profile: ServerProfile,
        vpnUrl: String,
        wgQuickConfig: String
    ) {
        self.client = client
        self.profile = profile
        self.vpnUrl = vpnUrl
        self.wgQuickConfig = wgQuickConfig
    }
}

// MARK: - Curve25519 WireGuard Keypair Generator

public enum WireGuardKeyGenerator {
    public struct KeyPair: Equatable, Sendable {
        public let privateKeyBase64: String
        public let publicKeyBase64: String
    }

    /// Generates a fresh Curve25519 keypair encoded in standard 44-char WireGuard Base64.
    public static func generateKeyPair() -> KeyPair {
        let privateKey = Curve25519.KeyAgreement.PrivateKey()
        let publicKey = privateKey.publicKey
        return KeyPair(
            privateKeyBase64: privateKey.rawRepresentation.base64EncodedString(),
            publicKeyBase64: publicKey.rawRepresentation.base64EncodedString()
        )
    }

    /// Generates a 32-byte random Base64 key (for PresharedKey or HeaderProtectionKey).
    public static func generateSymmetricKeyBase64() -> String {
        let key = SymmetricKey(size: .bits256)
        return key.withUnsafeBytes { Data($0).base64EncodedString() }
    }
}
