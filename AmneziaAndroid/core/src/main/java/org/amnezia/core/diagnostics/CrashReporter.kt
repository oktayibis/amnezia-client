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

    /**
     * Exception messages can carry user data: org.json, for one, appends the whole input (a
     * config with its private key) to its parse errors. Only class names and stack traces leave
     * the device; the message stays in Logcat.
     */
    internal fun sanitize(throwable: Throwable, depth: Int = 0): Throwable {
        val clean = SanitizedException(throwable.javaClass.name)
        clean.stackTrace = throwable.stackTrace
        val cause = throwable.cause
        if (cause != null && cause !== throwable && depth < 8) clean.initCause(sanitize(cause, depth + 1))
        return clean
    }

    /** Stand-in for a reported exception: original class name, original stack, no message. */
    class SanitizedException(originalClass: String) : Exception(originalClass)

    fun recordNonFatal(tag: String, throwable: Throwable, context: String? = null) {
        runCatching {
            if (!context.isNullOrBlank()) {
                logSink?.invoke("[$tag] $context")
            }
            errorSink?.invoke(tag, sanitize(throwable))
        }
        runCatching {
            Log.w(tag, context ?: throwable.javaClass.simpleName, throwable)
        }
    }
}
