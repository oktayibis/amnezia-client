package org.amnezia.core.parsers

import org.amnezia.core.models.ProtocolType
import org.amnezia.core.models.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class QrCodeChunkAssemblerTest {

    private val sampleProfile = ServerProfile(
        name = "Frankfurt AWG",
        protocolType = ProtocolType.AMNEZIA_WG,
        host = "198.51.100.25",
        port = 51820,
        clientIp = "10.8.1.2/32",
        dnsServers = listOf("1.1.1.1"),
        publicKey = "HIgoByamLBM63vLzGsm53+zR2yv8a0Q9G4v0vXgZ5xU=",
        privateKey = "yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=",
        allowedIps = listOf("0.0.0.0/0"),
        jc = 4,
        jmin = 40,
        jmax = 70,
        s1 = 15,
        s2 = 30,
        h1 = "12345678",
        h2 = "87654321",
        h3 = "11223344",
        h4 = "44332211",
        mtu = 1280
    )

    private fun wrapAmneziaChunk(count: Int, index: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(QrCodeChunkAssembler.QR_MAGIC_CODE.toShort())
        buf.put(count.toByte())
        buf.put(index.toByte())
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    @Test
    fun decodesStandardVpnUrlQr() {
        val assembler = QrCodeChunkAssembler()
        val url = AmneziaUrlDecoder.encodeToUrl(sampleProfile)
        val result = assembler.processScannedCode(url)
        assertTrue(result is QrScanResult.Single)
        assertEquals("198.51.100.25", (result as QrScanResult.Single).profile.host)
    }

    @Test
    fun decodesMultiChunkBinaryAmneziaQr() {
        val assembler = QrCodeChunkAssembler()
        val confBytes = WgQuickConfigParser.serialize(sampleProfile).toByteArray(Charsets.UTF_8)
        val compressed = ZlibHelper.compressQt(confBytes)
        val mid = compressed.size / 2
        val chunk0 = wrapAmneziaChunk(2, 0, compressed.copyOfRange(0, mid))
        val chunk1 = wrapAmneziaChunk(2, 1, compressed.copyOfRange(mid, compressed.size))

        val r0 = assembler.processScannedCode(null, chunk0)
        assertEquals(QrScanResult.ChunkProgress(1, 2), r0)

        val r1 = assembler.processScannedCode(null, chunk1)
        assertTrue(r1 is QrScanResult.Completed)
        assertEquals("198.51.100.25", (r1 as QrScanResult.Completed).profile.host)
    }

    @Test
    fun decodesBase64EncodedAmneziaChunkQr() {
        val assembler = QrCodeChunkAssembler()
        val confBytes = WgQuickConfigParser.serialize(sampleProfile).toByteArray(Charsets.UTF_8)
        val compressed = ZlibHelper.compressQt(confBytes)
        val singleChunk = wrapAmneziaChunk(1, 0, compressed)
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(singleChunk)

        val result = assembler.processScannedCode(b64)
        assertTrue(result is QrScanResult.Completed)
        assertEquals("198.51.100.25", (result as QrScanResult.Completed).profile.host)
    }

    /** Mirrors official amnezia-client qrCodeUtils::generateQrCodeImageSeries (850-byte chunks, QDataStream, Base64URL). */
    private fun officialQrSeries(data: ByteArray): List<String> {
        val k = 850
        val count = (data.size + k - 1) / k
        return (0 until count).map { idx ->
            val part = data.copyOfRange(idx * k, minOf(data.size, (idx + 1) * k))
            Base64.getUrlEncoder().withoutPadding().encodeToString(wrapAmneziaChunk(count, idx, part))
        }
    }

    /** Qt qCompress: 4-byte BE length + zlib stream (level 8). */
    private fun qCompress(bytes: ByteArray): ByteArray {
        val d = java.util.zip.Deflater(8)
        d.setInput(bytes); d.finish()
        val out = java.io.ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(bytes.size).array())
        val buf = ByteArray(1024)
        while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
        d.end()
        return out.toByteArray()
    }

    private fun officialAwgExportJson(): String {
        val rnd = java.util.Random(42)
        fun hex(n: Int) = (0 until n).joinToString("") { "%02x".format(rnd.nextInt(256)) }
        val wg = WgQuickConfigParser.serialize(sampleProfile)
        val lastConfig = org.json.JSONObject()
            .put("config", wg)
            .put("hostName", "198.51.100.25").put("port", 51820)
            .put("client_priv_key", sampleProfile.privateKey)
            .put("server_pub_key", sampleProfile.publicKey)
            .put("client_ip", "10.8.1.2")
            .put("Jc", "4").put("Jmin", "40").put("Jmax", "70").put("S1", "15").put("S2", "30")
            .put("H1", "12345678").put("H2", "87654321").put("H3", "11223344").put("H4", "44332211")
            .put("I1", "<b 0x${hex(700)}>")
            .put("I2", "<b 0x${hex(300)}>")
        val awg = org.json.JSONObject().put("last_config", lastConfig.toString(4)).put("port", "51820")
        val container = org.json.JSONObject().put("container", "amnezia-awg").put("awg", awg)
        return org.json.JSONObject()
            .put("containers", org.json.JSONArray().put(container))
            .put("defaultContainer", "amnezia-awg")
            .put("description", "Frankfurt AWG")
            .put("dns1", "1.1.1.1").put("dns2", "1.0.0.1")
            .put("hostName", "198.51.100.25")
            .toString(4)
    }

    @Test
    fun decodesOfficialTwoPartQrSeriesInAnyOrderWithRepeats() {
        val compressed = qCompress(officialAwgExportJson().toByteArray(Charsets.UTF_8))
        val series = officialQrSeries(compressed)
        assertTrue("expected multi-part series, got ${series.size} (compressed=${compressed.size})", series.size >= 2)

        val assembler = QrCodeChunkAssembler()
        // Camera sees the last part first, then the same part again (screen cycles), then the rest.
        assertEquals(QrScanResult.ChunkProgress(1, series.size), assembler.processScannedCode(series.last()))
        assertEquals(QrScanResult.ChunkProgress(1, series.size), assembler.processScannedCode(series.last()))
        var result: QrScanResult? = null
        for (code in series.dropLast(1)) result = assembler.processScannedCode(code)
        assertTrue("got $result", result is QrScanResult.Completed)
        assertEquals("198.51.100.25", (result as QrScanResult.Completed).profile.host)
        assertEquals(51820, result.profile.port)
        // The source is kept (as the equivalent vpn:// URL) and re-parses to the same server.
        val source = result.profile.rawConfig
        assertTrue("rawConfig=$source", source != null && source.startsWith("vpn://"))
        assertEquals("198.51.100.25", AmneziaUrlDecoder.decode(source!!).host)
    }

    @Test
    fun decodesOfficialPlainTextQrSeries() {
        // exportUiController / subscriptionUiController chunk the vpn:// text itself.
        val vpnUrl = "vpn://" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(qCompress(officialAwgExportJson().toByteArray(Charsets.UTF_8)))
        val series = officialQrSeries(vpnUrl.toByteArray(Charsets.UTF_8))
        assertTrue(series.size >= 2)
        val assembler = QrCodeChunkAssembler()
        var result: QrScanResult? = null
        for (code in series) result = assembler.processScannedCode(code)
        assertTrue("got $result", result is QrScanResult.Completed)
        assertEquals("198.51.100.25", (result as QrScanResult.Completed).profile.host)
    }

    @Test
    fun normalizesCommaSeparatedClientAddresses() {
        val lastConfig = org.json.JSONObject()
            .put("hostName", "198.51.100.25").put("port", 51820)
            .put("client_priv_key", sampleProfile.privateKey)
            .put("server_pub_key", sampleProfile.publicKey)
            .put("client_ip", "10.8.1.2, fd00::2")
        val json = org.json.JSONObject()
            .put("containers", org.json.JSONArray().put(
                org.json.JSONObject().put("container", "amnezia-awg")
                    .put("awg", org.json.JSONObject().put("last_config", lastConfig.toString()))
            ))
            .put("defaultContainer", "amnezia-awg")
        val profile = AmneziaUrlDecoder.decode(json.toString())
        assertEquals("10.8.1.2/32, fd00::2/128", profile.clientIp)
    }
}
