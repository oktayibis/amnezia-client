package org.amnezia.core.diagnostics

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.amnezia.awg.backend.GoBackend
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object AwgEngineInfo {
    const val FALLBACK_CORE_VERSION = "AmneziaWG 3.1"

    @Volatile
    private var cachedVersion: String? = null

    /** Returns the compiled native amneziawg-go version reported by GoBackend. */
    fun coreVersion(context: Context): String {
        cachedVersion?.let { return it }
        val resolved = runCatching {
            val raw = GoBackend(context.applicationContext).version.trim()
            if (raw.isNotEmpty()) "amneziawg-go $raw" else FALLBACK_CORE_VERSION
        }.getOrDefault(FALLBACK_CORE_VERSION)
        cachedVersion = resolved
        return resolved
    }
}

sealed class UpdateCheckResult {
    data object UpToDate : UpdateCheckResult()
    data class UpdateAvailable(val latestVersion: String, val releaseUrl: String) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

/**
 * Lightweight version check against GitHub Releases (used as fallback on sideloaded APKs
 * when Play Store In-App Updates is unavailable). Never downloads or installs APKs directly.
 */
object GitHubUpdateChecker {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/oktayibis/amnezia-client/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/oktayibis/amnezia-client/releases/latest"

    suspend fun checkLatest(currentVersion: String): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 6_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "AWGConnect/$currentVersion")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    return@withContext UpdateCheckResult.Failed("HTTP ${conn.responseCode}")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name").removePrefix("v").trim()
                val htmlUrl = json.optString("html_url").ifBlank { RELEASES_PAGE_URL }
                if (tag.isNotEmpty() && isNewerVersion(candidate = tag, current = currentVersion)) {
                    UpdateCheckResult.UpdateAvailable(latestVersion = tag, releaseUrl = htmlUrl)
                } else {
                    UpdateCheckResult.UpToDate
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            UpdateCheckResult.Failed(e.localizedMessage ?: "Network error")
        }
    }

    internal fun isNewerVersion(candidate: String, current: String): Boolean {
        val cParts = parseSemver(candidate)
        val curParts = parseSemver(current)
        for (i in 0 until maxOf(cParts.size, curParts.size)) {
            val a = cParts.getOrElse(i) { 0 }
            val b = curParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parseSemver(raw: String): List<Int> {
        val base = raw.trim().removePrefix("v").substringBefore('-')
        return base.split('.').map { it.toIntOrNull() ?: 0 }
    }
}
