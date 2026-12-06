package org.amnezia.tv.importer

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Tiny one-page HTTP server that lets a phone on the same Wi-Fi send a config to the TV: typing a
 * multi-kilobyte vpn:// key with a remote is not realistic. It runs only while the "Send from
 * phone" dialog is open, answers only on a random 128-bit path, and accepts at most 256 KB.
 */
class PhoneImportServer(
    private val onConfigReceived: (String) -> Boolean
) {
    private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** Starts listening; returns the URL to show as a QR code, or null without a LAN address. */
    fun start(): String? {
        val address = lanIpv4Address() ?: return null
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(address, 0))
        serverSocket = socket
        thread(name = "phone-import-server", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                }
                thread(isDaemon = true) { handle(client) }
            }
        }
        return "http://${address.hostAddress}:${socket.localPort}/$token"
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty().substringBefore('?')

            val out = socket.getOutputStream()
            fun respond(status: String, html: String) {
                val body = html.toByteArray(Charsets.UTF_8)
                out.write(
                    ("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                out.write(body)
                out.flush()
            }

            if (path != "/$token") {
                respond("404 Not Found", page("Not found", "<p>Scan the QR code shown on the TV again.</p>"))
                return
            }
            when (method) {
                "GET" -> respond("200 OK", formPage(error = null))
                "POST" -> {
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    if (length <= 0 || length > MAX_BODY_BYTES) {
                        respond("413 Payload Too Large", formPage("The config is empty or too large."))
                        return
                    }
                    val body = readExactly(input, length).toString(Charsets.UTF_8)
                    val config = body.split('&')
                        .firstOrNull { it.startsWith("config=") }
                        ?.removePrefix("config=")
                        ?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.trim()
                        .orEmpty()
                    if (config.isEmpty()) {
                        respond("400 Bad Request", formPage("Paste a vpn:// key or a WireGuard config first."))
                        return
                    }
                    if (onConfigReceived(config)) {
                        respond("200 OK", page("Sent", "<p class=ok>&#10004; The server was added on your TV.</p>"))
                    } else {
                        respond("422 Unprocessable Entity", formPage("The TV could not read this config. Check that it is complete."))
                    }
                }
                else -> respond("405 Method Not Allowed", page("Not allowed", ""))
            }
        }
    }

    private fun formPage(error: String?): String = page(
        "Send config to TV",
        """
        <p>Paste a <b>vpn://</b> key or a WireGuard/AmneziaWG <b>.conf</b> text, then tap Send.</p>
        ${if (error != null) "<p class=err>${escape(error)}</p>" else ""}
        <form method="post">
          <textarea name="config" rows="10" autofocus placeholder="vpn://... or [Interface]..."></textarea>
          <button type="submit">Send to TV</button>
        </form>
        """.trimIndent()
    )

    private fun page(title: String, content: String) = """
        <!DOCTYPE html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>${escape(title)}</title>
        <style>
          body{font-family:system-ui,sans-serif;background:#0b0f0d;color:#e8ecea;margin:0;padding:24px;max-width:640px}
          h1{font-size:20px} textarea{width:100%;box-sizing:border-box;font:13px monospace;background:#151b18;color:#e8ecea;border:1px solid #2a332e;border-radius:10px;padding:10px}
          button{margin-top:12px;width:100%;padding:14px;border:0;border-radius:999px;background:#3ddc84;color:#06200f;font-size:16px;font-weight:700}
          .err{color:#ff8a80}.ok{color:#3ddc84;font-size:18px}
        </style></head><body><h1>AWG Connect TV</h1>$content</body></html>
    """.trimIndent()

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) return null
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n < 0) break
            read += n
        }
        return data.copyOf(read)
    }

    companion object {
        private const val MAX_BODY_BYTES = 256 * 1024

        /** The TV's Wi-Fi/Ethernet IPv4 address, skipping the VPN's own tunnel interface. */
        fun lanIpv4Address(): Inet4Address? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .filterNot { iface -> listOf("tun", "awg", "wg", "ppp").any { iface.name.startsWith(it) } }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
        }.getOrNull()
    }
}
