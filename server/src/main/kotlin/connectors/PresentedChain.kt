package ch.nokillswit.connectors

import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference

/** The most certificates of one chain that are kept: the JDK itself refuses a longer one (`jdk.tls.maxCertificateChainLength`: 10). */
private const val MAX_PRESENTED = 10

/**
 * The certificate chain a server presented in a handshake, as the trust manager saw it. A connection test shows it to an administrator
 * (who compares it with what they expect and may trust it), whatever the handshake came to: a refused chain is exactly what they need.
 * It is only ever recorded: nothing here judges it, and nothing of it is sent to the server or kept.
 *
 * How it gets from the handshake to the test: a trust manager is made on the thread that connects (a driver builds its factory or
 * plugin there, and the handshake follows on that thread), where [current] says who is listening. The trust manager keeps the sink it
 * found at construction and writes to it from whichever thread the handshake runs on. A connection made with nobody listening records
 * nothing, which is every import.
 */
class PresentedChain {
    private val seen = AtomicReference(Seen(emptyList(), leftOut = false))

    /** What the last handshake presented, as far as it can be shown; [leftOut] says that something of it could not be. */
    private class Seen(val certificates: List<X509Certificate>, val leftOut: Boolean)

    /**
     * The last handshake's chain wins (a client that tries several addresses has made several). Only a certificate that Hypatia would
     * be willing to keep can be offered to be trusted, so a larger one is left out, and said to be. **A server's own certificate that is
     * left out leaves nothing**: the intermediate behind it would look like the server's own, and an administrator would be offered it.
     */
    fun record(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) return
        val kept = chain.take(MAX_PRESENTED).filter { it.fitsToBeTrusted() }
        val whole = kept.size == chain.size
        seen.set(if (chain[0] !in kept) Seen(emptyList(), leftOut = true) else Seen(kept, leftOut = !whole))
    }

    // One that cannot even be encoded is no certificate to offer, and must not turn a handshake into a failure.
    private fun X509Certificate.fitsToBeTrusted(): Boolean = runCatching { encoded.size <= MAX_CERTIFICATE_BYTES }.getOrDefault(false)

    fun certificates(): List<X509Certificate> = seen.get().certificates

    /** Something the server presented is not in [certificates]: too many of them, or one too large to be trusted. */
    fun leftOut(): Boolean = seen.get().leftOut

    companion object {
        private val listening = ThreadLocal<PresentedChain?>()

        /** Who listens on this thread, null for nobody. */
        fun current(): PresentedChain? = listening.get()

        /** Runs [block] with [chain] listening on this thread, and nobody afterwards (whoever listened before does again). */
        fun <T> listeningTo(chain: PresentedChain, block: () -> T): T {
            val before = listening.get()
            listening.set(chain)
            try {
                return block()
            } finally {
                if (before == null) listening.remove() else listening.set(before)
            }
        }
    }
}
