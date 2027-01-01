package ch.nokillswit.mail

import ch.nokillswit.auth.resetAppUrl
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.intOrNull
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.plugins.isLockNotAvailable
import ch.nokillswit.users.Feature
import ch.nokillswit.users.UserRole
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import java.security.GeneralSecurityException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val MailSettingsServiceKey = AttributeKey<MailSettingsService>("MailSettingsService")

/** How long a save waits for the row of the settings. */
private const val SAVE_WAIT_MILLIS = 5_000L

private const val STORED_COLUMNS = "transport, host, port, encryption, username, password_enc, from_address, public_url, revision"

private const val PASSWORD_FOR_SERVER =
    "password is required for another host, port, encryption or username: the stored password is never sent to another one"

private const val NO_READABLE_PASSWORD = "password is required: there is no stored one that can be read"

/** What the row of the settings says about sending, now. */
sealed interface MailSettingsNow {
    data object Off : MailSettingsNow

    /** A mail server is chosen and nothing can be sent: the stored password does not open, or a value may not be used. */
    data object Unusable : MailSettingsNow

    class Log(val publicUrl: String?) : MailSettingsNow

    class Smtp(val server: MailServer, val from: String, val publicUrl: String?) : MailSettingsNow
}

/** What a test is to try, and whether that is the server and sign-in the settings have. */
class MailTestTarget(val server: MailServer, val from: String, val storedServer: Boolean)

/** What a save changed, for the audit trail: which, never what to. */
class MailSettingsSaved(
    /** The revision the save wrote. */
    val revision: Long,
    val transport: MailTransport,
    /** Host, port, encryption or username; also a save that sends again where the stored password did not open for the row. */
    val serverChanged: Boolean,
    val passwordChanged: Boolean,
    val fromChanged: Boolean,
    val publicUrlChanged: Boolean,
)

/** What became of the stored password at a start. */
enum class SettledMailPassword { ABSENT, KEPT, REWRITTEN, UNREADABLE }

/** The four that a stored password belongs to, as they compare: the host in lower case. */
private data class SignInAt(val host: String?, val port: Int?, val encryption: String?, val username: String?)

private class Stored(
    val transport: String?,
    val host: String?,
    val port: Int?,
    val encryption: String?,
    val username: String?,
    val passwordEnc: String?,
    val from: String?,
    val publicUrl: String?,
    val revision: Long,
) {
    /** Null also where the column holds a word that is none of them: it was written outside the application. */
    val mode: MailEncryption? get() = MailEncryption.entries.find { it.name == encryption }

    val signInAt get() = SignInAt(host?.lowercase(), port, encryption, username)

    /** The seal of the row as it is, or null where the row does not say enough to make one. */
    val seal: String?
        get() {
            val known = mode
            return if (host == null || port == null || known == null) {
                null
            } else {
                mailPasswordSeal(host, port, known, username, from, publicUrl)
            }
        }
}

private fun Row.stored() = Stored(
    textOrNull("transport"),
    textOrNull("host"),
    intOrNull("port"),
    textOrNull("encryption"),
    textOrNull("username"),
    textOrNull("password_enc"),
    textOrNull("from_address"),
    textOrNull("public_url"),
    long("revision"),
)

/** A save as it was judged without looking at what is stored. */
private class Wanted(
    val transport: MailTransport,
    val host: String?,
    val port: Int?,
    val encryption: MailEncryption?,
    val username: String?,
    val password: String?,
    val from: String?,
    val publicUrl: String?,
    val revision: Long,
) {
    val signInAt get() = SignInAt(host?.lowercase(), port, encryption?.name, username)
}

private fun <T : Any> required(value: T?, member: String): T = value ?: throw BadRequestException("$member is required")

/** [value] as a parameter, or `NULL`. */
private fun SqlText.bindOrNull(value: String?): SqlText = if (value == null) sql("NULL") else bind(value)

/**
 * The one row of `mail_settings`. The password is encrypted by [cipher] here, sealed to the rest of the row, and decrypted only
 * into a [MailServer] (or to be encrypted anew under another key). Nothing read here is kept: each use reads the row, and its
 * transaction is over before anything is sent.
 */
class MailSettingsService(
    private val database: R2dbcDatabase,
    private val cipher: FieldCipher,
    private val developmentMode: Boolean,
) {
    private suspend fun <T> transaction(block: suspend R2dbcTransaction.() -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }

    private suspend fun stored(forUpdate: Boolean = false): Stored =
        SqlText("SELECT $STORED_COLUMNS FROM mail_settings WHERE id = 1" + if (forUpdate) " FOR UPDATE" else "")
            .rows { it.stored() }.single()

    /** What [stored] does: nothing chosen, and the log outside development, are judged here and nowhere else. */
    private fun inEffect(stored: String?): MailTransport = when (stored) {
        null, MailTransport.LOG.name -> if (developmentMode) MailTransport.LOG else MailTransport.OFF
        MailTransport.SMTP.name -> MailTransport.SMTP
        else -> MailTransport.OFF
    }

    /** The settings as an administrator is told of them: never the password. */
    suspend fun state(): MailSettingsState = transaction {
        val codeByMail = codeByMail()
        SqlText(
            "SELECT s.transport, s.host, s.port, s.encryption, s.username, s.password_enc, s.from_address, s.public_url, " +
                "s.revision, s.updated_at, u.name AS updated_by_name FROM mail_settings s " +
                "LEFT JOIN users u ON u.id = s.updated_by WHERE s.id = 1",
        ).rows { row ->
            val stored = row.stored()
            val transport = inEffect(stored.transport)
            MailSettingsState(
                transport = transport,
                host = stored.host,
                port = stored.port,
                encryption = stored.mode,
                username = stored.username,
                hasPassword = stored.username != null && stored.passwordEnc != null,
                passwordUnreadable = stored.passwordEnc != null && !opens(stored.passwordEnc, stored.seal),
                // The judgement of [current], so that the two never disagree.
                unusable = transport == MailTransport.SMTP && smtp(stored, publicUrl = null) == null,
                from = stored.from,
                publicUrl = stored.publicUrl,
                logAllowed = developmentMode,
                codeByMail = codeByMail,
                revision = stored.revision,
                updatedAt = row.longOrNull("updated_at"),
                updatedByName = row.textOrNull("updated_by_name"),
            )
        }.single()
    }

    private suspend fun codeByMail(): CodeByMail =
        SqlText("SELECT count(*) AS people, count(*) FILTER (WHERE u.\"role\" = ").bind(UserRole.ADMIN.name)
            .sql(") AS administrators FROM users u WHERE NOT u.marked_as_deleted AND NOT u.service_account ")
            // Whoever signs in only through single sign-on has no password and is never sent a code.
            .sql("AND u.password_hash IS NOT NULL AND NOT EXISTS ")
            .sql("(SELECT 1 FROM user_disabled_features f WHERE f.user_id = u.id AND f.feature = ").bind(Feature.MFA.name).sql(")")
            .rows { CodeByMail(it.int("people"), it.int("administrators")) }.single()

    /** What to send with now, from the row as it is. */
    suspend fun current(): MailSettingsNow {
        val stored = transaction { stored() }
        // Judged again at every use: the row may have been written outside the application, or in another mode.
        val publicUrl = resetAppUrl(stored.publicUrl, developmentMode)
        return when (inEffect(stored.transport)) {
            MailTransport.OFF -> MailSettingsNow.Off
            MailTransport.LOG -> MailSettingsNow.Log(publicUrl)
            MailTransport.SMTP -> smtp(stored, publicUrl) ?: MailSettingsNow.Unusable
        }
    }

    private fun smtp(stored: Stored, publicUrl: String?): MailSettingsNow.Smtp? {
        val host = stored.host?.takeIf(::isSmtpHost)
        val port = stored.port?.takeIf { it in 1..MAX_SMTP_PORT }
        val encryption = stored.mode
        val from = stored.from?.takeIf(::isMailAddress)
        if (host == null || port == null || encryption == null || from == null) return null
        if (stored.username != null && signsInTheClear(encryption)) return null
        // Also without a sign-in: the sealed empty text is what ties the row to the server and the addresses it was saved with.
        val password = openOrNull(stored.passwordEnc, stored.seal) ?: return null
        val server = MailServer(host, port, encryption, stored.username, if (stored.username == null) "" else password)
        return MailSettingsNow.Smtp(server, from, publicUrl)
    }

    private fun signsInTheClear(encryption: MailEncryption?) = encryption == MailEncryption.NONE && !developmentMode

    /**
     * Writes the settings, for `409` when [MailSettingsRequest.revision] is not the stored one. A lock that is not had in time is a
     * `409` too, and nothing is written.
     */
    suspend fun save(request: MailSettingsRequest, actingUserId: UInt?): MailSettingsSaved {
        val wanted = judged(request)
        return transaction {
            SqlText("SET LOCAL lock_timeout = $SAVE_WAIT_MILLIS").execute()
            try {
                write(wanted, actingUserId)
            } catch (failure: R2dbcException) {
                if (!failure.isLockNotAvailable()) throw failure
                throw DatabaseBusyException(
                    "The mail settings are being written. Nothing was changed; try again shortly",
                    emptyList(),
                )
            }
        }
    }

    /** What can be judged without what is stored. */
    private fun judged(request: MailSettingsRequest): Wanted {
        if (request.transport == MailTransport.LOG && !developmentMode) {
            throw BadRequestException("transport must be OFF or SMTP: the application log is allowed in development only")
        }
        val wanted = Wanted(
            transport = request.transport,
            host = smtpHost(request.host),
            port = smtpPort(request.port),
            encryption = request.encryption,
            username = smtpUsername(request.username),
            password = smtpPassword(request.password),
            from = mailFrom(request.from),
            publicUrl = mailPublicUrl(request.publicUrl, developmentMode),
            revision = request.revision,
        )
        if (wanted.transport == MailTransport.SMTP) {
            required(wanted.host, "host")
            required(wanted.port, "port")
            required(wanted.encryption, "encryption")
            required(wanted.from, "from")
        }
        // A row that sends nothing is not held to the encryption, so that it can be switched off with its settings kept.
        val sends = wanted.transport == MailTransport.SMTP
        judgeSignIn(wanted.host, wanted.port, wanted.encryption, wanted.username, wanted.password, sends)
        return wanted
    }

    /**
     * What a sign-in needs, of a save and of a test: a server to belong to and, where it [sends], outside development an encrypted
     * connection.
     */
    private fun judgeSignIn(
        host: String?,
        port: Int?,
        encryption: MailEncryption?,
        username: String?,
        password: String?,
        sends: Boolean,
    ) {
        if (username == null) {
            if (password != null) throw BadRequestException("password needs a username: without one there is no sign-in")
            return
        }
        required(host, "host")
        required(port, "port")
        required(encryption, "encryption")
        if (sends && signsInTheClear(encryption)) {
            throw BadRequestException("encryption must be STARTTLS or TLS where a username is set (NONE in development only)")
        }
    }

    private suspend fun write(wanted: Wanted, actingUserId: UInt?): MailSettingsSaved {
        val stored = stored(forUpdate = true)
        if (stored.revision != wanted.revision) throw MailSettingsChanged()
        val sameServer = stored.signInAt == wanted.signInAt
        val passwordEnc = passwordToStore(stored, wanted, sameServer)
        // The row was changed outside the application (or the key was): sending again by what it says now is told as another server.
        val redirected = wanted.transport == MailTransport.SMTP && stored.passwordEnc != null && !opens(stored.passwordEnc, stored.seal)
        val revision = stored.revision + 1
        SqlText("UPDATE mail_settings SET transport = ").bind(wanted.transport.name)
            .sql(", host = ").bindOrNull(wanted.host)
            .sql(", port = ").sql(wanted.port?.toString() ?: "NULL")
            .sql(", encryption = ").bindOrNull(wanted.encryption?.name)
            .sql(", username = ").bindOrNull(wanted.username)
            .sql(", password_enc = ").bindOrNull(passwordEnc)
            .sql(", from_address = ").bindOrNull(wanted.from)
            .sql(", public_url = ").bindOrNull(wanted.publicUrl)
            .sql(", revision = ").bind(revision)
            .sql(", updated_at = ").bind(System.currentTimeMillis())
            .sql(", updated_by = ").sql(actingUserId?.toString() ?: "NULL")
            .sql(" WHERE id = 1")
            .execute()
        val hadPassword = stored.username != null && stored.passwordEnc != null
        val forgotten = wanted.username == null && hadPassword && passwordEnc != stored.passwordEnc
        return MailSettingsSaved(
            revision = revision,
            transport = wanted.transport,
            serverChanged = !sameServer || redirected,
            passwordChanged = wanted.password != null || forgotten,
            fromChanged = wanted.from != stored.from,
            publicUrlChanged = wanted.publicUrl != stored.publicUrl,
        )
    }

    /**
     * The ciphertext the row is to hold. Another server or username needs the password with it, and sending needs one that opens;
     * switching off keeps what is there, readable or not. Another sender or public address needs nothing typed: a password that opens
     * for the stored ones is sealed anew. Without a sign-in a mail server gets the empty text, sealed, also while mail is off: only a
     * save that sends replaces what does not open, so that switching off never takes back the warning about a changed row.
     */
    private fun passwordToStore(stored: Stored, wanted: Wanted, sameServer: Boolean): String? {
        val sends = wanted.transport == MailTransport.SMTP
        val noServer = wanted.host == null || wanted.port == null || wanted.encryption == null
        if (wanted.username == null && !sends && noServer) return null
        val seal = mailPasswordSeal(
            required(wanted.host, "host"), required(wanted.port, "port"), required(wanted.encryption, "encryption"), wanted.username,
            wanted.from, wanted.publicUrl,
        )
        val kept = stored.passwordEnc
        if (wanted.username == null) {
            val changedOutside = kept != null && !opens(kept, stored.seal) && !opens(kept, seal)
            return if (changedOutside && !sends) kept else cipher.encrypt("", seal)
        }
        if (wanted.password != null) return cipher.encrypt(wanted.password, seal)
        if (!sameServer) throw BadRequestException(PASSWORD_FOR_SERVER)
        // As it is, also where the row was changed outside the application and is set back here to what the password is sealed to.
        if (opens(kept, seal)) return kept
        val password = openOrNull(kept, stored.seal)
        if (password != null) return cipher.encrypt(password, seal)
        if (sends) throw BadRequestException(NO_READABLE_PASSWORD)
        return kept
    }

    private fun opens(enc: String?, seal: String?): Boolean = enc != null && seal != null && cipher.opens(enc, seal)

    private fun openOrNull(enc: String?, seal: String?): String? = try {
        if (enc == null || seal == null) null else cipher.decrypt(enc, seal)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    /**
     * The settings a test tries, which are not saved. Without a password it takes the stored one, only for the stored host, port,
     * encryption and username, so that a test never sends it anywhere else.
     */
    suspend fun target(request: MailSettingsTestRequest): MailTestTarget {
        val host = required(smtpHost(request.host), "host")
        val port = required(smtpPort(request.port), "port")
        val username = smtpUsername(request.username)
        val typed = smtpPassword(request.password)
        val from = required(mailFrom(request.from), "from")
        judgeSignIn(host, port, request.encryption, username, typed, sends = true)
        val stored = transaction { stored() }
        val storedServer = stored.signInAt == SignInAt(host.lowercase(), port, request.encryption.name, username)
        val password = if (username == null) "" else typed ?: storedPasswordFor(stored, storedServer)
        return MailTestTarget(MailServer(host, port, request.encryption, username, password), from, storedServer)
    }

    private fun storedPasswordFor(stored: Stored, storedServer: Boolean): String {
        if (!storedServer) throw BadRequestException(PASSWORD_FOR_SERVER)
        return openOrNull(stored.passwordEnc, stored.seal) ?: throw BadRequestException(NO_READABLE_PASSWORD)
    }

    /**
     * Run at every start, as `ToadieConnectionService.settleKey` is. Says whether the stored password opens (the sealed empty text of
     * a server without a sign-in too), and with [rewrite] (a previous encryption key is configured) writes one that does under the
     * current key, the row locked so that a save of another instance is read as it is after it. One that does not open is left as it
     * is.
     */
    suspend fun settlePassword(rewrite: Boolean): SettledMailPassword = transaction {
        val stored = stored(forUpdate = rewrite)
        val enc = stored.passwordEnc ?: return@transaction SettledMailPassword.ABSENT
        val seal = stored.seal
        val password = openOrNull(enc, seal)
        if (seal == null || password == null) return@transaction SettledMailPassword.UNREADABLE
        if (!rewrite) return@transaction SettledMailPassword.KEPT
        val written = SqlText("UPDATE mail_settings SET password_enc = ").bind(cipher.encrypt(password, seal))
            .sql(" WHERE id = 1 AND password_enc = ").bind(enc).sql(" RETURNING id")
            .rows { true }.isNotEmpty()
        if (written) SettledMailPassword.REWRITTEN else SettledMailPassword.KEPT
    }
}
