package org.amnezia.mobile.viewmodel

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.models.ConnectionState
import org.amnezia.core.models.ConnectionStats
import org.amnezia.core.models.ServerProfile
import org.amnezia.core.parsers.AmneziaUrlDecoder
import org.amnezia.core.parsers.WgQuickConfigParser
import org.amnezia.core.storage.AppSettings
import org.amnezia.core.storage.ProfileStorage
import org.amnezia.core.vpn.MockTunnelService
import org.amnezia.core.vpn.RealTunnelService
import org.amnezia.core.vpn.TunnelOptions
import org.amnezia.core.vpn.VpnPermissionRequiredException
import org.amnezia.core.vpn.VpnTunnelService
import org.amnezia.mobile.BuildConfig

@OptIn(ExperimentalCoroutinesApi::class)
class MobileAppState(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main)
) {
    private val storage = ProfileStorage(context)
    val settings = AppSettings(context)

    private val realTunnel = RealTunnelService(context)
    private val mockTunnel: MockTunnelService? = if (BuildConfig.DEBUG) MockTunnelService() else null

    private val _tunnelService = MutableStateFlow(selectTunnel(settings.simulatedTunnel))
    private val tunnelService: VpnTunnelService get() = _tunnelService.value

    val connectionState: StateFlow<ConnectionState> = _tunnelService
        .flatMapLatest { it.state }
        .stateIn(scope, SharingStarted.Eagerly, ConnectionState.Disconnected)

    val stats: StateFlow<ConnectionStats> = _tunnelService
        .flatMapLatest { it.stats }
        .stateIn(scope, SharingStarted.Eagerly, ConnectionStats())

    /** False until a backend that counts bytes is integrated; the UI hides meters when false. */
    val providesTrafficStats: StateFlow<Boolean> = _tunnelService
        .map { it.providesTrafficStats }
        .stateIn(scope, SharingStarted.Eagerly, tunnelService.providesTrafficStats)

    /** Debug builds only. Always false in release. */
    val isSimulatedTunnel: StateFlow<Boolean> = _tunnelService
        .map { it is MockTunnelService }
        .stateIn(scope, SharingStarted.Eagerly, tunnelService is MockTunnelService)

    private val _profiles = MutableStateFlow<List<ServerProfile>>(emptyList())
    val profiles: StateFlow<List<ServerProfile>> = _profiles.asStateFlow()

    private val _selectedProfile = MutableStateFlow<ServerProfile?>(null)
    val selectedProfile: StateFlow<ServerProfile?> = _selectedProfile.asStateFlow()

    private val _isAddServerPresented = MutableStateFlow(false)
    val isAddServerPresented: StateFlow<Boolean> = _isAddServerPresented.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Set when Android's VPN consent dialog must be shown; the Activity launches it. */
    private val _pendingVpnPermission = MutableStateFlow<Intent?>(null)
    val pendingVpnPermission: StateFlow<Intent?> = _pendingVpnPermission.asStateFlow()

    init {
        loadProfiles()
        realTunnel.setAlwaysOnHandler { connectFromAlwaysOn() }
    }

    /** Always-on VPN started the service: connect the selected server through the real engine. */
    private fun connectFromAlwaysOn() {
        val profile = _selectedProfile.value ?: storage.selectedProfile() ?: return
        if (realTunnel.state.value.isConnected || realTunnel.state.value.isBusy) return
        scope.launch {
            runCatching { realTunnel.startTunnel(profile, currentOptions()) }
                .onFailure { CrashReporter.recordNonFatal("AlwaysOn", it, "Always-on connect failed") }
        }
    }

    private fun selectTunnel(simulated: Boolean): VpnTunnelService {
        val mock = mockTunnel
        return if (BuildConfig.DEBUG && simulated && mock != null) mock else realTunnel
    }

    fun setAddServerPresented(presented: Boolean) {
        _isAddServerPresented.value = presented
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    fun setSimulatedTunnel(enabled: Boolean) {
        if (!BuildConfig.DEBUG) return
        settings.simulatedTunnel = enabled
        scope.launch {
            runCatching { tunnelService.stopTunnel() }
            _tunnelService.value = selectTunnel(enabled)
        }
    }

    fun loadProfiles() {
        val loaded = storage.loadProfiles()
        _profiles.value = loaded

        if (loaded.isEmpty()) {
            _selectedProfile.value = null
            return
        }

        val storedSelected = storage.selectedProfile()
        if (storedSelected != null && loaded.any { it.id == storedSelected.id }) {
            _selectedProfile.value = storedSelected
        } else {
            val first = loaded.first()
            _selectedProfile.value = first
            storage.selectProfile(first.id)
        }
    }

    private fun currentOptions() = TunnelOptions(dnsOverride = settings.resolveDnsOverride())

    fun selectProfile(profile: ServerProfile) {
        _selectedProfile.value = profile
        storage.selectProfile(profile.id)

        if (connectionState.value.isConnected) {
            scope.launch { startTunnelSafely(profile) }
        }
    }

    fun addProfile(profile: ServerProfile) {
        // Importing the same config again (QR, link, file) selects the existing server instead of duplicating it.
        val duplicate = profile.rawConfig?.let { source -> _profiles.value.firstOrNull { it.rawConfig == source } }
        val target = duplicate ?: profile.also {
            storage.addProfile(it)
            loadProfiles()
        }
        // Never re-route a live tunnel because of an import (a vpn:// link on any web page can
        // trigger one): while connected the new server is only added; the user switches to it.
        val state = connectionState.value
        if (!state.isConnected && !state.isBusy) {
            selectProfile(target)
        }
    }

    fun deleteProfile(profile: ServerProfile) {
        if (_selectedProfile.value?.id == profile.id) {
            _selectedProfile.value = null
            if (connectionState.value.isConnected) {
                scope.launch { runCatching { tunnelService.stopTunnel() } }
            }
        }
        storage.deleteProfile(profile.id)
        loadProfiles()
    }

    fun toggleConnection() {
        scope.launch {
            if (connectionState.value.isConnected || connectionState.value.isBusy) {
                runCatching { tunnelService.stopTunnel() }
                    .onFailure { _errorMessage.value = it.localizedMessage ?: "Failed to disconnect" }
            } else {
                val profile = _selectedProfile.value
                if (profile == null) {
                    _isAddServerPresented.value = true
                    return@launch
                }
                startTunnelSafely(profile)
            }
        }
    }

    private suspend fun startTunnelSafely(profile: ServerProfile) {
        try {
            tunnelService.startTunnel(profile, currentOptions())
        } catch (e: VpnPermissionRequiredException) {
            _pendingVpnPermission.value = realTunnel.prepareIntent()
        } catch (e: Exception) {
            _errorMessage.value = e.localizedMessage ?: "Connection error"
        }
    }

    /** Result of the system VPN consent dialog launched by the Activity. */
    /** The consent dialog is showing: clear the request so recreation does not launch it twice. */
    fun onVpnPermissionLaunched() {
        _pendingVpnPermission.value = null
    }

    fun onVpnPermissionResult(granted: Boolean) {
        _pendingVpnPermission.value = null
        if (granted) {
            toggleConnection()
        } else {
            _errorMessage.value = "VPN permission was denied. Allow it in the system dialog to connect."
        }
    }

    /** Connects automatically on cold start when the user enabled it in Settings. */
    private var launchConnectAttempted = false

    fun connectOnLaunchIfNeeded() {
        // Once per process: not again after the user disconnected and the Activity was recreated.
        if (launchConnectAttempted) return
        launchConnectAttempted = true
        if (settings.connectOnLaunch &&
            !connectionState.value.isConnected &&
            !connectionState.value.isBusy &&
            _selectedProfile.value != null
        ) {
            toggleConnection()
        }
    }

    fun importFromText(input: String): ServerProfile {
        val trimmed = input.trim()
        val profile = when {
            trimmed.lowercase().startsWith("vpn://") -> AmneziaUrlDecoder.decode(trimmed)
            trimmed.contains("[Interface]") && trimmed.contains("[Peer]") -> WgQuickConfigParser.parse(trimmed)
            trimmed.startsWith("{") -> AmneziaUrlDecoder.decode(trimmed)
            else -> AmneziaUrlDecoder.decode("vpn://$trimmed")
        }
        profile.rawConfig = trimmed
        addProfile(profile)
        return _profiles.value.firstOrNull { it.rawConfig == trimmed } ?: profile
    }

    fun importFromUri(uri: Uri): ServerProfile {
        // Configs are a few KB; a cap keeps a wrong pick (video, archive) from exhausting memory.
        val maxBytes = 256 * 1024
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = input.readNBytesCompat(maxBytes + 1)
            require(buffer.size <= maxBytes) { "File is too large to be a VPN configuration" }
            buffer
        } ?: throw IllegalArgumentException("Could not read file content")
        val content = String(bytes, Charsets.UTF_8)
        return importFromText(content)
    }

    /** Reads the clipboard only when the user explicitly asks for it. */
    fun importFromClipboard() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString()?.trim()

        if (text.isNullOrEmpty()) {
            _errorMessage.value = "Clipboard is empty."
            return
        }
        try {
            importFromText(text)
        } catch (e: Exception) {
            _errorMessage.value = "Clipboard does not contain a valid configuration: ${e.localizedMessage}"
        }
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
