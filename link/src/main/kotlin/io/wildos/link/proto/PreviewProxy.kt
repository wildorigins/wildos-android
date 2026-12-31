package io.wildos.link.proto

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/** A connection to the PC's page, as the proxy needs it. */
interface Tunnel : Closeable {
    val output: OutputStream
    fun read(into: ByteArray): Int
}

fun SecureChannel.tunnel() = object : Tunnel {
    override val output = this@tunnel.output
    override fun read(into: ByteArray) = input.read(into, into.size)
    override fun close() = this@tunnel.close()
}

/**
 * Serves one page of the PC's on this phone's 127.0.0.1, for the app's own
 * WebView alone. Any app can connect to a port here, so each request must
 * carry a secret only that WebView was given, as a cookie. It is checked
 * before a stream to the PC opens, and taken out before anything is passed on.
 *
 * One request goes over each connection, so no later one can slip by the check
 * or take the secret with it. A WebSocket keeps its connection.
 */
class PreviewProxy(private val port: Int, private val open: () -> Tunnel) : Closeable {
    val secret: String = Crypto.bytes(32).joinToString("") { "%02x".format(it) }
    private val servers = listen(port)
    private val sockets = ConcurrentHashMap.newKeySet<Closeable>()
    private val room = Semaphore(64)

    /** The PC's own port when it is free here, so that addresses written into the page still work. */
    val localPort: Int get() = servers.first().localPort
    val origin: String get() = "http://localhost:$localPort"

    init {
        servers.forEach { server -> thread { accept(server) } }
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: IOException) { continue }
            if (!room.tryAcquire()) {
                quietly { socket.close() }
                continue
            }
            thread {
                sockets.add(socket)
                try {
                    serve(socket)
                } catch (_: IOException) {
                } finally {
                    quietly { socket.close() }
                    sockets.remove(socket)
                    room.release()
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        // Whoever connects and says nothing is not kept.
        socket.soTimeout = 15_000
        val input = socket.getInputStream().buffered()
        val head = head(input) ?: return
        val request = Request.parse(head)
        if (request == null || !MessageDigest.isEqual(request.cookie(COOKIE).toByteArray(), secret.toByteArray())) return refuse(socket, "403 Forbidden")
        if (request.chunked) return refuse(socket, "411 Length Required")
        socket.soTimeout = 0
        val tunnel = try {
            open()
        } catch (_: IOException) {
            return refuse(socket, "502 Bad Gateway")
        }
        sockets.add(tunnel)
        try {
            tunnel.output.write(request.forward(port, localPort))
            tunnel.output.flush()
            val up = thread {
                try {
                    if (request.upgrade) copy(input, tunnel.output, Long.MAX_VALUE) else copy(input, tunnel.output, request.length)
                    // A page that hangs up ends the PC's side too. After the one request this only waits for that.
                    if (request.upgrade || input.read() < 0) tunnel.close()
                } catch (_: IOException) {
                    quietly { tunnel.close() }
                }
            }
            back(tunnel, socket.getOutputStream(), request.upgrade)
            quietly { socket.close() }
            up.join(2_000)
        } finally {
            quietly { tunnel.close() }
            sockets.remove(tunnel)
        }
    }

    // The answer, with a rule added so that the page can reach out to no other port on this phone: another
    // app could be listening there, and would be handed the secret.
    private fun back(tunnel: Tunnel, out: OutputStream, upgrade: Boolean) {
        val buffer = ByteArray(32 * 1024)
        var held: ByteArrayOutputStream? = if (upgrade) null else ByteArrayOutputStream()
        while (true) {
            val n = tunnel.read(buffer)
            if (n < 0) break
            val head = held
            if (head == null) {
                out.write(buffer, 0, n)
            } else {
                head.write(buffer, 0, n)
                val so = head.toByteArray()
                val line = so.indexOf('\n'.code.toByte())
                if (line < 0 && so.size < MAX_HEAD) continue
                if (line < 0 || !String(so, 0, line, Charsets.ISO_8859_1).startsWith("HTTP/1.")) {
                    out.write(so)
                } else {
                    out.write(so, 0, line + 1)
                    out.write(rule().toByteArray())
                    out.write(so, line + 1, so.size - line - 1)
                }
                held = null
            }
            out.flush()
        }
        held?.writeTo(out)
        out.flush()
    }

    private fun rule() = "Content-Security-Policy: connect-src 'self' ws://localhost:$localPort https: wss: data: blob:\r\n"

    private fun refuse(socket: Socket, status: String) {
        socket.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        socket.getOutputStream().flush()
    }

    override fun close() {
        servers.forEach { quietly { it.close() } }
        sockets.toList().forEach { quietly { it.close() } }
    }

    class Request(private val line: String, private val headers: List<Pair<String, String>>) {
        private fun all(name: String) = headers.filter { it.first.equals(name, true) }.map { it.second }
        val upgrade = all("Upgrade").any { it.equals("websocket", true) }
        val chunked = all("Transfer-Encoding").isNotEmpty()
        val length = all("Content-Length").firstOrNull()?.toLongOrNull()?.coerceAtLeast(0) ?: 0

        fun cookie(name: String): String = all("Cookie").flatMap { it.split(';') }.map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }?.substringAfter('=') ?: ""

        /** The same request as the PC's own browser would make it. */
        fun forward(port: Int, localPort: Int): ByteArray {
            val out = StringBuilder(line).append("\r\n")
            for ((name, value) in headers) {
                val sent = when (name.lowercase()) {
                    "host" -> "localhost:$port"
                    "origin", "referer" -> value.replaceFirst("http://localhost:$localPort", "http://localhost:$port")
                    "cookie" -> value.split(';').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("$COOKIE=") }.joinToString("; ").ifEmpty { null }
                    "connection", "keep-alive", "proxy-connection" -> if (upgrade && name.equals("connection", true)) value else null
                    else -> value
                }
                if (sent != null) out.append(name).append(": ").append(sent).append("\r\n")
            }
            if (!upgrade) out.append("Connection: close\r\n")
            return out.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1)
        }

        companion object {
            fun parse(head: ByteArray): Request? {
                val lines = String(head, Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
                val line = lines.firstOrNull()?.takeIf { it.split(' ').size == 3 && it.endsWith(" HTTP/1.1") } ?: return null
                val headers = lines.drop(1).map {
                    val at = it.indexOf(':')
                    if (at <= 0 || it[0].isWhitespace() || it[at - 1].isWhitespace() || it.contains('\n') || it.contains('\r')) return null
                    it.take(at) to it.drop(at + 1).trim()
                }
                return Request(line, headers)
            }
        }
    }

    companion object {
        const val COOKIE = "wildos_preview"
        private const val MAX_HEAD = 64 * 1024

        // Both of this phone's own addresses, so that no other app can sit on
        // the same port of the one left over and be taken for the page.
        private fun listen(port: Int): List<ServerSocket> {
            val v4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val v6 = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 }).takeIf { on(it, 0)?.close() != null }
            for (wanted in listOf(port.takeIf { it >= 1024 } ?: 0, 0, 0, 0)) {
                val first = on(v4, wanted) ?: continue
                if (v6 == null) return listOf(first)
                on(v6, first.localPort)?.let { return listOf(first, it) }
                first.close()
            }
            throw IOException("No port to listen on")
        }

        private fun on(address: InetAddress, port: Int): ServerSocket? {
            val socket = ServerSocket()
            return try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(address, port))
                socket
            } catch (_: IOException) {
                socket.close()
                null
            }
        }

        /** Up to and with the empty line. No further, so that the body is left to be read. */
        private fun head(input: InputStream): ByteArray? {
            val out = ByteArrayOutputStream()
            var ending = 0
            while (out.size() < MAX_HEAD) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                ending = when {
                    b == '\r'.code && ending % 2 == 0 -> ending + 1
                    b == '\n'.code && ending % 2 == 1 -> ending + 1
                    else -> 0
                }
                if (ending == 4) return out.toByteArray()
            }
            return null
        }

        private fun copy(from: InputStream, to: OutputStream, most: Long) {
            val buffer = ByteArray(32 * 1024)
            var left = most
            while (left > 0) {
                val n = from.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) return
                to.write(buffer, 0, n)
                to.flush()
                left -= n
            }
        }

        private fun thread(what: () -> Unit) = Thread(what, "preview-pipe").apply { isDaemon = true; start() }

        private fun quietly(what: () -> Unit) = try {
            what()
        } catch (_: IOException) {
        }
    }
}
