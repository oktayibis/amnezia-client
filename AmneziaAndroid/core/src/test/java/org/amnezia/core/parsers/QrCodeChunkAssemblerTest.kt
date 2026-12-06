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
}
