package org.amnezia.core.parsers

import android.annotation.SuppressLint
import org.amnezia.core.models.ServerProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

sealed class QrScanResult {
    data class Single(val profile: ServerProfile) : QrScanResult()
    data class ChunkProgress(val received: Int, val total: Int) : QrScanResult()
    data class Completed(val profile: ServerProfile) : QrScanResult()
    data class Invalid(val reason: String) : QrScanResult()
}

/**
 * Decodes single and multi-part Amnezia / WireGuard QR codes on Android.
 *
 * Supports:
 * - Standard `vpn://` and `awgconnect://` URIs
 * - Raw WireGuard / AmneziaWG `[Interface] ... [Peer]` configs
 * - Raw Amnezia JSON configs
 * - Official Amnezia chunked QR format (magic Int16 = 1984 / 0x07C0, either Base64URL text or raw binary bytes)
 * - Raw Qt-zlib compressed binary QR payloads
 */
class QrCodeChunkAssembler {

    private var totalChunks: Int = 0
    private val chunks = mutableMapOf<Int, ByteArray>()

    @Synchronized
    fun reset() {
        totalChunks = 0
        chunks.clear()
    }

    /**
     * Decodes one scanned QR code. Every returned profile carries its source config in
     * [ServerProfile.rawConfig], like text imports, so later schema migrations can re-parse it.
     */
    @Synchronized
    fun processScannedCode(rawValue: String?, rawBytes: ByteArray? = null): QrScanResult =
        when (val result = decode(rawValue, rawBytes)) {
            is QrScanResult.Single -> result.also { it.profile.rawConfig = it.profile.rawConfig ?: rawValue?.trim() }
            else -> result
        }

    private fun decode(rawValue: String?, rawBytes: ByteArray?): QrScanResult {
        val trimmed = rawValue?.trim().orEmpty()

        // 1. Direct text formats (vpn://, awgconnect://, wg-quick, raw JSON)
        if (trimmed.isNotEmpty()) {
            val normalized = when {
                trimmed.startsWith("awgconnect://", ignoreCase = true) -> trimmed.substring("awgconnect://".length)
                else -> trimmed
            }
            if (normalized.startsWith("vpn://", ignoreCase = true)) {
                return runCatching { QrScanResult.Single(AmneziaUrlDecoder.decode(normalized)) }
                    .getOrElse { QrScanResult.Invalid("Failed to decode configuration URL: ${it.localizedMessage}") }
            }
            if (normalized.contains("[Interface]") && normalized.contains("[Peer]")) {
                return runCatching { QrScanResult.Single(WgQuickConfigParser.parse(normalized)) }
                    .getOrElse { QrScanResult.Invalid("Failed to parse WireGuard config: ${it.localizedMessage}") }
            }
            if (normalized.startsWith("{")) {
                return runCatching { QrScanResult.Single(AmneziaUrlDecoder.decode(normalized)) }
                    .getOrElse { QrScanResult.Invalid("Failed to parse JSON config: ${it.localizedMessage}") }
            }
        }

        // 2. Check raw binary bytes first (official Amnezia apps often emit raw binary QR codes)
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            parseChunk(rawBytes)?.let { return handleChunk(it) }
            tryDecodeBinaryPayload(rawBytes)?.let { return QrScanResult.Single(it) }
        }

        // 3. Check Base64 / Base64URL-encoded text (chunked or single Qt-zlib payload)
        if (trimmed.isNotEmpty()) {
            decodeBase64Flexible(trimmed)?.let { decodedBytes ->
                parseChunk(decodedBytes)?.let { return handleChunk(it) }
                tryDecodeBinaryPayload(decodedBytes)?.let { return QrScanResult.Single(it) }
            }
            // Final text fallback
            runCatching { AmneziaUrlDecoder.decode(trimmed) }.getOrNull()?.let {
                return QrScanResult.Single(it)
            }
        }

        return QrScanResult.Invalid("Unrecognized QR code format")
    }

    private data class ChunkInfo(
        val count: Int,
        val index: Int,
        val data: ByteArray
    )

    private fun parseChunk(data: ByteArray): ChunkInfo? {
        // Minimum: 2 bytes magic (1984) + 1 byte count + 1 byte index + 4 bytes Qt QByteArray length + >=1 byte
        if (data.size < 9) return null

        val magic = ByteBuffer.wrap(data, 0, 2).order(ByteOrder.BIG_ENDIAN).short.toInt()
        if (magic != QR_MAGIC_CODE) return null

        val count = data[2].toInt() and 0xFF
        val index = data[3].toInt() and 0xFF
        if (count <= 0 || index >= count) return null

        val declaredLen = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        val payload = if (declaredLen > 0 && data.size >= 8 + declaredLen) {
            data.copyOfRange(8, 8 + declaredLen)
        } else {
            data.copyOfRange(4, data.size)
        }

        return ChunkInfo(count = count, index = index, data = payload)
    }

    private fun handleChunk(chunk: ChunkInfo): QrScanResult {
        if (totalChunks != chunk.count) {
            totalChunks = chunk.count
            chunks.clear()
        }

        chunks[chunk.index] = chunk.data

        if (chunks.size == totalChunks) {
            val totalSize = (0 until totalChunks).sumOf { chunks[it]?.size ?: 0 }
            val assembled = ByteArray(totalSize)
            var offset = 0
            for (i in 0 until totalChunks) {
                val part = chunks[i] ?: continue
                System.arraycopy(part, 0, assembled, offset, part.size)
                offset += part.size
            }
            reset()

            tryDecodeBinaryPayload(assembled)?.let { profile ->
                profile.rawConfig = sourceConfigOf(assembled)
                return QrScanResult.Completed(profile)
            }
            return QrScanResult.Invalid("Assembled multi-chunk QR data could not be parsed")
        }

        return QrScanResult.ChunkProgress(received = chunks.size, total = totalChunks)
    }

    private fun tryDecodeBinaryPayload(bytes: ByteArray): ServerProfile? {
        // Try raw UTF-8 text first
        val asText = runCatching { String(bytes, Charsets.UTF_8).trim() }.getOrNull()
        if (!asText.isNullOrEmpty()) {
            if (asText.startsWith("vpn://", ignoreCase = true) || asText.startsWith("{")) {
                runCatching { AmneziaUrlDecoder.decode(asText) }.getOrNull()?.let { return it }
            }
            if (asText.contains("[Interface]") && asText.contains("[Peer]")) {
                runCatching { WgQuickConfigParser.parse(asText) }.getOrNull()?.let { return it }
            }
        }

        // Try Qt-zlib / raw zlib decompression
        val decompressed = ZlibHelper.decompress(bytes)
        if (!decompressed.contentEquals(bytes)) {
            val decompressedText = runCatching { String(decompressed, Charsets.UTF_8).trim() }.getOrNull()
            if (!decompressedText.isNullOrEmpty()) {
                runCatching { AmneziaUrlDecoder.decode(decompressedText) }.getOrNull()?.let { return it }
                if (decompressedText.contains("[Interface]") && decompressedText.contains("[Peer]")) {
                    runCatching { WgQuickConfigParser.parse(decompressedText) }.getOrNull()?.let { return it }
                }
            }
        }

        return null
    }

    /** Assembled text configs are stored as-is; compressed binary as the equivalent vpn:// URL. */
    private fun sourceConfigOf(assembled: ByteArray): String {
        val text = runCatching { String(assembled, Charsets.UTF_8).trim() }.getOrNull().orEmpty()
        if (text.startsWith("vpn://", ignoreCase = true) || text.startsWith("{") ||
            (text.contains("[Interface]") && text.contains("[Peer]"))
        ) return text
        return "vpn://" + Base64Compat.encodeUrlNoPadding(assembled)
    }

    // java.util.Base64 is API 26+: the catch (Throwable) branch is the API 24/25 fallback.
    @SuppressLint("NewApi")
    private fun decodeBase64Flexible(input: String): ByteArray? {
        val cleaned = input.replace("\\s+".toRegex(), "")
        val urlStandard = cleaned.replace('-', '+').replace('_', '/')
        val padded = when (urlStandard.length % 4) {
            2 -> "$urlStandard=="
            3 -> "$urlStandard="
            else -> urlStandard
        }
        return try {
            Base64.getDecoder().decode(padded)
        } catch (_: Throwable) {
            runCatching { android.util.Base64.decode(padded, android.util.Base64.DEFAULT) }.getOrNull()
        }
    }

    companion object {
        const val QR_MAGIC_CODE = 1984
    }
}
