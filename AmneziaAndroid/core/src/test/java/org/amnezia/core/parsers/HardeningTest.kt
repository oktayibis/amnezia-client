package org.amnezia.core.parsers

import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.models.ServerProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.zip.Deflater

class HardeningTest {

    @Test
    fun crashReportsDropExceptionMessages() {
        val secret = "PrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk="
        val original = IllegalArgumentException("bad json at character 3 of {$secret", RuntimeException(secret))
        val clean = CrashReporter.sanitize(original)
        assertEquals("java.lang.IllegalArgumentException", clean.message)
        assertEquals("java.lang.RuntimeException", clean.cause?.message)
        assertArrayEquals(original.stackTrace, clean.stackTrace)
        assertFalse(generateSequence(clean) { it.cause }.any { it.message?.contains("yAnz5") == true })
    }

    @Test
    fun ipv6EndpointsAreBracketed() {
        assertEquals("[2001:db8::1]:51820", ServerProfile(host = "2001:db8::1", port = 51820).endpointHostPort)
        assertEquals("198.51.100.1:443", ServerProfile(host = "198.51.100.1", port = 443).endpointHostPort)
        val conf = """
            [Interface]
            PrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=
            Address = 10.8.0.2/32, fd00::2/128
            [Peer]
            PublicKey = HIgoByamLBM63vLzGsm53+zR2yv8a0Q9G4v0vXgZ5xU=
            Endpoint = [2001:db8::1]:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            [Peer]
            PublicKey = AAAAByamLBM63vLzGsm53+zR2yv8a0Q9G4v0vXgZ5xU=
            Endpoint = 203.0.113.9:51820
        """.trimIndent()
        val profile = WgQuickConfigParser.parse(conf)
        assertEquals("2001:db8::1", profile.host)
        assertEquals("HIgoByamLBM63vLzGsm53+zR2yv8a0Q9G4v0vXgZ5xU=", profile.publicKey)
        assertEquals("10.8.0.2/32, fd00::2/128", profile.clientIp)
        assertTrue(WgQuickConfigParser.serialize(profile).contains("Endpoint = [2001:db8::1]:51820"))
    }

    @Test
    fun zlibRejectsPresetDictionaryAndBombs() {
        // FDICT stream: used to spin forever.
        val d = Deflater()
        d.setDictionary("dictionary".toByteArray())
        d.setInput("payload payload payload".toByteArray()); d.finish()
        val buf = ByteArray(256); val n = d.deflate(buf); d.end()
        val fdict = buf.copyOf(n)
        ZlibHelper.decompress(fdict) // must return

        // 4 MB of zeros compresses to a few KB: refused instead of inflated.
        val zeros = ByteArray(4 shl 20)
        val bomb = ZlibHelper.compressQt(zeros)
        val out = ZlibHelper.decompress(bomb)
        assertTrue(out.size < (2 shl 20))
        assertEquals(ByteBuffer.wrap(bomb, 0, 4).int, zeros.size)
    }
}
