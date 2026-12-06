package org.amnezia.core.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchChangedHostKeyException
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Properties

/**
 * Pure-JVM SSH command executor backed by JSch (`com.github.mwiede:jsch`).
 * Supports both password authentication and PEM / OpenSSH private key authentication.
 */
class JschSshClient(
    private val credentials: SshServerCredentials,
    private val connectTimeoutMs: Int = 10_000,
    private val commandTimeoutMs: Int = 30_000
) : SshExecutor {

    override suspend fun execute(command: String): SshCommandResult = run(command, commandTimeoutMs.toLong())

    override suspend fun executeLong(command: String, timeoutMs: Long): SshCommandResult = run(command, timeoutMs)

    private suspend fun run(command: String, timeoutMs: Long): SshCommandResult = withContext(Dispatchers.IO) {
        val host = credentials.host.trim()
        require(host.isNotEmpty()) { "SSH host cannot be empty" }
        val user = credentials.username.trim().ifEmpty { "root" }
        val port = credentials.port.takeIf { it in 1..65535 } ?: 22

        val jsch = JSch()
        jsch.hostKeyRepository = SshHostKeyStore.repositoryFor(host, port)
        if (credentials.usePrivateKey && credentials.privateKey.isNotBlank()) {
            val keyBytes = credentials.privateKey.trim().toByteArray(Charsets.UTF_8)
            val passphraseBytes = credentials.password
                .takeIf { it.isNotEmpty() }
                ?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity("amnezia-ssh-key", keyBytes, null, passphraseBytes)
        }

        var session: Session? = null
        var channel: ChannelExec? = null
        try {
            session = jsch.getSession(user, host, port).apply {
                if (!credentials.usePrivateKey && credentials.password.isNotEmpty()) {
                    setPassword(credentials.password)
                }
                val config = Properties().apply {
                    // With the TOFU repository: unknown keys are remembered, changed keys abort.
                    put("StrictHostKeyChecking", "yes")
                    put("PreferredAuthentications", "publickey,password,keyboard-interactive")
                }
                setConfig(config)
                timeout = connectTimeoutMs
                try {
                    connect(connectTimeoutMs)
                } catch (e: JSchChangedHostKeyException) {
                    throw SshHostKeyChangedException(host, port)
                }
            }

            val stdoutStream = ByteArrayOutputStream()
            val stderrStream = ByteArrayOutputStream()

            channel = (session.openChannel("exec") as ChannelExec).apply {
                setCommand(command)
                inputStream = null
                setOutputStream(stdoutStream)
                setErrStream(stderrStream)
                connect(connectTimeoutMs)
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                ensureActive()
                delay(40)
            }

            SshCommandResult(
                exitCode = channel.exitStatus,
                stdout = stdoutStream.toString(Charsets.UTF_8.name()).trim(),
                stderr = stderrStream.toString(Charsets.UTF_8.name()).trim()
            )
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session?.disconnect() }
        }
    }
}
