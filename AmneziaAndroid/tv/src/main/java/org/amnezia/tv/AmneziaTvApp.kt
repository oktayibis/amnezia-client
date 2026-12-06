package org.amnezia.tv

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.tv.viewmodel.TvAppState

class AmneziaTvApp : Application() {
    lateinit var appState: TvAppState
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        configureCrashlytics()
        appState = TvAppState(this)
    }

    private fun configureCrashlytics() {
        val firebaseInitialized = runCatching {
            FirebaseApp.getApps(this).isNotEmpty() || FirebaseApp.initializeApp(this) != null
        }.getOrDefault(false)

        if (!firebaseInitialized) return

        runCatching {
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCrashlyticsCollectionEnabled(!BuildConfig.DEBUG)
            crashlytics.setCustomKey("platform", "android-tv")
            crashlytics.setCustomKey("app_version", BuildConfig.VERSION_NAME)
            CrashReporter.install(
                onLog = { message -> crashlytics.log(message) },
                onNonFatal = { tag, throwable ->
                    crashlytics.setCustomKey("last_error_tag", tag)
                    crashlytics.recordException(throwable)
                }
            )
        }
    }

    companion object {
        lateinit var instance: AmneziaTvApp
            private set
    }
}
