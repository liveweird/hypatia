package ch.nokillswit

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** Certificates for the tests of who vouches for a server. They are made now, and `valid` says what their dates are relative to it. */
object TestCertificates {
    const val DAY = 86_400_000L

    private fun now() = System.currentTimeMillis()

    /** Dates that have passed. */
    fun expired(): LongRange = (now() - 3 * DAY)..(now() - DAY)

    /** Dates that have not come. */
    fun notYet(): LongRange = (now() + DAY)..(now() + 3 * DAY)

    fun valid(): LongRange = (now() - DAY)..(now() + 30 * DAY)

    /** An authority that may sign one authority below it, which is what a root with an intermediate is. */
    fun authority(name: String = "test authority", dates: LongRange = valid(), issuer: HeldCertificate? = null): HeldCertificate =
        HeldCertificate.Builder().commonName(name).certificateAuthority(if (issuer == null) 1 else 0)
            .validityInterval(dates.first, dates.last).apply { issuer?.let { signedBy(it) } }.build()

    /** A server's own certificate for [names] (the first is also its common name), signed by [issuer] or by itself. */
    fun server(vararg names: String, issuer: HeldCertificate? = null, dates: LongRange = valid(), subject: String? = names.firstOrNull()) =
        HeldCertificate.Builder().apply {
            subject?.let { commonName(it) }
            names.forEach { addSubjectAlternativeName(it) }
            validityInterval(dates.first, dates.last)
            issuer?.let { signedBy(it) }
        }.build()

    /** What a server that has [leaf] says in its handshake, [chain] being what it sends behind it. */
    fun serving(leaf: HeldCertificate, vararg chain: HeldCertificate): SSLContext =
        HandshakeCertificates.Builder().heldCertificate(leaf, *chain.map { it.certificate }.toTypedArray()).build().sslContext()
}

private const val STORE_PASSWORD = "changeit"

/**
 * Makes the JVM trust [authorities] until the result is closed, for a test that has to suspend meanwhile (use it with `use { }`). A
 * system property is shared by everything in the process, and tests of one fork run one after another. What the
 * properties were is what they are again afterwards.
 */
fun jvmTrusting(vararg authorities: X509Certificate): AutoCloseable {
    val store = Files.createTempFile("trust", ".p12")
    KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        authorities.forEachIndexed { index, certificate -> setCertificateEntry("c$index", certificate) }
        Files.newOutputStream(store).use { store(it, STORE_PASSWORD.toCharArray()) }
    }
    val properties = mapOf("javax.net.ssl.trustStore" to store.toString(), "javax.net.ssl.trustStorePassword" to STORE_PASSWORD)
    val earlier = properties.keys.associateWith { System.getProperty(it) }
    properties.forEach(System::setProperty)
    return AutoCloseable {
        // What was there before, not nothing: a test that already set the trust of the JVM, or a block inside a block, gets it back.
        earlier.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
        Files.delete(store)
    }
}

/** Runs [block] in a JVM that trusts [authorities] and, as far as the test goes, nobody else it would not have trusted before. */
fun <T> withJvmTrust(vararg authorities: X509Certificate, block: () -> T): T = jvmTrusting(*authorities).use { block() }

/**
 * A server that does TLS with the certificate of [context] and records, for each connection, what arrived before TLS and inside it:
 * the canary of a test that says no credential was sent to a server whose certificate was refused. [speaksPostgres] answers the
 * request for TLS the way PostgreSQL does (`S`, after eight bytes); otherwise the handshake starts at once.
 */
class FakeTlsServer(
    private val context: SSLContext,
    private val speaksPostgres: Boolean = false,
    address: String = "127.0.0.1",
) : AutoCloseable {
    /** What one connection came to. */
    class Outcome(val beforeTls: ByteArray, val handshaken: Boolean, val insideTls: ByteArray)

    private val listener = ServerSocket(0, BACKLOG, InetAddress.getByName(address))
    private val outcomes = LinkedBlockingQueue<Outcome>()

    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val client = try {
                    listener.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { client.use { outcomes += serve(it) } }
            }
        }
    }

    /** The next connection that is over, waited for with a bound so that a regression fails and does not hang. */
    fun next(): Outcome = outcomes.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: error("No connection came to an end in $WAIT_SECONDS seconds")

    /** No connection was left unseen: everything that came was looked at. */
    fun unseen(): Int = outcomes.size

    private fun serve(socket: Socket): Outcome {
        socket.soTimeout = READ_MILLIS
        var before = ByteArray(0)
        return try {
            if (speaksPostgres) {
                before = socket.getInputStream().readNBytes(SSL_REQUEST_BYTES)
                socket.getOutputStream().write('S'.code)
                socket.getOutputStream().flush()
            }
            val tls = context.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            val inside = ByteArrayOutputStream()
            try {
                if (speaksPostgres) {
                    // The startup message, which holds the user's name: its length first, and then the server has seen enough.
                    val input = DataInputStream(tls.inputStream)
                    val length = input.readInt()
                    inside.write(input.readNBytes((length - Int.SIZE_BYTES).coerceIn(0, MAX_STARTUP)))
                } else {
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val read = tls.inputStream.read(buffer)
                        if (read < 0) break
                        inside.write(buffer, 0, read)
                    }
                }
            } catch (_: IOException) {
                // The client went away, which is what it does when it has had enough.
            }
            Outcome(before, true, inside.toByteArray())
        } catch (_: IOException) {
            Outcome(before, false, ByteArray(0))
        }
    }

    override fun close() = listener.close()

    private companion object {
        const val BACKLOG = 50
        const val WAIT_SECONDS = 30L
        const val READ_MILLIS = 20_000
        const val SSL_REQUEST_BYTES = 8
        const val BUFFER = 4096
        const val MAX_STARTUP = 64 * 1024
    }
}
