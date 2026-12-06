package org.amnezia.tv.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class PhoneImportServerTest {

    private fun request(url: String, method: String, body: String? = null): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = conn.responseCode
        val text = (if (code < 400) conn.inputStream else conn.errorStream).bufferedReader().readText()
        return code to text
    }

    @Test
    fun servesFormAndReceivesConfigOnlyOnTokenPath() {
        assumeTrue("needs a LAN IPv4 address", PhoneImportServer.lanIpv4Address() != null)
        var received: String? = null
        val server = PhoneImportServer { received = it; it.startsWith("vpn://") }
        val url = server.start()
        assertNotNull(url)
        try {
            val (getCode, form) = request(url!!, "GET")
            assertEquals(200, getCode)
            assertTrue(form.contains("<textarea name=\"config\""))

            assertEquals(404, request(url.substringBeforeLast('/') + "/wrong", "GET").first)

            val config = "vpn://AAAA+bb/cc=="
            val (postCode, done) = request(url, "POST", "config=" + URLEncoder.encode(config, "UTF-8"))
            assertEquals(200, postCode)
            assertTrue(done.contains("added on your TV"))
            assertEquals(config, received)

            assertEquals(422, request(url, "POST", "config=garbage").first)
            assertEquals(400, request(url, "POST", "config=").first)
        } finally {
            server.stop()
        }
    }
}
