package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.auth.sso.SettledSsoSecret
import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.SsoNeedsPasswordAdministrator
import ch.nokillswit.auth.sso.SsoNotTested
import ch.nokillswit.auth.sso.SsoSettingsChanged
import ch.nokillswit.auth.sso.SsoSettingsRequest
import ch.nokillswit.auth.sso.SsoSettingsService
import ch.nokillswit.auth.sso.SsoSettingsServiceKey
import ch.nokillswit.auth.sso.SsoStanding
import ch.nokillswit.auth.sso.SsoTestRecord
import ch.nokillswit.auth.sso.SsoTested
import ch.nokillswit.auth.sso.ssoInUseSeal
import ch.nokillswit.auth.sso.ssoSecretSeal
import ch.nokillswit.auth.sso.storedSsoGate
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailSettingsService
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.server.plugins.BadRequestException
import java.sql.SQLException
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val ISSUER = "https://idp.sso.test/realms/a"
private const val OTHER_ISSUER = "https://idp.sso.test/realms/b"
private const val CLIENT_ID = "hypatia-client"
private const val SECRET = "a-client-secret-nobody-may-see"
private const val OTHER_SECRET = "another-client-secret-nobody-may-see"
private const val SCOPES = "openid email profile"
private const val PUBLIC_URL = "https://hypatia.sso.test"
private const val REDIRECT = "$PUBLIC_URL/api/v1/login/sso/callback"
private const val FORM = "SELECT enabled, label, auto_provision, allowed_email_domains, issuer, client_id, client_secret_enc, scopes " +
    "FROM sso_settings"
private const val IN_USE = "SELECT used_issuer, used_client_id, used_client_secret_enc, used_scopes, used_redirect_uri, tested_at, " +
    "tested_by FROM sso_settings"
private const val NOTHING_IN_USE = "-|-|-|-|-|-|-"

/** The single sign-on and mail rows of [ScheduledCopyDatabase] as its migrations left them. */
internal fun emptySsoAndMailSettings() = ScheduledCopyDatabase.sql(
    "UPDATE sso_settings SET enabled = FALSE, label = 'Okta', auto_provision = FALSE, allowed_email_domains = '', " +
        "issuer = NULL, client_id = NULL, client_secret_enc = NULL, scopes = DEFAULT, used_issuer = NULL, " +
        "used_client_id = NULL, used_client_secret_enc = NULL, used_scopes = NULL, used_redirect_uri = NULL, tested_at = NULL, " +
        "tested_by = NULL, revision = 0, updated_at = NULL, updated_by = NULL",
    "UPDATE mail_settings SET transport = NULL, public_url = NULL, revision = 0, updated_at = NULL, updated_by = NULL",
)

/** Each row of [ScheduledCopyDatabase] that [query] answers, as its columns with a bar between them. */
internal fun ssoRows(query: String): List<String> = ScheduledCopyDatabase.connect().use { db ->
    db.createStatement().use { statement ->
        statement.executeQuery(query).use { result ->
            val width = result.metaData.columnCount
            generateSequence { if (result.next()) (1..width).joinToString("|") { result.getString(it) ?: "-" } else null }.toList()
        }
    }
}

/**
 * The single sign-on settings that an administrator sets (`auth/sso/SsoSettingsService.kt`): the settings as entered beside the copy
 * in use, what each client secret is tied to, what is refused and what is said of it. The settings are one row, so these run on a
 * database that is not the shared one.
 */
class SsoSettingsServiceTest {
    private val cipher = FieldCipher(strongEncryptionKey())
    private val development = SsoSettingsService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
    private val production = SsoSettingsService(ScheduledCopyDatabase.database, cipher, developmentMode = false)
    private val users = UserService(ScheduledCopyDatabase.database)

    @BeforeTest
    fun emptySettings() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = '$PUBLIC_URL'")
    }

    /** The other tests of this database expect the rows and the accounts as they were. */
    @AfterTest
    fun leaveNothing() {
        emptySsoAndMailSettings()
        ScheduledCopyDatabase.sql("UPDATE users SET marked_as_deleted = TRUE WHERE email LIKE 'sso-settings-%'")
    }

    private fun value(query: String): String = ssoRows(query).single()

    private fun form() = value(FORM)

    private fun inUse() = value(IN_USE)

    private fun formSecret() = value("SELECT client_secret_enc FROM sso_settings")

    private fun usedSecret() = value("SELECT used_client_secret_enc FROM sso_settings")

    private fun revision() = value("SELECT revision FROM sso_settings").toLong()

    private suspend fun SsoSettingsService.saveSso(
        issuer: String? = ISSUER,
        clientId: String? = CLIENT_ID,
        clientSecret: String? = SECRET,
        scopes: String? = SCOPES,
        label: String? = "Acme",
        domains: List<String> = emptyList(),
        autoProvision: Boolean = false,
        enabled: Boolean = false,
        revision: Long? = null,
        by: UInt? = null,
    ) = save(
        SsoSettingsRequest(
            label, issuer, clientId, clientSecret, scopes, domains, autoProvision, enabled, revision ?: revision(),
        ),
        actingUserId = by,
    )

    private suspend fun account(
        role: UserRole = UserRole.ADMIN,
        withPassword: Boolean = true,
        ssoSubject: String? = null,
    ): UInt = users.create(
        User(
            name = "Sso Settings Admin",
            email = uniqueEmail("sso-settings"),
            passwordHash = if (withPassword) hashPassword("pw", cost = 4) else null,
            role = role,
            ssoIssuer = ssoSubject?.let { ISSUER },
            ssoSubject = ssoSubject,
        ),
    )

    private fun authVersion(id: UInt) = value("SELECT auth_version FROM users WHERE id = $id").toLong()

    private fun connection(
        issuer: String = ISSUER,
        clientId: String = CLIENT_ID,
        secret: String = SECRET,
        scopes: String = SCOPES,
        redirectUri: String = REDIRECT,
    ) = SsoConnection(issuer, clientId, secret, scopes, redirectUri)

    private fun inAnHour() = System.currentTimeMillis() + 3_600_000

    /** A session of [admin], as a sign-in leaves it, and its id. */
    private fun session(admin: UInt): String = UUID.randomUUID().toString().also {
        ScheduledCopyDatabase.sql(
            "INSERT INTO auth_sessions (id, user_id, auth_version, expires_at) " +
                "VALUES ('$it', $admin, ${authVersion(admin)}, ${inAnHour()})",
        )
    }

    /** A test sign-in that [admin] started on the row as it is now. */
    private fun testBy(admin: UInt, connection: SsoConnection = connection()) =
        SsoTested(revision(), connection, admin, authVersion(admin), session(admin))

    /** A saved form and a passed test of it, by a new administrator. */
    private suspend fun SsoSettingsService.savedAndTested(connection: SsoConnection = connection()): UInt {
        val admin = account()
        saveSso()
        assertIs<SsoTestRecord.Recorded>(recordTest(testBy(admin, connection)))
        return admin
    }

    private suspend fun refused(member: String, secret: String? = null, block: suspend () -> Unit): String {
        val message = assertFailsWith<BadRequestException> { block() }.message.orEmpty()
        assertTrue(message.startsWith(member), "expected $member first: $message")
        if (secret != null) assertFalse(secret in message, "a refusal holds no value: $message")
        return message
    }

    @Test
    fun `a new installation has single sign-on off and nothing entered`() = runBlocking<Unit> {
        val state = development.state()
        assertFalse(state.enabled)
        assertFalse(state.inEffect)
        assertEquals("Okta", state.label)
        assertNull(state.issuer)
        assertNull(state.clientId)
        assertFalse(state.hasClientSecret)
        assertFalse(state.clientSecretUnreadable)
        assertEquals(SCOPES, state.scopes)
        assertEquals(emptyList(), state.allowedEmailDomains)
        assertFalse(state.autoProvision)
        assertFalse(state.tested)
        assertNull(state.inUse)
        assertEquals(REDIRECT, state.redirectUri)
        assertEquals("$PUBLIC_URL/login", state.postLogoutRedirectUri)
        assertTrue(state.httpAllowed)
        assertFalse(production.state().httpAllowed)
        assertEquals(0, state.revision)
        assertNull(state.updatedAt)
        assertNull(state.updatedByName)
        assertNull(development.current())
    }

    @Test
    fun `the redirect address comes from the public address of the mail settings, where that may be used`() = runBlocking<Unit> {
        for ((address, redirect) in listOf(
            "NULL" to null,
            "''" to null,
            "'https://hypatia.sso.test/'" to REDIRECT,
            "'https://hypatia.sso.test/path'" to null,
            // Too long once the callback path follows it.
            "'https://' || repeat('a', 2030) || '.test'" to null,
        )) {
            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = $address")
            val state = development.state()
            assertEquals(redirect, state.redirectUri, address)
            assertEquals(redirect?.let { "$PUBLIC_URL/login" }, state.postLogoutRedirectUri, address)
        }
        ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = 'http://localhost:8092'")
        assertEquals("http://localhost:8092/api/v1/login/sso/callback", development.state().redirectUri)
        assertNull(production.state().redirectUri, "no sign-in over http")
    }

    @Test
    fun `a save writes the form as judged, the secret sealed to issuer and client ID, and nothing in use`() = runBlocking<Unit> {
        val admin = account()
        val saved = development.save(
            SsoSettingsRequest(
                " Acme ID ", " $ISSUER ", " $CLIENT_ID ", "  $SECRET \n", "  openid   email groups ",
                listOf(" @Example.com", "", "corp.example.com", "EXAMPLE.com"), autoProvision = true, enabled = false, revision = 0,
            ),
            actingUserId = admin,
        )

        assertEquals(1, saved.revision)
        assertFalse(saved.enabled)
        assertTrue(saved.autoProvision)
        assertFalse(saved.enabledChanged)
        assertTrue(saved.autoProvisionChanged && saved.connectionChanged && saved.secretChanged)
        assertTrue(saved.labelChanged && saved.domainsChanged)
        val stored = formSecret()
        assertTrue(stored.startsWith(FieldCipher.PREFIX), "encrypted")
        assertFalse(SECRET in form())
        assertEquals(SECRET, cipher.decrypt(stored, ssoSecretSeal(ISSUER, CLIENT_ID)))
        assertEquals("f|Acme ID|t|example.com,corp.example.com|$ISSUER|$CLIENT_ID|$stored|openid email groups", form())
        assertEquals(NOTHING_IN_USE, inUse())

        val state = development.state()
        assertEquals("Acme ID", state.label)
        assertEquals(listOf("example.com", "corp.example.com"), state.allowedEmailDomains)
        assertTrue(state.hasClientSecret)
        assertFalse(state.clientSecretUnreadable)
        assertFalse(state.tested)
        assertNull(state.inUse)
        assertNotNull(state.updatedAt)
        assertEquals("Sso Settings Admin", state.updatedByName)
        assertNull(development.current())

        val again = development.saveSso(
            label = "Acme ID", scopes = "openid email groups", clientSecret = null,
            domains = listOf("corp.example.com", "example.com"), autoProvision = true,
        )
        assertFalse(again.connectionChanged || again.secretChanged || again.labelChanged || again.domainsChanged)
        assertFalse(again.autoProvisionChanged)
        assertEquals(stored, formSecret())

        development.saveSso(label = " ", scopes = " ", clientSecret = "")
        assertEquals("Okta", development.state().label)
        assertEquals(SCOPES, development.state().scopes)
    }

    @Test
    fun `a passed test puts exactly the tested values into use, under a seal of their own`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val formBefore = form()
        val tested = testBy(admin, connection(scopes = "openid email", secret = OTHER_SECRET))

        val record = assertIs<SsoTestRecord.Recorded>(development.recordTest(tested))

        assertEquals(2, record.revision)
        assertEquals(2, revision())
        assertTrue(record.inUseChanged)
        assertEquals(formBefore, form(), "a test changes nothing of the form")
        val stored = usedSecret()
        assertEquals(OTHER_SECRET, cipher.decrypt(stored, ssoInUseSeal(ISSUER, CLIENT_ID, "openid email", REDIRECT)))
        assertEquals("$ISSUER|$CLIENT_ID|$stored|openid email|$REDIRECT", inUse().split("|").take(5).joinToString("|"))
        assertEquals("$admin", value("SELECT tested_by FROM sso_settings"))
        val state = development.state()
        val copy = assertNotNull(state.inUse)
        assertEquals(ISSUER, copy.issuer)
        assertEquals(CLIENT_ID, copy.clientId)
        assertEquals("openid email", copy.scopes)
        assertEquals(REDIRECT, copy.redirectUri)
        assertEquals("Sso Settings Admin", copy.testedByName)
        assertTrue(copy.testedAt > 0)
        assertFalse(copy.unreadable)
        assertFalse(state.tested, "the form has other scopes and another secret than the test ran with")
        assertNull(state.updatedByName, "a test is not a save")
        assertNull(development.current(), "off")

        assertIs<SsoTestRecord.Recorded>(development.recordTest(testBy(admin)))
        assertTrue(development.state().tested)
        val again = assertIs<SsoTestRecord.Recorded>(development.recordTest(testBy(admin)))
        assertFalse(again.inUseChanged, "the same values again")
        val otherSecret = assertIs<SsoTestRecord.Recorded>(development.recordTest(testBy(admin, connection(secret = OTHER_SECRET))))
        assertTrue(otherSecret.inUseChanged)
    }

    @Test
    fun `sign-in gets the copy in use while on, and a save does not touch it`() = runBlocking<Unit> {
        val admin = development.savedAndTested()
        development.saveSso(clientSecret = null, domains = listOf("example.com"), autoProvision = true, enabled = true)

        val now = assertNotNull(development.current())
        assertEquals("Acme", now.label)
        assertEquals(setOf("example.com"), now.allowedEmailDomains)
        assertTrue(now.autoProvision)
        assertEquals(ISSUER, now.connection.issuer)
        assertEquals(CLIENT_ID, now.connection.clientId)
        assertEquals(SECRET, now.connection.clientSecret)
        assertEquals(SCOPES, now.connection.scopes)
        assertEquals(REDIRECT, now.connection.redirectUri)
        assertEquals("$PUBLIC_URL/login", now.connection.postLogoutRedirectUri)
        assertTrue(development.state().inEffect)
        assertNotNull(production.current())

        val copy = inUse()
        val saved = development.saveSso(issuer = OTHER_ISSUER, clientSecret = OTHER_SECRET, label = "Other", enabled = true, by = admin)
        assertTrue(saved.connectionChanged && saved.secretChanged)
        assertEquals(copy, inUse(), "a save never touches the copy in use")
        val after = assertNotNull(development.current())
        assertEquals(ISSUER, after.connection.issuer)
        assertEquals(SECRET, after.connection.clientSecret)
        assertEquals("Other", after.label, "the label counts at the save")
        assertFalse(after.autoProvision)
        assertFalse(development.state().tested)
        assertTrue(development.state().inEffect)

        // The public address changes or goes: the address in use stays, and the change waits for a test.
        development.saveSso(enabled = true)
        assertTrue(development.state().tested)
        for (address in listOf("'https://moved.sso.test'", "NULL")) {
            ScheduledCopyDatabase.sql("UPDATE mail_settings SET public_url = $address")
            assertEquals(REDIRECT, assertNotNull(development.current()).connection.redirectUri, address)
            assertFalse(development.state().tested, address)
        }

        val off = development.saveSso(clientSecret = null, enabled = false)
        assertTrue(off.enabledChanged)
        assertNull(development.current())
        assertFalse(development.state().inEffect)
        assertNotNull(development.state().inUse, "switching off keeps the copy")
        development.saveSso(clientSecret = null, enabled = true)
        assertNotNull(development.current())
    }

    @Test
    fun `the stored secret is kept for the same issuer and client ID and required for another`() = runBlocking<Unit> {
        development.saveSso()
        val before = formSecret()

        val kept = development.saveSso(clientSecret = "  ", scopes = "openid")
        assertEquals(before, formSecret())
        assertFalse(kept.secretChanged)
        assertTrue(kept.connectionChanged)

        val row = form()
        val others: List<suspend () -> Unit> = listOf(
            { development.saveSso(issuer = OTHER_ISSUER, clientSecret = null) },
            // The issuer compares byte for byte.
            { development.saveSso(issuer = "$ISSUER/", clientSecret = null) },
            { development.saveSso(issuer = ISSUER.replace("idp", "IDP"), clientSecret = null) },
            { development.saveSso(clientId = "other-client", clientSecret = null) },
            { development.saveSso(clientId = CLIENT_ID.uppercase(), clientSecret = "") },
        )
        for (save in others) {
            refused("clientSecret", SECRET) { save() }
            assertEquals(row, form())
        }

        development.saveSso(issuer = OTHER_ISSUER, clientSecret = OTHER_SECRET)
        assertEquals(OTHER_SECRET, cipher.decrypt(formSecret(), ssoSecretSeal(OTHER_ISSUER, CLIENT_ID)))

        // Without an issuer or a client ID there is nothing the secret could belong to: it is forgotten.
        val cleared = development.saveSso(issuer = null, clientSecret = null)
        assertTrue(cleared.secretChanged)
        assertFalse(development.state().hasClientSecret)
        // A form that never had a secret is saved as it is, incomplete.
        development.saveSso(clientSecret = null)
        assertFalse(development.state().hasClientSecret)
        assertFalse(development.saveSso(clientId = null, clientSecret = null).secretChanged)
    }

    @Test
    fun `a ciphertext moved from one column to the other does not open`() = runBlocking<Unit> {
        development.savedAndTested()
        development.saveSso(clientSecret = null, enabled = true)
        val entered = formSecret()
        val used = usedSecret()

        ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_secret_enc = used_client_secret_enc")
        assertTrue(development.state().clientSecretUnreadable)
        assertFalse(development.state().tested)
        assertNotNull(development.current(), "the copy in use is as it was")

        ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_secret_enc = '$entered', used_client_secret_enc = '$entered'")
        assertNull(development.current())
        assertFalse(development.state().inEffect)
        assertTrue(assertNotNull(development.state().inUse).unreadable)
        assertFalse(development.state().clientSecretUnreadable)

        ScheduledCopyDatabase.sql("UPDATE sso_settings SET used_client_secret_enc = '$used'")
        assertNotNull(development.current())
    }

    @Test
    fun `no two lists of values give one seal`() {
        assertEquals("sso-v1\n29:$ISSUER\n14:$CLIENT_ID", ssoSecretSeal(ISSUER, CLIENT_ID))
        assertEquals("sso-used-v1\n1:a\n1:b\n6:openid\n1:c", ssoInUseSeal("a", "b", "openid", "c"))
        assertNotEquals(ssoSecretSeal("a\nb", "c"), ssoSecretSeal("a", "b\nc"))
        assertNotEquals(ssoSecretSeal("a\n1:b", "c"), ssoSecretSeal("a", "1:b\nc"))
        assertNotEquals(ssoSecretSeal("ab", "c"), ssoSecretSeal("a", "bc"))
        assertNotEquals(ssoInUseSeal("a", "b", "c\nd", "e"), ssoInUseSeal("a", "b", "c", "d\ne"))
    }

    @Test
    fun `a copy in use that was changed with SQL signs nobody in`() = runBlocking<Unit> {
        val changes = listOf(
            "used_issuer = '$OTHER_ISSUER'", "used_client_id = 'other-client'", "used_scopes = 'openid email'",
            "used_redirect_uri = 'https://elsewhere.test/api/v1/login/sso/callback'", "used_client_secret_enc = 'not an envelope'",
        )
        val admin = account()
        for (change in changes) {
            emptySettings()
            development.saveSso()
            development.recordTest(testBy(admin))
            development.saveSso(clientSecret = null, enabled = true)
            assertNotNull(development.current(), change)

            ScheduledCopyDatabase.sql("UPDATE sso_settings SET $change")

            assertNull(development.current(), change)
            assertFalse(development.state().inEffect, change)
            assertTrue(assertNotNull(development.state().inUse).unreadable, change)
            assertFalse(development.state().clientSecretUnreadable, change)
        }
        ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_id = 'other-client'")
        assertTrue(development.state().clientSecretUnreadable, "the form's secret belongs to the client ID it was entered with")
    }

    @Test
    fun `a second gate over the same database follows a save and a passed test`() = runBlocking<Unit> {
        // Two instances: each has a service and a gate of its own, and nothing of the row is kept by either.
        val first = storedSsoGate(development)
        val second = storedSsoGate(SsoSettingsService(ScheduledCopyDatabase.database, cipher, developmentMode = true))
        assertNull(second.now())

        development.savedAndTested()
        assertNull(second.now(), "passed, and not switched on")
        development.saveSso(clientSecret = null, enabled = true)
        assertEquals("Acme", assertNotNull(second.now()).label)
        assertEquals("Acme", assertNotNull(first.now()).label)

        development.saveSso(
            clientSecret = null, label = "Renamed", domains = listOf("example.com"), autoProvision = true, enabled = true,
        )
        val now = assertNotNull(second.now())
        assertEquals("Renamed", now.label)
        assertEquals(setOf("example.com"), now.allowedEmailDomains)
        assertTrue(now.autoProvision)

        val admin = account()
        development.recordTest(testBy(admin, connection(secret = OTHER_SECRET)))
        assertEquals(OTHER_SECRET, assertNotNull(second.now()).connection.clientSecret)

        development.saveSso(clientSecret = null, enabled = false)
        assertNull(second.now())
    }

    @Test
    fun `how single sign-on stands is told as the gate judges it`() = runBlocking<Unit> {
        assertEquals(SsoStanding.Off, development.standing())
        val plain = "http://idp.sso.test/realms/a"
        val admin = account()
        development.saveSso(issuer = plain)
        development.recordTest(testBy(admin, connection(issuer = plain)))
        assertEquals(SsoStanding.Off, development.standing(), "passed, and not switched on")
        development.saveSso(issuer = plain, clientSecret = null, enabled = true)

        val on = assertIs<SsoStanding.InEffect>(development.standing())
        assertEquals("idp.sso.test", on.issuerHost)
        assertFalse(on.autoProvision || on.domainsRestricted)
        assertFalse(assertIs<SsoStanding.NotInEffect>(production.standing()).secretUnreadable, "http outside development")
        ScheduledCopyDatabase.sql("UPDATE sso_settings SET used_client_secret_enc = 'not an envelope'")
        assertTrue(assertIs<SsoStanding.NotInEffect>(development.standing()).secretUnreadable)
    }

    @Test
    fun `a start says in one line whether single sign-on is in effect, and an unreadable secret once`() {
        val key = strongEncryptionKey()
        fun startSaying(
            encryptionKey: String = key,
            after: suspend (SsoSettingsService) -> Unit = {},
        ): List<Pair<String, ch.qos.logback.classic.Level>> {
            var said = emptyList<Pair<String, ch.qos.logback.classic.Level>>()
            testApplication {
                val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    startedWith("security.encryption.key" to encryptionKey)
                    said = log.events.map { it.formattedMessage to it.level }
                        .filter { (line, _) -> "single sign-on" in line.lowercase() && "test of" !in line }
                    after(application.attributes[SsoSettingsServiceKey])
                } finally {
                    log.detach()
                }
            }
            return said
        }
        val info = ch.qos.logback.classic.Level.INFO
        val warn = ch.qos.logback.classic.Level.WARN

        val off = startSaying { settings ->
            settings.savedAndTested()
            settings.saveSso(clientSecret = null, autoProvision = true, enabled = true)
        }
        assertEquals(listOf("Single sign-on is off" to info), off)

        val anybody = startSaying { settings ->
            settings.saveSso(clientSecret = null, domains = listOf("example.com"), autoProvision = true, enabled = true)
        }.single()
        assertEquals(warn, anybody.second)
        assertContains(anybody.first, "Single sign-on is on (issuer host idp.sso.test) and any identity")

        assertEquals(listOf("Single sign-on is on (issuer host idp.sso.test)" to info), startSaying())

        val unreadable = startSaying(strongEncryptionKey())
        assertEquals(2, unreadable.size, "$unreadable")
        assertContains(unreadable.first().first, "client secret cannot be read")
        assertEquals("Single sign-on is switched on and not in effect" to info, unreadable.last())
    }

    @Test
    fun `the copy in use is judged at every use, so that a value the mode does not allow signs nobody in`() = runBlocking<Unit> {
        val plain = "http://idp.sso.test/realms/a"
        val admin = account()
        development.saveSso(issuer = plain)
        development.recordTest(testBy(admin, connection(issuer = plain)))
        development.saveSso(issuer = plain, clientSecret = null, enabled = true)
        assertNotNull(development.current())
        assertNull(production.current())
        assertFalse(production.state().inEffect)
        assertTrue(production.state().enabled)

        // The issuer as it is stored passes where it could not be entered: the label is saved and it is switched off.
        val entered = formSecret()
        val copy = inUse()
        production.saveSso(issuer = plain, clientSecret = null, label = "Other", enabled = true)
        assertEquals("Other", production.state().label)
        val off = production.saveSso(issuer = plain, clientSecret = null, enabled = false)
        assertTrue(off.enabledChanged)
        assertFalse(off.connectionChanged || off.secretChanged)
        assertEquals(entered, formSecret())
        assertEquals(copy, inUse())
        assertFailsWith<SsoNotTested> { production.saveSso(issuer = plain, clientSecret = null, enabled = true) }
        refused("issuer", "elsewhere") { production.saveSso(issuer = "http://elsewhere.sso.test", clientSecret = SECRET) }
        development.saveSso(issuer = plain, clientSecret = null, enabled = true)

        // A value that may not be used, sealed properly: the judgement alone refuses it.
        val seal = ssoInUseSeal(ISSUER, CLIENT_ID, "email", REDIRECT)
        ScheduledCopyDatabase.sql(
            "UPDATE sso_settings SET used_issuer = '$ISSUER', used_scopes = 'email', " +
                "used_client_secret_enc = '${cipher.encrypt(SECRET, seal)}'",
        )
        assertNull(development.current())
        val elsewhere = "$PUBLIC_URL/elsewhere"
        ScheduledCopyDatabase.sql(
            "UPDATE sso_settings SET used_scopes = 'openid', used_redirect_uri = '$elsewhere', used_client_secret_enc = " +
                "'${cipher.encrypt(SECRET, ssoInUseSeal(ISSUER, CLIENT_ID, "openid", elsewhere))}'",
        )
        assertNull(development.current())
    }

    @Test
    fun `what is stored is taken when it is sent back, and a new value is judged`() = runBlocking<Unit> {
        development.saveSso()
        ScheduledCopyDatabase.sql(
            "UPDATE sso_settings SET label = E'two\\nlines', client_id = E'two\\nlines', scopes = 'email', " +
                "allowed_email_domains = 'not a domain'",
        )
        suspend fun sentBack(
            label: String = "two\nlines",
            clientId: String = "two\nlines",
            scopes: String = "email",
            domain: String = "not a domain",
        ) = development.saveSso(
            label = label, clientId = clientId, clientSecret = null, scopes = scopes, domains = listOf(domain),
        )

        val saved = sentBack()

        assertFalse(saved.labelChanged || saved.connectionChanged || saved.domainsChanged)
        refused("label") { sentBack(label = "other\nlines") }
        refused("clientId") { sentBack(clientId = "other\nlines") }
        refused("scopes") { sentBack(scopes = "profile") }
        refused("allowedEmailDomains") { sentBack(domain = "nor this one") }
    }

    @Test
    fun `a change made with SQL counts as a change when a save or a test puts it right`() = runBlocking<Unit> {
        val admin = development.savedAndTested()
        ScheduledCopyDatabase.sql("UPDATE sso_settings SET issuer = '$OTHER_ISSUER'")

        // Every column is sent as the row has it; only the secret did not belong to the row.
        val saved = development.saveSso(issuer = OTHER_ISSUER)
        assertTrue(saved.connectionChanged && saved.secretChanged)
        assertFalse(development.saveSso(issuer = OTHER_ISSUER).connectionChanged, "the secret of the row belonged to it")

        val changes = listOf(
            "used_issuer = '$OTHER_ISSUER'", "used_client_id = 'other-client'", "used_scopes = 'openid'",
            "used_redirect_uri = 'https://elsewhere.test/api/v1/login/sso/callback'",
        )
        for (change in changes) {
            ScheduledCopyDatabase.sql("UPDATE sso_settings SET $change")
            val record = assertIs<SsoTestRecord.Recorded>(development.recordTest(testBy(admin)), change)
            assertTrue(record.inUseChanged, change)
        }
        assertFalse(assertIs<SsoTestRecord.Recorded>(development.recordTest(testBy(admin))).inUseChanged)
    }

    @Test
    fun `without the row nobody signs in and a start goes on`() = runBlocking<Unit> {
        ScheduledCopyDatabase.sql("DELETE FROM sso_settings")
        try {
            assertNull(development.current())
            for (rewrite in listOf(false, true)) {
                val settled = development.settleSecrets(rewrite)
                assertEquals(SettledSsoSecret.ABSENT to SettledSsoSecret.ABSENT, settled.entered to settled.inUse)
            }
        } finally {
            ScheduledCopyDatabase.sql("INSERT INTO sso_settings (id) VALUES (1)")
        }
    }

    @Test
    fun `switching on needs a copy in use that can be used`() = runBlocking<Unit> {
        assertFailsWith<SsoNotTested> { development.saveSso(enabled = true) }
        assertEquals(0, revision(), "nothing of a refused save is written")
        development.saveSso()
        assertFailsWith<SsoNotTested> { development.saveSso(clientSecret = null, enabled = true) }

        val admin = account()
        development.recordTest(testBy(admin))
        // The key was changed: the copy in use cannot be read.
        val otherKey = SsoSettingsService(ScheduledCopyDatabase.database, FieldCipher(strongEncryptionKey()), developmentMode = true)
        val row = form()
        assertFailsWith<SsoNotTested> { otherKey.saveSso(enabled = true) }
        assertEquals(row, form())

        // Where it was on already, a save that leaves it on goes through, so that the secret can be entered again and tested.
        development.saveSso(clientSecret = null, enabled = true)
        otherKey.saveSso(clientSecret = OTHER_SECRET, enabled = true)
        assertTrue(otherKey.state().enabled)
        assertFalse(otherKey.state().inEffect)
        assertNull(otherKey.current())
        otherKey.recordTest(testBy(admin, connection(secret = OTHER_SECRET)))
        assertNotNull(otherKey.current())
    }

    @Test
    fun `switching on needs an administrator with a password`() = runBlocking<Unit> {
        val admin = development.savedAndTested()
        account(UserRole.USER)
        val hashes = ssoRows("SELECT id, password_hash FROM users WHERE \"role\" = 'ADMIN' AND password_hash IS NOT NULL")
            .map { it.substringBefore('|') to it.substringAfter('|') }
        try {
            ScheduledCopyDatabase.sql("UPDATE users SET password_hash = NULL WHERE \"role\" = 'ADMIN'")
            assertEquals(0, development.state().passwordAdministrators)
            assertFailsWith<SsoNeedsPasswordAdministrator> { development.saveSso(clientSecret = null, enabled = true) }
            assertFalse(development.state().enabled)

            // A deleted administrator counts for nothing.
            ScheduledCopyDatabase.sql("UPDATE users SET password_hash = 'x', marked_as_deleted = TRUE WHERE id = $admin")
            assertFailsWith<SsoNeedsPasswordAdministrator> { development.saveSso(clientSecret = null, enabled = true) }
            ScheduledCopyDatabase.sql("UPDATE users SET marked_as_deleted = FALSE WHERE id = $admin")

            development.saveSso(clientSecret = null, enabled = true)
            // Only the switching on asks: what is on already is saved as before.
            ScheduledCopyDatabase.sql("UPDATE users SET password_hash = NULL WHERE id = $admin")
            development.saveSso(clientSecret = null, enabled = true)
        } finally {
            for ((id, hash) in hashes) ScheduledCopyDatabase.sql("UPDATE users SET password_hash = '$hash' WHERE id = $id")
        }
    }

    @Test
    fun `the accounts that a switch is about are counted`() = runBlocking<Unit> {
        val before = development.state()
        account(UserRole.ADMIN)
        account(UserRole.ADMIN, withPassword = false)
        account(UserRole.USER)
        account(UserRole.USER, withPassword = false, ssoSubject = "subject-${System.nanoTime()}")
        account(UserRole.USER, ssoSubject = "subject-${System.nanoTime()}")
        val gone = account(UserRole.ADMIN, ssoSubject = "subject-${System.nanoTime()}")
        ScheduledCopyDatabase.sql("UPDATE users SET marked_as_deleted = TRUE WHERE id = $gone")
        val robot = account(UserRole.USER, withPassword = false)
        ScheduledCopyDatabase.sql("UPDATE users SET service_account = TRUE WHERE id = $robot")

        val state = development.state()

        assertEquals(before.passwordAdministrators + 1, state.passwordAdministrators)
        assertEquals(before.passwordlessAccounts + 2, state.passwordlessAccounts)
        assertEquals(before.linkedAccounts + 2, state.linkedAccounts)
    }

    @Test
    fun `the database itself keeps the switch off without a copy in use, and the copy whole`() = runBlocking<Unit> {
        assertFailsWith<SQLException> { ScheduledCopyDatabase.sql("UPDATE sso_settings SET enabled = TRUE") }
        for (column in listOf("used_issuer", "used_client_id", "used_client_secret_enc", "used_scopes", "used_redirect_uri")) {
            assertFailsWith<SQLException>(column) { ScheduledCopyDatabase.sql("UPDATE sso_settings SET $column = 'x'") }
        }
        development.savedAndTested()
        val whole = listOf(
            "used_issuer", "used_client_id", "used_client_secret_enc", "used_scopes", "used_redirect_uri", "tested_at", "tested_by",
        )
        for (column in whole) {
            assertFailsWith<SQLException>(column) { ScheduledCopyDatabase.sql("UPDATE sso_settings SET $column = NULL") }
        }
        assertFailsWith<SQLException> { ScheduledCopyDatabase.sql("INSERT INTO sso_settings (id) VALUES (2)") }
    }

    @Test
    fun `a save and a test of an old revision write nothing`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        assertFailsWith<SsoSettingsChanged> { development.saveSso(label = "Late", revision = 0) }
        assertEquals("Acme", development.state().label)

        val tested = testBy(admin)
        development.saveSso(clientSecret = OTHER_SECRET)
        assertEquals(SsoTestRecord.SettingsChanged, development.recordTest(tested))
        assertEquals(NOTHING_IN_USE, inUse())
        assertEquals(2, revision())

        // A test makes the form that was loaded before it an old one too.
        development.recordTest(testBy(admin, connection(secret = OTHER_SECRET)))
        assertFailsWith<SsoSettingsChanged> { development.saveSso(revision = 2) }
    }

    @Test
    fun `a test is recorded only for the same active administrator and the same public address`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val tested = testBy(admin)

        suspend fun refusedFor(expected: SsoTestRecord, change: String, back: String) {
            ScheduledCopyDatabase.sql(change)
            assertEquals(expected, development.recordTest(tested), change)
            assertEquals(NOTHING_IN_USE, inUse(), change)
            assertEquals(1, revision(), change)
            ScheduledCopyDatabase.sql(back)
        }

        val restore = "UPDATE users SET \"role\" = 'ADMIN', marked_as_deleted = FALSE, service_account = FALSE, " +
            "auth_version = ${tested.adminAuthVersion} WHERE id = $admin"
        for (change in listOf("\"role\" = 'USER'", "marked_as_deleted = TRUE", "auth_version = auth_version + 1")) {
            refusedFor(SsoTestRecord.NotAdministrator, "UPDATE users SET $change WHERE id = $admin", restore)
        }
        for (address in listOf("'https://moved.sso.test'", "NULL")) {
            refusedFor(
                SsoTestRecord.AddressChanged,
                "UPDATE mail_settings SET public_url = $address",
                "UPDATE mail_settings SET public_url = '$PUBLIC_URL'",
            )
        }
        assertIs<SsoTestRecord.Recorded>(development.recordTest(tested))
    }

    @Test
    fun `a test is recorded only while the session it was started in is there`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val tested = testBy(admin)
        val session = "id = '${tested.sessionId}'"
        ScheduledCopyDatabase.sql("UPDATE auth_sessions SET expires_at = 0 WHERE $session")
        assertEquals(SsoTestRecord.NotAdministrator, development.recordTest(tested), "an expired session")
        ScheduledCopyDatabase.sql("UPDATE auth_sessions SET expires_at = ${inAnHour()} WHERE $session")
        val another = SsoTested(tested.revision, tested.connection, admin, tested.adminAuthVersion, session(account()))
        assertEquals(SsoTestRecord.NotAdministrator, development.recordTest(another), "the session of another account")

        // A sign-out that is under way: the test waits for it and is then refused.
        val holder = holdLocks("DELETE FROM auth_sessions WHERE $session", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val record = async { development.recordTest(tested) }
                awaitBlockedBy(holder.pid)
                holder.connection.commit()
                assertEquals(SsoTestRecord.NotAdministrator, withTimeout(EVENT_LIMIT) { record.await() })
            }
        } finally {
            holder.release()
        }
        assertEquals(NOTHING_IN_USE, inUse())
    }

    @Test
    fun `two saves at once are taken one after the other and the second is told`() = runBlocking<Unit> {
        development.saveSso()
        val holder = holdLocks("SELECT 1 FROM sso_settings FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        val outcomes = try {
            coroutineScope {
                val saves = listOf("First", "Second").map { label ->
                    async { runCatching { development.saveSso(label = label, clientSecret = null, revision = 1) } }
                }
                awaitBlockedBy(holder.pid)
                awaitBlockedBehindWaiterOf(holder.pid)
                holder.release()
                withTimeout(EVENT_LIMIT) { saves.awaitAll() }
            }
        } finally {
            holder.release()
        }

        assertEquals(1, outcomes.count { it.isSuccess })
        assertIs<SsoSettingsChanged>(outcomes.single { it.isFailure }.exceptionOrNull())
        assertEquals(2, revision())
    }

    @Test
    fun `a test waits for a write that holds the settings and then reads what it wrote`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val tested = testBy(admin)
        val holder = holdLocks("UPDATE sso_settings SET revision = revision + 1", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val record = async { development.recordTest(tested) }
                awaitBlockedBy(holder.pid)
                holder.connection.commit()
                assertEquals(SsoTestRecord.SettingsChanged, withTimeout(EVENT_LIMIT) { record.await() })
            }
        } finally {
            holder.release()
        }
        assertEquals(NOTHING_IN_USE, inUse())
    }

    @Test
    fun `a test waits for a demotion of whoever started it and is then refused`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val tested = testBy(admin)
        val holder = holdLocks("UPDATE users SET \"role\" = 'USER' WHERE id = $admin", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val record = async { development.recordTest(tested) }
                awaitBlockedBy(holder.pid)
                holder.connection.commit()
                assertEquals(SsoTestRecord.NotAdministrator, withTimeout(EVENT_LIMIT) { record.await() })
            }
        } finally {
            holder.release()
        }
        assertEquals(NOTHING_IN_USE, inUse())
    }

    @Test
    fun `a test waits for a save of the public address and is then refused`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val tested = testBy(admin)
        val holder = holdLocks("UPDATE mail_settings SET public_url = 'https://moved.sso.test'", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val record = async { development.recordTest(tested) }
                awaitBlockedBy(holder.pid)
                holder.connection.commit()
                assertEquals(SsoTestRecord.AddressChanged, withTimeout(EVENT_LIMIT) { record.await() })
            }
        } finally {
            holder.release()
        }
        assertEquals(NOTHING_IN_USE, inUse())
    }

    /**
     * A demotion holds the administrators in id order, a mail save by the first of them waits to share that account, and the test of
     * the second waits for the mail settings: it must not hold the second account, which the demotion takes next.
     */
    @Test
    fun `a test that waits for the mail settings holds no account`() = runBlocking<Unit> {
        val saver = account()
        val starter = account()
        development.saveSso()
        val tested = testBy(starter)
        val mail = MailSettingsService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
        val holder = holdLocks("SELECT 1 FROM users WHERE id = $saver FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            coroutineScope {
                val request = MailSettingsRequest(MailTransport.OFF, null, null, null, null, null, null, PUBLIC_URL, 0)
                val mailSave = async { mail.save(request, actingUserId = saver) }
                awaitBlockedBy(holder.pid)
                val record = async { development.recordTest(tested) }
                awaitBlockedBehindWaiterOf(holder.pid)
                holder.connection.createStatement().use {
                    it.execute("SELECT 1 FROM users WHERE id = $starter FOR UPDATE NOWAIT")
                }
                holder.connection.commit()
                withTimeout(EVENT_LIMIT) {
                    mailSave.await()
                    assertIs<SsoTestRecord.Recorded>(record.await())
                }
            }
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a row that is held is a conflict, and neither the answer nor the log holds the secret`() = runBlocking<Unit> {
        val admin = account()
        development.saveSso()
        val row = form()
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val holder = holdLocks("SELECT 1 FROM sso_settings FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            val failures = withTimeout(EVENT_LIMIT) {
                listOf(
                    assertFailsWith<DatabaseBusyException> { development.saveSso(clientSecret = OTHER_SECRET) },
                    assertFailsWith<DatabaseBusyException> { development.recordTest(testBy(admin, connection(secret = OTHER_SECRET))) },
                )
            }
            for (failure in failures) assertFalse(OTHER_SECRET in failure.stackTraceToString())
            assertFalse(OTHER_SECRET in log.text())
        } finally {
            holder.release()
            log.detach()
        }
        assertEquals(row, form())
        assertEquals(NOTHING_IN_USE, inUse())
    }

    @Test
    fun `no string form holds the client secret`() = runBlocking<Unit> {
        development.savedAndTested()
        development.saveSso(clientSecret = null, enabled = true)
        val request = SsoSettingsRequest("Acme", ISSUER, CLIENT_ID, SECRET, SCOPES, emptyList(), false, false, 0)
        val now = assertNotNull(development.current())
        val tested = SsoTested(1, connection(), 1u, 0, "a-session")
        for (shown in listOf(
            request.toString(), now.connection.toString(), now.toString(), tested.toString(), development.state().toString(),
        )) {
            assertFalse(SECRET in shown, shown)
        }
    }

    @Test
    fun `an issuer written as an address is held to the address rule at the save`() = runBlocking<Unit> {
        val refusedHosts = listOf(
            "169.254.169.254", "0.0.0.0", "224.0.0.1", "100.100.100.200", "168.63.129.16",
            "[fe80::1]", "[::]", "[fd00:ec2::254]", "[::ffff:169.254.169.254]", "[::ffff:a9fe:a9fe]", "[64:ff9b::a9fe:a9fe]",
        )
        // The same address as numbers of other forms.
        val numbers = listOf("2852039166", "0xa9fea9fe", "0251.0376.0251.0376", "169.254.43518", "169.254.169.254.")
        for (host in refusedHosts + numbers) {
            refused("issuer", host) { development.saveSso(issuer = "https://$host/realms/a") }
        }
        assertEquals(0, revision(), "nothing was written")

        // Private and loopback addresses pass, and a name is not looked up: idp.sso.test resolves nowhere.
        for (host in listOf("127.0.0.1", "10.0.0.5", "192.168.1.2", "[::1]", "[fc00::1]", "idp.sso.test")) {
            development.saveSso(issuer = "https://$host/realms/a")
        }

        // An issuer sent back as it is stored is not judged again, so that the row can still be saved.
        val stored = "https://169.254.169.254/realms/a"
        ScheduledCopyDatabase.sql("UPDATE sso_settings SET issuer = '$stored'")
        development.saveSso(issuer = stored, label = "Kept")
        assertEquals("Kept", development.state().label)
    }

    @Test
    fun `a refusal names the member and holds no value`() = runBlocking<Unit> {
        val long = "s".repeat(1_001)
        val cases: List<Triple<String, String?, suspend () -> Unit>> = listOf(
            Triple("label", "x".repeat(51), { development.saveSso(label = "x".repeat(51)) }),
            Triple("label", "two\nlines", { development.saveSso(label = "two\nlines") }),
            Triple("issuer", "bad host", { development.saveSso(issuer = "https://bad host/x") }),
            Triple("issuer", "nohost", { development.saveSso(issuer = "https:///nohost") }),
            Triple("issuer", "ftp", { development.saveSso(issuer = "ftp://idp.sso.test") }),
            Triple("issuer", "user:pw", { development.saveSso(issuer = "https://user:pw@idp.sso.test") }),
            Triple("issuer", "a=b", { development.saveSso(issuer = "$ISSUER?a=b") }),
            Triple("issuer", "#f", { development.saveSso(issuer = "$ISSUER#f") }),
            Triple("issuer", "99999", { development.saveSso(issuer = "https://idp.sso.test:99999/x") }),
            Triple("issuer", "xxxx", { development.saveSso(issuer = "https://idp.sso.test/" + "x".repeat(500)) }),
            Triple("issuer", "http://", { production.saveSso(issuer = "http://idp.sso.test") }),
            Triple("clientId", "two\nlines", { development.saveSso(clientId = "two\nlines") }),
            Triple("clientId", "cccc", { development.saveSso(clientId = "c".repeat(256)) }),
            Triple("clientSecret", long, { development.saveSso(clientSecret = long) }),
            Triple("clientSecret", "one\u0000two", { development.saveSso(clientSecret = "one\u0000two") }),
            Triple("clientSecret", SECRET, { development.saveSso(issuer = null) }),
            Triple("clientSecret", SECRET, { development.saveSso(clientId = " ") }),
            Triple("scopes", "profile", { development.saveSso(scopes = "email profile") }),
            Triple("scopes", "quoted", { development.saveSso(scopes = "openid \"quoted\"") }),
            Triple("scopes", "back", { development.saveSso(scopes = "openid back\\slash") }),
            Triple("scopes", "ssss", { development.saveSso(scopes = "openid " + "s".repeat(494)) }),
            Triple("allowedEmailDomains", "not a domain", { development.saveSso(domains = listOf("not a domain")) }),
            Triple("allowedEmailDomains", "-bad", { development.saveSso(domains = listOf("-bad.example")) }),
            Triple("allowedEmailDomains", "a.test,b.test", { development.saveSso(domains = listOf("a.test,b.test")) }),
            Triple("allowedEmailDomains", "dddd", { development.saveSso(domains = listOf("d".repeat(254))) }),
            Triple("allowedEmailDomains", null, { development.saveSso(domains = List(101) { "d$it.test" }) }),
        )
        for ((member, value, save) in cases) refused(member, value) { save() }
        assertEquals(0, revision(), "nothing was written")

        // Each at its limit is taken.
        development.saveSso(
            label = "x".repeat(50), issuer = "https://idp.sso.test/" + "x".repeat(491), clientId = "c".repeat(255),
            clientSecret = "s".repeat(1_000), scopes = "openid " + "s".repeat(493),
            domains = List(99) { "d$it.test" } + "d".repeat(253),
        )
        assertEquals(1, revision())
    }

    @Test
    fun `both secrets are settled, each under its own seal`() = runBlocking<Unit> {
        fun settled(service: SsoSettingsService, rewrite: Boolean) =
            runBlocking { service.settleSecrets(rewrite).let { it.entered to it.inUse } }

        assertEquals(SettledSsoSecret.ABSENT to SettledSsoSecret.ABSENT, settled(development, true))

        val old = strongEncryptionKey()
        val before = SsoSettingsService(ScheduledCopyDatabase.database, FieldCipher(old), developmentMode = true)
        val rotated = SsoSettingsService(
            ScheduledCopyDatabase.database, FieldCipher(strongEncryptionKey(), old), developmentMode = true,
        )
        before.savedAndTested()
        val secrets = formSecret() to usedSecret()

        assertEquals(SettledSsoSecret.KEPT to SettledSsoSecret.KEPT, settled(rotated, false))
        assertEquals(secrets, formSecret() to usedSecret())
        assertEquals(SettledSsoSecret.REWRITTEN to SettledSsoSecret.REWRITTEN, settled(rotated, true))
        assertNotEquals(secrets.first, formSecret())
        assertNotEquals(secrets.second, usedSecret())
        assertEquals(2, revision(), "not a save")
        assertEquals(SettledSsoSecret.UNREADABLE to SettledSsoSecret.UNREADABLE, settled(development, true))

        // One that does not open is left as it is, and the other is settled all the same.
        ScheduledCopyDatabase.sql("UPDATE sso_settings SET client_secret_enc = 'not an envelope'")
        assertEquals(SettledSsoSecret.UNREADABLE to SettledSsoSecret.REWRITTEN, settled(rotated, true))
        assertEquals("not an envelope", formSecret())
    }

    @Test
    fun `a start re-encrypts both secrets while the old key is the previous one, and says once what it cannot read`() {
        val keyA = strongEncryptionKey()
        val keyB = strongEncryptionKey()
        val usedSeal = ssoInUseSeal(ISSUER, CLIENT_ID, SCOPES, REDIRECT)
        var underA = "" to ""
        testApplication {
            startedWith("security.encryption.key" to keyA)
            val settings = application.attributes[SsoSettingsServiceKey]
            settings.savedAndTested()
            underA = formSecret() to usedSecret()
            assertEquals(SECRET, FieldCipher(keyA).decrypt(underA.first, ssoSecretSeal(ISSUER, CLIENT_ID)))
        }

        testApplication {
            startedWith("security.encryption.key" to keyB, "security.encryption.previousKey" to keyA)

            assertNotEquals(underA.first, formSecret())
            assertNotEquals(underA.second, usedSecret())
            assertEquals(SECRET, FieldCipher(keyB).decrypt(formSecret(), ssoSecretSeal(ISSUER, CLIENT_ID)), "with the new key alone")
            assertEquals(SECRET, FieldCipher(keyB).decrypt(usedSecret(), usedSeal))
            assertEquals(2, revision(), "not a save")
        }

        testApplication {
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val stored = formSecret() to usedSecret()
            try {
                startedWith("security.encryption.key" to strongEncryptionKey())
                val said = log.events.filter { "single sign-on client secret cannot be read" in it.formattedMessage }
                assertEquals(1, said.size)
                assertEquals(ch.qos.logback.classic.Level.WARN, said.single().level)
                assertContains(said.single().formattedMessage, "as entered: true, in use: true")
                assertFalse(SECRET in log.text())
            } finally {
                log.detach()
            }
            assertEquals(stored, formSecret() to usedSecret(), "left as they were: the right key may come back")
        }
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.startedWith(vararg extra: Pair<String, String>) {
        // No reading of Toadie is left due for the clock of this application.
        ScheduledCopyDatabase.emptyCopy()
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            *extra,
        )
        startApplication()
    }
}
