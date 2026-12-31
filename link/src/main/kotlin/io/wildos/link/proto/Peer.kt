package io.wildos.link.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.system.exitProcess

/**
 * The phone's side of the link on the command line, so tests/daemon.sh can
 * put it against the real daemon. Commands come on standard input:
 *   pair HOST | find | send TYPE JSON | sendfile TYPE PATH JSON | off FEATURE
 *   | on FEATURE | approve yes|no | unpair | wait SECONDS | quit
 */
fun main(args: Array<String>) {
    val store = Store(File(args[0]), Sealer.None)
    var approve = true
    lateinit var engine: Engine
    fun say(text: String) = synchronized(System.out) { println(text); System.out.flush() }
    engine = Engine(
        store, { "Test Android" },
        { setOf("notifications", "sms", "telephony", "clipboard", "share", "findmyphone", "mpris", "battery", "approve", GANGER) },
        object : LinkEvents {
            override fun connected(deviceId: String) = say("connected ${store.get(deviceId)?.name} ${engine.peerFeatures(deviceId).sorted()}")
            override fun removed(deviceId: String) = say("removed $deviceId")
            override fun nearby(pcs: List<NearbyPc>) = pcs.forEach { say("nearby ${it.name} ${it.address} pairing=${it.pairing}") }
            override fun approval(request: ApprovalRequest) {
                say("approval ${request.kind} ${request.title}")
                say("answered ${engine.answer(request.id, approve)}")
            }

            override fun packet(deviceId: String, packet: Packet) {
                say("<- ${packet.type} ${packet.body}")
                if (packet.payloadSize > 0) Thread {
                    val out = ByteArrayOutputStream()
                    val started = System.nanoTime()
                    try {
                        engine.fetch(deviceId, packet, out)
                        say("payload ${out.size()} ${Crypto.sha256(out.toByteArray()).joinToString("") { "%02x".format(it) }} ${(System.nanoTime() - started) / 1_000_000} ms")
                    } catch (e: Exception) {
                        say("payload failed $e")
                    }
                }.start()
            }
        },
    )
    engine.start()
    say("id ${store.identity.deviceId}")
    for (line in generateSequence(::readlnOrNull)) {
        val words = line.trim().split(" ", limit = 2)
        val rest = words.getOrElse(1) { "" }
        val pc = store.all().firstOrNull()?.id ?: ""
        fun json(text: String) = Json.parseToJsonElement(text.ifEmpty { "{}" }) as JsonObject
        when (words[0]) {
            "pair" -> try {
                lateinit var pairing: Pairing
                val device = engine.pair(rest, { pairing = it }) { code, name ->
                    say("code $code with $name")
                    pairing.confirm(true)
                }
                say("paired ${device.id} ${device.name}")
            } catch (e: Pairing.Failed) {
                say("pairing failed ${e.reason}")
            }
            "find" -> engine.findNearby(10)
            "send" -> {
                val (type, body) = (rest.split(" ", limit = 2) + "").take(2)
                say("-> $type ${engine.send(pc, Packet(System.currentTimeMillis(), type, json(body)))}")
            }
            "sendfile" -> {
                val (type, path, body) = rest.split(" ", limit = 3)
                val file = File(path)
                val started = System.nanoTime()
                val sent = engine.sendWithPayload(pc, type, Payload(file.length(), file::inputStream, done = {
                    say("sent $it ${(System.nanoTime() - started) / 1_000_000} ms")
                })) { json(body).forEach { (k, v) -> put(k, v) } }
                say("-> $type $sent")
            }
            "off" -> engine.setFeature(pc, rest, false)
            "on" -> engine.setFeature(pc, rest, true)
            "approve" -> approve = rest == "yes"
            "unpair" -> engine.unpair(pc)
            "wait" -> Thread.sleep((rest.toDouble() * 1000).toLong())
            "quit" -> exitProcess(0)
        }
    }
}
