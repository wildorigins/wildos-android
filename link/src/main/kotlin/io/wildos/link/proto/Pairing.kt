package io.wildos.link.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * One pairing from the phone's side, which opens the connection (the daemon's
 * pairing.h has the exchange): hellos, a signature each over both, the code
 * compared by the person on both screens, and a secret both sides derive.
 */
class Pairing(
    private val socket: Socket,
    private val identity: Identity,
    private val deviceName: String,
    private val onCode: (code: String, peerName: String) -> Unit,
) {
    class Failed(val reason: String) : Exception(reason)

    private val output = socket.getOutputStream()
    private val ephemeral = X25519PrivateKeyParameters(Crypto.random)
    private val answer = java.util.concurrent.locks.ReentrantLock()
    private val answered = answer.newCondition()
    private var codeShown = false
    private var accepted = false
    private var refused = false

    /** Runs the pairing to its end on the calling thread. */
    fun run(): PairedDevice {
        try {
            socket.soTimeout = TIMEOUT_MS
            return exchange()
        } catch (_: IOException) {
            throw Failed(if (answer.withLock { refused }) "refused" else "closed")
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun exchange(): PairedDevice {
        val input = LineInput(socket.getInputStream())
        val own = buildJsonObject {
            put("deviceName", deviceName)
            put("deviceType", "phone")
            put("protocolVersion", 1)
            put("identityKey", Crypto.base64(identity.publicKey))
            put("ephemeralKey", Crypto.base64(ephemeral.generatePublicKey().encoded))
        }
        send(Packet(System.currentTimeMillis(), HELLO, own))

        val hello = expect(input, HELLO)
        val peerKey = Crypto.unbase64(hello.text("identityKey"))
        val peerEphemeral = Crypto.unbase64(hello.text("ephemeralKey"))
        if (peerKey.size != 32 || peerEphemeral.size != 32 || peerKey.contentEquals(identity.publicKey)) throw Failed("error")
        // A phone links to PCs only; two phones have nothing to say to each other yet.
        if (hello.text("deviceType") != "desktop") throw Failed("error")

        val transcript = Canonical.bytes(JsonArray(listOf(own, hello)))
        send(Packet.of(PROOF) { put("signature", Crypto.base64(identity.sign(transcript))) })
        val proof = expect(input, PROOF)
        if (!Crypto.verify(peerKey, transcript, Crypto.unbase64(proof.text("signature")))) throw Failed("mismatch")

        val name = hello.text("deviceName").take(64)
        answer.withLock { codeShown = true }
        onCode(code(transcript), name)
        if (!expect(input, CONFIRM).flag("accept")) throw Failed("refused")

        answer.withLock {
            val until = System.currentTimeMillis() + TIMEOUT_MS
            while (!accepted && !refused) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) throw Failed("timeout")
                answered.await(left, TimeUnit.MILLISECONDS)
            }
            if (refused) throw Failed("refused")
        }
        val shared = Crypto.agree(ephemeral, peerEphemeral) ?: throw Failed("error")
        return PairedDevice(
            id = Crypto.deviceId(peerKey), name = name, identityKey = peerKey,
            pairSecret = Crypto.hkdf(shared, Crypto.sha256(transcript), "wildos-link pair v1".toByteArray(), 32),
            address = socket.inetAddress.hostAddress ?: "",
        )
    }

    /** The person's answer to the code. Not from the UI thread: it writes to the network. */
    fun confirm(accept: Boolean) {
        answer.withLock {
            if (!codeShown || accepted || refused) return
            try {
                send(Packet.of(CONFIRM) { put("accept", accept) })
            } catch (_: IOException) {
                refused = true
            }
            if (accept) accepted = !refused else refused = true
            answered.signalAll()
        }
        if (!accept) cancel()
    }

    fun cancel() {
        answer.withLock {
            if (!accepted) refused = true
            answered.signalAll()
        }
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun send(packet: Packet) {
        output.write(packet.line())
        output.flush()
    }

    private fun expect(input: LineInput, type: String): JsonObject {
        val line = input.line(MAX_PAIRING_LINE) ?: throw Failed("closed")
        val packet = Packet.parse(line) ?: throw Failed("error")
        if (type == PROOF && packet.type == CONFIRM && !packet.body.flag("accept")) throw Failed("refused")
        if (packet.type != type) throw Failed("error")
        return packet.body
    }

    companion object {
        const val PORT = 1717
        private const val HELLO = "wildos.pair.hello"
        private const val PROOF = "wildos.pair.proof"
        private const val CONFIRM = "wildos.pair.confirm"
        private const val MAX_PAIRING_LINE = 8 * 1024
        private const val TIMEOUT_MS = 2 * 60 * 1000

        /** The first 20 bits of SHA-256 over the transcript, as "123 456". */
        fun code(transcript: ByteArray): String {
            val hash = Crypto.sha256(transcript)
            val bits = (hash[0].toInt() and 0xff shl 12) or (hash[1].toInt() and 0xff shl 4) or (hash[2].toInt() and 0xff shr 4)
            val digits = "%06d".format(bits % 1_000_000)
            return digits.take(3) + " " + digits.drop(3)
        }
    }
}
