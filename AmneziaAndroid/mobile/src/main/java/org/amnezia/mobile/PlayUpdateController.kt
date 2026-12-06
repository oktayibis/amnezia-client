package org.amnezia.mobile

import android.app.Activity
import android.content.Context
import android.os.Build
import android.content.Intent
import android.net.Uri
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.diagnostics.GitHubUpdateChecker
import org.amnezia.core.diagnostics.UpdateCheckResult

sealed class PlayUpdateUiState {
    data object Idle : PlayUpdateUiState()
    data object Checking : PlayUpdateUiState()
    data object UpToDate : PlayUpdateUiState()
    data class PlayUpdateAvailable(val availableVersionCode: Int) : PlayUpdateUiState()
    data object ReadyToRestart : PlayUpdateUiState()
    data class ExternalUpdateAvailable(val latestVersion: String, val releaseUrl: String) : PlayUpdateUiState()
}

/**
 * Wraps Google Play In-App Updates (Flexible flow) for Play Store installs, with a clean
 * GitHub Releases version check fallback for sideloaded APKs.
 */
class PlayUpdateController(context: Context) {
    private val appContext = context.applicationContext
    private val appUpdateManager = AppUpdateManagerFactory.create(appContext)

    private val _state = MutableStateFlow<PlayUpdateUiState>(PlayUpdateUiState.Idle)
    val state: StateFlow<PlayUpdateUiState> = _state.asStateFlow()

    private val installListener = InstallStateUpdatedListener { installState ->
        if (installState.installStatus() == InstallStatus.DOWNLOADED) {
            _state.value = PlayUpdateUiState.ReadyToRestart
        }
    }

    init {
        appUpdateManager.registerListener(installListener)
    }

    fun checkForUpdate(
        activity: Activity?,
        autoPrompt: Boolean,
        onFallbackCheck: (suspend () -> Unit)? = null,
        launchScope: ((suspend () -> Unit) -> Unit)? = null
    ) {
        _state.value = PlayUpdateUiState.Checking
        appUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                when {
                    info.installStatus() == InstallStatus.DOWNLOADED -> {
                        _state.value = PlayUpdateUiState.ReadyToRestart
                    }
                    info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) -> {
                        _state.value = PlayUpdateUiState.PlayUpdateAvailable(info.availableVersionCode())
                        if (autoPrompt && activity != null) {
                            startFlexibleUpdate(activity, info)
                        }
                    }
                    else -> {
                        _state.value = PlayUpdateUiState.UpToDate
                    }
                }
            }
            .addOnFailureListener { error ->
                // Play Store In-App Updates returns an error on sideloaded/emulator installs;
                // fall back silently to GitHub Releases version check.
                CrashReporter.log("PlayUpdate", "Play update check unavailable: ${error.javaClass.simpleName}")
                // Google Play forbids Play-installed apps from updating outside Play: only
                // sideloaded copies (e.g. the GitHub APK) may point users to GitHub Releases.
                if (isInstalledFromPlay()) {
                    _state.value = PlayUpdateUiState.Idle
                    return@addOnFailureListener
                }
                if (launchScope != null) {
                    launchScope {
                        when (val res = GitHubUpdateChecker.checkLatest(BuildConfig.VERSION_NAME)) {
                            is UpdateCheckResult.UpdateAvailable -> {
                                _state.value = PlayUpdateUiState.ExternalUpdateAvailable(
                                    latestVersion = res.latestVersion,
                                    releaseUrl = res.releaseUrl
                                )
                            }
                            is UpdateCheckResult.UpToDate -> _state.value = PlayUpdateUiState.UpToDate
                            is UpdateCheckResult.Failed -> _state.value = PlayUpdateUiState.Idle
                        }
                        onFallbackCheck?.invoke()
                    }
                } else {
                    _state.value = PlayUpdateUiState.Idle
                }
            }
    }

    private fun isInstalledFromPlay(): Boolean = runCatching {
        val pm = appContext.packageManager
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(appContext.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(appContext.packageName)
        }
        installer == PLAY_STORE_PACKAGE
    }.getOrDefault(false)

    fun startUpdateIfAvailable(activity: Activity) {
        when (val current = _state.value) {
            is PlayUpdateUiState.ReadyToRestart -> {
                appUpdateManager.completeUpdate()
            }
            is PlayUpdateUiState.ExternalUpdateAvailable -> {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(current.releaseUrl)))
                }
            }
            else -> {
                appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
                    if (info.installStatus() == InstallStatus.DOWNLOADED) {
                        appUpdateManager.completeUpdate()
                    } else if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
                    ) {
                        startFlexibleUpdate(activity, info)
                    } else {
                        _state.value = PlayUpdateUiState.UpToDate
                    }
                }
            }
        }
    }

    fun completeUpdate() {
        runCatching { appUpdateManager.completeUpdate() }
    }

    private fun startFlexibleUpdate(
        activity: Activity,
        info: com.google.android.play.core.appupdate.AppUpdateInfo
    ) {
        runCatching {
            appUpdateManager.startUpdateFlowForResult(
                info,
                activity,
                AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(),
                REQUEST_CODE_PLAY_UPDATE
            )
        }.onFailure { e ->
            CrashReporter.recordNonFatal("PlayUpdate", e, "Failed to start flexible update flow")
        }
    }

    fun unregister() {
        runCatching { appUpdateManager.unregisterListener(installListener) }
    }

    companion object {
        const val REQUEST_CODE_PLAY_UPDATE = 9401
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
    }
}
