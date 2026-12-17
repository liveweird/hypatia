package ch.nokillswit

import ch.nokillswit.connectors.CertificateRefusal
import ch.nokillswit.connectors.CertificateRefused
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.PostgresTrustFactory
import ch.nokillswit.connectors.ServerTrust
import ch.nokillswit.connectors.certificateProblem
import ch.nokillswit.connectors.certificateRefusal
import ch.nokillswit.connectors.dnsNamesMatch
import java.io.IOException
import java.net.ConnectException
import java.net.Socket
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/**
 * [ServerTrust] with real handshakes over loopback, so that what is pinned is what the JDK does with it: the name, the dates and the
 * path. Hostile cases first. Every acceptance of a certificate the JDK would take by itself has its control, so that a JDK that
 * changes is seen here and not in a connection.
 */
class ServerTrustTest {
    private val host = "db.internal"

    /** What a handshake came to for the client. */
    private sealed interface Verdict {
        data object Accepted : Verdict

        class Refused(val why: CertificateRefusal) : Verdict

        /** It failed, and not by the doing of [ServerTrust]. */
        class Failed(val type: String) : Verdict
    }

    private fun Verdict.isRefusedAs(expected: CertificateRefusal) = this is Verdict.Refused && why == expected

    /** The client side of a handshake with a server that presents [leaf] (and [chain] behind it), asking for the name of [claimed]. */
    private fun handshake(
        leaf: HeldCertificate,
        vararg chain: HeldCertificate,
        trust: ServerTrust,
        claimed: String? = host,
    ): Verdict = FakeTlsServer(TestCertificates.serving(leaf, *chain)).use { server ->
        Socket("127.0.0.1", server.port).use { raw ->
            raw.soTimeout = TIMEOUT_MILLIS
            val failure = try {
                (trust.socketFactory().createSocket(raw, claimed, server.port, true) as SSLSocket).startHandshake()
                null
            } catch (e: IOException) {
                e
            }
            when {
                failure == null -> Verdict.Accepted
                else -> failure.certificateRefusal()?.let { Verdict.Refused(it.refusal) } ?: Verdict.Failed(failure.javaClass.simpleName)
            }
        }
    }

    private fun trusting(vararg given: HeldCertificate) = ServerTrust(given.map { it.certificate })

    /** The JDK's own trust over [given] alone, which asks for no name and looks at no date of what it trusts: the control. */
    private fun plainJdkAccepts(leaf: HeldCertificate, vararg chain: HeldCertificate, given: HeldCertificate): Boolean =
        FakeTlsServer(TestCertificates.serving(leaf, *chain)).use { server ->
            val client = HandshakeCertificates.Builder().addTrustedCertificate(given.certificate).build()
            Socket("127.0.0.1", server.port).use { raw ->
                raw.soTimeout = TIMEOUT_MILLIS
                try {
                    (client.sslSocketFactory().createSocket(raw, host, server.port, true) as SSLSocket).startHandshake()
                    true
                } catch (_: IOException) {
                    false
                }
            }
        }

    // ---- hostile ----

    @Test
    fun `a handshake that does not ask for the name is refused, whoever vouches`() {
        val root = TestCertificates.authority()
        val leaf = TestCertificates.server(host, issuer = root)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trusting(root).manager), null) }
        FakeTlsServer(TestCertificates.serving(leaf)).use { server ->
            Socket("127.0.0.1", server.port).use { raw ->
                raw.soTimeout = TIMEOUT_MILLIS
                // The socket of the context as it is: it asks for no check of the name.
                val failure = assertFailsWith<IOException> {
                    (context.socketFactory.createSocket(raw, host, server.port, true) as SSLSocket).startHandshake()
                }
                assertEquals(CertificateRefusal.NAME_NOT_ASKED, failure.certificateRefusal()?.refusal)
            }
        }
    }

    @Test
    fun `a handshake that was given no host is judged by the address it is connected to, never by no name`() {
        val root = TestCertificates.authority()
        // The JDK fills in the address of the socket, so the name is still matched: with what the certificate says of it.
        val forTheName = TestCertificates.server(host, issuer = root)
        val forTheAddress = TestCertificates.server("127.0.0.1", issuer = root)
        assertTrue(handshake(forTheName, trust = trusting(root), claimed = null).isRefusedAs(CertificateRefusal.OTHER_HOST))
        assertEquals(Verdict.Accepted, handshake(forTheAddress, trust = trusting(root), claimed = null))
    }

    @Test
    fun `the calls that know no socket refuse, so that a name is never skipped by asking another way`() {
        val root = TestCertificates.authority()
        val chain = arrayOf(TestCertificates.server(host, issuer = root).certificate)
        val manager = trusting(root).manager
        val engine = SSLContext.getDefault().createSSLEngine()

        val refusals = listOf(
            assertFailsWith<CertificateRefused> { manager.checkServerTrusted(chain, "ECDHE_ECDSA") },
            assertFailsWith<CertificateRefused> { manager.checkServerTrusted(chain, "ECDHE_ECDSA", engine) },
            assertFailsWith<CertificateRefused> { manager.checkServerTrusted(chain, "ECDHE_ECDSA", null as Socket?) },
            assertFailsWith<CertificateRefused> { manager.checkClientTrusted(chain, "ECDHE_ECDSA") },
            assertFailsWith<CertificateRefused> { manager.checkClientTrusted(chain, "ECDHE_ECDSA", engine) },
            assertFailsWith<CertificateRefused> { manager.checkClientTrusted(chain, "ECDHE_ECDSA", null as Socket?) },
        )
        assertEquals(setOf(CertificateRefusal.NAME_NOT_ASKED, CertificateRefusal.OTHER), refusals.map { it.refusal }.toSet())
    }

    @Test
    fun `a certificate of a trusted authority for another name is refused as another name`() {
        val root = TestCertificates.authority()
        val elsewhere = TestCertificates.server("other.internal", issuer = root)
        assertTrue(handshake(elsewhere, trust = trusting(root)).isRefusedAs(CertificateRefusal.OTHER_HOST))
        // The control: it is the name alone. The same certificate is taken for the name it carries.
        assertEquals(Verdict.Accepted, handshake(elsewhere, trust = trusting(root), claimed = "other.internal"))
    }

    @Test
    fun `an IP address has to be among the alternative names and a common name does not count`() {
        val root = TestCertificates.authority()
        val onlyCommonName = TestCertificates.server(issuer = root, subject = "127.0.0.1")
        val named = TestCertificates.server("127.0.0.1", issuer = root)
        assertTrue(handshake(onlyCommonName, trust = trusting(root), claimed = "127.0.0.1").isRefusedAs(CertificateRefusal.OTHER_HOST))
        assertEquals(Verdict.Accepted, handshake(named, trust = trusting(root), claimed = "127.0.0.1"))
    }

    @Test
    fun `a certificate of another authority is one nobody vouches for`() {
        val root = TestCertificates.authority()
        val another = TestCertificates.authority("another authority")
        val leaf = TestCertificates.server(host, issuer = another)
        assertTrue(handshake(leaf, trust = trusting(root)).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
    }

    @Test
    fun `an authority is not enough when the server leaves out the intermediate, and is when it is given too`() {
        val root = TestCertificates.authority()
        val intermediate = TestCertificates.authority("intermediate", issuer = root)
        val leaf = TestCertificates.server(host, issuer = intermediate)
        assertTrue(handshake(leaf, trust = trusting(root)).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
        assertEquals(Verdict.Accepted, handshake(leaf, intermediate, trust = trusting(root)))
        assertEquals(Verdict.Accepted, handshake(leaf, trust = trusting(root, intermediate)))
    }

    @Test
    fun `a server certificate that ran out is refused as expired, and one that is not valid yet too`() {
        val root = TestCertificates.authority()
        assertTrue(handshake(TestCertificates.server(host, issuer = root, dates = TestCertificates.expired()), trust = trusting(root))
            .isRefusedAs(CertificateRefusal.EXPIRED))
        assertTrue(handshake(TestCertificates.server(host, issuer = root, dates = TestCertificates.notYet()), trust = trusting(root))
            .isRefusedAs(CertificateRefusal.EXPIRED))
        // Alone, with nobody to vouch but itself, the same.
        val selfSigned = TestCertificates.server(host, dates = TestCertificates.expired())
        assertTrue(handshake(selfSigned, trust = trusting(selfSigned)).isRefusedAs(CertificateRefusal.EXPIRED))
    }

    @Test
    fun `a self-signed server certificate that was given and ran out vouches for nobody, though the JDK would take it`() {
        val expired = TestCertificates.server(host, dates = TestCertificates.expired())
        val notYet = TestCertificates.server(host, dates = TestCertificates.notYet())
        for (certificate in listOf(expired, notYet)) {
            assertTrue(plainJdkAccepts(certificate, given = certificate), "the JDK checks the dates of what it trusts: ours is not needed")
            assertTrue(handshake(certificate, trust = trusting(certificate)).isRefusedAs(CertificateRefusal.EXPIRED))
        }
    }

    @Test
    fun `a server certificate that ran out is refused when the JVM itself trusts it, though the JDK would take it`() {
        val expired = TestCertificates.server(host, dates = TestCertificates.expired())
        withJvmTrust(expired.certificate) {
            assertTrue(handshake(expired, trust = ServerTrust(emptyList())).isRefusedAs(CertificateRefusal.EXPIRED))
        }
        val inDate = TestCertificates.server(host)
        withJvmTrust(inDate.certificate) { assertEquals(Verdict.Accepted, handshake(inDate, trust = ServerTrust(emptyList()))) }
    }

    @Test
    fun `an authority that was given and ran out vouches for nobody, though the JDK would take it`() {
        val expired = TestCertificates.authority("old authority", dates = TestCertificates.expired())
        // Signed in the days the authority was valid: the leaf is valid now, the authority that vouches for it is not.
        val leaf = TestCertificates.server(host, issuer = expired)
        assertTrue(plainJdkAccepts(leaf, given = expired), "the JDK checks no dates of an authority it trusts: ours is needed")
        assertTrue(handshake(leaf, trust = trusting(expired)).isRefusedAs(CertificateRefusal.EXPIRED))
    }

    @Test
    fun `when everything given is out of its dates, that is what is said`() {
        val old = TestCertificates.authority("old", dates = TestCertificates.expired())
        val later = TestCertificates.authority("later", dates = TestCertificates.notYet())
        val leaf = TestCertificates.server(host, issuer = TestCertificates.authority("a third"))
        assertTrue(handshake(leaf, trust = trusting(old, later)).isRefusedAs(CertificateRefusal.EXPIRED))
    }

    @Test
    fun `one authority in its dates still vouches, beside one that ran out`() {
        val old = TestCertificates.authority("old", dates = TestCertificates.expired())
        val current = TestCertificates.authority("current")
        val signedByCurrent = TestCertificates.server(host, issuer = current)
        val signedByOld = TestCertificates.server(host, issuer = old)
        val stranger = TestCertificates.server(host, issuer = TestCertificates.authority("stranger"))
        assertEquals(Verdict.Accepted, handshake(signedByCurrent, trust = trusting(old, current)))
        assertTrue(handshake(signedByOld, trust = trusting(old, current)).isRefusedAs(CertificateRefusal.EXPIRED))
        assertTrue(handshake(stranger, trust = trusting(old, current)).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
    }

    @Test
    fun `only what was given vouches, the JVM's own trust does not count beside it`() {
        val root = TestCertificates.authority()
        val someoneElse = TestCertificates.authority("someone else")
        val leaf = TestCertificates.server(host, issuer = root)
        withJvmTrust(root.certificate) {
            assertEquals(Verdict.Accepted, handshake(leaf, trust = ServerTrust(emptyList())))
            assertTrue(handshake(leaf, trust = trusting(someoneElse)).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
        }
    }

    @Test
    fun `a JVM that trusts nobody lets no certificate in`() {
        val root = TestCertificates.authority()
        val leaf = TestCertificates.server(host, issuer = root)
        // The JDK's own manager fails with an error of its own over no anchors at all; that it does not accept is what counts.
        withJvmTrust { assertTrue(handshake(leaf, trust = ServerTrust(emptyList())) !is Verdict.Accepted) }
    }

    @Test
    fun `a failure that only the algorithm constraints of the JDK cause is not another host`() {
        val root = WeakSignatureCertificates.rsaAuthority()
        val weak = WeakSignatureCertificates.serverSignedWithSha224(root, host)
        // The control: the same authority, the same name, signed the usual way.
        val usual = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).rsa2048().signedBy(root).build()
        assertEquals(Verdict.Accepted, handshake(usual, trust = trusting(root)))
        // The JDK refuses it for its path, and the name was never in question: whatever it is, it is not the host.
        val verdict = handshake(weak, trust = trusting(root))
        assertTrue(verdict.isRefusedAs(CertificateRefusal.OTHER), "$verdict")
    }

    @Test
    fun `a self-signed certificate that is not the one that was given is nobody's, though its subject is the same`() {
        // A server that was set up again: the same subject and the same name, and another key.
        val given = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).build()
        val regenerated = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).build()
        assertEquals(Verdict.Accepted, handshake(given, trust = trusting(given)))
        assertTrue(handshake(regenerated, trust = trusting(given)).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
        // An authority set up again, with the same subject, is the same kind of stranger.
        val root = TestCertificates.authority()
        val rootAgain = TestCertificates.authority()
        assertTrue(handshake(TestCertificates.server(host, issuer = rootAgain), trust = trusting(root))
            .isRefusedAs(CertificateRefusal.NOT_TRUSTED))
    }

    @Test
    fun `a certificate whose names cannot be read is refused, whatever the JDK throws about them`() {
        val odd = WeakSignatureCertificates.selfSignedWithUnparseableAddress()
        assertFailsWith<RuntimeException> { odd.certificate.subjectAlternativeNames }
        // The JDK throws it for a name it judges itself, and our own match of a name it does not judge reads the same names.
        for (claimed in listOf(host, "my_db")) {
            val verdict = handshake(odd, trust = trusting(odd), claimed = claimed)
            assertTrue(verdict is Verdict.Refused, "$claimed: $verdict")
        }
    }

    @Test
    fun `the trust of the JVM that a test set is the trust that is there again afterwards`() {
        val key = "javax.net.ssl.trustStore"
        val before = System.getProperty(key)
        withJvmTrust(TestCertificates.authority().certificate) {
            val outer = System.getProperty(key)
            assertNotNull(outer)
            withJvmTrust(TestCertificates.authority().certificate) { assertTrue(System.getProperty(key) != outer) }
            assertEquals(outer, System.getProperty(key), "the inner block took the trust of the outer one away")
        }
        assertEquals(before, System.getProperty(key))
    }

    // ---- a host name that the JDK cannot judge ----

    /** What `ServerTrust` is asked by a host such as `my_db`: the JDK calls the name illegal, and the path is proven first. */
    @Test
    fun `a host with an underscore is matched by the DNS alternative names, once the path is proven`() {
        val root = TestCertificates.authority()
        fun serving(names: List<String>) = TestCertificates.server(*names.toTypedArray(), issuer = root)
        val accepted = listOf(
            "my_db" to listOf("my_db"),
            "MY_DB" to listOf("my_db"),
            "my_db" to listOf("other", "MY_DB"),
            "my_db.internal" to listOf("my_db.internal"),
            "my_db.db.internal" to listOf("*.db.internal"),
            "localhost." to listOf("localhost"),
        )
        for ((claimed, names) in accepted) {
            assertEquals(Verdict.Accepted, handshake(serving(names), trust = trusting(root), claimed = claimed), "$claimed $names")
        }
        val refused = listOf(
            "my_db" to listOf("other_db"),
            "my_db" to listOf("my_db.internal"),
            "my_db.internal" to listOf("my_db"),
            "my_db.internal" to listOf("*.internal"),
            "my_db.internal" to listOf("my*.internal"),
            "my_db.internal" to listOf("*"),
            "a.my_db.db.internal" to listOf("*.db.internal"),
            "my_db.db.internal" to listOf("*.internal"),
            "localhost." to listOf("other"),
        )
        for ((claimed, names) in refused) {
            val verdict = handshake(serving(names), trust = trusting(root), claimed = claimed)
            assertTrue(verdict.isRefusedAs(CertificateRefusal.OTHER_HOST), "$claimed $names")
        }
    }

    @Test
    fun `the common name never names a host with an underscore`() {
        val root = TestCertificates.authority()
        val onlyCommonName = TestCertificates.server(issuer = root, subject = "my_db")
        assertTrue(handshake(onlyCommonName, trust = trusting(root), claimed = "my_db").isRefusedAs(CertificateRefusal.OTHER_HOST))
        // A common name and a name that is not the host: the alternative names are all there is.
        val elsewhere = TestCertificates.server("other_db", issuer = root, subject = "my_db")
        assertTrue(handshake(elsewhere, trust = trusting(root), claimed = "my_db").isRefusedAs(CertificateRefusal.OTHER_HOST))
    }

    @Test
    fun `a host with an underscore is matched after the path and not instead of it`() {
        val root = TestCertificates.authority()
        val another = TestCertificates.authority("another authority")
        val trust = trusting(root)
        assertTrue(handshake(TestCertificates.server("my_db", issuer = another), trust = trust, claimed = "my_db")
            .isRefusedAs(CertificateRefusal.NOT_TRUSTED))
        val expired = TestCertificates.server("my_db", issuer = root, dates = TestCertificates.expired())
        assertTrue(handshake(expired, trust = trust, claimed = "my_db").isRefusedAs(CertificateRefusal.EXPIRED))
        assertEquals(Verdict.Accepted, handshake(TestCertificates.server("my_db", issuer = root), trust = trust, claimed = "my_db"))
    }

    @Test
    fun `a host with a NUL, a control character or a letter that is not ASCII is nobody's`() {
        val root = TestCertificates.authority()
        val leaf = TestCertificates.server("my_db", "my_db.evil.example", issuer = root)
        val claims = listOf("my_db\u0000.evil.example", "my\u0000db", "my_db\n", "my_db ", "my_d\u00e9", "\u0001my_db", "my_db..x")
        for (claimed in claims) {
            val verdict = handshake(leaf, trust = trusting(root), claimed = claimed)
            assertTrue(verdict !is Verdict.Accepted, "accepted: ${claimed.map { it.code }}")
        }
    }

    @Test
    fun `a name the JDK matches is the JDK's, whatever the alternative names say beside it`() {
        val root = TestCertificates.authority()
        val wrong = TestCertificates.server("my_db", issuer = root)
        assertTrue(handshake(wrong, trust = trusting(root), claimed = "my-db").isRefusedAs(CertificateRefusal.OTHER_HOST))
        // The JDK takes a common name alone for a host name, which is why the second check of OkHttp, after it, stays on.
        val onlyCommonName = TestCertificates.server(issuer = root, subject = host)
        assertEquals(Verdict.Accepted, handshake(onlyCommonName, trust = trusting(root)))
    }

    @Test
    fun `the DNS names are read strictly`() {
        fun names(vararg n: String): () -> Collection<List<*>> = { n.map { listOf(2, it) } }
        assertTrue(dnsNamesMatch("my_db", names("my_db")))
        assertTrue(dnsNamesMatch("My_Db.", names("MY_DB")))
        assertTrue(dnsNamesMatch("x_y.db.internal", names("*.db.internal")))
        assertFalse(dnsNamesMatch("db.internal", names("*.db.internal")))
        assertFalse(dnsNamesMatch("a.b.db.internal", names("*.db.internal")))
        assertFalse(dnsNamesMatch("a_b.internal", names("*.internal")))
        assertFalse(dnsNamesMatch("a_b.com", names("*.com", "*", "*.", "a_*.com", "*_b.com", "a_b.*.com", "**.a.com")))
        assertFalse(dnsNamesMatch("a_b.db.internal", names("*.*.internal", "*b.db.internal", "*.db.*")))
        // Only a DNS name is a name.
        assertFalse(dnsNamesMatch("my_db", { listOf(listOf(7, "my_db")) }))
        assertFalse(dnsNamesMatch("my_db", { listOf(listOf(2, 5), listOf(2), emptyList<Any>(), listOf("my_db", 2)) }))
        assertFalse(dnsNamesMatch("my_db", { null }))
        assertFalse(dnsNamesMatch("my_db", { emptyList() }))
        // Anything that goes wrong reading the names is a refusal, of whatever kind.
        assertFalse(dnsNamesMatch("my_db") { throw CertificateParsingException("unreadable") })
        assertFalse(dnsNamesMatch("my_db") { throw IllegalStateException("IPAddress cannot be parsed") })
        val notNames = listOf(
            "", ".", "..", "my_db..x", ".my_db", "my_db\u0000", "my db", "my_d\u00e9", "my\tdb", "-my_db", "my_db-.x", "a".repeat(64),
            "a.".repeat(130), "*.db", "my_db/x", "my_db:1",
        )
        for (host in notNames) {
            assertFalse(dnsNamesMatch(host, names(host, "*.db.internal", "*.x")), "accepted: ${host.map { it.code }}")
        }
    }

    // ---- what is accepted ----

    @Test
    fun `an authority, a self-signed server certificate, a certificate of an authority alone and an intermediate alone vouch`() {
        val root = TestCertificates.authority()
        val intermediate = TestCertificates.authority("intermediate", issuer = root)
        val signed = TestCertificates.server(host, issuer = intermediate)
        assertEquals(Verdict.Accepted, handshake(signed, intermediate, trust = trusting(root)))
        assertEquals(Verdict.Accepted, handshake(signed, trust = trusting(intermediate)))
        assertEquals(Verdict.Accepted, handshake(signed, trust = trusting(signed)))
        val selfSigned = TestCertificates.server(host)
        assertEquals(Verdict.Accepted, handshake(selfSigned, trust = trusting(selfSigned)))
    }

    @Test
    fun `a certificate that is given and is no authority vouches for itself and for no other`() {
        val root = TestCertificates.authority()
        val given = TestCertificates.server(host, issuer = root)
        val forged = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).signedBy(given).build()
        assertEquals(Verdict.Accepted, handshake(given, trust = trusting(given)))
        assertTrue(handshake(forged, given, trust = trusting(given)) is Verdict.Refused, "it signed another certificate")
        assertTrue(handshake(forged, trust = trusting(given)) is Verdict.Refused, "it signed another certificate")
    }

    @Test
    fun `an old and a new authority side by side, as in a rotation, each vouch for what it signed`() {
        val old = TestCertificates.authority("old")
        val new = TestCertificates.authority("new")
        val trust = trusting(old, new)
        assertEquals(Verdict.Accepted, handshake(TestCertificates.server(host, issuer = old), trust = trust))
        assertEquals(Verdict.Accepted, handshake(TestCertificates.server(host, issuer = new), trust = trust))
    }

    @Test
    fun `none given is the JVM's trust, and that is a refusal for one it does not hold`() {
        val root = TestCertificates.authority()
        val leaf = TestCertificates.server(host, issuer = root)
        assertTrue(handshake(leaf, trust = ServerTrust(emptyList())).isRefusedAs(CertificateRefusal.NOT_TRUSTED))
        withJvmTrust(root.certificate) { assertEquals(Verdict.Accepted, handshake(leaf, trust = ServerTrust(emptyList()))) }
    }

    // ---- the text a driver is given ----

    @Test
    fun `eight certificates go over as text and come back, and the text is nothing a driver could open`() {
        val certificates = List(8) { TestCertificates.authority("authority $it").certificate }
        val text = ServerTrust.handOver(certificates)
        assertTrue(Regex("[A-Za-z0-9_.-]+").matches(text), "the text has characters that mean something to a driver")
        assertEquals(certificates, handedBack(text))
        assertEquals("jvm", ServerTrust.handOver(emptyList()))
        assertEquals(emptyList(), handedBack("jvm"))
    }

    private fun handedBack(text: String): List<X509Certificate> = ServerTrust.fromHandOver(text).given

    @Test
    fun `text that is not what Hypatia wrote is refused, and never read as the JVM's trust`() {
        val one = ServerTrust.handOver(listOf(TestCertificates.authority().certificate))
        val nine = List(9) { one }.joinToString(".")
        val refused = listOf(
            null, "", "garbage", "file:///etc/passwd", "-----BEGIN CERTIFICATE-----", "classpath:cacerts", "env:CERT", "sys:user.home",
            ".", "$one.", ".$one", "$one..$one", "JVM", "jvm.jvm", "jvm.$one", nine, "A".repeat(100_000), "%2e%2e/etc/passwd",
            // The DER form of a certificate, with a byte more than it is.
            one + "AA",
        )
        for (text in refused) {
            assertFailsWith<IllegalArgumentException>("accepted: ${text?.take(20)}") { ServerTrust.fromHandOver(text) }
        }
    }

    @Test
    fun `the factory for PostgreSQL's driver has one constructor and it takes one String`() {
        val constructors = PostgresTrustFactory::class.java.declaredConstructors
        assertEquals(1, constructors.size, "the driver prefers a constructor that takes the properties, the password among them")
        assertEquals(listOf(String::class.java), constructors.single().parameterTypes.toList())
        assertEquals(1, PostgresTrustFactory::class.java.constructors.size)
    }

    @Test
    fun `the factory for PostgreSQL's driver refuses an argument that is not ours, and offers only the layered socket`() {
        assertFailsWith<IllegalArgumentException> { PostgresTrustFactory(null) }
        assertFailsWith<IllegalArgumentException> { PostgresTrustFactory("file:///etc/passwd") }
        val factory = PostgresTrustFactory("jvm")
        assertFailsWith<IOException> { factory.createSocket("127.0.0.1", 1) }
        assertFailsWith<IOException> { factory.createSocket(java.net.InetAddress.getByName("127.0.0.1"), 1) }
    }

    // ---- finding the refusal ----

    @Test
    fun `the refusal is found among the causes of what a driver throws, and among what is suppressed`() {
        val refusal = CertificateRefused(CertificateRefusal.OTHER_HOST)
        val inCauses = IOException("driver", SSLHandshakeException("handshake").initCause(refusal))
        assertEquals(refusal, inCauses.certificateRefusal())

        // An HTTP client that tries several addresses throws the last failure, and keeps the earlier ones beside it.
        val suppressed = ConnectException("refused").apply { addSuppressed(IOException("first", refusal)) }
        assertEquals(refusal, suppressed.certificateRefusal())

        val inner = RuntimeException("c").apply { addSuppressed(refusal) }
        val deeper = RuntimeException("a", ConnectException("b").apply { addSuppressed(inner) })
        assertEquals(refusal, deeper.certificateRefusal())

        assertNull(IOException("nobody's", IOException("again")).certificateRefusal())
    }

    @Test
    fun `looking for the refusal ends, in a loop of causes and in a chain that is too long`() {
        val first = RuntimeException("first")
        val second = RuntimeException("second", first)
        first.addSuppressed(second)
        assertNull(first.certificateRefusal())
        var chain: Throwable = CertificateRefused(CertificateRefusal.EXPIRED)
        repeat(1_000) { chain = RuntimeException("wrapped", chain) }
        assertNull(chain.certificateRefusal())
        assertNotNull(RuntimeException("short", CertificateRefused(CertificateRefusal.EXPIRED)).certificateRefusal())
    }

    @Test
    fun `a refusal tells a person what is wrong, and a handshake that did not ask for the name is logged as a mistake of ours`() {
        val told = mapOf(
            CertificateRefusal.EXPIRED to ConnectionProblem.CERTIFICATE_EXPIRED,
            CertificateRefusal.OTHER_HOST to ConnectionProblem.CERTIFICATE_OTHER_HOST,
            CertificateRefusal.NOT_TRUSTED to ConnectionProblem.CERTIFICATE_NOT_TRUSTED,
            CertificateRefusal.NAME_NOT_ASKED to ConnectionProblem.TLS_FAILED,
            CertificateRefusal.OTHER to ConnectionProblem.TLS_FAILED,
        )
        assertEquals(CertificateRefusal.entries.toSet(), told.keys, "a refusal that nobody decided what to tell")
        val capture = LogCapture(ServerTrust::class.java.name)
        try {
            for ((refusal, problem) in told) {
                assertEquals(problem, IOException("driver", CertificateRefused(refusal)).certificateProblem(), "$refusal")
            }
            assertNull(IOException("nobody's").certificateProblem())
        } finally {
            capture.detach()
        }
        // One line, for the one refusal that is a mistake of ours, and it names nothing but that.
        assertEquals(1, capture.events.size)
        assertEquals(ch.qos.logback.classic.Level.ERROR, capture.events.single().level)
        assertNull(capture.events.single().throwableProxy, "what the driver threw would carry the host")
    }

    @Test
    fun `a refusal says what it is and nothing of the server`() {
        val failure = CertificateRefused(CertificateRefusal.OTHER_HOST)
        assertNull(failure.cause)
        assertEquals("The server's certificate was refused: OTHER_HOST", failure.message)
        assertContentEquals(emptyArray<Throwable>(), failure.suppressed)
    }

    private companion object {
        const val TIMEOUT_MILLIS = 20_000
    }
}
