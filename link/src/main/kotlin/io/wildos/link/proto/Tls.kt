package io.wildos.link.proto

import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.NameType
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.ServerName
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsContext
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsProtocol
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Vector

/**
 * A TLS 1.3 connection both ends prove their identity key on. The
 * certificates are self-signed on purpose: trust is the paired key, checked
 * by `trusted` during the handshake, before a byte is sent or read.
 */
class SecureChannel private constructor(
    private val socket: Socket,
    private val protocol: TlsProtocol,
    val peerKey: ByteArray,
) {
    val input = LineInput(protocol.inputStream)
    val output: OutputStream = protocol.outputStream
    val address: String = socket.inetAddress?.hostAddress?.substringBefore('%') ?: ""

    /** The network this runs over, as the PC names it too: "vpn" or "network". */
    val via: String = if (Addresses.overVpn(socket.localAddress)) "vpn" else "network"

    /** Told when this end closes, possibly more than once. */
    @Volatile var onClose: () -> Unit = {}

    /** How long a read may wait before the other end counts as gone. */
    fun readTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    /** Whether this phone still has the address the connection was made from. */
    fun onLiveAddress(): Boolean = try {
        java.net.NetworkInterface.getByInetAddress(socket.localAddress) != null
    } catch (_: IOException) {
        false
    }

    /** Says goodbye, for the end of a payload. */
    fun finish() {
        try {
            protocol.close()
        } catch (_: IOException) {
        }
        close()
    }

    fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
        onClose()
    }

    companion object {
        private const val HANDSHAKE_MS = 10_000

        // ChaCha20 first: this TLS runs without AES instructions.
        private val SUITES = intArrayOf(
            CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
            CipherSuite.TLS_AES_128_GCM_SHA256,
            CipherSuite.TLS_AES_256_GCM_SHA384,
        )

        fun client(socket: Socket, identity: Identity, name: String, trusted: (ByteArray) -> Boolean): SecureChannel {
            socket.soTimeout = HANDSHAKE_MS
            socket.tcpNoDelay = true
            val protocol = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
            val peer = Client(identity, Crypto.certificate(identity, name), trusted)
            return open(socket, protocol, { protocol.connect(peer) }, { peer.key })
        }

        fun server(socket: Socket, identity: Identity, name: String, trusted: (ByteArray) -> Boolean): SecureChannel {
            socket.soTimeout = HANDSHAKE_MS
            socket.tcpNoDelay = true
            val protocol = TlsServerProtocol(socket.getInputStream(), socket.getOutputStream())
            val peer = Server(identity, Crypto.certificate(identity, name), trusted)
            return open(socket, protocol, { protocol.accept(peer) }, { peer.key })
        }

        private fun open(socket: Socket, protocol: TlsProtocol, handshake: () -> Unit, key: () -> ByteArray?): SecureChannel {
            try {
                handshake()
                return SecureChannel(socket, protocol, key() ?: throw IOException("The other device showed no key"))
            } catch (e: Exception) {
                socket.close()
                throw if (e is IOException) e else IOException(e)
            }
        }

        private fun credentials(context: TlsContext, crypto: BcTlsCrypto, identity: Identity, certificate: ByteArray, request: ByteArray): TlsCredentials =
            BcDefaultTlsCredentialedSigner(
                TlsCryptoParameters(context), crypto, identity.key,
                Certificate(request, arrayOf(CertificateEntry(crypto.createCertificate(certificate), null))),
                SignatureAndHashAlgorithm.ed25519,
            )

        private fun check(certificate: Certificate?, trusted: (ByteArray) -> Boolean): ByteArray {
            val key = certificate?.takeIf { !it.isEmpty }?.let { Crypto.certificateKey(it.getCertificateAt(0).encoded) }
            if (key == null || !trusted(key)) throw TlsFatalAlert(AlertDescription.certificate_unknown)
            return key
        }
    }

    private class Client(val identity: Identity, val certificate: ByteArray, val trusted: (ByteArray) -> Boolean) :
        DefaultTlsClient(BcTlsCrypto(Crypto.random)) {
        var key: ByteArray? = null

        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()
        override fun getSupportedCipherSuites() = SUITES
        override fun getSNIServerNames(): Vector<*> = Vector(listOf(ServerName(NameType.host_name, "wildos-link".toByteArray())))
        override fun getHandshakeTimeoutMillis() = HANDSHAKE_MS

        override fun getAuthentication() = object : TlsAuthentication {
            override fun notifyServerCertificate(server: TlsServerCertificate) {
                key = check(server.certificate, trusted)
            }

            override fun getClientCredentials(request: CertificateRequest): TlsCredentials =
                credentials(context, crypto as BcTlsCrypto, identity, certificate, request.certificateRequestContext)
        }
    }

    private class Server(val identity: Identity, val certificate: ByteArray, val trusted: (ByteArray) -> Boolean) :
        DefaultTlsServer(BcTlsCrypto(Crypto.random)) {
        var key: ByteArray? = null

        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()
        override fun getSupportedCipherSuites() = SUITES
        override fun getHandshakeTimeoutMillis() = HANDSHAKE_MS
        override fun getCredentials(): TlsCredentials = credentials(context, crypto as BcTlsCrypto, identity, certificate, ByteArray(0))
        override fun getCertificateRequest() =
            CertificateRequest(ByteArray(0), Vector(listOf(SignatureAndHashAlgorithm.ed25519)), null, null)

        override fun notifyClientCertificate(client: Certificate?) {
            key = check(client, trusted)
        }
    }
}

/** Lines, then possibly raw bytes, off one stream. */
class LineInput(private val source: InputStream) {
    private val buffer = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    private fun fill(): Boolean {
        if (start < end) return true
        start = 0
        end = maxOf(0, source.read(buffer))
        return end > 0
    }

    /** The next line without its newline, or null at the end of the stream. */
    fun line(max: Int = MAX_LINE): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        while (fill()) {
            var i = start
            while (i < end && buffer[i] != '\n'.code.toByte()) i++
            out.write(buffer, start, i - start)
            if (out.size() > max) throw IOException("A line is too long")
            if (i < end) {
                start = i + 1
                return out.toByteArray()
            }
            start = end
        }
        return null
    }

    fun read(into: ByteArray, limit: Int): Int {
        if (!fill()) return -1
        val n = minOf(limit, into.size, end - start)
        System.arraycopy(buffer, start, into, 0, n)
        start += n
        return n
    }
}
