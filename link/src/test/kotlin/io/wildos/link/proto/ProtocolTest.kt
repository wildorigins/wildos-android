package io.wildos.link.proto

import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

class ProtocolTest {
    private fun canonical(json: String) = String(Canonical.bytes(Json.parseToJsonElement(json)))

    @Test fun `the code is the daemon's for the same transcript`() =
        assertEquals("631 992", Pairing.code(Canonical.bytes(Json.parseToJsonElement("""[{"z":1,"a":2}]"""))))

    @Test fun `canonical JSON sorts keys, keeps arrays and escapes as Qt does`() {
        assertEquals("""{"a":[3,1],"b":{"c":true,"d":null}}""", canonical("""{ "b": {"d":null,"c":true}, "a":[3, 1] }"""))
        assertEquals("""{"t":"a/b \"q\" \\ \n\u0001 é 漢"}""", canonical("""{"t":"a\/b \"q\" \\ \n\u0001 \u00e9 漢"}"""))
        assertEquals("""[1,1800000000000]""", canonical("[1.0,1800000000000]"))
    }

    @Test fun `what is not a packet is dropped`() {
        assertNull(Packet.parse("not json".toByteArray()))
        assertNull(Packet.parse("""{"type":"x"}""".toByteArray()))
        assertNull(Packet.parse("""[1]""".toByteArray()))
        assertNull(Packet.parse(("[".repeat(500_000)).toByteArray()))
        assertEquals("x", Packet.parse("""{"id":1,"type":"x","body":{}}""".toByteArray())?.type)
    }

    @Test fun `signatures verify and forged ones do not`() {
        val key = Identity.create()
        val signature = key.sign("hello".toByteArray())
        assertTrue(Crypto.verify(key.publicKey, "hello".toByteArray(), signature))
        assertFalse(Crypto.verify(key.publicKey, "hellp".toByteArray(), signature))
        assertFalse(Crypto.verify(Identity.create().publicKey, "hello".toByteArray(), signature))
    }

    private fun handshake(clientTrusts: Boolean, serverTrusts: Boolean): Pair<Result<SecureChannel>, Result<SecureChannel>> {
        val a = Identity.create()
        val b = Identity.create()
        ServerSocket(0).use { listening ->
            val server = CompletableFuture.supplyAsync {
                runCatching { SecureChannel.server(listening.accept(), b, "PC") { serverTrusts && it.contentEquals(a.publicKey) } }
            }
            val client = runCatching {
                SecureChannel.client(Socket("127.0.0.1", listening.localPort), a, "Phone") { clientTrusts && it.contentEquals(b.publicKey) }
            }
            return client to server.get()
        }
    }

    @Test fun `a connection opens only between keys both ends trust`() {
        val (client, server) = handshake(clientTrusts = true, serverTrusts = true)
        client.getOrThrow().output.write("hi\n".toByteArray())
        assertEquals("hi", String(server.getOrThrow().input.line()!!))
        assertTrue(handshake(clientTrusts = false, serverTrusts = true).first.exceptionOrNull() is IOException)
        assertTrue(handshake(clientTrusts = true, serverTrusts = false).second.exceptionOrNull() is IOException)
    }

    @Test fun `pairings are kept, and lost when the key cannot be opened`() {
        val dir = Files.createTempDirectory("store").toFile()
        val pc = Identity.create()
        val first = Store(dir, Sealer.None)
        first.put(PairedDevice(pc.deviceId, "PC", pc.publicKey, Crypto.bytes(32), "10.0.0.2", off = setOf("sms")))
        val again = Store(dir, Sealer.None)
        assertArrayEquals(first.identity.secret, again.identity.secret)
        assertEquals(first.all(), again.all())
        val moved = Store(dir, object : Sealer {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = throw IOException("another phone's key")
        })
        assertTrue(moved.all().isEmpty())
        assertFalse(moved.identity.secret.contentEquals(first.identity.secret))
    }
}
