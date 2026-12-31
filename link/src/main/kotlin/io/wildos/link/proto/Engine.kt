package io.wildos.link.proto

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** What the link tells the app. Calls come on the link's own threads. */
interface LinkEvents {
    fun changed() {}
    fun connected(deviceId: String) {}
    fun packet(deviceId: String, packet: Packet) {}
    fun approval(request: ApprovalRequest) {}
    fun nearby(pcs: List<NearbyPc>) {}
    fun removed(deviceId: String) {}
}

/** Ties the link's sockets to the network the PC is on. */
interface NetworkBinder {
    /** The ways to an address, best first, each tying a socket to one network. None when it cannot be reached from here. */
    fun ways(host: InetAddress): List<(Socket) -> Unit> = listOf({})
    fun bind(socket: DatagramSocket) {}

    /** Whether this phone is on a local network, and not only on mobile data with a VPN. */
    val local: Boolean get() = true
}

data class ApprovalRequest(val deviceId: String, val body: JsonObject) {
    val id get() = body.text("reqId")
    val kind get() = body.text("kind")
    val title get() = body.text("title").take(200)
    val changes get() = body.text("changes").take(500)
    val source get() = body.text("source").take(200)
    val expiresAt get() = body.long("expiresAt")
}

/** Sending a file: opened when the PC comes for it. */
class Payload(val size: Long, val open: () -> InputStream, val progress: (Long) -> Unit = {}, val done: (Boolean) -> Unit = {})

/**
 * The link itself: pairs, keeps one session with each paired PC, and moves
 * packets and files. The phone's half of the daemon's service.cpp, with the
 * same rules, since either side may be the one that dials.
 */
class Engine(
    private val store: Store,
    private val deviceName: () -> String,
    /** The features this phone can offer now, before the person's switches. */
    private val available: () -> Set<String>,
    private val events: LinkEvents,
    private val binder: NetworkBinder = object : NetworkBinder {},
    private val listenPort: Int = PORT,
    private val peerPort: Int = PORT,
    private val ownAddresses: () -> List<String> = Addresses::own,
) {
    private val sessions = ConcurrentHashMap<String, Session>()
    private val outgoing = ConcurrentHashMap<Long, Outgoing>()
    private val approvals = ConcurrentHashMap<String, ApprovalRequest>()
    private val dialled = ConcurrentHashMap<String, Long>()
    private val dialling = ConcurrentHashMap.newKeySet<String>()
    private val nearby = ConcurrentHashMap<String, NearbyPc>()
    private val work = Executors.newCachedThreadPool { Thread(it, "link").apply { isDaemon = true } }
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "link-clock").apply { isDaemon = true } }
    private val streams = ConcurrentHashMap<String, MutableSet<SecureChannel>>()
    private val patience = Patience()
    private val race = Race<SecureChannel>({ work.execute(it) }) { it.close() }
    // Connections that have not proven who they are yet.
    private val strangers = Semaphore(8)
    private val discovery = Discovery(store, { binder.bind(it) }, ::onHere, ::onAsked)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var port = listenPort
    @Volatile private var lookUntil = 0L
    @Volatile private var running = false

    fun start() {
        running = true
        server = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(listenPort)) }
        } catch (_: IOException) {
            // Taken by another link app. Whoever dials learns the port from the query and the identity.
            try { ServerSocket(0) } catch (_: IOException) { null }
        }
        server?.let { listening ->
            port = listening.localPort
            Thread({ accept(listening) }, "link-listen").apply { isDaemon = true }.start()
        }
        discovery.start()
        clock.scheduleWithFixedDelay({ quietly { tick() } }, 0, 30, TimeUnit.SECONDS)
        clock.scheduleWithFixedDelay({ quietly { look() } }, 0, 2, TimeUnit.SECONDS)
    }

    fun stop() {
        running = false
        clock.shutdownNow()
        discovery.stop()
        try { server?.close() } catch (_: IOException) { }
        sessions.values.forEach { it.close() }
        streams.keys.forEach(::closeStreams)
        work.shutdown()
    }

    /** The phone joined another network: sockets on the old one are dead, whatever they say. */
    fun networkChanged() {
        run {
            discovery.stop()
            discovery.start()
            streams.values.flatten().filter { !it.onLiveAddress() }.forEach { it.close() }
            sessions.values.filter { !it.channel.onLiveAddress() }.forEach { it.close() }
            val own = ownAddresses()
            sessions.values.filter { it.saidAddresses != own }.forEach { it.sendIdentity() }
            dialled.clear()
            // One still waiting on the old network must not hold up a try on the new one.
            dialling.clear()
            dialNow()
        }
    }

    // Devices

    fun devices(): List<PairedDevice> = store.all()
    fun reachable(id: String): Boolean = sessions.containsKey(id)
    fun peerFeatures(id: String): Set<String> = sessions[id]?.peerFeatures ?: emptySet()

    /** "vpn" or "network" for the way a PC is connected now, null without a session. */
    fun via(id: String): String? = sessions[id]?.channel?.via

    fun setFeature(id: String, feature: String, on: Boolean) {
        store.update(id) { it.with(feature, on) }
        if (feature == GANGER && !on) closeStreams(id)
        sessions[id]?.sendIdentity()
        events.changed()
    }

    /** What this phone can offer changed, such as a permission given in Settings. */
    fun featuresChanged() {
        sessions.values.forEach { it.sendIdentity() }
        events.changed()
    }

    private fun offered(device: PairedDevice): Set<String> = available().filterTo(HashSet(), device::wants)

    fun usable(id: String, feature: String): Boolean {
        val device = store.get(id) ?: return false
        return feature in offered(device) && sessions[id]?.peerFeatures?.contains(feature) == true
    }

    fun unpair(id: String) {
        val session = sessions.remove(id)
        store.remove(id)
        closeStreams(id)
        session?.send(Packet.of(Types.UNPAIR))
        session?.closeAfterSending()
        events.removed(id)
        events.changed()
    }

    // Packets

    /** Sends one packet if its feature is on at both ends and the PC is there. */
    fun send(id: String, type: String, body: JsonObjectBuilder.() -> Unit = {}): Boolean = send(id, Packet.of(type, body))

    fun send(id: String, packet: Packet): Boolean {
        val feature = featureOf(packet.type)
        if (feature != null && !usable(id, feature)) return false
        return sessions[id]?.send(packet) == true
    }

    fun sendToAll(type: String, body: JsonObjectBuilder.() -> Unit = {}) = store.all().forEach { send(it.id, type, body) }

    fun sendWithPayload(id: String, type: String, payload: Payload, body: JsonObjectBuilder.() -> Unit = {}): Boolean {
        val feature = featureOf(type) ?: return false
        if (payload.size <= 0 || !usable(id, feature)) return false
        var packet = Packet.of(type, body)
        while (outgoing.putIfAbsent(packet.id, Outgoing(id, payload)) != null) packet = packet.copy(id = packet.id + 1)
        packet = packet.copy(payloadSize = payload.size, payloadPort = port)
        clock.schedule({ outgoing.remove(packet.id)?.payload?.done?.invoke(false) }, 10, TimeUnit.MINUTES)
        if (sessions[id]?.send(packet) == true) return true
        outgoing.remove(packet.id)
        return false
    }

    /** Fetches the file that came with a packet. Blocks until it is all there. */
    fun fetch(id: String, packet: Packet, into: OutputStream, progress: (Long) -> Unit = {}) {
        val device = store.get(id) ?: throw IOException("Not paired")
        val channel = connect(device, packet.payloadPort.takeIf { it in 1..65535 } ?: peerPort)
        try {
            channel.readTimeout(60_000)
            channel.output.write(Packet.of(Types.PAYLOAD_FETCH) { put("packetId", packet.id) }.line())
            channel.output.flush()
            while (true) {
                val line = channel.input.line() ?: throw IOException("The connection closed early")
                val start = Packet.parse(line) ?: continue
                if (start.type != Types.PAYLOAD_START) continue
                if (start.body.long("size") != packet.payloadSize) throw IOException("The size does not match")
                break
            }
            val buffer = ByteArray(64 * 1024)
            var got = 0L
            while (got < packet.payloadSize) {
                val n = channel.input.read(buffer, minOf(buffer.size.toLong(), packet.payloadSize - got).toInt())
                if (n < 0) throw IOException("The connection closed early")
                into.write(buffer, 0, n)
                got += n
                progress(got)
            }
        } finally {
            channel.close()
        }
    }

    /**
     * Opens a connection of its own beside the session. After the packet that
     * says what it is for, it is raw bytes both ways.
     */
    fun openStream(id: String, type: String, body: JsonObjectBuilder.() -> Unit): SecureChannel {
        val device = store.get(id) ?: throw IOException("Not paired")
        if (!usable(id, featureOf(type) ?: throw IOException("No such stream"))) throw IOException("Not connected")
        val channel = connect(device, peerPort)
        val open = streams.getOrPut(id) { ConcurrentHashMap.newKeySet() }
        open.add(channel)
        channel.onClose = { open.remove(channel) }
        try {
            // Turned off or gone while it was being opened.
            if (!usable(id, featureOf(type)!!)) throw IOException("Not connected")
            channel.readTimeout(0)
            channel.output.write(Packet.of(type, body).line())
            channel.output.flush()
            return channel
        } catch (e: IOException) {
            channel.close()
            throw e
        }
    }

    private fun closeStreams(id: String) = streams.remove(id)?.toList()?.forEach { it.close() } ?: Unit

    private fun serve(channel: SecureChannel, deviceId: String, packetId: Long) {
        val out = outgoing[packetId]
        // Only the PC it was sent to may fetch it, and only once.
        if (out == null || out.deviceId != deviceId || !outgoing.remove(packetId, out)) {
            channel.close()
            return
        }
        var ok = false
        try {
            out.payload.open().use { source ->
                channel.output.write(Packet.of(Types.PAYLOAD_START) { put("size", out.payload.size) }.line())
                val buffer = ByteArray(64 * 1024)
                var left = out.payload.size
                while (left > 0) {
                    val n = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("The file got shorter")
                    channel.output.write(buffer, 0, n)
                    left -= n
                    out.payload.progress(out.payload.size - left)
                }
                channel.output.flush()
                ok = true
            }
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        } finally {
            if (ok) channel.finish() else channel.close()
            out.payload.done(ok)
        }
    }

    // Approvals

    /** Signs and sends the person's answer. False when the request ran out or the PC is gone. */
    fun answer(requestId: String, approve: Boolean): Boolean {
        val request = approvals.remove(requestId) ?: return false
        if (System.currentTimeMillis() > request.expiresAt) return false
        val decision = if (approve) "approve" else "deny"
        val signature = store.identity.sign(Canonical.bytes(request.body) + decision.toByteArray())
        return sessions[request.deviceId]?.send(Packet.of(Types.APPROVE_RESPONSE) {
            put("reqId", requestId)
            put("nonce", request.body.text("nonce"))
            put("decision", decision)
            put("decidedAt", System.currentTimeMillis())
            put("sig", Crypto.base64(signature))
        }) == true
    }

    private fun onApproval(deviceId: String, body: JsonObject) {
        val request = ApprovalRequest(deviceId, body)
        val now = System.currentTimeMillis()
        // At most a minute ahead, with a little room for clocks that differ.
        if (request.id.isEmpty() || request.id.length > 64 || request.expiresAt < now || request.expiresAt > now + 65_000 ||
            Crypto.unbase64(body.text("nonce")).size != 32 || approvals.putIfAbsent(request.id, request) != null
        ) return
        clock.schedule({ approvals.remove(request.id) }, request.expiresAt - now, TimeUnit.MILLISECONDS)
        events.approval(request)
    }

    // Finding and dialling

    /** Looks for PCs nearby for a while; 0 stops. */
    fun findNearby(seconds: Int) {
        lookUntil = if (seconds == 0) 0 else System.currentTimeMillis() + seconds * 1000L
        nearby.clear()
        events.nearby(emptyList())
        if (seconds > 0) run { look() }
    }

    private fun look() {
        val now = System.currentTimeMillis()
        if (now > lookUntil) return
        if (nearby.values.removeIf { now - it.seen > 8000 }) events.nearby(nearbyList())
        discovery.query(emptyList(), port, true)
    }

    private fun nearbyList() = nearby.values.sortedBy { it.name.lowercase() }

    private fun onHere(pc: NearbyPc) {
        if (System.currentTimeMillis() > lookUntil || (nearby.size > 64 && !nearby.containsKey(pc.id))) return
        nearby[pc.id] = pc
        events.nearby(nearbyList())
    }

    private fun onAsked(deviceId: String, address: String, port: Int) {
        val device = store.get(deviceId) ?: return
        val now = System.currentTimeMillis()
        if (reachable(deviceId) || now - (dialled[deviceId] ?: 0) < 10_000) return
        dialled[deviceId] = now
        run { dial(device, listOf(address), port) }
    }

    private fun tick() {
        sessions.values.forEach { it.keepAlive() }
        if (binder.local || patience.due(System.currentTimeMillis())) dialAll()
    }

    /** Tries now, and often again for a while: something changed, or someone is waiting. */
    fun dialNow() {
        patience.reset()
        patience.due(System.currentTimeMillis())
        dialAll()
    }

    /** Tries every paired PC that is not connected. */
    private fun dialAll() {
        val lost = store.all().filter { !reachable(it.id) }
        if (lost.isEmpty() || !running) return
        lost.forEach { run { dial(it, Addresses.candidates(it), peerPort) } }
        // An address may be another device's by now; the query finds the PC wherever it is on this network.
        if (discovery.broadcasts().isNotEmpty()) run { discovery.query(lost, port, false) }
    }

    private fun tries(host: String, port: Int): List<() -> Socket> {
        val address = Addresses.literal(host) ?: return emptyList()
        return binder.ways(address).map { way -> { dialSocket(address, port, way) } }
    }

    private fun dialSocket(host: InetAddress, port: Int, way: (Socket) -> Unit): Socket {
        val socket = Socket()
        try {
            way(socket)
            socket.connect(InetSocketAddress(host, port), 5000)
            return socket
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    /** The first of a device's addresses that proves to be that device. */
    private fun reach(device: PairedDevice, hosts: List<String>, port: Int): SecureChannel? = race.run(
        hosts.distinct().flatMap { tries(it, port) }.map { dial ->
            { SecureChannel.client(dial(), store.identity, deviceName()) { it.contentEquals(device.identityKey) } }
        },
    )

    private fun connect(device: PairedDevice, port: Int): SecureChannel =
        reach(device, listOfNotNull(sessions[device.id]?.address) + Addresses.candidates(device), port) ?: throw IOException("Out of reach")

    private fun dial(device: PairedDevice, hosts: List<String>, port: Int) {
        if (!dialling.add("${device.id}:$port")) return
        val channel = try {
            reach(device, hosts, port)
        } finally {
            dialling.remove("${device.id}:$port")
        }
        if (channel != null) Session(device.id, channel, dialledHere = true).open()
    }

    private fun accept(listening: ServerSocket) {
        while (running) {
            val socket = try {
                listening.accept()
            } catch (_: IOException) {
                if (listening.isClosed) return
                continue
            }
            if (!strangers.tryAcquire()) {
                socket.close()
                continue
            }
            run { greet(socket) }
        }
    }

    // A PC that dialled this phone: for a session, or to fetch a file.
    private fun greet(socket: Socket) {
        val session: Session
        val first: Packet
        try {
            val channel = SecureChannel.server(socket, store.identity, deviceName()) { store.byKey(it) != null }
            val device = store.byKey(channel.peerKey) ?: return channel.close()
            session = Session(device.id, channel, dialledHere = false)
            session.sendIdentity()
            first = channel.input.line()?.let(Packet::parse) ?: return session.close()
        } catch (_: IOException) {
            socket.close()
            return
        } finally {
            strangers.release()
        }
        when (first.type) {
            Types.PAYLOAD_FETCH -> {
                session.stopWriting()
                serve(session.channel, session.deviceId, first.body.long("packetId"))
            }
            Types.IDENTITY -> session.open(first)
            // Call audio: Android keeps a call's sound to itself, so there is none to give.
            else -> session.close()
        }
    }

    private fun establish(session: Session): Boolean {
        val id = session.deviceId
        synchronized(sessions) {
            val old = sessions[id]
            if (old != null) {
                // Both may dial at once, and both ends keep the same one: the
                // one the lower device id dialled, or else the newest.
                val lowerDials = store.identity.deviceId < id
                if (old.dialledHere == lowerDials && session.dialledHere != lowerDials) return false
                sessions.remove(id)
                old.close()
            }
            sessions[id] = session
        }
        store.update(id) {
            it.copy(address = session.address.ifEmpty { it.address }, lastSeen = System.currentTimeMillis(), formFactor = session.formFactor)
        }
        return true
    }

    private inner class Session(val deviceId: String, val channel: SecureChannel, val dialledHere: Boolean) {
        val address = channel.address
        @Volatile var peerFeatures: Set<String> = emptySet()
        var formFactor = ""
        @Volatile private var lastSent = 0L
        @Volatile var saidAddresses: List<String> = emptyList()
            private set
        private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(1000)) {
            Thread(it, "link-write").apply { isDaemon = true }
        }

        fun sendIdentity() {
            val device = store.get(deviceId) ?: return
            val own = ownAddresses()
            saidAddresses = own
            send(Packet.of(Types.IDENTITY) {
                put("deviceName", deviceName())
                put("deviceType", "phone")
                put("protocolVersion", 1)
                put("formFactor", "android")
                put("features", buildJsonArray { offered(device).sorted().forEach { add(JsonPrimitive(it)) } })
                put("port", port)
                put("addresses", buildJsonArray { own.forEach { add(JsonPrimitive(it)) } })
            })
        }

        fun send(packet: Packet): Boolean {
            val line = packet.line()
            // The other end hangs up on a line that is too long.
            if (line.size > MAX_LINE) return false
            return try {
                writer.execute {
                    try {
                        channel.output.write(line)
                        channel.output.flush()
                        lastSent = System.nanoTime()
                    } catch (_: IOException) {
                        close()
                    }
                }
                true
            } catch (_: RejectedExecutionException) {
                close()
                false
            }
        }

        /** Hands the connection's writing over to whoever sends the file. */
        fun stopWriting() {
            writer.shutdown()
            writer.awaitTermination(10, TimeUnit.SECONDS)
        }

        fun open(identity: Packet? = null) {
            if (identity == null) sendIdentity()
            try {
                val hello = identity ?: channel.input.line()?.let(Packet::parse)
                if (hello?.type != Types.IDENTITY) return close()
                readIdentity(hello)
                if (!establish(this)) return close()
                // The PC pings every 30 seconds.
                channel.readTimeout(95_000)
                events.connected(deviceId)
                events.changed()
                while (true) {
                    val packet = Packet.parse(channel.input.line() ?: break) ?: continue
                    handle(packet)
                }
            } catch (_: IOException) {
            } finally {
                close()
            }
        }

        private fun readIdentity(packet: Packet) {
            peerFeatures = packet.body.items("features").mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
            formFactor = packet.body.text("formFactor").takeIf { it == "laptop" || it == "desktop" } ?: ""
            val name = packet.body.text("deviceName").take(64)
            val addresses = if ("addresses" in packet.body) Addresses.parse(packet.body.items("addresses").map { (it as? JsonPrimitive)?.content ?: "" }) else null
            store.update(deviceId) {
                it.copy(name = name.ifEmpty { it.name }, addresses = addresses ?: it.addresses, ganger = packet.body.flag("ganger"))
            }
        }

        private fun handle(packet: Packet) {
            when (packet.type) {
                // Answered, because with the phone asleep this is the only
                // moment it is awake to say it is still here.
                Types.PING -> keepAlive()
                Types.IDENTITY -> {
                    readIdentity(packet)
                    events.changed()
                }
                Types.UNPAIR -> {
                    sessions.remove(deviceId, this)
                    store.remove(deviceId)
                    closeStreams(deviceId)
                    events.removed(deviceId)
                    close()
                }
                else -> {
                    val feature = featureOf(packet.type) ?: return
                    val device = store.get(deviceId) ?: return
                    if (feature !in offered(device)) return
                    if (packet.type == Types.APPROVE_REQUEST) onApproval(deviceId, packet.body) else events.packet(deviceId, packet)
                }
            }
        }

        fun keepAlive() {
            if (System.nanoTime() - lastSent > 20_000_000_000) send(Packet.of(Types.PING))
        }

        fun closeAfterSending() {
            writer.shutdown()
            work.execute {
                writer.awaitTermination(3, TimeUnit.SECONDS)
                channel.finish()
            }
        }

        fun close() {
            channel.close()
            writer.shutdown()
            if (sessions.remove(deviceId, this)) {
                closeStreams(deviceId)
                store.update(deviceId) { it.copy(lastSeen = System.currentTimeMillis()) }
                events.changed()
            }
        }
    }

    private class Outgoing(val deviceId: String, val payload: Payload)

    // Pairing

    /**
     * Pairs with a PC that has Link a device open. `onStart` gets the pairing
     * to confirm or cancel; blocks until it is over.
     */
    fun pair(host: String, onStart: (Pairing) -> Unit, onCode: (String, String) -> Unit): PairedDevice {
        val socket = try {
            val address = InetAddress.getByName(host)
            binder.ways(address).firstNotNullOfOrNull { way ->
                try { dialSocket(address, Pairing.PORT, way) } catch (_: IOException) { null }
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw Pairing.Failed("unreachable")
        val pairing = Pairing(socket, store.identity, deviceName(), onCode)
        onStart(pairing)
        val device = pairing.run()
        sessions.remove(device.id)?.close()
        store.put(device)
        events.changed()
        clock.schedule({ quietly { dialNow() } }, 700, TimeUnit.MILLISECONDS)
        return device
    }

    private fun run(task: () -> Unit) {
        try {
            work.execute { quietly(task) }
        } catch (_: RejectedExecutionException) {
        }
    }

    // A scheduled task that throws is never run again.
    private fun quietly(task: () -> Unit) {
        try {
            task()
        } catch (e: Exception) {
            System.err.println("link: $e")
        }
    }

    companion object {
        const val PORT = 1716
    }
}
