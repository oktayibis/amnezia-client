package org.amnezia.core.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.models.ConnectionState
import org.amnezia.core.models.ConnectionStats
import org.amnezia.core.models.ServerProfile

/**
 * Fully functional [VpnTunnelService] backed by the native AmneziaWG [GoBackend].
 *
 * Encrypts all device IP traffic using WireGuard / AmneziaWG obfuscation,
 * manages the TUN adapter in kernel space, and streams real Rx/Tx statistics.
 */
class RealTunnelService(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main)
) : VpnTunnelService {

    private val appContext = context.applicationContext
    private val backend = GoBackend(appContext)
    private val tunnel = AwgTunnel("awg0")
    private val notificationHelper = VpnNotificationHelper(appContext)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(ConnectionStats())
    override val stats: StateFlow<ConnectionStats> = _stats.asStateFlow()

    /** Live kernel statistics are streamed directly from GoBackend. */
    override val providesTrafficStats: Boolean = true

    private var statsJob: Job? = null
    private var activeProfile: ServerProfile? = null

    /**
     * GoBackend.setState is not thread-safe. Serialise every UP/DOWN so a Disconnect tapped while
     * a connect is still in flight cannot run its DOWN before the UP and leave the tunnel up.
     */
    private val backendLock = Mutex()

    private suspend fun setBackendState(state: Tunnel.State, config: org.amnezia.awg.config.Config?) {
        backendLock.withLock {
            withContext(Dispatchers.IO) { backend.setState(tunnel, state, config) }
        }
    }

    private val disconnectReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action == VpnNotificationHelper.ACTION_DISCONNECT_BROADCAST) {
                scope.launch { stopTunnel() }
            }
        }
    }

    init {
        val filter = IntentFilter(VpnNotificationHelper.ACTION_DISCONNECT_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(disconnectReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ContextCompat.registerReceiver(appContext, disconnectReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    /**
     * Called when Android starts the VPN service on its own: always-on VPN at boot, or after the
     * system restarted the service. The app must then bring the tunnel up itself.
     */
    fun setAlwaysOnHandler(handler: () -> Unit) {
        GoBackend.setAlwaysOnCallback { handler() }
    }

    /** Non-null when the user has not yet accepted the system VPN consent dialog. */
    fun prepareIntent(): Intent? = VpnService.prepare(appContext)

    override suspend fun startTunnel(profile: ServerProfile, options: TunnelOptions) {
        if (prepareIntent() != null) {
            throw VpnPermissionRequiredException()
        }

        // Switching servers while up: bring the old tunnel down first. Otherwise GoBackend's own
        // DOWN callback for the old tunnel lands while we are Connecting, flips the state to
        // Disconnected and leaves the new tunnel running with no way to stop it from the UI.
        if (_state.value != ConnectionState.Disconnected) stopTunnel()

        _state.value = ConnectionState.Connecting
        activeProfile = profile

        try {
            val awgConfig = profile.toAwgConfig(options.dnsOverride)

            setBackendState(Tunnel.State.UP, awgConfig)

            // Cancelled while UP was running: the stop path already ran, so undo the UP here.
            if (_state.value != ConnectionState.Connecting) {
                runCatching { setBackendState(Tunnel.State.DOWN, null) }
                return
            }

            // The TUN interface being up says nothing about the server: WireGuard has no connect
            // phase, so only report Connected once the peer has actually completed a handshake.
            if (!awaitHandshake()) {
                if (_state.value != ConnectionState.Connecting) return // cancelled by the user
                runCatching { setBackendState(Tunnel.State.DOWN, null) }
                activeProfile = null
                CrashReporter.recordNonFatal(
                    TAG,
                    IllegalStateException("Handshake timeout"),
                    "WireGuard/AmneziaWG handshake timed out after ${HANDSHAKE_TIMEOUT_MS}ms"
                )
                _state.value = ConnectionState.Error(
                    "The server did not respond. Check that the server is online and the config is current."
                )
                return
            }

            _state.value = ConnectionState.Connected
            notificationHelper.showConnected(profile)
            startStatsPolling(profile, options.dnsOverride)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AmneziaWG tunnel", e)
            CrashReporter.recordNonFatal(TAG, e, "Failed to start AmneziaWG tunnel")
            // A failed UP can leave the previous tunnel restored by GoBackend: make sure nothing runs.
            runCatching { setBackendState(Tunnel.State.DOWN, null) }
            activeProfile = null
            _state.value = ConnectionState.Error(e.localizedMessage ?: "Failed to establish VPN tunnel")
            stopStatsPolling()
            notificationHelper.cancel()
        }
    }

    /** Polls peer stats until a handshake is seen; false on timeout or if the attempt was cancelled. */
    private suspend fun awaitHandshake(): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && _state.value == ConnectionState.Connecting) {
            val handshaked = runCatching {
                val statistics = backend.getStatistics(tunnel)
                statistics.peers().any { statistics.peer(it)?.latestHandshakeEpochMillis()?.let { t -> t > 0 } == true }
            }.getOrDefault(false)
            if (handshaked) return@withContext true
            delay(HANDSHAKE_POLL_MS)
        }
        false
    }

    override suspend fun stopTunnel() {
        if (_state.value == ConnectionState.Disconnected) return

        _state.value = ConnectionState.Disconnecting
        stopStatsPolling()

        try {
            setBackendState(Tunnel.State.DOWN, null)
        } catch (e: Exception) {
            Log.w(TAG, "Error while bringing tunnel down", e)
            CrashReporter.recordNonFatal(TAG, e, "Error while bringing tunnel down")
        } finally {
            _state.value = ConnectionState.Disconnected
            _stats.value = ConnectionStats()
            notificationHelper.cancel()
            activeProfile = null
        }
    }

    private fun startStatsPolling(profile: ServerProfile, dnsOverride: List<String>? = null) {
        stopStatsPolling()
        val connectStartTime = System.currentTimeMillis()

        statsJob = scope.launch(Dispatchers.Default) {
            var lastRx = 0L
            var lastTx = 0L
            var currentLatencyMs: Long? = profile.pingMs
            var currentJitterMs: Long? = null
            var lastPingTimeMs = 0L
            var pingInFlight = false

            while (isActive && _state.value is ConnectionState.Connected) {
                val now = System.currentTimeMillis()
                if (!pingInFlight && (currentLatencyMs == null || now - lastPingTimeMs >= PING_INTERVAL_MS)) {
                    pingInFlight = true
                    lastPingTimeMs = now
                    launch(Dispatchers.IO) {
                        try {
                            val measured = LatencyProbe.measureTunnelLatencyMs(profile, dnsOverride)
                            if (measured != null) {
                                val prev = currentLatencyMs
                                val jitter = if (prev != null) kotlin.math.abs(measured - prev) else 0L
                                currentLatencyMs = measured
                                currentJitterMs = jitter
                                profile.pingMs = measured
                                if (_state.value is ConnectionState.Connected) {
                                    _stats.value = _stats.value.copy(
                                        latencyMs = measured,
                                        jitterMs = jitter
                                    )
                                }
                            }
                        } finally {
                            pingInFlight = false
                        }
                    }
                }

                delay(1000)
                try {
                    val statistics = backend.getStatistics(tunnel)
                    val currentRx = statistics.totalRx()
                    val currentTx = statistics.totalTx()
                    val latestHandshakeMs = statistics.peers()
                        .mapNotNull { statistics.peer(it)?.latestHandshakeEpochMillis() }
                        .maxOrNull()
                        ?.takeIf { it > 0L }

                    val speedDown = if (lastRx > 0L) (currentRx - lastRx).coerceAtLeast(0L) else 0L
                    val speedUp = if (lastTx > 0L) (currentTx - lastTx).coerceAtLeast(0L) else 0L

                    lastRx = currentRx
                    lastTx = currentTx

                    val durationSecs = (System.currentTimeMillis() - connectStartTime) / 1000L

                    _stats.value = ConnectionStats(
                        bytesIn = currentRx,
                        bytesOut = currentTx,
                        bytesInPerSecond = speedDown,
                        bytesOutPerSecond = speedUp,
                        durationSeconds = durationSecs,
                        latencyMs = currentLatencyMs,
                        jitterMs = currentJitterMs,
                        lastHandshakeEpochMs = latestHandshakeMs
                    )
                } catch (e: Exception) {
                    Log.v(TAG, "Stats poll exception: ${e.message}")
                }
            }
        }
    }

    private fun stopStatsPolling() {
        statsJob?.cancel()
        statsJob = null
    }

    private inner class AwgTunnel(private val name: String) : Tunnel {
        override fun getName(): String = name

        override fun onStateChange(newState: Tunnel.State) {
            Log.d(TAG, "Tunnel state changed to: $newState")
            when (newState) {
                // Connected is set by startTunnel once a handshake is confirmed.
                Tunnel.State.UP, Tunnel.State.TOGGLE -> Unit
                Tunnel.State.DOWN -> {
                    if (_state.value != ConnectionState.Disconnected) {
                        _state.value = ConnectionState.Disconnected
                        stopStatsPolling()
                        notificationHelper.cancel()
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "RealTunnelService"
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val HANDSHAKE_POLL_MS = 500L
        private const val PING_INTERVAL_MS = 5_000L
    }
}
