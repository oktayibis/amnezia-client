package org.amnezia.core.parsers

import android.annotation.SuppressLint

/**
 * java.util.Base64 only exists from API 26, but the TV app runs on API 24+. Uses it when present
 * (and in JVM unit tests, where android.util.Base64 is a stub), android.util.Base64 otherwise.
 */
object Base64Compat {
    // java.util.Base64 is API 26+: the catch (Throwable) branch is the API 24/25 fallback.
    @SuppressLint("NewApi")
    fun encode(bytes: ByteArray): String = try {
        java.util.Base64.getEncoder().encodeToString(bytes)
    } catch (_: Throwable) {
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    /** Base64URL without padding, as Qt's Base64UrlEncoding | OmitTrailingEquals produces. */
    // java.util.Base64 is API 26+: the catch (Throwable) branch is the API 24/25 fallback.
    @SuppressLint("NewApi")
    fun encodeUrlNoPadding(bytes: ByteArray): String = try {
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    } catch (_: Throwable) {
        android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
    }
}
