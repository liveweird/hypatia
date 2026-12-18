package ch.nokillswit.connectors

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import org.slf4j.LoggerFactory

/** Why a certificate was refused, as far as that is told: what a person can act on, and nothing the server wrote. */
enum class CertificateRefusal {
    /**
     * A certificate the server presents, or one that was given to vouch for it, is outside its dates. A certificate of the JVM's own
     * trust is the JDK's business: it checks the dates of what the server sends and none of what it trusts.
     */
    EXPIRED,

    /** The chain is sound, but not for the host this connection is for. */
    OTHER_HOST,

    /** Nobody that is trusted vouches for it. */
    NOT_TRUSTED,

    /** The handshake did not ask for the host name to be checked, so nothing could be said about it: a mistake of ours. */
    NAME_NOT_ASKED,

    OTHER,
}

/** What a person is told of a refusal. A mistake of ours and what is not told stay a failure of TLS. */
fun CertificateRefusal.problem(): ConnectionProblem = when (this) {
    CertificateRefusal.EXPIRED -> ConnectionProblem.CERTIFICATE_EXPIRED
    CertificateRefusal.OTHER_HOST -> ConnectionProblem.CERTIFICATE_OTHER_HOST
    CertificateRefusal.NOT_TRUSTED -> ConnectionProblem.CERTIFICATE_NOT_TRUSTED
    CertificateRefusal.NAME_NOT_ASKED, CertificateRefusal.OTHER -> ConnectionProblem.TLS_FAILED
}

/**
 * A server's certificate was refused by [ServerTrust]. Raised inside the handshake, so a driver carries it in the causes of what it
 * throws, or among the suppressed of it ([certificateRefusal]). It has no cause and no text of the certificate or the host: a driver
 * may print what it holds, and the JDK's own reasons quote the host name and the subject.
 */
class CertificateRefused(val refusal: CertificateRefusal) : CertificateException("The server's certificate was refused: $refusal")

/**
 * Who vouches for a server, for every connection that checks the certificate (`TlsMode.VERIFIED`), whatever the engine and whatever
 * driver: the certificates in [given] and no other, or, when none are given, those the JVM trusts.
 *
 * It is the JDK's own PKIX trust manager underneath, and has to be asked for the host name: the JDK matches the name during the
 * handshake with the rules of HTTPS, but only when the trust manager passes on the socket and the socket asks for it, and a wrapper
 * that forgot either would switch the name check off without a sound. So [manager] refuses every handshake that does not ask, and its
 * calls without a socket, which know no host, always refuse. What the JDK does not do, it does: it checks the dates of what the server
 * presents, and lets a certificate that is given vouch only inside its own dates (the JDK looks at the dates of neither). A trusted
 * authority of the JVM's own, where none is given, is the JDK's business: it checks no date of what it trusts.
 *
 * A host name that the JDK cannot judge at all (an underscore, a trailing dot: not [isJudgedByJdk]) is matched here, after the JDK has
 * proven the path, by [dnsNamesMatch].
 */
class ServerTrust(val given: List<X509Certificate>, private val presented: PresentedChain? = PresentedChain.current()) {
    val manager: X509ExtendedTrustManager = Judge()

    /**
     * Sockets that ask for the host name to be checked during the handshake, over [manager]. Only the layered one is offered: a socket
     * of its own, made from a host and a port, would have to be told apart from the one the driver connected.
     */
    fun socketFactory(): SSLSocketFactory = HostCheckingSocketFactory(
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(manager), null) }.socketFactory,
    )

    private inner class Judge : X509ExtendedTrustManager() {
        private val vouching = given.filter { it.isInDate() }

        /** Every given certificate is outside its dates: nobody vouches, and that is told as what it is. */
        private val noneInDate = given.isNotEmpty() && vouching.isEmpty()
        private val delegate: X509ExtendedTrustManager? = if (noneInDate) null else pkix(vouching)

        /** Over all of [given], asked only to explain a refusal: would one that is out of its dates have vouched. */
        private val withLapsed: X509ExtendedTrustManager? = if (given.isEmpty() || vouching.size == given.size) null else pkix(given)

        private fun X509Certificate.isInDate() = try {
            checkValidity(Date())
            true
        } catch (_: CertificateExpiredException) {
            false
        } catch (_: CertificateNotYetValidException) {
            false
        }

        /** What the JDK throws that is not a [CertificateException] (it does for names it cannot parse) is a refusal, not an escape. */
        @Suppress("TooGenericExceptionCaught") // A failure of any kind to judge a certificate is a refusal of it.
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            try {
                // Before it is judged: a chain that is refused is what an administrator has to see. Inside the try: nothing that
                // goes wrong in recording it may become anything but a refusal.
                presented?.record(chain)
                decide(chain, authType, socket)
            } catch (_: RuntimeException) {
                throw CertificateRefused(CertificateRefusal.OTHER)
            }
        }

        private fun decide(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            val host = hostAsked(socket)
            val presented = chain?.takeIf { it.isNotEmpty() } ?: throw CertificateRefused(CertificateRefusal.OTHER)
            if (!presented[0].isInDate()) throw CertificateRefused(CertificateRefusal.EXPIRED)
            val pkix = delegate ?: throw CertificateRefused(CertificateRefusal.EXPIRED)
            try {
                pkix.checkServerTrusted(presented, authType, socket)
            } catch (first: CertificateException) {
                // The path comes before the name in the JDK: a failure of the path is the whole reason, whatever the name is.
                if (first.hasPathFailure()) throw CertificateRefused(why(presented, authType, first))
                judgeName(pkix, presented, authType, host, first)
            }
        }

        /**
         * The JDK refused and it was not the path. Asked again without the name, to know that the path is sound: then it was the name,
         * which is the JDK's to judge, unless it cannot judge it at all.
         */
        private fun judgeName(
            judge: X509ExtendedTrustManager,
            chain: Array<out X509Certificate>,
            authType: String?,
            host: String,
            first: CertificateException,
        ) {
            try {
                judge.checkServerTrusted(chain, authType)
            } catch (path: CertificateException) {
                throw CertificateRefused(why(chain, authType, path))
            }
            // The JDK says so itself when the name is one it cannot judge: any other refusal is final, whatever the name looks like.
            val leftToUs = first.cause is IllegalArgumentException && !isJudgedByJdk(host)
            if (!leftToUs || !dnsNamesMatch(host) { chain[0].subjectAlternativeNames }) {
                throw CertificateRefused(CertificateRefusal.OTHER_HOST)
            }
        }

        /** The handshake has to ask for the host name, and have one to ask about: that host. */
        private fun hostAsked(socket: Socket?): String {
            val tls = socket as? SSLSocket ?: throw CertificateRefused(CertificateRefusal.NAME_NOT_ASKED)
            val asked = tls.sslParameters.endpointIdentificationAlgorithm.equals(HTTPS, ignoreCase = true)
            val host = tls.handshakeSession?.peerHost
            if (!asked || host.isNullOrEmpty()) throw CertificateRefused(CertificateRefusal.NAME_NOT_ASKED)
            return host
        }

        private fun why(chain: Array<out X509Certificate>, authType: String?, path: CertificateException): CertificateRefusal = when {
            path.isDateFailure() -> CertificateRefusal.EXPIRED
            // One of ours that is outside its dates would have vouched.
            withLapsed.vouchesFor(chain, authType) -> CertificateRefusal.EXPIRED
            path.hasNoPath() -> CertificateRefusal.NOT_TRUSTED
            else -> CertificateRefusal.OTHER
        }

        private fun X509ExtendedTrustManager?.vouchesFor(chain: Array<out X509Certificate>, authType: String?) =
            this != null && try {
                checkServerTrusted(chain, authType)
                true
            } catch (_: CertificateException) {
                false
            }

        /** No socket, no host: nothing here could be told whether the name was checked. */
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            throw CertificateRefused(CertificateRefusal.NAME_NOT_ASKED)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateRefused(CertificateRefusal.NAME_NOT_ASKED)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = notAServer()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = notAServer()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = notAServer()

        private fun notAServer(): Nothing = throw CertificateRefused(CertificateRefusal.OTHER)

        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate?.acceptedIssuers ?: emptyArray()
    }

    private class HostCheckingSocketFactory(private val inner: SSLSocketFactory) : SSLSocketFactory() {
        override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
            val tls = inner.createSocket(socket, host, port, autoClose) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = HTTPS }
            return tls
        }

        override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites

        override fun createSocket(host: String, port: Int): Socket = unsupported()

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

        override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = unsupported()

        private fun unsupported(): Nothing = throw IOException("Only a socket over a connection that is already made is offered")
    }

    companion object {
        /** The host name is matched with the rules of HTTPS: an IP address has to be among the alternative names. */
        private const val HTTPS = "HTTPS"
        private const val MAX_DEPTH = 16
        private const val JVM = "jvm"
        private const val MAX_HAND_OVER = 90_000
        private val URL_SAFE = Base64.getUrlEncoder().withoutPadding()

        /** The JDK's trust manager over [anchors], or over what the JVM trusts when there are none. */
        private fun pkix(anchors: List<X509Certificate>): X509ExtendedTrustManager {
            val store = if (anchors.isEmpty()) null else KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                anchors.forEachIndexed { index, certificate -> setCertificateEntry("c$index", certificate) }
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return factory.trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()
        }

        /** Whether [this] or what caused it is a certificate outside its dates. */
        private fun Throwable.isDateFailure(): Boolean = generateSequence(this) { it.cause }.take(MAX_DEPTH).any {
            it is CertificateExpiredException || it is CertificateNotYetValidException ||
                (it is CertPathValidatorException && it.reason in DATE_REASONS)
        }

        private val NOBODY_VOUCHES = setOf(PKIXReason.NO_TRUST_ANCHOR, CertPathValidatorException.BasicReason.INVALID_SIGNATURE)

        private val DATE_REASONS =
            setOf(CertPathValidatorException.BasicReason.EXPIRED, CertPathValidatorException.BasicReason.NOT_YET_VALID)

        /** Whether the JDK would match [host] itself: an IP address, or a name its matcher for HTTPS does not call illegal. */
        private fun isJudgedByJdk(host: String): Boolean = ':' in host || try {
            SNIHostName(host)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

        /** Whether the JDK's path validation is among the causes: it came before the name was looked at. */
        private fun Throwable.hasPathFailure(): Boolean = generateSequence(this) { it.cause }.take(MAX_DEPTH).any {
            it is CertPathBuilderException || it is CertPathValidatorException
        }

        /**
         * Nobody that is trusted vouches for it: no path to a trusted certificate, or one by name that its signature does not bear out
         * (a server that was set up again has the same subject and another key: the JDK finds the certificate it was given by its
         * name and the signature does not match). Any other reason is not told.
         */
        private fun Throwable.hasNoPath(): Boolean = generateSequence(this) { it.cause }.take(MAX_DEPTH).any {
            it is CertPathBuilderException ||
                (it is CertPathValidatorException && it.reason in NOBODY_VOUCHES)
        }

        /**
         * What a trust manager is told to trust, as text a driver can carry as one string option without it meaning anything to the
         * driver: [JVM] when nobody is given, else the certificates as URL-safe base64 of their DER form, without padding, joined by
         * dots. Nothing but `A-Z a-z 0-9 _ - .`, so no path, no URL and no word such as `file:` or `env:` can be in it.
         */
        fun handOver(certificates: List<X509Certificate>): String =
            if (certificates.isEmpty()) JVM else certificates.joinToString(".") { URL_SAFE.encodeToString(it.encoded) }

        /**
         * The trust that [handOver] wrote. Anything else, absent or empty text included, is refused: a connection that was meant to be
         * given certificates must never end up with the JVM's trust because the text did not arrive.
         */
        fun fromHandOver(text: String?): ServerTrust {
            require(!text.isNullOrEmpty() && text.length <= MAX_HAND_OVER) { "The trusted certificates did not arrive" }
            if (text == JVM) return ServerTrust(emptyList())
            val parts = text.split('.')
            require(parts.size <= MAX_CERTIFICATES) { "The trusted certificates are not what Hypatia wrote" }
            val certificates = parts.map { part ->
                val der = try {
                    Base64.getUrlDecoder().decode(part)
                } catch (_: IllegalArgumentException) {
                    null
                }
                der?.let(::certificateOf)
            }
            require(certificates.none { it == null }) { "The trusted certificates are not what Hypatia wrote" }
            return ServerTrust(certificates.filterNotNull())
        }
    }
}

/**
 * [this], what caused it, and everything suppressed along the way, in that order of nearness. An HTTP client that tries several
 * addresses throws the last attempt's failure and keeps the earlier ones as suppressed, so the reason for a failure may be in any of
 * them. Bounded: what a driver throws can be deep or a loop, and is never trusted to be finite.
 */
internal fun Throwable.related(): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val found = ArrayList<Throwable>()
    val queue = ArrayDeque<Throwable>().apply { add(this@related) }
    while (queue.isNotEmpty() && found.size < MAX_THROWABLES) {
        val next = queue.removeFirst()
        if (!seen.add(next)) continue
        found += next
        next.cause?.let(queue::add)
        queue.addAll(next.suppressed)
    }
    return found
}

/** The refusal of [ServerTrust] among what a driver threw ([related]). Nobody's text is read for it. */
fun Throwable.certificateRefusal(): CertificateRefused? = related().filterIsInstance<CertificateRefused>().firstOrNull()

private val log = LoggerFactory.getLogger(ServerTrust::class.java)

/**
 * What a refusal of [ServerTrust] among what a driver threw comes to for a person, or null where there is none. A handshake that did
 * not ask for the name is a mistake of ours and is logged as one, by its class: nothing of the server is in it.
 */
internal fun Throwable.certificateProblem(): ConnectionProblem? = certificateRefusal()?.refusal?.let { refusal ->
    if (refusal == CertificateRefusal.NAME_NOT_ASKED) {
        log.error("A handshake did not ask for the host name to be checked, and ServerTrust refused it: a mistake in Hypatia's own code")
    }
    refusal.problem()
}

private const val MAX_THROWABLES = 64

/**
 * [ch.nokillswit.catalog.TlsMode.REQUIRED] is "encrypt, do not check": the administrator's choice for a self-signed server. It looks at
 * the chain only to hand it to [presented], which a connection test shows.
 */
internal class UncheckedCertificates(private val presented: PresentedChain? = PresentedChain.current()) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        // Only a note for the connection test: whatever goes wrong in taking it, a connection that accepts everything still does.
        runCatching { presented?.record(chain) }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
