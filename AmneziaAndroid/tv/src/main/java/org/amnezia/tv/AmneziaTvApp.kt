package org.amnezia.tv

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.ssh.SshHostKeyStore
import org.amnezia.tv.viewmodel.TvAppState

class AmneziaTvApp : Application() {
    lateinit var appState: TvAppState
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        configureCrashlytics()
        SshHostKeyStore.init(this)
        appState = TvAppState(this)
    }

    private fun configureCrashlytics() {
        val firebaseInitialized = runCatching {
            FirebaseApp.getApps(this).isNotEmpty() || FirebaseApp.initializeApp(this) != null
        }.getOrDefault(false)

        if (!firebaseInitialized) return

        val prefs = getSharedPreferences("awg_settings", MODE_PRIVATE)
        val userOptIn = prefs.getBoolean("crash_reports_enabled", false)

        runCatching {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCrashlyticsCollectionEnabled(!BuildConfig.DEBUG && userOptIn)
            crashlytics.setCustomKey("platform", "android-tv")
            crashlytics.setCustomKey("app_version", BuildConfig.VERSION_NAME)
            CrashReporter.install(
                onLog = { message -> crashlytics.log(message) },
                onNonFatal = { tag, throwable ->
                    crashlytics.setCustomKey("last_error_tag", tag)
                    crashlytics.recordException(throwable)
                },
                onSetEnabled = { enabled ->
                    crashlytics.setCrashlyticsCollectionEnabled(!BuildConfig.DEBUG && enabled)
                }
            )
        }
    }

    companion object {
        lateinit var instance: AmneziaTvApp
            private set
    }
}
