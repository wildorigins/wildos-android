package io.wildos.link.proto

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** A PC that answered on this network. */
data class NearbyPc(val id: String, val name: String, val address: String, val port: Int, val pairing: Boolean, val seen: Long)

/**
 * Finding PCs on the local network, the phone's side of the daemon's
 * discovery.cpp. A query for paired PCs carries only tags they alone can
 * recognise, so it does not say which phone is asking. This phone never
 * answers anybody else's nearby query.
 */
class Discovery(
    private val store: Store,
    private val bind: (DatagramSocket) -> Unit,
    private val onHere: (NearbyPc) -> Unit,
    private val onAsked: (deviceId: String, address: String, port: Int) -> Unit,
) {
    private var socket: DatagramSocket? = null
    private val nonces = ArrayDeque<String>()

    @Synchronized fun start() {
        if (socket != null) return
        val opened = try {
            DatagramSocket(null as java.net.SocketAddress?).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(PORT))
            }
        } catch (_: IOException) {
            return
        }
        try {
            bind(opened)
        } catch (_: IOException) {
        }
        socket = opened
        Thread({ listen(opened) }, "link-discovery").apply { isDaemon = true }.start()
    }

    @Synchronized fun stop() {
        socket?.close()
        socket = null
    }

    /** Asks for the paired PCs in `lost`, and for every PC nearby when `nearby`. */
    fun query(lost: List<PairedDevice>, sessionPort: Int, nearby: Boolean) {
        val out = synchronized(this) { socket } ?: return
        val nonce = Crypto.bytes(16)
        val text = Crypto.base64(nonce)
        synchronized(nonces) {
            nonces.addLast(text)
            while (nonces.size > 64) nonces.removeFirst()
        }
        val data = Packet.of(QUERY) {
            put("nonce", text)
            put("port", sessionPort)
            put("nearby", nearby)
            put("tags", buildJsonArray { lost.take(MAX_TAGS).forEach { add(JsonPrimitive(Crypto.base64(tag(it.pairSecret, nonce)))) } })
        }.line()
        for (address in broadcasts()) {
            try {
                out.send(DatagramPacket(data, data.size, address, PORT))
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
    }

    /** Every local network this phone is on, by its broadcast address. */
    fun broadcasts(): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address }
            .mapNotNull { it.broadcast }
    } catch (_: IOException) {
        emptyList()
    }

    private fun listen(from: DatagramSocket) {
        val buffer = ByteArray(MAX_DATAGRAM + 1)
        while (!from.isClosed) {
            val datagram = DatagramPacket(buffer, buffer.size)
            try {
                from.receive(datagram)
            } catch (_: IOException) {
                if (from.isClosed) return
                continue
            }
            if (datagram.length > MAX_DATAGRAM) continue
            val packet = Packet.parse(buffer.copyOf(datagram.length)) ?: continue
            val address = datagram.address.hostAddress ?: continue
            handle(packet, address)
        }
    }

    private fun handle(packet: Packet, address: String) {
        val nonceText = packet.body.text("nonce")
        val nonce = Crypto.unbase64(nonceText)
        if (nonce.size != 16) return
        val ours = synchronized(nonces) { nonceText in nonces }
        val port = packet.body.long("port").toInt()
        if (port !in 1..65535) return
        if (packet.type == HERE && ours) here(packet.body, address, port)
        if (packet.type == QUERY && !ours) {
            val tags = packet.body.items("tags")
            if (tags.isEmpty() || tags.size > MAX_TAGS) return
            val wanted = tags.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
            store.all().filter { Crypto.base64(tag(it.pairSecret, nonce)) in wanted }.forEach { onAsked(it.id, address, port) }
        }
    }

    private fun here(body: JsonObject, address: String, port: Int) {
        val name = body.text("name").trim().take(64)
        if (body.text("type") != "desktop" || body.text("id").length != 32 || name.isEmpty()) return
        onHere(NearbyPc(body.text("id"), name, address, port, body.flag("pairing"), System.currentTimeMillis()))
    }

    companion object {
        const val PORT = 1718
        private const val QUERY = "wildos.discover.query"
        private const val HERE = "wildos.discover.here"
        private const val MAX_DATAGRAM = 1400
        private const val MAX_TAGS = 32

        fun tag(secret: ByteArray, nonce: ByteArray): ByteArray =
            Crypto.hmac(secret, "wildos-link seek v1".toByteArray() + nonce).copyOf(8)
    }
}
