package org.amnezia.core.ssh

import kotlinx.serialization.Serializable
import org.amnezia.core.models.ServerProfile

@Serializable
data class SshServerCredentials(
    val host: String = "",
    val port: Int = 22,
    val username: String = "root",
    val password: String = "",
    val privateKey: String = "",
    val usePrivateKey: Boolean = false
)

data class SshCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean
        get() = exitCode == 0
}

fun interface SshExecutor {
    suspend fun execute(command: String): SshCommandResult

    /** For package upgrades, Docker installs and image pulls, which take minutes. */
    suspend fun executeLong(command: String, timeoutMs: Long): SshCommandResult = execute(command)
}

data class RemoteServerStatus(
    val host: String,
    val dockerInstalled: Boolean,
    val containerName: String?,
    val containerRunning: Boolean,
    val containerStatusText: String,
    val serverPort: Int,
    val subnetAddress: String,
    val serverPublicKey: String,
    val presharedKey: String,
    val protocolVersion: String,
    val clientCount: Int,
    val interfaceConfig: Map<String, String>,
    val osName: String = "",
    val uptimeText: String = "",
    val cpuLoadText: String = "",
    val memoryUsageText: String = "",
    val diskUsageText: String = "",
    val awgBinaryVersion: String = "",
    val rebootRequired: Boolean = false
)

data class ServerMaintenanceOutput(
    val title: String,
    val success: Boolean,
    val logOutput: String,
    val updatedStatus: RemoteServerStatus? = null
)

data class RemoteVpnUser(
    val clientId: String,
    val clientName: String,
    val clientIp: String,
    val creationDate: String,
    val latestHandshakeEpochSec: Long = 0L,
    val bytesRx: Long = 0L,
    val bytesTx: Long = 0L,
    val endpoint: String? = null
) {
    val hasHandshake: Boolean
        get() = latestHandshakeEpochSec > 0L

    val isRecentlyActive: Boolean
        get() {
            if (latestHandshakeEpochSec <= 0L) return false
            val nowSec = System.currentTimeMillis() / 1000L
            return (nowSec - latestHandshakeEpochSec) in 0..240
        }

    val formattedHandshakeAge: String
        get() {
            if (latestHandshakeEpochSec <= 0L) return "Never"
            val ageSec = ((System.currentTimeMillis() / 1000L) - latestHandshakeEpochSec).coerceAtLeast(0L)
            return when {
                ageSec < 5L -> "Just now"
                ageSec < 60L -> "${ageSec}s ago"
                ageSec < 3600L -> "${ageSec / 60}m ago"
                ageSec < 86400L -> "${ageSec / 3600}h ago"
                else -> "${ageSec / 86400}d ago"
            }
        }

    val formattedTraffic: String
        get() = "↓ ${formatBytes(bytesRx)} • ↑ ${formatBytes(bytesTx)}"

    companion object {
        internal fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1_000_000_000L -> String.format("%.2f GB", bytes / 1_000_000_000.0)
                bytes >= 1_000_000L -> String.format("%.1f MB", bytes / 1_000_000.0)
                bytes >= 1_000L -> String.format("%.1f KB", bytes / 1_000.0)
                else -> "$bytes B"
            }
        }
    }
}

data class CreatedVpnUserResult(
    val user: RemoteVpnUser,
    val profile: ServerProfile,
    val vpnUrl: String,
    val rawAmneziaJson: String,
    val wgQuickConfig: String
)
