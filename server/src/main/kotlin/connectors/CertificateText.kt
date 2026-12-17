package ch.nokillswit.connectors

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Why text that should hold certificates was refused. The texts are ours and echo nothing of what was given: a private key that was
 * pasted by mistake must not come back in an answer, a log or an audit event.
 */
enum class CertificatesProblem(val text: String) {
    TOO_LONG("trustedCertificates must be at most $MAX_CERTIFICATE_TEXT characters"),
    PRIVATE_KEY("trustedCertificates holds a private key: it was not stored, remove it"),
    NOT_CERTIFICATES("trustedCertificates must hold certificates only"),
    NONE("trustedCertificates holds no certificate"),
    TOO_MANY("trustedCertificates must hold at most $MAX_CERTIFICATES certificates"),
    UNREADABLE("trustedCertificates holds a certificate that cannot be read"),
}

/** Text did not hold certificates Hypatia is willing to keep. [message] is fixed and safe to show. */
class CertificatesRefused(val problem: CertificatesProblem) : RuntimeException(problem.text)

/** What a connection may be told to trust: the most certificates, characters of pasted text, and bytes of one certificate. */
const val MAX_CERTIFICATES = 8
const val MAX_CERTIFICATE_TEXT = 32_768
const val MAX_CERTIFICATE_BYTES = 8 * 1024

private const val BEGIN = "-----BEGIN "
private const val DASHES = "-----"
private const val CERTIFICATE_LABEL = "CERTIFICATE"
private const val END = "-----END CERTIFICATE-----"
private const val PEM_LINE = 64
private const val MAX_NAMES = 50
private const val DNS_NAME = 2
private const val IP_ADDRESS = 7
private const val V3 = 3

/**
 * A block of any kind that holds a key: its label is the only thing looked at, before anything is parsed. No dash in a label, so that a
 * text of many beginnings is read once and not once for each of them.
 */
private val PRIVATE_KEY_BLOCK = Regex("-----BEGIN [^\\r\\n-]*PRIVATE KEY")

/**
 * The certificates in [text], which is what a person pastes: PEM blocks, with anything around them ignored (so that the output of
 * `openssl s_client -showcerts` goes in as it is). Blank text holds none. Text with a block of another kind, a private key above
 * all, or one that is not exactly a certificate, is refused whole, and nothing of it is part of the refusal.
 *
 * The text is only ever read as text: a path, a URL or a word such as `file:` or `env:` is not a block and so is not a certificate.
 * Each body is decoded strictly and has to be what it parses to, so what is kept is what the certificate says, byte for byte.
 */
fun readCertificates(text: String): List<X509Certificate> {
    if (text.length > MAX_CERTIFICATE_TEXT) throw CertificatesRefused(CertificatesProblem.TOO_LONG)
    if (PRIVATE_KEY_BLOCK.containsMatchIn(text)) throw CertificatesRefused(CertificatesProblem.PRIVATE_KEY)
    if (text.isBlank()) return emptyList()
    val found = LinkedHashMap<String, X509Certificate>()
    var from = 0
    while (true) {
        val begin = text.indexOf(BEGIN, from)
        if (begin < 0) break
        val labelStart = begin + BEGIN.length
        val labelEnd = text.indexOf(DASHES, labelStart)
        if (labelEnd < 0) throw CertificatesRefused(CertificatesProblem.UNREADABLE)
        if (text.substring(labelStart, labelEnd) != CERTIFICATE_LABEL) throw CertificatesRefused(CertificatesProblem.NOT_CERTIFICATES)
        val bodyStart = labelEnd + DASHES.length
        val end = text.indexOf(END, bodyStart)
        if (end < 0) throw CertificatesRefused(CertificatesProblem.UNREADABLE)
        val certificate = parseCertificate(text.substring(bodyStart, end))
        found.putIfAbsent(certificate.sha256(), certificate)
        if (found.size > MAX_CERTIFICATES) throw CertificatesRefused(CertificatesProblem.TOO_MANY)
        from = end + END.length
    }
    if (found.isEmpty()) throw CertificatesRefused(CertificatesProblem.NONE)
    val read = found.values.toList()
    // What is kept is [writeCertificates], in lines of 64 characters, which is longer than the same certificates pasted in one line: what
    // was read has to be what can be read again.
    if (writeCertificates(read).orEmpty().length > MAX_CERTIFICATE_TEXT) throw CertificatesRefused(CertificatesProblem.TOO_LONG)
    return read
}

/** One block's body: base64 with line breaks, and nothing else. */
private fun parseCertificate(body: String): X509Certificate {
    val der = try {
        Base64.getDecoder().decode(body.filterNot(Char::isWhitespace))
    } catch (_: IllegalArgumentException) {
        throw CertificatesRefused(CertificatesProblem.UNREADABLE)
    }
    return certificateOf(der) ?: throw CertificatesRefused(CertificatesProblem.UNREADABLE)
}

/** The certificate that [der] is exactly, or null: bytes after it, or a form that would be written differently, are not one. */
@Suppress("TooGenericExceptionCaught") // What the JDK's parser trips over (a key without bytes) is no certificate.
internal fun certificateOf(der: ByteArray): X509Certificate? {
    if (der.isEmpty() || der.size > MAX_CERTIFICATE_BYTES) return null
    val certificate = try {
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
    } catch (_: CertificateException) {
        null
    } catch (_: RuntimeException) {
        null
    }
    return certificate?.takeIf { it.encoded.contentEquals(der) }
}

/** [certificates] as Hypatia stores them: PEM in one canonical shape and in their order. Null for none. */
fun writeCertificates(certificates: List<X509Certificate>): String? {
    if (certificates.isEmpty()) return null
    val lines = Base64.getMimeEncoder(PEM_LINE, "\n".toByteArray())
    return certificates.joinToString("") { "$BEGIN$CERTIFICATE_LABEL$DASHES\n${lines.encodeToString(it.encoded)}\n$END\n" }
}

/** SHA-256 of the certificate's DER form in lower case without colons, as `openssl x509 -fingerprint -sha256` prints it. */
fun X509Certificate.sha256(): String = MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }

/** The DNS names and IP addresses among the alternative names, at most 50 of them. */
@Suppress("TooGenericExceptionCaught") // See below: whatever the JDK throws about names that cannot be read, they are no names.
fun X509Certificate.names(): List<String> {
    // The names are only shown. The JDK throws a plain RuntimeException for an address it cannot parse: no names, then.
    val alternatives = try {
        subjectAlternativeNames.orEmpty()
    } catch (_: CertificateException) {
        emptyList()
    } catch (_: RuntimeException) {
        emptyList()
    }
    return alternatives.filter { it.size == 2 && it[0] in setOf(DNS_NAME, IP_ADDRESS) }.mapNotNull { it[1] as? String }.take(MAX_NAMES)
}

/** May sign other certificates. One older than version 3 cannot say that it may not, and the JDK lets it when it is trusted. */
fun X509Certificate.isAuthority(): Boolean = basicConstraints >= 0 || version < V3

/** Signed with its own key. */
fun X509Certificate.isSelfSigned(): Boolean =
    subjectX500Principal == issuerX500Principal && runCatching { verify(publicKey) }.isSuccess
