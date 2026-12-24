package io.wildos.link.proto

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.Certificate
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Date
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Crypto {
    val random = SecureRandom()
    private val ED25519 = AlgorithmIdentifier(ASN1ObjectIdentifier("1.3.101.112"))
    private const val DAY = 24 * 3600 * 1000L

    fun bytes(length: Int) = ByteArray(length).also(random::nextBytes)
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun hkdf(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        HKDFBytesGenerator(SHA256Digest()).run { init(HKDFParameters(secret, salt, info)); generateBytes(out, 0, length) }
        return out
    }

    fun base64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    fun unbase64(text: String): ByteArray = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        ByteArray(0)
    }

    /** A device's id: the first 16 bytes of SHA-256 over its public key, in hex. */
    fun deviceId(publicKey: ByteArray): String = sha256(publicKey).take(16).joinToString("") { "%02x".format(it) }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return try {
            Ed25519Signer().run {
                init(false, Ed25519PublicKeyParameters(publicKey, 0))
                update(message, 0, message.size)
                verifySignature(signature)
            }
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** The X25519 shared secret, or null when the peer's key gives none. */
    fun agree(own: X25519PrivateKeyParameters, peer: ByteArray): ByteArray? {
        if (peer.size != 32) return null
        val out = ByteArray(32)
        return try {
            X25519Agreement().run { init(own); calculateAgreement(X25519PublicKeyParameters(peer, 0), out, 0) }
            out.takeIf { secret -> secret.any { it.toInt() != 0 } }
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The Ed25519 key in a DER certificate, or null for any other kind. */
    fun certificateKey(der: ByteArray): ByteArray? = try {
        val info = Certificate.getInstance(der).subjectPublicKeyInfo
        info.publicKeyData.bytes.takeIf { info.algorithm.algorithm == ED25519.algorithm && it.size == 32 }
    } catch (_: RuntimeException) {
        null
    }

    internal fun certificate(identity: Identity, name: String): ByteArray {
        val subject = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, identity.deviceId)
            .addRDN(BCStyle.O, name.take(60).ifEmpty { "Phone" })
            .build()
        val now = System.currentTimeMillis()
        val body = V3TBSCertificateGenerator().run {
            setSerialNumber(ASN1Integer(BigInteger(63, random).add(BigInteger.ONE)))
            setSignature(ED25519)
            setIssuer(subject)
            setSubject(subject)
            setStartDate(Time(Date(now - DAY)))
            setEndDate(Time(Date(now + 3650 * DAY)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo(ED25519, identity.publicKey))
            generateTBSCertificate()
        }
        return DERSequence(arrayOf(body, ED25519, DERBitString(identity.sign(body.getEncoded("DER"))))).getEncoded("DER")
    }
}

/** This device's long-lived key: what the other side trusts once paired. */
class Identity(val secret: ByteArray) {
    internal val key = Ed25519PrivateKeyParameters(secret, 0)
    val publicKey: ByteArray = key.generatePublicKey().encoded
    val deviceId: String = Crypto.deviceId(publicKey)

    fun sign(message: ByteArray): ByteArray =
        Ed25519Signer().run { init(true, key); update(message, 0, message.size); generateSignature() }

    companion object {
        fun create() = Identity(Crypto.bytes(32))
    }
}
