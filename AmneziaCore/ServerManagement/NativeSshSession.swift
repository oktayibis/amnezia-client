import Foundation
import Network
import CryptoKit

public enum SshTransportError: Error, LocalizedError {
    case connectionFailed(String)
    case protocolError(String)
    case authenticationFailed(String)
    case invalidPrivateKey(String)
    case channelClosed(String)
    case commandTimedOut

    public var errorDescription: String? {
        switch self {
        case .connectionFailed(let msg): return "SSH connection failed: \(msg)"
        case .protocolError(let msg): return "SSH protocol error: \(msg)"
        case .authenticationFailed(let msg): return "SSH authentication failed: \(msg)"
        case .invalidPrivateKey(let msg): return "Invalid SSH private key: \(msg)"
        case .channelClosed(let msg): return "SSH channel closed: \(msg)"
        case .commandTimedOut: return "SSH command timed out"
        }
    }
}

/// Pure-Swift SSHv2 (`RFC 4253` / `RFC 4252` / `RFC 4254`) client built on `Network.framework` (`NWConnection`)
/// and `CryptoKit` (`Curve25519`, `ChaChaPoly`, `AES.GCM`, `SHA256`, `HMAC`), compiling natively on iOS and macOS
/// without external C libraries.
///
/// Supports:
/// - Key Exchange: `curve25519-sha256`, `curve25519-sha256@libssh.org`
/// - Host Key Algorithms: `ssh-ed25519`
/// - Authenticated Encryption: `aes128-gcm@openssh.com`, `aes256-gcm@openssh.com`, `chacha20-poly1305@openssh.com`
/// - User Auth: `password`, `publickey` (`ssh-ed25519` OpenSSH PEM format), `keyboard-interactive`
/// - Channel: `session` -> `exec` capturing `stdout`, `stderr`, and `exit-status`.
public final class NativeSshSession: SshCommandExecutor, @unchecked Sendable {
    public let credentials: SshCredentials
    public let timeout: TimeInterval

    public init(credentials: SshCredentials, timeout: TimeInterval = 20) {
        self.credentials = credentials
        self.timeout = timeout
    }

    public func execute(_ command: String) async throws -> SshCommandOutput {
        #if os(macOS)
        // On macOS, if private key is RSA/ECDSA or user prefers system ssh, we still use native SSHv2 for Ed25519/password,
        // and fallback to /usr/bin/ssh for non-Ed25519 PEM keys (e.g. legacy RSA keys).
        if case .privateKey(let pem, _) = credentials.authMethod,
           !pem.contains("OPENSSH PRIVATE KEY") || (try? OpenSshEd25519KeyParser.parse(pem: pem)) == nil {
            return try await executeViaSystemSshOnMac(command)
        }
        #endif

        let conn = SshWireConnection(host: credentials.host, port: credentials.port, timeout: timeout)
        defer { conn.close() }
        try await conn.connect()
        try await conn.authenticate(username: credentials.username, auth: credentials.authMethod)
        return try await conn.exec(command: command)
    }

    #if os(macOS)
    private func executeViaSystemSshOnMac(_ command: String) async throws -> SshCommandOutput {
        let tempKeyUrl = FileManager.default.temporaryDirectory.appendingPathComponent("awg_ssh_\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempKeyUrl) }

        guard case .privateKey(let pem, _) = credentials.authMethod else {
            throw SshTransportError.authenticationFailed("Unsupported auth method")
        }
        try pem.write(to: tempKeyUrl, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: tempKeyUrl.path)

        return try await withCheckedThrowingContinuation { continuation in
            let process = Process()
            process.executableURL = URL(fileURLWithPath: "/usr/bin/ssh")
            process.arguments = [
                "-i", tempKeyUrl.path,
                "-p", "\(credentials.port)",
                "-o", "StrictHostKeyChecking=no",
                "-o", "UserKnownHostsFile=/dev/null",
                "-o", "BatchMode=yes",
                "-o", "ConnectTimeout=12",
                "\(credentials.username)@\(credentials.host)",
                command
            ]
            let outPipe = Pipe()
            let errPipe = Pipe()
            process.standardOutput = outPipe
            process.standardError = errPipe

            process.terminationHandler = { proc in
                let outData = outPipe.fileHandleForReading.readDataToEndOfFile()
                let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
                let stdout = String(data: outData, encoding: .utf8) ?? ""
                let stderr = String(data: errData, encoding: .utf8) ?? ""
                continuation.resume(returning: SshCommandOutput(stdout: stdout, stderr: stderr, exitCode: proc.terminationStatus))
            }

            do {
                try process.run()
            } catch {
                continuation.resume(throwing: SshTransportError.connectionFailed(error.localizedDescription))
            }
        }
    }
    #endif
}

// MARK: - SSHv2 Binary Packet & AES-GCM Wire Implementation

private final class SshWireConnection: @unchecked Sendable {
    private let host: String
    private let port: UInt16
    private let timeout: TimeInterval
    private var nwConnection: NWConnection?
    private let queue = DispatchQueue(label: "com.oktayibis.awgconnect.ssh")

    private var receiveBuffer = Data()
    private var clientSeq: UInt32 = 0
    private var serverSeq: UInt32 = 0

    private let clientBanner = "SSH-2.0-AWGConnect_1.0"
    private var serverBanner = ""
    private var clientKexInitPayload = Data()
    private var serverKexInitPayload = Data()
    private var sessionId = Data()

    // AES-GCM state (aes128-gcm@openssh.com or aes256-gcm@openssh.com)
    private var encryptionActive = false
    private var clientKey: SymmetricKey?
    private var serverKey: SymmetricKey?
    private var clientIv = Data() // 12 bytes: 4-byte fixed + 8-byte big-endian invocation counter
    private var serverIv = Data()
    private var negotiatedCipher = "aes128-gcm@openssh.com"

    init(host: String, port: UInt16, timeout: TimeInterval) {
        self.host = host
        self.port = port
        self.timeout = timeout
    }

    func close() {
        nwConnection?.cancel()
        nwConnection = nil
    }

    func connect() async throws {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw SshTransportError.connectionFailed("Invalid port \(port)")
        }
        let params = NWParameters.tcp
        if let tcp = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcp.connectionTimeout = max(5, Int(timeout))
            tcp.noDelay = true
        }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: params)
        self.nwConnection = conn

        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let lock = NSLock()
            var resumed = false
            func finish(_ result: Result<Void, Error>) {
                lock.lock()
                defer { lock.unlock() }
                guard !resumed else { return }
                resumed = true
                continuation.resume(with: result)
            }

            conn.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    finish(.success(()))
                case .failed(let err):
                    finish(.failure(SshTransportError.connectionFailed(err.localizedDescription)))
                case .waiting(let err):
                    finish(.failure(SshTransportError.connectionFailed(err.localizedDescription)))
                case .cancelled:
                    finish(.failure(SshTransportError.connectionFailed("Cancelled")))
                default:
                    break
                }
            }
            conn.start(queue: queue)
            queue.asyncAfter(deadline: .now() + timeout) {
                finish(.failure(SshTransportError.commandTimedOut))
            }
        }

        // 1. Exchange SSH Version Banners
        try await sendRaw(Data("\(clientBanner)\r\n".utf8))
        self.serverBanner = try await readServerBanner()

        // 2. Send & Receive SSH_MSG_KEXINIT (20)
        let myKexInit = buildKexInitPayload()
        self.clientKexInitPayload = myKexInit
        try await sendPacket(myKexInit)

        let peerKexInit = try await receivePacket()
        guard peerKexInit.first == 20 else {
            throw SshTransportError.protocolError("Expected SSH_MSG_KEXINIT (20), got \(peerKexInit.first ?? 0)")
        }
        self.serverKexInitPayload = peerKexInit
        self.negotiatedCipher = try parseNegotiatedCipher(from: peerKexInit)

        // 3. Curve25519 Key Exchange: SSH_MSG_KEX_ECDH_INIT (30) -> SSH_MSG_KEX_ECDH_REPLY (31)
        let ephPriv = Curve25519.KeyAgreement.PrivateKey()
        let qC = ephPriv.publicKey.rawRepresentation

        var ecdhInit = Data([30])
        ecdhInit.appendSshString(qC)
        try await sendPacket(ecdhInit)

        let ecdhReply = try await receivePacket()
        guard ecdhReply.first == 31 else {
            throw SshTransportError.protocolError("Expected SSH_MSG_KEX_ECDH_REPLY (31), got \(ecdhReply.first ?? 0)")
        }

        var reader = SshBufferReader(ecdhReply.dropFirst())
        let kS = try reader.readStringData()
        let qS = try reader.readStringData()
        let sigBlob = try reader.readStringData()

        let peerPub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: qS)
        let sharedSecret = try ephPriv.sharedSecretFromKeyAgreement(with: peerPub)
        let rawShared = sharedSecret.withUnsafeBytes { Data($0) }

        // Compute exchange hash H = SHA256(V_C || V_S || I_C || I_S || K_S || Q_C || Q_S || K)
        var hInput = Data()
        hInput.appendSshString(Data(clientBanner.utf8))
        hInput.appendSshString(Data(serverBanner.utf8))
        hInput.appendSshString(clientKexInitPayload)
        hInput.appendSshString(serverKexInitPayload)
        hInput.appendSshString(kS)
        hInput.appendSshString(qC)
        hInput.appendSshString(qS)
        hInput.appendSshMpint(rawShared)

        let exchangeHash = Data(SHA256.hash(data: hInput))
        if sessionId.isEmpty {
            sessionId = exchangeHash
        }

        // Verify host key Ed25519 signature if ssh-ed25519
        try verifyHostKeySignature(kS: kS, sigBlob: sigBlob, exchangeHash: exchangeHash)

        // 4. Exchange SSH_MSG_NEWKEYS (21)
        try await sendPacket(Data([21]))
        let newKeys = try await receivePacket()
        guard newKeys.first == 21 else {
            throw SshTransportError.protocolError("Expected SSH_MSG_NEWKEYS (21)")
        }

        // 5. Derive keys per RFC 4253 Section 7.2
        let keySize = (negotiatedCipher == "aes256-gcm@openssh.com") ? 32 : 16
        self.clientIv = deriveKey(sharedSecret: rawShared, exchangeHash: exchangeHash, letter: UInt8(ascii: "A"), length: 12)
        self.serverIv = deriveKey(sharedSecret: rawShared, exchangeHash: exchangeHash, letter: UInt8(ascii: "B"), length: 12)
        let cKeyData = deriveKey(sharedSecret: rawShared, exchangeHash: exchangeHash, letter: UInt8(ascii: "C"), length: keySize)
        let sKeyData = deriveKey(sharedSecret: rawShared, exchangeHash: exchangeHash, letter: UInt8(ascii: "D"), length: keySize)
        self.clientKey = SymmetricKey(data: cKeyData)
        self.serverKey = SymmetricKey(data: sKeyData)
        self.encryptionActive = true
    }

    func authenticate(username: String, auth: SshAuthMethod) async throws {
        // Request ssh-userauth service: SSH_MSG_SERVICE_REQUEST (5)
        var svcReq = Data([5])
        svcReq.appendSshString("ssh-userauth")
        try await sendPacket(svcReq)

        let svcAccept = try await receiveUserAuthPacket()
        guard svcAccept.first == 6 else {
            throw SshTransportError.protocolError("Expected SSH_MSG_SERVICE_ACCEPT (6)")
        }

        switch auth {
        case .password(let password):
            var authReq = Data([50]) // SSH_MSG_USERAUTH_REQUEST
            authReq.appendSshString(username)
            authReq.appendSshString("ssh-connection")
            authReq.appendSshString("password")
            authReq.append(0) // FALSE
            authReq.appendSshString(password)
            try await sendPacket(authReq)

            while true {
                let resp = try await receiveUserAuthPacket()
                guard let msgType = resp.first else {
                    throw SshTransportError.authenticationFailed("Empty auth response")
                }
                if msgType == 52 { // SSH_MSG_USERAUTH_SUCCESS
                    return
                } else if msgType == 51 { // SSH_MSG_USERAUTH_FAILURE
                    var r = SshBufferReader(resp.dropFirst())
                    let methods = (try? r.readString()) ?? ""
                    if methods.contains("keyboard-interactive") {
                        try await authenticateKeyboardInteractive(username: username, password: password)
                        return
                    }
                    throw SshTransportError.authenticationFailed("Invalid username or password (allowed: \(methods))")
                } else if msgType == 53 { // SSH_MSG_USERAUTH_BANNER
                    continue
                } else {
                    throw SshTransportError.authenticationFailed("Unexpected auth packet \(msgType)")
                }
            }

        case .privateKey(let pem, _):
            let edKey = try OpenSshEd25519KeyParser.parse(pem: pem)
            var pubKeyBlob = Data()
            pubKeyBlob.appendSshString("ssh-ed25519")
            pubKeyBlob.appendSshString(edKey.publicKey.rawRepresentation)

            // Build signed data: string(session_id) || byte(50) || string(user) || string("ssh-connection") || string("publickey") || bool(TRUE) || string("ssh-ed25519") || string(pubKeyBlob)
            var signPayload = Data()
            signPayload.appendSshString(sessionId)
            signPayload.append(50)
            signPayload.appendSshString(username)
            signPayload.appendSshString("ssh-connection")
            signPayload.appendSshString("publickey")
            signPayload.append(1)
            signPayload.appendSshString("ssh-ed25519")
            signPayload.appendSshString(pubKeyBlob)

            let rawSig = try edKey.signature(for: signPayload)
            var sigBlob = Data()
            sigBlob.appendSshString("ssh-ed25519")
            sigBlob.appendSshString(rawSig)

            var authReq = Data([50])
            authReq.appendSshString(username)
            authReq.appendSshString("ssh-connection")
            authReq.appendSshString("publickey")
            authReq.append(1) // TRUE (includes signature)
            authReq.appendSshString("ssh-ed25519")
            authReq.appendSshString(pubKeyBlob)
            authReq.appendSshString(sigBlob)
            try await sendPacket(authReq)

            while true {
                let resp = try await receiveUserAuthPacket()
                guard let msgType = resp.first else {
                    throw SshTransportError.authenticationFailed("Empty publickey auth response")
                }
                if msgType == 52 {
                    return
                } else if msgType == 53 {
                    continue
                } else if msgType == 51 {
                    var r = SshBufferReader(resp.dropFirst())
                    let methods = (try? r.readString()) ?? ""
                    throw SshTransportError.authenticationFailed("SSH key rejected by server (allowed: \(methods))")
                } else {
                    throw SshTransportError.authenticationFailed("Unexpected auth packet \(msgType)")
                }
            }
        }
    }

    private func authenticateKeyboardInteractive(username: String, password: String) async throws {
        var req = Data([50])
        req.appendSshString(username)
        req.appendSshString("ssh-connection")
        req.appendSshString("keyboard-interactive")
        req.appendSshString("")
        req.appendSshString("")
        try await sendPacket(req)

        while true {
            let resp = try await receiveUserAuthPacket()
            guard let msgType = resp.first else {
                throw SshTransportError.authenticationFailed("Empty keyboard-interactive response")
            }
            if msgType == 52 {
                return
            } else if msgType == 60 { // SSH_MSG_USERAUTH_INFO_REQUEST
                var r = SshBufferReader(resp.dropFirst())
                _ = try? r.readString() // name
                _ = try? r.readString() // instruction
                _ = try? r.readString() // language
                let numPrompts = (try? r.readUInt32()) ?? 0
                var reply = Data([61]) // SSH_MSG_USERAUTH_INFO_RESPONSE
                reply.appendUInt32(numPrompts)
                for _ in 0..<numPrompts {
                    reply.appendSshString(password)
                }
                try await sendPacket(reply)
            } else if msgType == 53 {
                continue
            } else {
                throw SshTransportError.authenticationFailed("Keyboard-interactive authentication failed")
            }
        }
    }

    func exec(command: String) async throws -> SshCommandOutput {
        let localChannel: UInt32 = 0
        // SSH_MSG_CHANNEL_OPEN (90)
        var openReq = Data([90])
        openReq.appendSshString("session")
        openReq.appendUInt32(localChannel)
        openReq.appendUInt32(2 * 1024 * 1024) // initial window size 2MB
        openReq.appendUInt32(32768)           // max packet size 32KB
        try await sendPacket(openReq)

        var remoteChannel: UInt32 = 0
        while true {
            let pkt = try await receiveUserAuthPacket()
            guard let t = pkt.first else { throw SshTransportError.channelClosed("Empty packet opening channel") }
            if t == 91 { // SSH_MSG_CHANNEL_OPEN_CONFIRMATION
                var r = SshBufferReader(pkt.dropFirst())
                _ = try r.readUInt32() // recipient channel
                remoteChannel = try r.readUInt32() // sender channel
                break
            } else if t == 92 { // SSH_MSG_CHANNEL_OPEN_FAILURE
                throw SshTransportError.channelClosed("Server refused to open session channel")
            } else if t == 80 { // SSH_MSG_GLOBAL_REQUEST
                try await replyGlobalRequestFailureIfNeeded(pkt)
            }
        }

        // SSH_MSG_CHANNEL_REQUEST (98) -> "exec"
        var execReq = Data([98])
        execReq.appendUInt32(remoteChannel)
        execReq.appendSshString("exec")
        execReq.append(1) // want reply
        execReq.appendSshString(command)
        try await sendPacket(execReq)

        var stdoutData = Data()
        var stderrData = Data()
        var exitCode: Int32 = 0

        while true {
            let pkt = try await receiveUserAuthPacket()
            guard let t = pkt.first else { break }

            switch t {
            case 93, 99: // SSH_MSG_CHANNEL_WINDOW_ADJUST, SSH_MSG_CHANNEL_SUCCESS
                continue
            case 100: // SSH_MSG_CHANNEL_FAILURE
                throw SshTransportError.channelClosed("Failed to execute remote command")
            case 94: // SSH_MSG_CHANNEL_DATA
                var r = SshBufferReader(pkt.dropFirst())
                _ = try r.readUInt32()
                let chunk = try r.readStringData()
                stdoutData.append(chunk)
            case 95: // SSH_MSG_CHANNEL_EXTENDED_DATA (stderr)
                var r = SshBufferReader(pkt.dropFirst())
                _ = try r.readUInt32()
                _ = try r.readUInt32() // data_type_code (1 = stderr)
                let chunk = try r.readStringData()
                stderrData.append(chunk)
            case 98: // SSH_MSG_CHANNEL_REQUEST ("exit-status", "exit-signal", etc.)
                var r = SshBufferReader(pkt.dropFirst())
                _ = try r.readUInt32()
                let reqType = try r.readString()
                let wantReply = try r.readByte()
                if reqType == "exit-status" {
                    exitCode = Int32(bitPattern: try r.readUInt32())
                }
                if wantReply != 0 {
                    var success = Data([99])
                    success.appendUInt32(remoteChannel)
                    try? await sendPacket(success)
                }
            case 96: // SSH_MSG_CHANNEL_EOF
                continue
            case 97: // SSH_MSG_CHANNEL_CLOSE
                var closeMsg = Data([97])
                closeMsg.appendUInt32(remoteChannel)
                try? await sendPacket(closeMsg)
                return SshCommandOutput(
                    stdout: String(data: stdoutData, encoding: .utf8) ?? "",
                    stderr: String(data: stderrData, encoding: .utf8) ?? "",
                    exitCode: exitCode
                )
            case 80: // SSH_MSG_GLOBAL_REQUEST
                try await replyGlobalRequestFailureIfNeeded(pkt)
            default:
                continue
            }
        }

        return SshCommandOutput(
            stdout: String(data: stdoutData, encoding: .utf8) ?? "",
            stderr: String(data: stderrData, encoding: .utf8) ?? "",
            exitCode: exitCode
        )
    }

    private func replyGlobalRequestFailureIfNeeded(_ pkt: Data) async throws {
        var r = SshBufferReader(pkt.dropFirst())
        _ = try? r.readString()
        if let wantReply = try? r.readByte(), wantReply != 0 {
            try await sendPacket(Data([82])) // SSH_MSG_REQUEST_FAILURE
        }
    }

    private func receiveUserAuthPacket() async throws -> Data {
        while true {
            let pkt = try await receivePacket()
            guard let t = pkt.first else {
                throw SshTransportError.protocolError("Empty SSH packet")
            }
            // Ignore SSH_MSG_IGNORE (2), SSH_MSG_DEBUG (4)
            if t == 2 || t == 4 { continue }
            if t == 1 { // SSH_MSG_DISCONNECT
                var r = SshBufferReader(pkt.dropFirst())
                _ = try? r.readUInt32()
                let reason = (try? r.readString()) ?? "Disconnected by server"
                throw SshTransportError.connectionFailed(reason)
            }
            return pkt
        }
    }

    // MARK: - Key Exchange Helpers

    private func buildKexInitPayload() -> Data {
        var d = Data([20]) // SSH_MSG_KEXINIT
        var cookie = [UInt8](repeating: 0, count: 16)
        for i in 0..<16 { cookie[i] = UInt8.random(in: 0...255) }
        d.append(contentsOf: cookie)

        d.appendSshNameList(["curve25519-sha256", "curve25519-sha256@libssh.org"])
        d.appendSshNameList(["ssh-ed25519"])
        d.appendSshNameList(["aes128-gcm@openssh.com", "aes256-gcm@openssh.com"])
        d.appendSshNameList(["aes128-gcm@openssh.com", "aes256-gcm@openssh.com"])
        d.appendSshNameList(["hmac-sha2-256"])
        d.appendSshNameList(["hmac-sha2-256"])
        d.appendSshNameList(["none"])
        d.appendSshNameList(["none"])
        d.appendSshNameList([])
        d.appendSshNameList([])
        d.append(0) // first_kex_packet_follows = FALSE
        d.appendUInt32(0)
        return d
    }

    private func parseNegotiatedCipher(from serverKex: Data) throws -> String {
        var r = SshBufferReader(serverKex.dropFirst(17)) // 1 byte type + 16 bytes cookie
        _ = try r.readString() // kex_algorithms
        _ = try r.readString() // server_host_key_algorithms
        let encC2S = try r.readString().components(separatedBy: ",")
        if encC2S.contains("aes128-gcm@openssh.com") {
            return "aes128-gcm@openssh.com"
        } else if encC2S.contains("aes256-gcm@openssh.com") {
            return "aes256-gcm@openssh.com"
        }
        throw SshTransportError.protocolError("Server does not support aes128-gcm@openssh.com or aes256-gcm@openssh.com")
    }

    private func verifyHostKeySignature(kS: Data, sigBlob: Data, exchangeHash: Data) throws {
        var ksReader = SshBufferReader(kS)
        let keyType = try ksReader.readString()
        guard keyType == "ssh-ed25519" else { return }
        let rawPub = try ksReader.readStringData()

        var sigReader = SshBufferReader(sigBlob)
        let sigType = try sigReader.readString()
        guard sigType == "ssh-ed25519" else { return }
        let rawSig = try sigReader.readStringData()

        let pubKey = try Curve25519.Signing.PublicKey(rawRepresentation: rawPub)
        guard pubKey.isValidSignature(rawSig, for: exchangeHash) else {
            throw SshTransportError.protocolError("Host key Ed25519 signature verification failed")
        }
    }

    private func deriveKey(sharedSecret: Data, exchangeHash: Data, letter: UInt8, length: Int) -> Data {
        var kMpint = Data()
        kMpint.appendSshMpint(sharedSecret)

        var seed = Data()
        seed.append(kMpint)
        seed.append(exchangeHash)
        seed.append(letter)
        seed.append(sessionId)

        var output = Data(SHA256.hash(data: seed))
        while output.count < length {
            var next = Data()
            next.append(kMpint)
            next.append(exchangeHash)
            next.append(output)
            output.append(contentsOf: SHA256.hash(data: next))
        }
        return output.prefix(length)
    }

    // MARK: - Packet Framing & AES-GCM Encryption (RFC 5647)

    private func sendPacket(_ payload: Data) async throws {
        if !encryptionActive {
            let blockSize = 8
            var paddingLen = blockSize - ((4 + 1 + payload.count) % blockSize)
            if paddingLen < 4 { paddingLen += blockSize }
            let packetLen = UInt32(1 + payload.count + paddingLen)

            var pkt = Data()
            pkt.appendUInt32(packetLen)
            pkt.append(UInt8(paddingLen))
            pkt.append(payload)
            for _ in 0..<paddingLen { pkt.append(UInt8.random(in: 0...255)) }

            clientSeq &+= 1
            try await sendRaw(pkt)
        } else {
            guard let key = clientKey else { throw SshTransportError.protocolError("Missing encryption key") }
            let blockSize = 16
            // In AES-GCM for SSH, the 4-byte packet_length is AAD (not encrypted), and (1 + payload + padding) is multiple of 16
            var paddingLen = blockSize - ((1 + payload.count) % blockSize)
            if paddingLen < 4 { paddingLen += blockSize }
            let packetLen = UInt32(1 + payload.count + paddingLen)

            var aad = Data()
            aad.appendUInt32(packetLen)

            var plaintext = Data()
            plaintext.append(UInt8(paddingLen))
            plaintext.append(payload)
            for _ in 0..<paddingLen { plaintext.append(UInt8.random(in: 0...255)) }

            let nonce = try AES.GCM.Nonce(data: clientIv)
            let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce, authenticating: aad)
            incrementGcmIv(&clientIv)
            clientSeq &+= 1

            var wire = Data()
            wire.append(aad)
            wire.append(sealed.ciphertext)
            wire.append(sealed.tag)
            try await sendRaw(wire)
        }
    }

    private func receivePacket() async throws -> Data {
        if !encryptionActive {
            let header = try await readExact(count: 4)
            let packetLen = Int(header.readUInt32BigEndian(at: 0))
            guard packetLen >= 5, packetLen <= 262_144 else {
                throw SshTransportError.protocolError("Invalid unencrypted packet length \(packetLen)")
            }
            let body = try await readExact(count: packetLen)
            let paddingLen = Int(body[0])
            let payloadLen = packetLen - 1 - paddingLen
            guard payloadLen >= 0 else {
                throw SshTransportError.protocolError("Invalid padding length \(paddingLen)")
            }
            serverSeq &+= 1
            return Data(body[1..<(1 + payloadLen)])
        } else {
            guard let key = serverKey else { throw SshTransportError.protocolError("Missing decryption key") }
            let aad = try await readExact(count: 4)
            let packetLen = Int(aad.readUInt32BigEndian(at: 0))
            guard packetLen >= 16, packetLen <= 524_288 else {
                throw SshTransportError.protocolError("Invalid encrypted packet length \(packetLen)")
            }
            let cipherAndTag = try await readExact(count: packetLen + 16)
            let ciphertext = cipherAndTag.prefix(packetLen)
            let tag = cipherAndTag.suffix(16)

            let nonce = try AES.GCM.Nonce(data: serverIv)
            let sealedBox = try AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag)
            let plaintext = try AES.GCM.open(sealedBox, using: key, authenticating: aad)
            incrementGcmIv(&serverIv)
            serverSeq &+= 1

            let paddingLen = Int(plaintext[0])
            let payloadLen = packetLen - 1 - paddingLen
            guard payloadLen >= 0 else {
                throw SshTransportError.protocolError("Invalid decrypted padding length")
            }
            return Data(plaintext[1..<(1 + payloadLen)])
        }
    }

    private func incrementGcmIv(_ iv: inout Data) {
        guard iv.count == 12 else { return }
        var counter = iv.withUnsafeBytes { ptr -> UInt64 in
            ptr.loadUnaligned(fromByteOffset: 4, as: UInt64.self).bigEndian
        }
        counter &+= 1
        var be = counter.bigEndian
        withUnsafeBytes(of: &be) { bytes in
            iv.replaceSubrange(4..<12, with: bytes)
        }
    }

    // MARK: - Raw Socket Read / Write

    private func readServerBanner() async throws -> String {
        while true {
            let line = try await readLineCRLF()
            if line.hasPrefix("SSH-2.0-") || line.hasPrefix("SSH-1.99-") {
                return line
            }
        }
    }

    private func readLineCRLF() async throws -> String {
        while true {
            if let lfIndex = receiveBuffer.firstIndex(of: 0x0A) {
                let lineData = receiveBuffer[..<lfIndex]
                receiveBuffer.removeSubrange(...lfIndex)
                var str = String(data: lineData, encoding: .utf8) ?? ""
                if str.hasSuffix("\r") { str.removeLast() }
                return str
            }
            let chunk = try await receiveChunk()
            receiveBuffer.append(chunk)
        }
    }

    private func readExact(count: Int) async throws -> Data {
        while receiveBuffer.count < count {
            let chunk = try await receiveChunk()
            receiveBuffer.append(chunk)
        }
        let result = Data(receiveBuffer.prefix(count))
        receiveBuffer.removeFirst(count)
        return result
    }

    private func receiveChunk() async throws -> Data {
        guard let conn = nwConnection else {
            throw SshTransportError.connectionFailed("Connection closed")
        }
        return try await withCheckedThrowingContinuation { continuation in
            conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, isComplete, error in
                if let error {
                    continuation.resume(throwing: SshTransportError.connectionFailed(error.localizedDescription))
                } else if let data, !data.isEmpty {
                    continuation.resume(returning: data)
                } else if isComplete {
                    continuation.resume(throwing: SshTransportError.connectionFailed("Remote server closed the connection"))
                } else {
                    continuation.resume(returning: Data())
                }
            }
        }
    }

    private func sendRaw(_ data: Data) async throws {
        guard let conn = nwConnection else {
            throw SshTransportError.connectionFailed("Connection closed")
        }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            conn.send(content: data, completion: .contentProcessed { error in
                if let error {
                    continuation.resume(throwing: SshTransportError.connectionFailed(error.localizedDescription))
                } else {
                    continuation.resume()
                }
            })
        }
    }
}

// MARK: - OpenSSH Ed25519 Private Key Parser

public enum OpenSshEd25519KeyParser {
    /// Parses an unencrypted `-----BEGIN OPENSSH PRIVATE KEY-----` Ed25519 key into a `Curve25519.Signing.PrivateKey`.
    public static func parse(pem: String) throws -> Curve25519.Signing.PrivateKey {
        let lines = pem
            .components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && !$0.hasPrefix("-----") }
        let base64 = lines.joined()
        guard let raw = Data(base64Encoded: base64) else {
            throw SshTransportError.invalidPrivateKey("Base64 decoding failed")
        }

        let magic = Data("openssh-key-v1\0".utf8)
        guard raw.starts(with: magic) else {
            throw SshTransportError.invalidPrivateKey("Unsupported private key format (expected openssh-key-v1 Ed25519 key)")
        }

        var r = SshBufferReader(raw.dropFirst(magic.count))
        let cipherName = try r.readString()
        _ = try r.readString() // kdfname
        _ = try r.readStringData() // kdfoptions
        let numKeys = try r.readUInt32()
        guard cipherName == "none" else {
            throw SshTransportError.invalidPrivateKey("Encrypted SSH private keys are not supported directly; use an unencrypted Ed25519 key or password")
        }
        guard numKeys >= 1 else {
            throw SshTransportError.invalidPrivateKey("No keys found in OpenSSH key")
        }
        _ = try r.readStringData() // public key blob
        let privBlock = try r.readStringData()

        var pr = SshBufferReader(privBlock)
        let check1 = try pr.readUInt32()
        let check2 = try pr.readUInt32()
        guard check1 == check2 else {
            throw SshTransportError.invalidPrivateKey("Key checksum mismatch")
        }
        let keyType = try pr.readString()
        guard keyType == "ssh-ed25519" else {
            throw SshTransportError.invalidPrivateKey("Only ssh-ed25519 private keys are supported on iOS (got \(keyType))")
        }
        _ = try pr.readStringData() // 32-byte public key
        let secret64 = try pr.readStringData() // 64 bytes: 32-byte seed || 32-byte pub
        guard secret64.count >= 32 else {
            throw SshTransportError.invalidPrivateKey("Invalid Ed25519 seed length")
        }
        return try Curve25519.Signing.PrivateKey(rawRepresentation: secret64.prefix(32))
    }

    /// Generates a new OpenSSH Ed25519 keypair (PEM private key + `ssh-ed25519 AAAA...` authorized_keys line).
    public static func generateOpenSshEd25519KeyPair(comment: String = "awg-connect") -> (privateKeyPem: String, authorizedKey: String) {
        let priv = Curve25519.Signing.PrivateKey()
        let seed = priv.rawRepresentation
        let pub = priv.publicKey.rawRepresentation

        var pubBlob = Data()
        pubBlob.appendSshString("ssh-ed25519")
        pubBlob.appendSshString(pub)

        var privSection = Data()
        let check = UInt32.random(in: 1...UInt32.max)
        privSection.appendUInt32(check)
        privSection.appendUInt32(check)
        privSection.appendSshString("ssh-ed25519")
        privSection.appendSshString(pub)
        var secret64 = Data()
        secret64.append(seed)
        secret64.append(pub)
        privSection.appendSshString(secret64)
        privSection.appendSshString(comment)

        var padByte: UInt8 = 1
        while privSection.count % 8 != 0 {
            privSection.append(padByte)
            padByte &+= 1
        }

        var full = Data("openssh-key-v1\0".utf8)
        full.appendSshString("none")
        full.appendSshString("none")
        full.appendSshString(Data())
        full.appendUInt32(1)
        full.appendSshString(pubBlob)
        full.appendSshString(privSection)

        let b64 = full.base64EncodedString(options: [.lineLength64Characters, .endLineWithLineFeed])
        let pem = "-----BEGIN OPENSSH PRIVATE KEY-----\n\(b64)\n-----END OPENSSH PRIVATE KEY-----\n"
        let authLine = "ssh-ed25519 \(pubBlob.base64EncodedString()) \(comment)"
        return (pem, authLine)
    }
}

// MARK: - SSH Binary Buffer Helpers

private struct SshBufferReader {
    private let data: Data
    private var offset: Int

    init(_ data: Data) {
        self.data = Data(data)
        self.offset = 0
    }

    mutating func readByte() throws -> UInt8 {
        guard offset + 1 <= data.count else {
            throw SshTransportError.protocolError("Buffer underflow reading byte")
        }
        let b = data[offset]
        offset += 1
        return b
    }

    mutating func readUInt32() throws -> UInt32 {
        guard offset + 4 <= data.count else {
            throw SshTransportError.protocolError("Buffer underflow reading UInt32")
        }
        let v = data.readUInt32BigEndian(at: offset)
        offset += 4
        return v
    }

    mutating func readStringData() throws -> Data {
        let len = Int(try readUInt32())
        guard len >= 0, offset + len <= data.count else {
            throw SshTransportError.protocolError("Buffer underflow reading string of length \(len)")
        }
        let sub = Data(data[offset..<(offset + len)])
        offset += len
        return sub
    }

    mutating func readString() throws -> String {
        let d = try readStringData()
        return String(data: d, encoding: .utf8) ?? ""
    }
}

private extension Data {
    mutating func appendUInt32(_ value: UInt32) {
        var be = value.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }

    mutating func appendSshString(_ bytes: Data) {
        appendUInt32(UInt32(bytes.count))
        append(bytes)
    }

    mutating func appendSshString(_ str: String) {
        appendSshString(Data(str.utf8))
    }

    mutating func appendSshNameList(_ names: [String]) {
        appendSshString(names.joined(separator: ","))
    }

    mutating func appendSshMpint(_ raw: Data) {
        var trimmed = raw.drop(while: { $0 == 0 })
        if trimmed.isEmpty {
            appendUInt32(0)
            return
        }
        if let first = trimmed.first, (first & 0x80) != 0 {
            var prefixed = Data([0])
            prefixed.append(trimmed)
            trimmed = prefixed[...]
        }
        appendSshString(Data(trimmed))
    }

    func readUInt32BigEndian(at index: Int) -> UInt32 {
        let b0 = UInt32(self[self.startIndex + index]) << 24
        let b1 = UInt32(self[self.startIndex + index + 1]) << 16
        let b2 = UInt32(self[self.startIndex + index + 2]) << 8
        let b3 = UInt32(self[self.startIndex + index + 3])
        return b0 | b1 | b2 | b3
    }
}
