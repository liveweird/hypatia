package ch.nokillswit

import java.io.ByteArrayInputStream
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import okhttp3.tls.HeldCertificate

/**
 * A certificate that the JDK refuses in a TLS 1.3 handshake for its signature alone, with nothing wrong with its name, its dates or
 * the authority behind it: signed with SHA224withRSA, which the handshake's own list of signature schemes does not have (the JDK's
 * trust manager says "Algorithm constraints check failed on signature algorithm: SHA224withRSA"). OkHttp's certificate builder signs
 * with SHA-256 only, so the one thing that differs is changed in the bytes: the algorithm of the signature, in the certificate and in
 * what it signs, and the signature, by the key of [issuer].
 */
object WeakSignatureCertificates {
    private val SHA256_WITH_RSA = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)
    private const val LAST_BYTE_OF_SHA224 = 0x0E.toByte()
    private const val SEQUENCE = 0x30
    private const val BIT_STRING = 0x03
    private const val LONG_FORM = 0x80

    /** An authority with an RSA key, which is what can sign with SHA224withRSA. */
    fun rsaAuthority(name: String = "rsa authority"): HeldCertificate =
        HeldCertificate.Builder().commonName(name).certificateAuthority(0).rsa2048().build()

    /** A server's certificate for [names], as [TestCertificates.server] makes one, but signed by [issuer] with SHA224withRSA. */
    fun serverSignedWithSha224(issuer: HeldCertificate, vararg names: String): HeldCertificate {
        val leaf = HeldCertificate.Builder().commonName(names.first()).apply { names.forEach { addSubjectAlternativeName(it) } }
            .rsa2048().signedBy(issuer).build()
        val body = leaf.certificate.tbsCertificate.copyOf()
        val at = indexOf(body, SHA256_WITH_RSA)
        check(at >= 0) { "the certificate is not signed with SHA256withRSA" }
        body[at + SHA256_WITH_RSA.size - 1] = LAST_BYTE_OF_SHA224
        val signature = Signature.getInstance("SHA224withRSA").run {
            initSign(issuer.keyPair.private)
            update(body)
            sign()
        }
        val algorithm = der(SEQUENCE, SHA256_WITH_RSA.copyOf().also { it[it.size - 1] = LAST_BYTE_OF_SHA224 } + byteArrayOf(0x05, 0x00))
        val whole = der(SEQUENCE, body + algorithm + der(BIT_STRING, byteArrayOf(0) + signature))
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(whole)) as X509Certificate
        return HeldCertificate(leaf.keyPair, certificate)
    }

    /**
     * A self-signed certificate with an alternative name that the JDK cannot parse: an IP address of 32 bytes is an address and its
     * mask, and a mask that is not made of ones and then zeros makes it throw a plain RuntimeException ("IPAddress cannot be parsed")
     * where it is asked for the names. The signature is no longer right, which does not matter where the certificate is given.
     */
    fun selfSignedWithUnparseableAddress(): HeldCertificate {
        val held = HeldCertificate.Builder().commonName("odd.internal").addSubjectAlternativeName("a".repeat(NAME_BYTES)).build()
        val der = held.certificate.encoded
        val at = (0 until der.size - NAME_BYTES - 2).first {
            der[it] == 0x82.toByte() && der[it + 1] == NAME_BYTES.toByte() && der[it + 2] == 'a'.code.toByte() &&
                der[it + NAME_BYTES + 1] == 'a'.code.toByte()
        }
        der[at] = 0x87.toByte()
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return HeldCertificate(held.keyPair, certificate)
    }

    private const val NAME_BYTES = 32

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val header = when {
            length < LONG_FORM -> byteArrayOf(tag.toByte(), length.toByte())
            length < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
            else -> byteArrayOf(tag.toByte(), 0x82.toByte(), (length shr 8).toByte(), length.toByte())
        }
        return header + content
    }

    private fun indexOf(whole: ByteArray, part: ByteArray): Int =
        (0..whole.size - part.size).firstOrNull { start -> part.indices.all { whole[start + it] == part[it] } } ?: -1
}
