package io.wildos.link.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GangerTest {
    private val closing = ArrayList<() -> Unit>()

    @After fun close() = closing.forEach { it() }

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    private fun until(what: String, seconds: Int = 10, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ok()) {
            if (System.currentTimeMillis() > end) fail("Waited too long: $what")
            Thread.sleep(20)
        }
    }

    // Addresses

    @Test fun `own addresses leave out what nobody can dial, local network first`() {
        val found = listOf(
            "tun0" to ip("100.101.1.2"), "lo" to ip("127.0.0.1"), "docker0" to ip("172.17.0.1"), "rmnet_data0" to ip("10.44.0.9"),
            "wlan0" to ip("fe80::1"), "wlan0" to ip("2001:db8::5"), "wlan0" to ip("192.168.1.7"), "virbr0" to ip("192.168.122.1"),
        )
        assertEquals(listOf("192.168.1.7", "100.101.1.2", "2001:db8:0:0:0:0:0:5"), Addresses.order(found))
    }

    @Test fun `addresses from a device are numbers only, and at most sixteen`() {
        assertEquals(listOf("192.168.1.9", "100.64.0.3"), Addresses.parse(listOf("192.168.1.9", "evil.example", "127.0.0.1", "0.0.0.0", "", "100.64.0.3", "192.168.1.9", "999.1.1.1", "fe80::2")))
        assertEquals(16, Addresses.parse((1..40).map { "10.0.0.$it" }).size)
    }

    @Test fun `the last address that worked is dialled first`() {
        val device = PairedDevice("x", "PC", ByteArray(32), ByteArray(32), "100.64.0.3", addresses = listOf("192.168.1.9", "100.64.0.3"))
        assertEquals(listOf("100.64.0.3", "192.168.1.9"), Addresses.candidates(device))
        assertEquals(listOf("192.168.1.9"), Addresses.candidates(device.copy(address = "192.168.1.9", addresses = emptyList())))
    }

    @Test fun `a VPN is used for what it leads to, and mobile data for nothing`() {
        fun net(name: String, vpn: Boolean, vararg routes: String) =
            Way(name, vpn, routes.map { Prefix(ip(it.substringBefore('/')), it.substringAfter('/').toInt()) })
        val home = net("wifi", false, "192.168.1.0/24", "0.0.0.0/0")
        val tailscale = net("vpn", true, "100.64.0.0/10")
        val all = net("vpn", true, "0.0.0.0/0")
        assertEquals(listOf("wifi"), waysTo(ip("192.168.1.9"), listOf(home, tailscale)))
        assertEquals(listOf("vpn", "wifi"), waysTo(ip("100.64.0.3"), listOf(home, tailscale)))
        assertEquals(listOf("wifi", "vpn"), waysTo(ip("192.168.1.9"), listOf(all, home)))
        assertEquals(listOf("vpn"), waysTo(ip("192.168.1.9"), listOf(all)))
        assertEquals(emptyList<String>(), waysTo(ip("192.168.1.9"), listOf(tailscale)))
        assertEquals(emptyList<String>(), waysTo(ip("2001:db8::1"), listOf(all)))
    }

    @Test fun `tries over a VPN get further apart until something changes`() {
        val patience = Patience(30_000, 15 * 60_000)
        var now = 1_000_000L
        val tries = ArrayList<Long>()
        repeat(240) {
            if (patience.due(now)) tries.add(now)
            now += 30_000
        }
        assertEquals(listOf(30L, 60, 120, 240, 480, 900, 900), tries.zipWithNext { a, b -> (b - a) / 1000 }.take(7))
        patience.reset()
        assertTrue(patience.due(now))
    }

    // The race between addresses

    @Test fun `the first that works wins and the others are closed`() {
        val pool = Executors.newCachedThreadPool().also { closing.add(it::shutdownNow) }
        val dropped = CopyOnWriteArrayList<String>()
        val race = Race<String>(pool, 50) { dropped.add(it) }
        val slow = CompletableFuture<String>()
        val started = System.nanoTime()
        assertEquals("b", race.run(listOf({ slow.get() }, { "b" }, { "c" })))
        assertTrue(System.nanoTime() - started < 2_000_000_000)
        slow.complete("a")
        until("the late one is thrown away") { "a" in dropped }
        assertNull(race.run(listOf({ throw IOException() }, { null })))
        assertNull(race.run(emptyList()))
    }

    // The engine against a PC

    private inner class FakePc(val stream: (SecureChannel, JsonObject) -> Unit = { channel, _ -> channel.close() }) {
        val identity = Identity.create()
        val listening = ServerSocket(0, 50, ip("127.0.0.1"))
        val sessions = CopyOnWriteArrayList<SecureChannel>()
        val said = CopyOnWriteArrayList<Packet>()
        lateinit var phone: ByteArray
        var features = listOf("ganger")

        fun start() = Thread {
            while (!listening.isClosed) {
                val socket = try { listening.accept() } catch (_: IOException) { break }
                Thread { try { greet(socket) } catch (_: IOException) { } }.start()
            }
        }.also { closing.add { listening.close(); sessions.forEach { it.close() } } }.start()

        private fun greet(socket: Socket) {
            val channel = SecureChannel.server(socket, identity, "studio-pc") { it.contentEquals(phone) }
            val first = Packet.parse(channel.input.line() ?: return)!!
            if (first.type == Types.GANGER_STREAM) return stream(channel, first.body)
            sessions.add(channel)
            said.add(first)
            tell(channel, Packet.of(Types.IDENTITY) {
                put("deviceName", "studio-pc")
                put("features", buildJsonArray { features.forEach { add(JsonPrimitive(it)) } })
                put("ganger", true)
                put("addresses", buildJsonArray { listOf("127.0.0.1", "192.168.7.7", "100.64.0.3").forEach { add(JsonPrimitive(it)) } })
            })
            while (true) said.add(Packet.parse(channel.input.line() ?: return) ?: continue)
        }

        fun tell(channel: SecureChannel, packet: Packet) {
            channel.output.write(packet.line())
            channel.output.flush()
        }
    }

    private inner class Phone(pc: FakePc, addresses: List<String> = listOf("127.0.0.1"), binder: NetworkBinder = object : NetworkBinder {}) {
        val store = Store(Files.createTempDirectory("phone").toFile(), Sealer.None)
        val got = CopyOnWriteArrayList<Packet>()
        val id = Crypto.deviceId(pc.identity.publicKey)
        @Volatile var own = listOf("192.168.1.7")
        val engine = Engine(store, { "Phone" }, { setOf("battery", GANGER) }, object : LinkEvents {
            override fun packet(deviceId: String, packet: Packet) { got.add(packet) }
        }, binder, 0, pc.listening.localPort) { own }

        init {
            pc.phone = store.identity.publicKey
            store.put(PairedDevice(id, "PC", pc.identity.publicKey, Crypto.bytes(32), addresses.first(), addresses = addresses.drop(1)))
            pc.start()
            closing.add(engine::stop)
            engine.start()
        }
    }

    @Test fun `a dead address does not keep the PC from being found`() {
        val pc = FakePc()
        val phone = Phone(pc, listOf("192.0.2.1", "198.51.100.1", "127.0.0.1"), object : NetworkBinder {
            override fun ways(host: InetAddress): List<(Socket) -> Unit> =
                if (host.isLoopbackAddress) listOf({ }) else listOf({ throw IOException("no way") })
        })
        until("a session") { phone.engine.reachable(phone.id) }
        val device = phone.store.get(phone.id)!!
        assertEquals("127.0.0.1", device.address)
        assertEquals(listOf("192.168.7.7", "100.64.0.3"), device.addresses)
        assertTrue(device.ganger)
        assertEquals("network", phone.engine.via(phone.id))
        assertEquals(device, Store(phoneFolder(phone.store), Sealer.None).get(phone.id))
    }

    @Test fun `another device on the PC's address is not the PC`() {
        val stranger = FakePc()
        val phone = Phone(stranger)
        until("the stranger is there") { phone.engine.reachable(phone.id) }
        phone.engine.stop()
        val store = Store(Files.createTempDirectory("phone").toFile(), Sealer.None)
        stranger.phone = store.identity.publicKey
        val pc = Identity.create()
        store.put(PairedDevice(pc.deviceId, "PC", pc.publicKey, Crypto.bytes(32), "127.0.0.1"))
        val engine = Engine(store, { "Phone" }, { setOf(GANGER) }, object : LinkEvents {}, listenPort = 0, peerPort = stranger.listening.localPort)
        closing.add(engine::stop)
        engine.start()
        Thread.sleep(1500)
        assertFalse(engine.reachable(pc.deviceId))
        assertEquals(1, stranger.sessions.size)
    }

    private fun phoneFolder(store: Store) = Store::class.java.getDeclaredField("directory").run { isAccessible = true; get(store) as java.io.File }

    @Test fun `the phone says its addresses, and again when they change`() {
        val pc = FakePc()
        val phone = Phone(pc)
        until("a session") { phone.engine.reachable(phone.id) }
        assertEquals(listOf("192.168.1.7"), Lines.words(pc.said.first().body["addresses"]))
        phone.own = listOf("192.168.1.7", "100.64.0.9")
        phone.engine.networkChanged()
        until("the new ones") { Lines.words(pc.said.last().body["addresses"]) == phone.own }
        assertEquals(1, pc.sessions.size)
    }

    @Test fun `Ganger is off until it is turned on, and nothing passes then`() {
        val opened = AtomicInteger()
        val pc = FakePc { channel, _ ->
            opened.incrementAndGet()
            channel.input.read(ByteArray(1), 1)
        }
        val phone = Phone(pc)
        until("a session") { phone.engine.reachable(phone.id) }
        assertFalse("ganger" in Lines.words(pc.said.first().body["features"]))
        fun ask() = phone.engine.openStream(phone.id, Types.GANGER_STREAM) { put("kind", "phone") }
        assertTrue(runCatching { ask() }.exceptionOrNull() is IOException)
        pc.tell(pc.sessions[0], Packet.of("wildos.ganger.alert") { put("id", "early") })

        phone.engine.setFeature(phone.id, GANGER, true)
        until("the PC hears") { "ganger" in Lines.words(pc.said.last().body["features"]) }
        val stream = ask()
        until("a stream") { opened.get() == 1 }
        pc.tell(pc.sessions[0], Packet.of("wildos.ganger.alert") { put("id", "later") })
        until("an alert") { phone.got.isNotEmpty() }
        assertEquals("later", phone.got.single().body.text("id"))

        phone.engine.setFeature(phone.id, GANGER, false)
        assertTrue(runCatching { stream.input.line() ?: throw IOException("closed") }.isFailure)
        assertFalse(phone.engine.usable(phone.id, GANGER))
        assertEquals(1, opened.get())
    }

    @Test fun `streams end with the session`() {
        val pc = FakePc { channel, _ -> channel.input.read(ByteArray(1), 1) }
        val phone = Phone(pc)
        phone.engine.setFeature(phone.id, GANGER, true)
        until("a session") { phone.engine.usable(phone.id, GANGER) }
        val stream = phone.engine.openStream(phone.id, Types.GANGER_STREAM) { put("kind", "phone") }
        val ended = CompletableFuture.supplyAsync { runCatching { stream.input.line() ?: throw IOException("closed") }.isFailure }
        pc.sessions[0].close()
        assertTrue(ended.get(5, TimeUnit.SECONDS))
    }

    // The API

    private inner class Wire(events: GangerClient.Events = object : GangerClient.Events {}) {
        private val toPhone = PipedOutputStream()
        private val asked = PipedInputStream(1 shl 16)
        private val lines = LineInput(asked)
        private val answers = PipedInputStream(toPhone, 1 shl 16)
        val client = GangerClient(LineInput(answers), PipedOutputStream(asked), { toPhone.close() }, events)
        val reading = Thread(client::run).apply { isDaemon = true; start() }

        fun next() = json(String(lines.line()!!))
        fun say(text: String) { toPhone.write(text.toByteArray()); toPhone.flush() }
        fun drop() = toPhone.close()
    }

    private fun <T> later(what: () -> T) = CompletableFuture.supplyAsync { runCatching(what) }
    private fun code(result: Result<*>) = (result.exceptionOrNull() as? GangerFailure)?.code

    @Test fun `answers find their question, in any order and split anywhere`() {
        val wire = Wire()
        val first = later { wire.client.merge("a") }
        val one = wire.next()
        val second = later { wire.client.stopAll() }
        val two = wire.next()
        assertEquals("job.merge", one.text("method"))
        assertEquals("a", one.child("params")!!.text("id"))
        wire.say("""{"id":${two.long("id")},"result":{"stopped":3}}""" + "\n" + """{"id":${one.long("id")},"res""")
        assertEquals(3, second.get(5, TimeUnit.SECONDS).getOrThrow())
        wire.say("""ult":{"base":"main"}}""" + "\nnot json\n[1]\n")
        assertEquals("main", first.get(5, TimeUnit.SECONDS).getOrThrow())
    }

    @Test fun `a refusal has its code, and a lost link fails what was waiting without asking again`() {
        val wire = Wire()
        val refused = later { wire.client.merge("a") }
        wire.say("""{"id":${wire.next().long("id")},"error":{"code":"merge_conflict","message":"CONFLICT"}}""" + "\n")
        assertEquals("merge_conflict", code(refused.get(5, TimeUnit.SECONDS)))
        val waiting = later { wire.client.answer("a", "r", "keep", null) }
        wire.next()
        wire.drop()
        assertEquals(GangerFailure.LOST, code(waiting.get(5, TimeUnit.SECONDS)))
        assertEquals(GangerFailure.LOST, code(later { wire.client.merge("a") }.get(5, TimeUnit.SECONDS)))
    }

    @Test fun `silence counts as lost`() {
        val wire = Wire()
        assertEquals(GangerFailure.LOST, code(runCatching { wire.client.request("job.open", 1) }))
    }

    @Test fun `snapshots and chats are read leniently`() {
        val snapshots = CopyOnWriteArrayList<Snapshot>()
        var chat = emptyList<Entry>()
        val wire = Wire(object : GangerClient.Events {
            override fun snapshot(snapshot: Snapshot, raw: JsonObject) { snapshots.add(snapshot) }
            override fun chat(job: String, reset: Boolean, entries: List<Entry>) { chat = Entry.merge(chat, entries, reset) }
        })
        wire.say(
            """{"event":"snapshot","data":{"at":"2026-12-31T13:10:00Z","working":2,"needsYou":[{"id":"n","title":"Move","state":"needs_you","since":"2026-12-31T12:58:00.250Z",""" +
                """"question":{"requestId":"r","text":"Which?","options":[{"id":"a","label":"A","primary":true},{"label":"no id"}],"freeText":true},"files":null,"extra":[1]},7,{"title":"no id"}],""" +
                """"active":"nonsense","agents":[{"id":"claude","name":"Claude Code"}],"project":null}}""" + "\n",
        )
        until("a snapshot") { snapshots.isNotEmpty() }
        val job = snapshots[0].needsYou.single()
        assertEquals(12 * 60 * 1000L - 250, snapshots[0].at - job.since)
        assertEquals(listOf(Choice("a", "A", true)), job.question!!.options)
        assertNull(job.files)
        assertNull(job.network)
        assertTrue(snapshots[0].active.isEmpty())
        wire.say("""{"event":"chat","data":{"id":"n","reset":true,"entries":[{"key":"1","kind":"user","text":"Go"},{"key":"2","kind":"text","text":"On"}]}}""" + "\n")
        wire.say("""{"event":"chat","data":{"id":"n","reset":false,"entries":[{"key":"2","kind":"text","text":"On it"},{"key":"3","kind":"tools","tools":[{"icon":"read","text":"Read","result":null}]}]}}""" + "\n")
        until("the chat") { chat.size == 3 }
        assertEquals(listOf("Go", "On it", ""), chat.map { it.text })
    }

    // Alerts

    private fun alert(id: String, kind: String = Alert.QUESTION) = Alert.of(json("""{"id":"$id","kind":"$kind"}"""))!!

    @Test fun `an alert shows once, whatever happens in between`() {
        var kept = emptySet<String>()
        val book = AlertBook { kept = it }
        assertEquals(1, book.arrived(alert("a"), Tell.NEEDS).show.size)
        assertEquals(0, book.arrived(alert("a"), Tell.NEEDS).show.size)
        assertEquals(0, book.all(listOf(alert("a")), Tell.NEEDS).show.size)
        val restarted = AlertBook(kept)
        val change = restarted.all(listOf(alert("a"), alert("b"), alert("b")), Tell.NEEDS)
        assertEquals(listOf("b"), change.show.map { it.id })
        assertEquals(listOf("a"), restarted.all(listOf(alert("b")), Tell.NEEDS).clear)
        assertEquals(listOf("b"), restarted.cleared("b").clear)
        assertEquals(1, restarted.arrived(alert("b"), Tell.NEEDS).show.size)
        assertEquals(listOf("b"), restarted.empty().clear)
    }

    @Test fun `the notification choice decides, and what it held back can still come`() {
        val book = AlertBook()
        assertTrue(book.arrived(alert("r", Alert.REVIEW), Tell.NEEDS).show.isEmpty())
        assertTrue(book.arrived(alert("e", Alert.ERROR), Tell.NONE).show.isEmpty())
        assertEquals(listOf("r", "e"), book.all(listOf(alert("r", Alert.REVIEW), alert("e", Alert.ERROR)), Tell.DONE).show.map { it.id })
        assertNull(Alert.of(json("""{"kind":"question"}""")))
    }

    // The preview's proxy

    /** A page on the PC: answers with the request it got, and echoes after an upgrade. */
    private inner class Page {
        val opened = AtomicInteger()
        val asked = CopyOnWriteArrayList<String>()
        private val listening = ServerSocket(0, 50, ip("127.0.0.1")).also { closing.add(it::close) }
        val proxy = PreviewProxy(0) {
            opened.incrementAndGet()
            val socket = Socket("127.0.0.1", listening.localPort)
            object : Tunnel {
                override val output = socket.getOutputStream()
                override fun read(into: ByteArray) = socket.getInputStream().read(into)
                override fun close() = socket.close()
            }
        }.also { closing.add(it::close) }

        init {
            Thread {
                while (!listening.isClosed) {
                    val socket = try { listening.accept() } catch (_: IOException) { break }
                    Thread {
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return@Thread }.toChar())
                        val length = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        val body = String(input.readNBytes(length))
                        asked.add("$head$body")
                        val out = socket.getOutputStream()
                        if ("Upgrade: websocket" in head) {
                            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n".toByteArray())
                            while (true) out.write(input.read().also { if (it < 0) return@Thread })
                        }
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi".toByteArray())
                        socket.close()
                    }.start()
                }
            }.start()
        }

        fun ask(text: String): Socket = Socket("127.0.0.1", proxy.localPort).apply {
            soTimeout = 5000
            getOutputStream().write(text.replace("\n", "\r\n").toByteArray())
        }
    }

    @Test fun `without the secret nothing opens`() {
        val page = Page()
        for (cookie in listOf("", "Cookie: ${PreviewProxy.COOKIE}=\n", "Cookie: ${PreviewProxy.COOKIE}=${"0".repeat(64)}\n", "Cookie: other=${page.proxy.secret}\n")) {
            assertTrue(String(page.ask("GET / HTTP/1.1\nHost: x\n$cookie\n").getInputStream().readAllBytes()).startsWith("HTTP/1.1 403"))
        }
        assertEquals(0, page.opened.get())
    }

    @Test fun `with it the request passes once, without the secret in it`() {
        val page = Page()
        val origin = page.proxy.origin
        val request = "POST /save HTTP/1.1\nHost: localhost:${page.proxy.localPort}\nOrigin: $origin\nReferer: $origin/form\n" +
            "Cookie: a=1; ${PreviewProxy.COOKIE}=${page.proxy.secret}; b=2\nConnection: keep-alive\nContent-Length: 4\n\nname"
        val answer = String(page.ask(request + "GET /second HTTP/1.1\nCookie: ${PreviewProxy.COOKIE}=${page.proxy.secret}\n\n").getInputStream().readAllBytes())
        assertTrue(answer, answer.startsWith("HTTP/1.1 200 OK\r\nContent-Security-Policy: connect-src 'self' ") && answer.endsWith("hi"))
        val got = page.asked.single()
        assertFalse(page.proxy.secret in got)
        assertTrue(got, "Cookie: a=1; b=2\r\n" in got && "Connection: close\r\n" in got && got.endsWith("\r\n\r\nname"))
        assertTrue(got, "Host: localhost:0\r\n" in got && "Origin: http://localhost:0\r\n" in got && "Referer: http://localhost:0/form\r\n" in got)
        assertFalse("second" in got)
    }

    @Test fun `a WebSocket stays open both ways`() {
        val page = Page()
        val socket = page.ask("GET /hmr HTTP/1.1\nHost: x\nUpgrade: websocket\nConnection: Upgrade\nCookie: ${PreviewProxy.COOKIE}=${page.proxy.secret}\n\n")
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
        assertTrue(head.startsWith("HTTP/1.1 101"))
        assertFalse("Security-Policy" in head)
        for (word in listOf("ping", "pong")) {
            socket.getOutputStream().write(word.toByteArray())
            assertEquals(word, String(input.readNBytes(4)))
        }
        assertTrue("Connection: Upgrade\r\n" in page.asked.single())
        assertFalse(page.proxy.secret in page.asked.single())
        page.proxy.close()
        assertTrue(runCatching { input.read() }.getOrDefault(-1) == -1)
        until("the port is given up") { runCatching { Socket("127.0.0.1", page.proxy.localPort).close() }.isFailure }
    }

    @Test fun `a broken request goes nowhere`() {
        assertNull(PreviewProxy.Request.parse("GET / HTTP/1.1\r\nCookie : a=b\r\n\r\n".toByteArray()))
        assertNull(PreviewProxy.Request.parse("GET / HTTP/1.1\r\nA: b\r\n c\r\n\r\n".toByteArray()))
        assertNull(PreviewProxy.Request.parse("GET /\r\n\r\n".toByteArray()))
    }
}
