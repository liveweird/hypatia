package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.mail.CodeByMail
import ch.nokillswit.mail.MailSettingsChanged
import ch.nokillswit.mail.MailSettingsNow
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailSettingsService
import ch.nokillswit.mail.MailSettingsServiceKey
import ch.nokillswit.mail.MailSettingsTestRequest
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.mail.SettledMailPassword
import ch.nokillswit.mail.mailPasswordSeal
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig

private const val HOST = "smtp.mail.test"
private const val OTHER_HOST = "smtp.elsewhere.test"
private const val USERNAME = "mailer@mail.test"
private const val PASSWORD = "a-mail-password-nobody-may-see"
private const val FROM = "hypatia@mail.test"
private const val PUBLIC_URL = "https://hypatia.mail.test"

/** Written out, so that a change of the seal shows here: every password stored with another one is lost. */
private const val SEAL = "mail-v2\n14:smtp.mail.test\n3:587\n8:STARTTLS\n16:mailer@mail.test\n17:hypatia@mail.test\n" +
    "25:https://hypatia.mail.test"

/** The form up to 0.36.0, which knew neither the sender nor the public address. */
private const val OLD_SEAL = "mail-v1\n$HOST\n587\nSTARTTLS\n$USERNAME"
private const val ROW = "SELECT transport, host, port, encryption, username, password_enc, from_address, public_url, revision " +
    "FROM mail_settings"

/** The settings are one row, and what is in it would send the mail of every other test, so these have a database of their own. */
internal object MailSettingsDatabase {
    private val name = "mail_settings_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    val jdbcUrl: String by lazy {
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        Flyway.configure().dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration").load().migrate()
        url
    }

    val r2dbcUrl: String by lazy {
        jdbcUrl
        PostgresTestSupport.r2dbcUrl.replace("/hypatia_test", "/$name")
    }

    val database: R2dbcDatabase by lazy {
        val options = ConnectionFactoryOptions.parse(r2dbcUrl).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        R2dbcDatabase.connect(
            connectionFactory = ConnectionFactories.get(options),
            databaseConfig = R2dbcDatabaseConfig.Builder().apply { connectionFactoryOptions = options },
        )
    }

    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    fun sql(vararg statements: String) = connect().use { db ->
        db.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
    }

    /** Each row as its columns with a bar between them. */
    fun rows(query: String): List<String> = connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(query).use { result ->
                val width = result.metaData.columnCount
                generateSequence {
                    if (result.next()) (1..width).joinToString("|") { result.getString(it) ?: "-" } else null
                }.toList()
            }
        }
    }

    fun emptySettings() = sql(
        "UPDATE mail_settings SET transport = NULL, host = NULL, port = NULL, encryption = NULL, username = NULL, password_enc = NULL, " +
            "from_address = NULL, public_url = NULL, revision = 0, updated_at = NULL, updated_by = NULL",
    )
}

/**
 * The mail settings that an administrator sets (`mail/MailSettingsService.kt`): what is stored, what the password is tied to, what is
 * refused and what is said of it.
 */
class MailSettingsServiceTest {
    private val cipher = FieldCipher(strongEncryptionKey())
    private val development = MailSettingsService(MailSettingsDatabase.database, cipher, developmentMode = true)
    private val production = MailSettingsService(MailSettingsDatabase.database, cipher, developmentMode = false)

    @BeforeTest
    fun emptySettings() {
        MailSettingsDatabase.emptySettings()
    }

    private fun row() = MailSettingsDatabase.rows(ROW).single()

    private fun storedPassword() = MailSettingsDatabase.rows("SELECT password_enc FROM mail_settings").single()

    private suspend fun MailSettingsService.saveMail(
        transport: MailTransport = MailTransport.SMTP,
        host: String? = HOST,
        port: Int? = 587,
        encryption: MailEncryption? = MailEncryption.STARTTLS,
        username: String? = USERNAME,
        password: String? = PASSWORD,
        from: String? = FROM,
        publicUrl: String? = PUBLIC_URL,
        revision: Long? = null,
    ) = save(
        MailSettingsRequest(
            transport, host, port, encryption, username, password, from, publicUrl, revision ?: state().revision,
        ),
        actingUserId = null,
    )

    private suspend fun refused(member: String, secret: String? = null, block: suspend () -> Unit): String {
        val message = assertFailsWith<BadRequestException> { block() }.message.orEmpty()
        assertTrue(message.startsWith(member), "expected $member first: $message")
        if (secret != null) assertFalse(secret in message, "a refusal holds no value: $message")
        return message
    }

    @Test
    fun `what was never chosen is the log in development and off in production`() = runBlocking<Unit> {
        val state = development.state()
        assertEquals(MailTransport.LOG, state.transport)
        assertTrue(state.logAllowed)
        assertFalse(state.hasPassword)
        assertFalse(state.passwordUnreadable)
        assertFalse(state.unusable)
        assertEquals(0, state.revision)
        assertNull(state.updatedAt)
        assertIs<MailSettingsNow.Log>(development.current())

        assertEquals(MailTransport.OFF, production.state().transport)
        assertFalse(production.state().logAllowed)
        assertEquals(MailSettingsNow.Off, production.current())
    }

    @Test
    fun `the password is sealed to the server and the sign-in and never comes back`() = runBlocking<Unit> {
        val admin = MailSettingsDatabase.rows("SELECT id, name FROM users WHERE email = 'admin@hypatia.local'").single().split("|")
        val request = MailSettingsRequest(
            MailTransport.SMTP, " SMTP.Mail.Test ", 587, MailEncryption.STARTTLS, " $USERNAME ", PASSWORD, FROM,
            "https://hypatia.mail.test/", 0,
        )
        val saved = development.save(request, actingUserId = admin[0].toUInt())

        assertEquals(1, saved.revision)
        assertTrue(saved.serverChanged && saved.passwordChanged && saved.fromChanged && saved.publicUrlChanged)
        val stored = storedPassword()
        assertTrue(stored.startsWith(FieldCipher.PREFIX), "encrypted")
        assertFalse(PASSWORD in row())
        assertEquals(PASSWORD, cipher.decrypt(stored, SEAL), "the host in lower case")

        val state = development.state()
        assertEquals("SMTP.Mail.Test", state.host)
        assertEquals(USERNAME, state.username)
        assertEquals("https://hypatia.mail.test", state.publicUrl)
        assertTrue(state.hasPassword)
        assertFalse(state.passwordUnreadable)
        assertFalse(state.unusable)
        assertEquals(admin[1], state.updatedByName)

        val now = assertIs<MailSettingsNow.Smtp>(development.current())
        assertEquals(PASSWORD, now.server.password)
        assertEquals(USERNAME, now.server.username)
        assertEquals(FROM, now.from)
        assertEquals("https://hypatia.mail.test", now.publicUrl)
        assertIs<MailSettingsNow.Smtp>(production.current())

        val test = MailSettingsTestRequest(HOST, 587, MailEncryption.STARTTLS, USERNAME, PASSWORD, FROM)
        for (shown in listOf(request.toString(), test.toString(), now.server.toString(), state.toString())) {
            assertFalse(PASSWORD in shown, shown)
        }
    }

    @Test
    fun `without a sign-in the empty text is sealed`() = runBlocking<Unit> {
        development.saveMail(port = 25, encryption = MailEncryption.NONE, username = " ", password = null)

        val seal = "mail-v2\n14:$HOST\n2:25\n4:NONE\n-\n17:$FROM\n25:$PUBLIC_URL"
        assertEquals("", cipher.decrypt(storedPassword(), seal))
        val state = development.state()
        assertNull(state.username)
        assertFalse(state.hasPassword)
        assertFalse(state.passwordUnreadable)
        val now = assertIs<MailSettingsNow.Smtp>(production.current(), "no sign-in: in the clear also in production")
        assertEquals("", now.server.password)
        assertNull(now.server.username)

        assertFailsWith<java.sql.SQLException>("the row of a mail server always holds a ciphertext") {
            MailSettingsDatabase.sql("UPDATE mail_settings SET password_enc = NULL")
        }
    }

    @Test
    fun `the stored password is kept for the same server and required for another`() = runBlocking<Unit> {
        development.saveMail()
        val before = storedPassword()

        val same = development.saveMail(host = HOST.uppercase(), password = "  ")
        assertEquals(before, storedPassword())
        assertFalse(same.serverChanged || same.passwordChanged || same.fromChanged || same.publicUrlChanged)

        val kept = development.saveMail(password = "  ", from = "other@mail.test")
        assertEquals(PASSWORD, cipher.decrypt(storedPassword(), SEAL.replace(FROM, "other@mail.test").replace("17:other", "15:other")))
        assertFalse(kept.serverChanged)
        assertFalse(kept.passwordChanged)
        assertTrue(kept.fromChanged)
        assertFalse(kept.publicUrlChanged)
        val moved = development.saveMail(password = null, publicUrl = null)
        assertTrue(moved.fromChanged && moved.publicUrlChanged)
        assertFalse(moved.serverChanged || moved.passwordChanged)
        assertEquals(PASSWORD, assertIs<MailSettingsNow.Smtp>(development.current()).server.password)
        development.saveMail(password = null)

        val row = row()
        val others: List<Pair<String, suspend () -> Unit>> = listOf(
            "host" to { development.saveMail(host = OTHER_HOST, password = null) },
            "port" to { development.saveMail(port = 2525, password = null) },
            "encryption" to { development.saveMail(encryption = MailEncryption.TLS, password = null) },
            "username" to { development.saveMail(username = "somebody-else", password = null) },
        )
        for ((changed, save) in others) {
            val message = refused("password", OTHER_HOST) { save() }
            assertFalse(PASSWORD in message, changed)
            refused("password") { development.saveMail(MailTransport.OFF, host = OTHER_HOST, password = null) }
            assertEquals(row, row(), changed)
        }

        // Switching off keeps everything, and on again needs nothing to be typed.
        val off = development.saveMail(MailTransport.OFF, password = null)
        assertFalse(off.serverChanged)
        assertEquals(row.split("|")[5], storedPassword())
        assertEquals(MailSettingsNow.Off, development.current())
        assertTrue(development.state().hasPassword)
        assertEquals(HOST, development.state().host)
        development.saveMail(password = null)
        assertIs<MailSettingsNow.Smtp>(development.current())

        // Another address while mail is off is sealed too, so that switching on finds a password that opens.
        development.saveMail(MailTransport.OFF, password = null, publicUrl = "https://other.mail.test")
        development.saveMail(password = null, publicUrl = "https://other.mail.test")
        assertEquals("https://other.mail.test", assertIs<MailSettingsNow.Smtp>(development.current()).publicUrl)

        val elsewhere = development.saveMail(host = OTHER_HOST, password = "another-password")
        assertTrue(elsewhere.serverChanged && elsewhere.passwordChanged)
        assertEquals("another-password", cipher.decrypt(storedPassword(), SEAL.replace("14:$HOST", "${OTHER_HOST.length}:$OTHER_HOST")))

        val anonymous = development.saveMail(host = OTHER_HOST, username = null, password = null)
        assertTrue(anonymous.passwordChanged, "the stored password is forgotten")
        assertFalse(development.state().hasPassword)
    }

    @Test
    fun `a row changed with SQL sends nothing`() = runBlocking<Unit> {
        val changes = listOf(
            "host = '$OTHER_HOST'", "port = 2525", "encryption = 'TLS'", "username = 'somebody-else'", "username = NULL",
            "password_enc = 'not an envelope'", "from_address = 'somebody@mail.test'", "public_url = 'https://elsewhere.test'",
            "public_url = NULL",
        )
        for (change in changes) {
            MailSettingsDatabase.emptySettings()
            development.saveMail()
            MailSettingsDatabase.sql("UPDATE mail_settings SET $change")

            assertEquals(MailSettingsNow.Unusable, development.current(), change)
            assertTrue(development.state().passwordUnreadable, change)
            assertTrue(development.state().unusable, change)
        }

        MailSettingsDatabase.emptySettings()
        development.saveMail()
        MailSettingsDatabase.sql("UPDATE mail_settings SET host = '$OTHER_HOST'")
        val stored = storedPassword()
        // Also where the form sends what the row says now.
        refused("password") { development.saveMail(host = OTHER_HOST, password = null) }
        refused("password") {
            development.target(MailSettingsTestRequest(OTHER_HOST, 587, MailEncryption.STARTTLS, USERNAME, null, FROM))
        }
        // Whoever cannot read it can still switch mail off.
        val off = development.saveMail(MailTransport.OFF, host = OTHER_HOST, password = null)
        assertFalse(off.serverChanged)
        assertEquals(stored, storedPassword())
        assertFalse(development.state().unusable, "off is not unusable")

        // Without a sign-in too: the empty text is sealed to the server.
        development.saveMail(host = OTHER_HOST, username = null, password = null)
        MailSettingsDatabase.sql("UPDATE mail_settings SET host = '$HOST'")
        assertEquals(MailSettingsNow.Unusable, development.current())
        assertTrue(development.state().passwordUnreadable)
        assertTrue(development.state().unusable)
        val again = development.saveMail(username = null, password = null)
        assertTrue(again.serverChanged, "the audit says that mail goes to another server than the one last saved")
        assertFalse(development.saveMail(username = null, password = null).serverChanged)
        assertIs<MailSettingsNow.Smtp>(development.current())
        MailSettingsDatabase.sql("UPDATE mail_settings SET host = '${HOST.uppercase()}'")
        assertIs<MailSettingsNow.Smtp>(development.current(), "the same host in other letters")
    }

    @Test
    fun `no two rows have the same seal`() {
        fun seal(username: String?, from: String?, publicUrl: String?) =
            mailPasswordSeal(HOST, 25, MailEncryption.NONE, username, from, publicUrl)
        assertNotEquals(seal("a\nb", "c", "d"), seal("a", "b\nc", "d"), "a line break does not move a value on")
        assertNotEquals(seal(null, FROM, null), seal("", FROM, null))
        assertNotEquals(seal(null, FROM, null), seal(null, FROM, "-"))
    }

    @Test
    fun `links that were pointed elsewhere with SQL are sent only after an administrator saved them`() = runBlocking<Unit> {
        for (username in listOf(USERNAME, null)) {
            MailSettingsDatabase.emptySettings()
            development.saveMail(username = username, password = PASSWORD.takeIf { username != null })
            val stored = storedPassword()
            MailSettingsDatabase.sql("UPDATE mail_settings SET public_url = 'https://elsewhere.test'")
            assertEquals(MailSettingsNow.Unusable, production.current())

            // Switching off does not take the warning back, whatever the form sends for the address.
            development.saveMail(MailTransport.OFF, username = username, password = null, publicUrl = "https://elsewhere.test")
            assertEquals(stored, storedPassword())
            assertTrue(development.state().passwordUnreadable)
            if (username != null) {
                // Neither does it make the address good, nor does a test, which has no password to use.
                refused("password") { development.saveMail(password = null, publicUrl = "https://elsewhere.test") }
                refused("password") {
                    development.target(MailSettingsTestRequest(HOST, 587, MailEncryption.STARTTLS, USERNAME, null, FROM))
                }
                // Set back to what was saved, it needs nothing.
                development.saveMail(password = null)
                assertEquals(stored, storedPassword())
            } else {
                // Without a sign-in there is nothing to type: the administrator who was warned saves, and the audit tells of it.
                val again = development.saveMail(username = null, password = null, publicUrl = "https://elsewhere.test")
                assertTrue(again.serverChanged)
                assertFalse(development.state().passwordUnreadable)
                development.saveMail(username = null, password = null)
            }
            assertEquals(PUBLIC_URL, assertIs<MailSettingsNow.Smtp>(production.current()).publicUrl)
        }
    }

    @Test
    fun `a password that an older version stored is entered again`() = runBlocking<Unit> {
        development.saveMail()
        MailSettingsDatabase.sql("UPDATE mail_settings SET password_enc = '${cipher.encrypt(PASSWORD, OLD_SEAL)}'")
        val old = storedPassword()

        for (rewrite in listOf(false, true)) assertEquals(SettledMailPassword.UNREADABLE, development.settlePassword(rewrite))
        assertEquals(old, storedPassword())
        assertEquals(MailSettingsNow.Unusable, development.current())
        assertTrue(development.state().passwordUnreadable)
        refused("password") { development.saveMail(password = null) }
        val again = development.saveMail()
        assertTrue(again.serverChanged && again.passwordChanged)
        assertFalse(again.fromChanged || again.publicUrlChanged)
        assertIs<MailSettingsNow.Smtp>(development.current())
    }

    @Test
    fun `without a sign-in the row stays sealed while mail is off`() = runBlocking<Unit> {
        development.saveMail(MailTransport.OFF, username = null, password = null)
        assertFalse(development.state().passwordUnreadable)
        assertFalse(development.state().hasPassword)
        MailSettingsDatabase.sql("UPDATE mail_settings SET public_url = 'https://elsewhere.test'")
        assertTrue(development.state().passwordUnreadable)
        assertEquals(MailSettingsNow.Off, development.current())

        // Set back to what it was, it opens; without a server there is nothing to seal.
        development.saveMail(MailTransport.OFF, username = null, password = null)
        assertFalse(development.state().passwordUnreadable)
        development.saveMail(MailTransport.OFF, host = null, port = null, encryption = null, username = null, password = null)
        assertEquals("-", storedPassword())
    }

    @Test
    fun `a word or a value that may not be used sends nothing`() = runBlocking<Unit> {
        for (change in listOf("from_address = 'Hypatia <$FROM>'", "host = 'smtp.mail.test/x'", "encryption = 'SSL'")) {
            MailSettingsDatabase.emptySettings()
            development.saveMail()
            MailSettingsDatabase.sql("UPDATE mail_settings SET $change")
            assertEquals(MailSettingsNow.Unusable, development.current(), change)
            assertTrue(development.state().unusable, change)
        }
        assertNull(development.state().encryption)

        MailSettingsDatabase.sql("UPDATE mail_settings SET transport = 'PIGEON'")
        assertEquals(MailSettingsNow.Off, development.current())
        assertEquals(MailTransport.OFF, development.state().transport)
        assertFalse(development.state().unusable)
    }

    @Test
    fun `mail off or to the log needs no server, and a server may be an IPv6 address`() = runBlocking<Unit> {
        for (transport in listOf(MailTransport.OFF, MailTransport.LOG)) {
            development.saveMail(
                transport, host = null, port = null, encryption = null, username = null, password = null, from = null,
                publicUrl = null,
            )
            assertEquals("$transport|-|-|-|-|-|-|-", row().substringBeforeLast('|'))
            assertFalse(development.state().unusable)
        }

        development.saveMail(host = "2001:db8::25")
        assertEquals("2001:db8::25", assertIs<MailSettingsNow.Smtp>(development.current()).server.host)
        assertEquals(PASSWORD, cipher.decrypt(storedPassword(), SEAL.replace("14:$HOST", "12:2001:db8::25")))
        assertFalse(development.saveMail(host = "2001:DB8::25", password = null).serverChanged)
    }

    @Test
    fun `an old revision and a row that is held are a conflict`() = runBlocking<Unit> {
        development.saveMail()
        val before = row()

        assertFailsWith<MailSettingsChanged> { development.saveMail(MailTransport.OFF, revision = 0) }
        assertEquals(before, row())

        MailSettingsDatabase.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("SELECT 1 FROM mail_settings FOR UPDATE") }
            try {
                withTimeout(30.seconds) {
                    assertFailsWith<DatabaseBusyException> { development.saveMail(MailTransport.OFF, revision = 1) }
                }
            } finally {
                holder.rollback()
            }
        }
        assertEquals(before, row())
    }

    @Test
    fun `a refusal names the member and holds no value`() = runBlocking<Unit> {
        val long = "x".repeat(1_001)
        val cases: List<Triple<String, String?, suspend () -> Unit>> = listOf(
            Triple("host", "bad host", { development.saveMail(host = "bad host") }),
            Triple("host", "smtp.mail.test/inbox", { development.saveMail(host = "smtp.mail.test/inbox") }),
            Triple("host", "user@smtp.mail.test", { development.saveMail(host = "user@smtp.mail.test") }),
            Triple("host", null, { development.saveMail(host = "a".repeat(254)) }),
            Triple("host", null, { development.saveMail(host = " ") }),
            Triple("port", null, { development.saveMail(port = 0) }),
            Triple("port", "70000", { development.saveMail(port = 70_000) }),
            Triple("port", null, { development.saveMail(port = null) }),
            Triple("encryption", null, { development.saveMail(encryption = null) }),
            Triple("username", "two\nlines", { development.saveMail(username = "two\nlines") }),
            Triple("username", null, { development.saveMail(username = "u".repeat(321)) }),
            Triple("password", long, { development.saveMail(password = long) }),
            Triple("password", "one\u0000two", { development.saveMail(password = "one\u0000two") }),
            Triple("password", PASSWORD, { development.saveMail(username = null) }),
            Triple("password", null, { development.saveMail(password = null) }),
            Triple("from", null, { development.saveMail(from = null) }),
            Triple("from", "nobody", { development.saveMail(from = "nobody") }),
            Triple("from", "Hypatia", { development.saveMail(from = "Hypatia <$FROM>") }),
            Triple("from", "second@mail.test", { development.saveMail(from = "$FROM, second@mail.test") }),
            Triple("from", "team:", { development.saveMail(from = "team:$FROM;") }),
            Triple("from", "comment", { development.saveMail(from = "$FROM (comment)") }),
            Triple("from", "Bcc:", { development.saveMail(from = "$FROM\r\nBcc: x@mail.test") }),
            Triple("from", null, { development.saveMail(from = "a".repeat(64) + "@" + "b.".repeat(96) + "test") }),
            Triple("from", "\u00FC@b.test", { development.saveMail(from = "\u00FC@b.test") }),
            Triple("from", "a@b\u00FC.test", { development.saveMail(from = "a@b\u00FC.test") }),
            Triple("from", "hlava\u010D", { development.saveMail(from = "hlava\u010D@b.test") }),
            Triple("from", "\u202E", { development.saveMail(from = "a\u202E@b.test") }),
            Triple("from", "\u2028", { development.saveMail(from = "a\u2028@b.test") }),
            Triple("from", "\u00A0", { development.saveMail(from = "a\u00A0@b.test") }),
            Triple("from", "two words", { development.saveMail(from = "\"two words\"@b.test") }),
            Triple("publicUrl", "/path", { development.saveMail(publicUrl = "https://hypatia.mail.test/path") }),
            Triple("publicUrl", "secret", { development.saveMail(publicUrl = "https://secret@hypatia.mail.test") }),
            Triple("publicUrl", "token", { development.saveMail(publicUrl = "https://hypatia.mail.test?token=1") }),
            Triple("publicUrl", "ftp", { development.saveMail(publicUrl = "ftp://hypatia.mail.test") }),
            Triple("host", "bad host", { development.saveMail(MailTransport.OFF, host = "bad host") }),
            Triple("host", null, { development.saveMail(MailTransport.OFF, host = null) }),
        )
        for ((member, value, save) in cases) refused(member, value) { save() }
        assertEquals("-|-|-|-|-|-|-|-|0", row(), "nothing was written")

        val tests = listOf(
            "host" to MailSettingsTestRequest("", 587, MailEncryption.STARTTLS, null, null, FROM),
            "port" to MailSettingsTestRequest(HOST, 0, MailEncryption.STARTTLS, null, null, FROM),
            "from" to MailSettingsTestRequest(HOST, 587, MailEncryption.STARTTLS, null, null, " "),
            "password" to MailSettingsTestRequest(HOST, 587, MailEncryption.STARTTLS, null, PASSWORD, FROM),
        )
        for ((member, request) in tests) refused(member, PASSWORD) { development.target(request) }
    }

    @Test
    fun `production refuses the log, a plain public address and a sign-in in the clear, and judges the stored row so`() =
        runBlocking<Unit> {
            refused("transport") { production.saveMail(MailTransport.LOG) }
            refused("encryption") { production.saveMail(encryption = MailEncryption.NONE) }
            refused("publicUrl") { production.saveMail(publicUrl = "http://hypatia.mail.test") }
            refused("encryption") {
                production.target(MailSettingsTestRequest(HOST, 25, MailEncryption.NONE, USERNAME, PASSWORD, FROM))
            }

            development.saveMail(MailTransport.LOG, publicUrl = "http://localhost:8092")
            assertEquals("http://localhost:8092", assertIs<MailSettingsNow.Log>(development.current()).publicUrl)
            assertEquals(MailSettingsNow.Off, production.current())
            assertEquals(MailTransport.OFF, production.state().transport)

            // Sealed for the connection in the clear, so that the password opens and the mode alone refuses.
            development.saveMail(encryption = MailEncryption.NONE, publicUrl = "http://localhost:8092")
            assertEquals(PASSWORD, assertIs<MailSettingsNow.Smtp>(development.current()).server.password)
            assertEquals(MailSettingsNow.Unusable, production.current())
            assertTrue(production.state().unusable)
            assertFalse(development.state().unusable)

            // Switched off as it is, keeping its settings; on again it is refused.
            production.saveMail(MailTransport.OFF, encryption = MailEncryption.NONE, password = null)
            val inTheClear = SEAL.replace("8:STARTTLS", "4:NONE")
            assertEquals(PASSWORD, cipher.decrypt(storedPassword(), inTheClear), "for the address it is saved with")
            assertEquals(MailSettingsNow.Off, production.current())
            refused("encryption") { production.saveMail(encryption = MailEncryption.NONE, password = null) }

            development.saveMail(publicUrl = "http://localhost:8092")
            assertNull(assertIs<MailSettingsNow.Smtp>(production.current()).publicUrl, "no link starts with http")
        }

    @Test
    fun `a test takes the stored password only for the stored server`() = runBlocking<Unit> {
        development.saveMail()

        val same = development.target(MailSettingsTestRequest(HOST.uppercase(), 587, MailEncryption.STARTTLS, USERNAME, "", FROM))
        assertTrue(same.storedServer)
        assertEquals(PASSWORD, same.server.password)

        val others = listOf(
            MailSettingsTestRequest(OTHER_HOST, 587, MailEncryption.STARTTLS, USERNAME, null, FROM),
            MailSettingsTestRequest(HOST, 2525, MailEncryption.STARTTLS, USERNAME, null, FROM),
            MailSettingsTestRequest(HOST, 587, MailEncryption.TLS, USERNAME, null, FROM),
            MailSettingsTestRequest(HOST, 587, MailEncryption.STARTTLS, "somebody-else", null, FROM),
        )
        for (request in others) refused("password", PASSWORD) { development.target(request) }

        val typed = development.target(MailSettingsTestRequest(OTHER_HOST, 587, MailEncryption.STARTTLS, USERNAME, "typed", FROM))
        assertFalse(typed.storedServer)
        assertEquals("typed", typed.server.password)

        val anonymous = development.target(MailSettingsTestRequest(OTHER_HOST, 25, MailEncryption.NONE, null, null, FROM))
        assertEquals("", anonymous.server.password)
        assertEquals(1, development.state().revision, "a test saves nothing")
    }

    @Test
    fun `those who are sent a code are counted`() = runBlocking<Unit> {
        assertEquals(CodeByMail(0, 0), development.state().codeByMail, "the seeded administrator is sent no code")
        val users = UserService(MailSettingsDatabase.database)
        val hash = hashPassword("pw", cost = 4)
        suspend fun account(role: UserRole, passwordHash: String? = hash): UInt = users.create(
            User(name = "Ada", email = uniqueEmail("code-by-mail"), passwordHash = passwordHash, role = role, language = "en"),
        )
        fun codesOn(id: UInt) = MailSettingsDatabase.sql("DELETE FROM user_disabled_features WHERE user_id = $id")

        codesOn(account(UserRole.USER))
        codesOn(account(UserRole.USER))
        codesOn(account(UserRole.ADMIN))
        account(UserRole.ADMIN)
        codesOn(account(UserRole.ADMIN, passwordHash = null))
        val deleted = account(UserRole.ADMIN)
        codesOn(deleted)
        MailSettingsDatabase.sql("UPDATE users SET marked_as_deleted = TRUE WHERE id = $deleted")
        val robot = account(UserRole.USER)
        codesOn(robot)
        MailSettingsDatabase.sql("UPDATE users SET service_account = TRUE WHERE id = $robot")
        try {
            assertEquals(CodeByMail(people = 3, administrators = 1), development.state().codeByMail)
        } finally {
            // The tests share this database, in whatever order they run.
            MailSettingsDatabase.sql("UPDATE users SET marked_as_deleted = TRUE WHERE email LIKE 'code-by-mail-%'")
        }
    }

    @Test
    fun `the password is encrypted under the new key at startup while the old key is the previous one`() {
        val keyA = strongEncryptionKey()
        val keyB = strongEncryptionKey()
        var underA = ""
        testApplication {
            startedWith("security.encryption.key" to keyA)
            application.attributes[MailSettingsServiceKey].saveMail()
            underA = storedPassword()
            assertEquals(PASSWORD, FieldCipher(keyA).decrypt(underA, SEAL))
        }

        testApplication {
            startedWith("security.encryption.key" to keyB, "security.encryption.previousKey" to keyA)

            val underB = storedPassword()
            assertNotEquals(underA, underB)
            assertEquals(PASSWORD, FieldCipher(keyB).decrypt(underB, SEAL), "readable with the new key alone")
            assertEquals("1", MailSettingsDatabase.rows("SELECT revision FROM mail_settings").single(), "not a save")
        }

        testApplication {
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val stored = storedPassword()
            try {
                startedWith("security.encryption.key" to strongEncryptionKey())
                assertContains(log.text(), "the stored mail password cannot be read")
                assertFalse(PASSWORD in log.text())
            } finally {
                log.detach()
            }
            assertEquals(stored, storedPassword(), "left as it was: the right key may come back")
        }
    }

    @Test
    fun `the sealed empty text is re-encrypted too, and an empty row has nothing to settle`() = runBlocking<Unit> {
        assertEquals(SettledMailPassword.ABSENT, development.settlePassword(rewrite = true))

        val old = strongEncryptionKey()
        val rotated = MailSettingsService(
            MailSettingsDatabase.database, FieldCipher(strongEncryptionKey(), old), developmentMode = true,
        )
        MailSettingsService(MailSettingsDatabase.database, FieldCipher(old), developmentMode = true)
            .saveMail(username = null, password = null)
        val before = storedPassword()

        assertEquals(SettledMailPassword.KEPT, rotated.settlePassword(rewrite = false))
        assertEquals(before, storedPassword())
        assertEquals(SettledMailPassword.REWRITTEN, rotated.settlePassword(rewrite = true))
        assertNotEquals(before, storedPassword())
        assertEquals(SettledMailPassword.UNREADABLE, development.settlePassword(rewrite = true))
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.startedWith(vararg extra: Pair<String, String>) {
        configureApp(
            "postgres.jdbcUrl" to MailSettingsDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to MailSettingsDatabase.r2dbcUrl,
            *extra,
        )
        startApplication()
    }
}
