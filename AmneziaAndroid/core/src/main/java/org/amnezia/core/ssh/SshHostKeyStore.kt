package org.amnezia.core.ssh

import android.content.Context
import android.content.SharedPreferences
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.security.MessageDigest

/**
 * Trust-on-first-use SSH host keys. The first key a server presents is remembered per host:port;
 * a different key later aborts the connection during key exchange, before any password or key
 * is sent, so a man-in-the-middle cannot capture credentials or the generated client keys.
 */
object SshHostKeyStore {
    private const val PREFS_NAME = "ssh_known_hosts"

    @Volatile
    private var prefs: SharedPreferences? = null

    /** In-memory fallback (unit tests, or before [init]). */
    private val memory = mutableMapOf<String, String>()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    fun knownFingerprint(host: String, port: Int): String? =
        prefs?.getString(entryKey(host, port), null) ?: memory[entryKey(host, port)]

    @Synchronized
    fun remember(host: String, port: Int, fingerprint: String) {
        memory[entryKey(host, port)] = fingerprint
        prefs?.edit()?.putString(entryKey(host, port), fingerprint)?.apply()
    }

    /** Lets the user accept a server's new key after a legitimate reinstall. */
    @Synchronized
    fun forget(host: String, port: Int) {
        memory.remove(entryKey(host, port))
        prefs?.edit()?.remove(entryKey(host, port))?.apply()
    }

    fun fingerprintOf(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        return "SHA256:" + android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    private fun entryKey(host: String, port: Int) = "${host.trim().lowercase()}:$port"

    /** JSch repository bound to one host:port. */
    internal fun repositoryFor(host: String, port: Int): HostKeyRepository = object : HostKeyRepository {
        override fun check(hostName: String?, key: ByteArray): Int {
            val presented = runCatching { fingerprintOf(key) }
                .getOrElse { MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) } }
            val known = knownFingerprint(host, port)
            return when {
                known == null -> {
                    remember(host, port, presented)
                    HostKeyRepository.OK
                }
                known == presented -> HostKeyRepository.OK
                else -> HostKeyRepository.CHANGED
            }
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "awgconnect-tofu"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}

/** Thrown when a server presents a different host key than the one remembered for it. */
class SshHostKeyChangedException(host: String, port: Int) : Exception(
    "The SSH host key of $host:$port has changed. This can mean someone is intercepting the " +
        "connection. If you reinstalled the server, reset its saved key and try again."
)
