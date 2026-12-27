package ch.nokillswit

import ch.nokillswit.catalog.CertificatesUnreadable
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.PasswordUnreadable
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.catalog.shownCertificates
import ch.nokillswit.catalog.trustedCertificatesToKeep
import ch.nokillswit.catalog.trustedFingerprints
import ch.nokillswit.connectors.CertificatesProblem
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.ServerTrust
import ch.nokillswit.connectors.StrictTlsPlugin
import ch.nokillswit.connectors.readCertificates
import ch.nokillswit.connectors.sha256
import ch.nokillswit.connectors.writeCertificates
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.sync.SyncRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.tls.HeldCertificate
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What an administrator may say about whom a connection trusts, over HTTP: what is refused (and that nothing of it is echoed), what is
 * kept and shown, and the rule that changing it asks for the password again. Handshakes against servers are in
 * `TrustedCertificatesConnectionTest`.
 */
class TrustedCertificatesTest {
    private val password = "s3cret-pw"
    private val verified = connectionTo("db.example.test", 5432, "orders", "reader", password, TlsMode.VERIFIED)

    /** A self-signed server certificate under a name of its own, so that nothing of it is mistaken for another test's. */
    private fun leaf(name: String = "${UUID.randomUUID().toString().take(8)}.example.test") = TestCertificates.server(name)

    private fun pems(vararg certificates: HeldCertificate) = certificates.joinToString("") { it.certificatePem() }

    private fun HeldCertificate.fingerprint() = certificate.sha256()

    private fun DatabaseConnectionRequest.trusting(vararg certificates: HeldCertificate) = copy(trustedCertificates = pems(*certificates))

    private suspend fun HttpClient.replace(database: DatabaseResponse, connection: DatabaseConnectionRequest?): HttpResponse =
        putJson("/api/v1/databases/${database.id}", DatabaseRequest(database.name, DatabaseEngine.POSTGRESQL, connection))

    private suspend fun HttpClient.create(connection: DatabaseConnectionRequest, name: String = freshName("tc")): HttpResponse =
        postJson("/api/v1/databases", DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection))

    private suspend fun HttpClient.detailOf(response: HttpResponse, status: HttpStatusCode): String {
        assertEquals(status, response.status)
        return response.body<ProblemDetail>().detail.orEmpty()
    }

    private suspend fun HttpClient.shown(database: DatabaseResponse) =
        checkNotNull(get("/api/v1/databases/${database.id}").body<DatabaseResponse>().connection)

    private suspend fun storedCertificates(id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT trusted_certificates FROM databases WHERE id = ").bind(id)
            .rows { it.textOrNull("trusted_certificates").orEmpty() }.single().takeIf { it.isNotEmpty() }
    }

    private suspend fun storedPassword(id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT password_enc FROM databases WHERE id = ").bind(id)
            .rows { it.textOrNull("password_enc").orEmpty() }.single().takeIf { it.isNotEmpty() }
    }

    private suspend fun writeStored(id: UInt, text: String?) = suspendTransaction(sharedDatabaseForTests()) {
        (if (text == null) SqlText("UPDATE databases SET trusted_certificates = NULL WHERE id = ")
        else SqlText("UPDATE databases SET trusted_certificates = ").bind(text).sql(" WHERE id = ")).bind(id).execute()
    }

    /** Everything an audit trail or a log would hold of these events, with the fields. */
    private fun rendered(capture: LogCapture) = capture.events.joinToString("\n") { event ->
        event.formattedMessage + event.keyValuePairs.orEmpty().joinToString(" ") { " ${it.key}=${it.value}" }
    }

    /** Key material that no answer, log or event may hold: every line of the body of the text. */
    private fun bodyLines(text: String) = text.lines().filter { it.length > 16 && !it.startsWith("-----") }

    private fun fakeKey(label: String, body: String = MARKER) = "-----BEGIN $label-----\n$body\n-----END $label-----\n"

    // 1 and 2: the guard comes first, and a private key is the worst thing to be given.

    @Test
    fun `a private key is refused whole, and nothing of it is answered, logged, audited or stored`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val trusted = leaf()
        val existing = admin.addDatabase(connection = verified.trusting(trusted))
        val real = leaf().privateKeyPkcs8Pem()
        val keys = listOf(
            real,
            fakeKey("RSA PRIVATE KEY"),
            fakeKey("EC PRIVATE KEY"),
            fakeKey("ENCRYPTED PRIVATE KEY"),
            fakeKey("OPENSSH PRIVATE KEY"),
            pems(trusted) + fakeKey("PRIVATE KEY"),
            fakeKey("PRIVATE KEY").replace("\n", "\r\n"),
            "noise before\n" + fakeKey("PRIVATE KEY") + "noise after",
        )
        val secrets = bodyLines(real) + MARKER
        val refused = freshName("refused")
        val root = LogCapture("ROOT")
        try {
            withAuditCapture { audit ->
                for (key in keys) for (tls in listOf(TlsMode.VERIFIED, TlsMode.REQUIRED)) {
                    val create = admin.create(verified.copy(tls = tls, trustedCertificates = key), refused)
                    val created = create.bodyAsText()
                    assertEquals(HttpStatusCode.BadRequest, create.status, created)
                    assertContains(created, CertificatesProblem.PRIVATE_KEY.text)
                    val update = admin.replace(existing, verified.copy(tls = tls, password = password, trustedCertificates = key))
                    val updated = update.bodyAsText()
                    assertEquals(HttpStatusCode.BadRequest, update.status, updated)
                    for (secret in secrets) {
                        assertFalse(secret in created, "the key came back in the answer to a create")
                        assertFalse(secret in updated, "the key came back in the answer to an update")
                    }
                }
                val trail = rendered(root) + rendered(audit)
                for (secret in secrets) assertFalse(secret in trail, "the key is in a log or an audit event")
                assertTrue(audit.events.none { it.message == "database.created" || it.message == "database.updated" })
            }
        } finally {
            root.detach()
        }
        assertEquals(writeCertificates(readCertificates(pems(trusted))), storedCertificates(existing.id), "the row was touched")
        assertEquals(0L, admin.get("/api/v1/databases?q=$refused").body<DatabasePage>().total, "a database was made of a refused request")
    }

    @Test
    fun `a path, a URL and the words a driver would open are no certificates, and nothing of them is echoed`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val texts = listOf(
            "/etc/passwd",
            "file:///etc/passwd",
            "https://evil.example/ca.pem",
            "env:HYPATIA_SECRET",
            "sys:user.home",
            "classpath:/hypatia/ca.pem",
        )
        for (text in texts) {
            val response = admin.create(verified.copy(trustedCertificates = text))
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, text)
            assertTrue(CertificatesProblem.NONE.text in body, text)
            assertFalse(text.drop(5) in body, "$text came back")
        }
        // An open block is not one, and says that, not what was in it.
        val open = admin.create(verified.copy(trustedCertificates = "-----BEGIN CERTIFICATE-----\n$MARKER"))
        assertEquals(CertificatesProblem.UNREADABLE.text, admin.detailOf(open, HttpStatusCode.BadRequest))
    }

    @Test
    fun `what reaches the drivers is text of ours made from the certificates, and never what was pasted`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = leaf()
        val second = leaf()
        val db = admin.addDatabase(connection = verified.trusting(first, second))
        val target = checkNotNull(application.attributes[DatabaseServiceKey].connectionTarget(db.id)).second

        assertEquals(listOf(first.fingerprint(), second.fingerprint()), target.trustedCertificates.map { it.sha256() })
        val handedOver = ServerTrust.handOver(target.trustedCertificates)
        val postgres = PostgresConnector().properties(target).getProperty("sslfactoryarg")
        val mariadb = MySqlConnector(DatabaseEngine.MARIADB).configuration(target, MAX_BYTES).nonMappedOptions()
            .getProperty(StrictTlsPlugin.TRUSTED)
        for (arrived in listOf(postgres, mariadb)) {
            assertEquals(handedOver, arrived)
            assertTrue(Regex("[A-Za-z0-9_.-]+").matches(arrived), "something a driver could read as a path or a URL")
            assertFalse("BEGIN" in arrived || "/" in arrived || ":" in arrived || password in arrived)
        }
        assertEquals(2, handedOver.split('.').size)
    }

    @Test
    fun `the number and the size of what is pasted are bounded`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val nine = (1..9).map { leaf() }
        val tooMany = admin.create(verified.trusting(*nine.toTypedArray()))
        assertContains(admin.detailOf(tooMany, HttpStatusCode.BadRequest), CertificatesProblem.TOO_MANY.text)
        val eight = admin.create(verified.trusting(*nine.take(8).toTypedArray()))
        assertEquals(HttpStatusCode.Created, eight.status, eight.bodyAsText())
        assertEquals(8, admin.shown(eight.body()).trustedCertificates.size)

        val tooLong = admin.create(verified.copy(trustedCertificates = "x".repeat(32_769)))
        assertEquals(CertificatesProblem.TOO_LONG.text, admin.detailOf(tooLong, HttpStatusCode.BadRequest))
        val one = pems(leaf())
        val justEnough = admin.create(verified.copy(trustedCertificates = one + " ".repeat(32_768 - one.length)))
        assertEquals(HttpStatusCode.Created, justEnough.status, justEnough.bodyAsText())
    }

    // What is kept, and in what shape.

    @Test
    fun `only a connection that checks the certificate keeps certificates, as one canonical text, and shows them`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val trusted = leaf()
        for (tls in listOf(TlsMode.REQUIRED, TlsMode.DISABLED)) {
            val db = admin.create(verified.copy(tls = tls, trustedCertificates = pems(trusted))).body<DatabaseResponse>()
            assertNull(storedCertificates(db.id), "$tls keeps no certificates")
            assertEquals(emptyList(), admin.shown(db).trustedCertificates)
        }

        val canonical = writeCertificates(listOf(trusted.certificate))
        val untidy = "noise\r\n" + pems(trusted).replace("\n", "\r\n") + pems(trusted) + "\ntail"
        val db = admin.create(verified.copy(trustedCertificates = untidy)).body<DatabaseResponse>()
        assertEquals(canonical, storedCertificates(db.id))
        assertEquals(1, admin.shown(db).trustedCertificates.size, "the same certificate twice is one")

        // Nothing, or blank, is none; and a connection that once had them can go back to none.
        for (blank in listOf(null, "", "  \n ")) {
            val without = admin.create(verified.copy(trustedCertificates = blank)).body<DatabaseResponse>()
            assertNull(storedCertificates(without.id), "[$blank]")
        }
        // Weakened and with the password, the certificates go: a connection that does not check has none to keep.
        val weakened = admin.replace(db, verified.copy(tls = TlsMode.REQUIRED, trustedCertificates = pems(trusted)))
        assertEquals(HttpStatusCode.NoContent, weakened.status)
        assertNull(storedCertificates(db.id))
    }

    @Test
    fun `an administrator sees what is trusted, with its dates and names, and nobody else sees anything`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val authority = TestCertificates.authority("shown authority")
        val server = TestCertificates.server("shown.example.test", issuer = authority)
        val expired = TestCertificates.server("old.example.test", dates = TestCertificates.expired())
        val db = admin.addDatabase(connection = verified.trusting(authority, server, expired))

        val shown = admin.shown(db).trustedCertificates
        assertEquals(listOf(authority, server, expired).map { it.fingerprint() }, shown.map { it.sha256 })
        val (shownAuthority, shownServer, shownExpired) = shown
        assertTrue(shownAuthority.authority && shownAuthority.selfSigned)
        assertContains(shownAuthority.subject, "shown authority")
        assertEquals(emptyList(), shownAuthority.names)
        assertFalse(shownServer.authority || shownServer.selfSigned)
        assertContains(shownServer.issuer, "shown authority")
        assertEquals(listOf("shown.example.test"), shownServer.names)
        assertEquals(server.certificate.notAfter.time, shownServer.notAfter)
        assertEquals(server.certificate.notBefore.time, shownServer.notBefore)
        assertTrue(shownExpired.notAfter < System.currentTimeMillis(), "an expired certificate may be kept, and says so")
        for ((certificate, known) in listOf(authority, server, expired).zip(shown)) {
            assertEquals(writeCertificates(listOf(certificate.certificate)), known.pem, "the pem is what is stored")
        }

        // What is sent back is kept, and keeping it asks for no password.
        val kept = admin.replace(db, verified.copy(password = null, trustedCertificates = shown.joinToString("") { it.pem }))
        assertEquals(HttpStatusCode.NoContent, kept.status, kept.bodyAsText())

        for (path in listOf("/api/v1/databases/${db.id}", "/api/v1/databases?q=${db.name}")) {
            val raw = user.get(path).bodyAsText()
            assertNotNull(raw)
            for (secret in shown.flatMap { listOf(it.sha256, it.subject) } + "BEGIN CERTIFICATE" + "trustedCertificates") {
                assertFalse(secret in raw, "$path shows $secret to somebody who is no administrator")
            }
            assertTrue(db.name in raw || path.endsWith("${db.id}"))
        }
        assertNull(user.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection)
    }

    // 4: whom a connection trusts decides who can be given the stored password, so changing it asks for the password again.

    private class Change(val stored: DatabaseConnectionRequest, val wanted: DatabaseConnectionRequest)

    private suspend fun HttpClient.attempt(change: Change): Pair<DatabaseResponse, HttpResponse> {
        val db = addDatabase(connection = change.stored)
        return db to replace(db, change.wanted.copy(password = null))
    }

    @Test
    fun `a certificate added or replaced, or the last one removed, is not done without the password, and is audited`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (a, b) = leaf() to leaf()
        val cases = mapOf(
            "added to one" to Change(verified.trusting(a), verified.trusting(a, b)),
            "replaced" to Change(verified.trusting(a), verified.trusting(b)),
            "the last one removed" to Change(verified.trusting(a), verified),
            "the first of a connection that trusted the JVM's" to Change(verified, verified.trusting(a)),
            "from REQUIRED to VERIFIED with one" to Change(verified.copy(tls = TlsMode.REQUIRED), verified.trusting(a)),
            "from DISABLED to VERIFIED with one" to Change(verified.copy(tls = TlsMode.DISABLED), verified.trusting(a)),
        )
        withAuditCapture { audit ->
            for ((what, change) in cases) {
                val (db, response) = admin.attempt(change)
                val before = storedPassword(db.id)
                val certificatesBefore = storedCertificates(db.id)
                assertTrue("password is required" in admin.detailOf(response, HttpStatusCode.BadRequest), what)
                assertEquals(before, storedPassword(db.id), "$what: the password was touched")
                assertEquals(certificatesBefore, storedCertificates(db.id), "$what: the certificates were touched")
                assertNotNull(
                    audit.awaitEvent {
                        it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                            it.hasKeyValue("reasons", "trust_changed")
                    },
                    what,
                )
                // With the password it is what an administrator may do.
                assertEquals(HttpStatusCode.NoContent, admin.replace(db, change.wanted.copy(password = password)).status, what)
            }
            val combined = admin.addDatabase(connection = verified.trusting(a))
            assertEquals(
                HttpStatusCode.BadRequest,
                admin.replace(combined, verified.copy(host = "elsewhere.example.test", password = null).trusting(a, b)).status,
            )
            assertNotNull(
                audit.awaitEvent { it.message == "database.password_not_kept" && it.hasKeyValue("reasons", "place,trust_changed") },
            )
        }
    }

    @Test
    fun `less trust, the same trust reordered, and a change from what could reach anybody already keep the password`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (a, b, c) = Triple(leaf(), leaf(), leaf())
        val cases = mapOf(
            "one of two removed" to Change(verified.trusting(a, b), verified.trusting(a)),
            "the same two in another order" to Change(verified.trusting(a, b), verified.trusting(b, a)),
            "the same one again" to Change(verified.trusting(a), verified.trusting(a)),
            "the same one, with the rest of the connection changed" to
                Change(verified.trusting(a), verified.trusting(a).copy(databaseName = "elsewhere", schemas = listOf("s"))),
            "none and none" to Change(verified, verified),
            "from REQUIRED with the permission to VERIFIED with one" to
                Change(verified.copy(tls = TlsMode.REQUIRED, passwordToUnverifiedServer = true), verified.trusting(a)),
            "from DISABLED with the permission to VERIFIED with two" to
                Change(verified.copy(tls = TlsMode.DISABLED, passwordToUnverifiedServer = true), verified.trusting(b, c)),
        )
        withAuditCapture { audit ->
            for ((what, change) in cases) {
                val db = admin.addDatabase(connection = change.stored)
                val response = admin.replace(db, change.wanted.copy(password = null))
                assertEquals(HttpStatusCode.NoContent, response.status, "$what: ${response.bodyAsText()}")
                assertTrue(storedPassword(db.id) != null, "$what: the stored password is the one that was kept")
                val shown = checkNotNull(admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection)
                assertFalse(shown.passwordUnreadable, "$what: it still opens")
                assertNotNull(audit.awaitEvent { it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) }, what)
                assertTrue(
                    audit.events.none { it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) },
                    what,
                )
            }
        }
    }

    @Test
    fun `weakening TLS says that, and not that the certificates changed`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = verified.trusting(leaf()))
        withAuditCapture { audit ->
            assertEquals(HttpStatusCode.BadRequest, admin.replace(db, verified.copy(tls = TlsMode.REQUIRED, password = null)).status)
            assertNotNull(audit.awaitEvent { it.message == "database.password_not_kept" && it.hasKeyValue("reasons", "tls_weaker") })
        }
    }

    // The trail: fingerprints and counts, never a certificate.

    @Test
    fun `the audit trail has the count of the certificates and the fingerprints of what changed, and nothing of the certificates`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val (a, b, c) = Triple(leaf(), leaf(), leaf())
            val d = leaf()
            val root = LogCapture("ROOT")
            try {
                withAuditCapture { audit ->
                    val db = admin.addDatabase(connection = verified.trusting(a, b))
                    val created = assertNotNull(
                        audit.awaitEvent { it.message == "database.created" && it.hasKeyValue("databaseId", db.id.toLong()) },
                    )
                    assertTrue(created.hasKeyValue("trustedCertificates", 2))

                    assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(a, b, c).copy(password = password)).status)
                    val added = assertNotNull(
                        audit.awaitEvent {
                            it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                                it.hasKeyValue("trustedCertificatesAdded", c.fingerprint())
                        },
                    )
                    assertTrue(added.keyValuePairs.orEmpty().none { it.key == "trustedCertificatesRemoved" })

                    assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(b, d).copy(password = password)).status)
                    assertNotNull(
                        audit.awaitEvent {
                            it.message == "database.updated" && it.hasKeyValue("trustedCertificatesAdded", d.fingerprint()) &&
                                it.hasKeyValue("trustedCertificatesRemoved", "${a.fingerprint()},${c.fingerprint()}")
                        },
                    )

                    // Nothing about the certificates changes: nothing is said of them.
                    assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(d, b).copy(password = null)).status)
                    assertNotNull(
                        audit.awaitEvent {
                            it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                                it.keyValuePairs.orEmpty().none { pair -> pair.key.startsWith("trustedCertificates") }
                        },
                    )

                    val trail = rendered(audit) + rendered(root)
                    for (certificate in listOf(a, b, c, d)) {
                        val subject = certificate.certificate.subjectX500Principal.name
                        assertFalse(subject in trail, "a subject is in the trail")
                        assertFalse(subject.removePrefix("CN=") in trail, "a name is in the trail")
                        assertFalse(Base64.getEncoder().encodeToString(certificate.certificate.encoded).take(40) in trail)
                    }
                    assertFalse("BEGIN CERTIFICATE" in trail)
                }
            } finally {
                root.detach()
            }
        }

    // 8: the column is written by somebody who is not this program.

    @Test
    fun `a stored text that no longer parses shows as none, is never the JVM's trust, and nothing is connected to`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val server = leaf("127.0.0.1")
        FakeTlsServer(TestCertificates.serving(server), speaksPostgres = true).use { fake ->
            val connection = connectionTo("127.0.0.1", fake.port, "x", "reader", password, TlsMode.VERIFIED).trusting(server)
            val db = admin.addDatabase(connection = connection)
            val good = checkNotNull(storedCertificates(db.id))

            // The control: as written, the server is gone on to, so a refusal below is not a server that never answers.
            assertFalse(admin.connectionTest(db.id).problem in CERTIFICATE_PROBLEMS)
            assertTrue(fake.next().handshaken)

            val garbled = listOf(
                "garbage",
                "file:///etc/passwd",
                pems(server).dropLast(30),
                fakeKey("PRIVATE KEY"),
                "-----BEGIN CERTIFICATE-----\n!!\n-----END CERTIFICATE-----",
            )
            for (garbage in garbled) {
                writeStored(db.id, garbage)
                val shownBack = admin.shown(db)
                assertEquals(emptyList(), shownBack.trustedCertificates, "a text that does not parse reads as none, never as an error")
                val test = admin.post("/api/v1/databases/${db.id}/connection-test")
                assertEquals(HttpStatusCode.Conflict, test.status, garbage)
                // What it says is fixed, so nothing of the text can be in it.
                assertEquals(UNREADABLE, test.body<ProblemDetail>().detail, garbage)
                val start = admin.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest(false))
                assertEquals(HttpStatusCode.Conflict, start.status, garbage)
                // Saving what the form shows, which is no certificates, is a change of whom to trust, and asks for the password.
                val resaved = admin.replace(db, connection.copy(password = null, trustedCertificates = null))
                assertEquals(HttpStatusCode.BadRequest, resaved.status)
                assertEquals(garbage, storedCertificates(db.id), "the text was replaced by a request without the password")
            }

            writeStored(db.id, good)
            assertFalse(admin.connectionTest(db.id).problem in CERTIFICATE_PROBLEMS)
            assertTrue(fake.next().handshaken)
            assertEquals(0, fake.unseen(), "a connection was opened while the text did not parse")
        }
    }

    // The column is written by somebody who is not this program: what is stored may be anything, and it must not become a 500.

    /** Certificate that parses and is kept as it is, and whose alternative names cannot be read back (an address of 32 bytes). */
    private fun oddCertificate(): String {
        val der = HeldCertificate.Builder().commonName("odd").addSubjectAlternativeName("a".repeat(32)).build().certificate.encoded
        val at = (0 until der.size - 34).first {
            der[it] == 0x82.toByte() && der[it + 1] == 0x20.toByte() && der[it + 2] == 'a'.code.toByte() &&
                der[it + 33] == 'a'.code.toByte()
        }
        der[at] = 0x87.toByte()
        return "-----BEGIN CERTIFICATE-----\n${Base64.getEncoder().encodeToString(der)}\n-----END CERTIFICATE-----\n"
    }

    @Test
    fun `a certificate that cannot be shown is no failed read, and no failed answer to a write that was committed`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val odd = oddCertificate()
        val created = admin.create(verified.copy(trustedCertificates = odd))
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val db = created.body<DatabaseResponse>()
        assertNotNull(storedCertificates(db.id), "it was committed")
        for (client in listOf(admin, user)) {
            for (path in listOf("/api/v1/databases/${db.id}", "/api/v1/databases?q=${db.name}")) {
                val response = client.get(path)
                assertEquals(HttpStatusCode.OK, response.status, "$path: ${response.bodyAsText()}")
            }
        }
        // The same, as a stored text that was written by hand and parses as nothing.
        writeStored(db.id, "garbage")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/databases/${db.id}").status)
    }

    @Test
    fun `whatever goes wrong with a stored certificate shows as none, and the certificates are shown to nobody who may not see them`() {
        val certificate = leaf().certificate
        val stored = checkNotNull(writeCertificates(listOf(certificate, leaf().certificate)))
        assertEquals(2, shownCertificates(stored).size)
        assertEquals(emptyList(), shownCertificates(stored) { error("one cannot be shown") }, "all or none: half a list is no trust")
        assertEquals(emptyList(), shownCertificates(stored) { throw java.security.GeneralSecurityException("x") })
        assertEquals(emptyList(), shownCertificates("garbage"))
        assertEquals(emptyList(), shownCertificates(null))
    }

    @Test
    fun `the certificates are built for the caller who asks for them, and for nobody else`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val service = application.attributes[DatabaseServiceKey]
        val trusted = leaf()
        val db = admin.addDatabase(connection = verified.trusting(trusted))
        val fingerprints = listOf(trusted.fingerprint())
        val byName = PageRequest(1, 50, listOf(SortField("name", descending = false)))
        val shown = checkNotNull(checkNotNull(service.read(db.id, asAdministrator = true)).connection).trustedCertificates
        assertEquals(fingerprints, shown.map { it.sha256 })
        assertEquals(emptyList(), checkNotNull(checkNotNull(service.read(db.id)).connection).trustedCertificates)
        val listed = { page: DatabasePage -> page.items.single { it.id == db.id }.connection?.trustedCertificates?.map { it.sha256 } }
        assertEquals(fingerprints, listed(service.list(db.name, null, byName, Reach.EVERYTHING, asAdministrator = true)))
        assertEquals(emptyList(), listed(service.list(db.name, null, byName, Reach.EVERYTHING)))
        assertEquals(emptyList(), checkNotNull(checkNotNull(service.findByName(db.name, Reach.EVERYTHING)).connection).trustedCertificates)
    }

    /** Eight certificates under the limit as they are pasted, and over it as Hypatia would write them (it breaks lines). */
    private fun pastedUnderAndWrittenOver(): String {
        fun certificate(index: Int, names: Int) = HeldCertificate.Builder().commonName("big$index")
            .apply { repeat(names) { addSubjectAlternativeName("h$it.example.test") } }.build()
        fun flat(held: HeldCertificate) =
            "-----BEGIN CERTIFICATE-----\n${Base64.getEncoder().encodeToString(held.certificate.encoded)}\n-----END CERTIFICATE-----\n"
        var names = 1
        while (flat(certificate(0, names)).length < 4_040) names++
        val certificates = (1..8).map { certificate(it, names) }
        val text = certificates.joinToString("", transform = ::flat)
        assertTrue(text.length <= 32_768, "pasted: ${text.length}")
        assertTrue(checkNotNull(writeCertificates(certificates.map { it.certificate })).length > 32_768, "written")
        return text
    }

    @Test
    fun `text that would be stored as what cannot be read again is refused, whole, and nothing is stored`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val text = pastedUnderAndWrittenOver()
        val refused = freshName("unstorable")
        val create = admin.create(verified.copy(trustedCertificates = text), refused)
        assertEquals(CertificatesProblem.TOO_LONG.text, admin.detailOf(create, HttpStatusCode.BadRequest))
        assertEquals(0L, admin.get("/api/v1/databases?q=$refused").body<DatabasePage>().total)
        val db = admin.addDatabase(connection = verified.trusting(leaf()))
        val before = storedCertificates(db.id)
        admin.detailOf(admin.replace(db, verified.copy(trustedCertificates = text)), HttpStatusCode.BadRequest)
        assertEquals(before, storedCertificates(db.id))
        // Whatever the TLS mode, like everything else that is wrong with a pasted text, though nothing would be kept there.
        val unchecked = admin.create(verified.copy(tls = TlsMode.REQUIRED, trustedCertificates = text))
        assertEquals(CertificatesProblem.TOO_LONG.text, admin.detailOf(unchecked, HttpStatusCode.BadRequest))
    }

    @Test
    fun `what is kept is what parses back to the same certificates in the same order`() {
        val (a, b, c) = Triple(leaf(), leaf(), leaf())
        for (certificates in listOf(listOf(a), listOf(a, b), listOf(c, a, b))) {
            val kept = checkNotNull(trustedCertificatesToKeep(pems(*certificates.toTypedArray()), TlsMode.VERIFIED))
            assertEquals(certificates.map { it.fingerprint() }, trustedFingerprints(kept), "the order is kept: it is text, and not a set")
        }
        assertNull(trustedCertificatesToKeep(pems(a), TlsMode.REQUIRED))
        assertNull(trustedCertificatesToKeep(null, TlsMode.VERIFIED))
        val text = pastedUnderAndWrittenOver()
        val refused = runCatching { trustedCertificatesToKeep(text, TlsMode.VERIFIED) }.exceptionOrNull()
        assertTrue(refused is io.ktor.server.plugins.BadRequestException, "$refused")
        assertEquals(CertificatesProblem.TOO_LONG.text, refused.message)
    }

    @Test
    fun `an unreadable stored text is said in the audit trail of the update that replaces it, and only then`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val added = leaf()
        val db = admin.addDatabase(connection = verified.trusting(leaf()))
        withAuditCapture { audit ->
            writeStored(db.id, "garbage")
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(added).copy(password = password)).status)
            val event = assertNotNull(
                audit.awaitEvent { it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) },
            )
            assertTrue(event.hasKeyValue("trustedCertificatesUnreadable", true), "what was there could not be read, and nothing says so")
            assertTrue(event.hasKeyValue("trustedCertificatesAdded", added.fingerprint()))
            assertTrue(event.keyValuePairs.orEmpty().none { it.key == "trustedCertificatesRemoved" })

            // Readable again: nothing to say.
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(added).copy(password = null)).status)
            assertNotNull(
                audit.awaitEvent {
                    it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                        it.keyValuePairs.orEmpty().none { pair -> pair.key.startsWith("trustedCertificates") }
                },
            )
        }
    }

    @Test
    fun `certificates are forgotten when the connection is taken away`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val withoutConnection = admin.addDatabase(connection = verified.trusting(leaf()))
        assertNotNull(storedCertificates(withoutConnection.id))
        assertEquals(HttpStatusCode.NoContent, admin.replace(withoutConnection, null).status)
        assertNull(storedCertificates(withoutConnection.id), "the connection is gone and its certificates are kept")
    }

    @Test
    fun `certificates are forgotten when the database is deleted`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val deleted = admin.addDatabase(connection = verified.trusting(leaf()))
        assertNotNull(storedCertificates(deleted.id))
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${deleted.id}").status)
        assertNull(storedCertificates(deleted.id), "the database is gone and its certificates are kept")
    }

    @Test
    fun `with a stored text that does not parse, a new certificate is not taken without the password, and is with it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (stored, added) = leaf() to leaf()
        withAuditCapture { audit ->
            val db = admin.addDatabase(connection = verified.trusting(stored))
            writeStored(db.id, "garbage")
            val refused = admin.replace(db, verified.trusting(added).copy(password = null))
            assertTrue("password is required" in admin.detailOf(refused, HttpStatusCode.BadRequest))
            assertEquals("garbage", storedCertificates(db.id))
            assertNotNull(
                audit.awaitEvent {
                    it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                        it.hasKeyValue("reasons", "trust_changed")
                },
            )
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, verified.trusting(added).copy(password = password)).status)
            assertEquals(writeCertificates(listOf(added.certificate)), storedCertificates(db.id))
        }
    }

    @Test
    fun `certificates that mean nothing where the certificate is not checked are not judged there`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val service = application.attributes[DatabaseServiceKey]
        for (tls in listOf(TlsMode.REQUIRED, TlsMode.DISABLED)) {
            val db = admin.addDatabase(connection = verified.copy(tls = tls))
            writeStored(db.id, "garbage")
            // They are not judged: no word of certificates. But the password is sealed with them as they are stored, so it is
            // what no longer opens, and that is what is said.
            assertFailsWith<PasswordUnreadable> { service.connectionTarget(db.id) }
            val shown = checkNotNull(admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection)
            assertFalse(shown.trustedCertificatesUnreadable, "$tls")
            assertTrue(shown.passwordUnreadable, "$tls")
        }
        val db = admin.addDatabase(connection = verified)
        writeStored(db.id, "garbage")
        assertFailsWith<CertificatesUnreadable> { service.connectionTarget(db.id) }
    }

    // 9: nothing over MCP.

    @Test
    fun `an agent that lists the databases is told nothing of whom they trust`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val trusted = leaf()
        val db = admin.addDatabase(connection = verified.trusting(trusted))
        withMcpAgent(IntegrationScope.READ) { agent ->
            var found: JsonObject? = null
            var page = 1
            while (found == null) {
                val outcome = agent.call("list_databases", mcpArgs("page" to page, "pageSize" to 100))
                assertFalse(outcome.isError, outcome.message)
                val text = outcome.data.toString()
                for (secret in listOf(trusted.fingerprint(), "BEGIN CERTIFICATE", "trustedCertificates")) {
                    assertFalse(secret in text, "list_databases shows $secret")
                }
                found = outcome.items.firstOrNull { it["name"]!!.jsonPrimitive.content == db.name }
                if (outcome.items.isEmpty()) break
                page++
            }
            // Only what the tool picks: nothing of how a database is reached.
            assertEquals(LISTED, checkNotNull(found).keys.minus(setOf("lastImportStatus", "lastImportAt")))
        }
    }

    private companion object {
        const val MAX_BYTES = 4096L

        /** Base64, so that a refusal that echoes it can be told. */
        val MARKER = Base64.getEncoder().encodeToString("hypatia-test-private-key-material-1234567890".toByteArray())

        /** What a connection says of a certificate it refused. */
        val CERTIFICATE_PROBLEMS = setOf(
            ConnectionProblem.CERTIFICATE_NOT_TRUSTED,
            ConnectionProblem.CERTIFICATE_OTHER_HOST,
            ConnectionProblem.CERTIFICATE_EXPIRED,
        )

        const val UNREADABLE = "The stored trusted certificates can no longer be read: enter them again"

        /** What `list_databases` shows of a database that has never been imported. */
        val LISTED = setOf("name", "path", "engine", "schemas", "tables", "columns", "importedOverConnection")
    }
}
