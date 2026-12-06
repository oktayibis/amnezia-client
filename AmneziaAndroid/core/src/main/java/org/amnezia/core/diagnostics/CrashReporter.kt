package org.amnezia.core.diagnostics

import android.util.Log

/**
 * Lightweight, privacy-preserving crash & non-fatal error reporting facade.
 *
 * App modules wire this to Firebase Crashlytics when `google-services.json` is configured.
 * Without Firebase configured (e.g. open-source local builds), calls fall back to Android Logcat.
 * Never pass VPN private keys, server IPs, or SSH passwords into [log] or [recordNonFatal].
 */
object CrashReporter {
    @Volatile
    private var logSink: ((String) -> Unit)? = null

    @Volatile
    private var errorSink: ((String, Throwable) -> Unit)? = null

    @Volatile
    private var toggleSink: ((Boolean) -> Unit)? = null

    fun install(
        onLog: (String) -> Unit,
        onNonFatal: (String, Throwable) -> Unit,
        onSetEnabled: ((Boolean) -> Unit)? = null
    ) {
        logSink = onLog
        errorSink = onNonFatal
        toggleSink = onSetEnabled
    }

    fun setCollectionEnabled(enabled: Boolean) {
        runCatching { toggleSink?.invoke(enabled) }
    }

    fun log(tag: String, message: String) {
        runCatching { logSink?.invoke("[$tag] $message") }
    }

    fun recordNonFatal(tag: String, throwable: Throwable, context: String? = null) {
        runCatching {
            if (!context.isNullOrBlank()) {
                logSink?.invoke("[$tag] $context")
            }
            errorSink?.invoke(tag, throwable)
        }
        runCatching {
            Log.w(tag, context ?: throwable.javaClass.simpleName, throwable)
        }
    }
}
