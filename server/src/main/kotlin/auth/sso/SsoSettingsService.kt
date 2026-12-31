package ch.nokillswit.auth.sso

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.fetch.callableAddressProblem
import ch.nokillswit.plugins.isLockNotAvailable
import ch.nokillswit.users.UserRole
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import java.net.URI
import java.security.GeneralSecurityException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val SsoSettingsServiceKey = AttributeKey<SsoSettingsService>("SsoSettingsService")

/** How long a write waits for the row of the settings, and for the rows of whoever started a test and of their session. */
private const val WRITE_WAIT_MILLIS = 5_000L

private const val STORED_COLUMNS = "enabled, label, auto_provision, allowed_email_domains, issuer, client_id, client_secret_enc, " +
    "scopes, used_issuer, used_client_id, used_client_secret_enc, used_scopes, used_redirect_uri, tested_at, revision"

private const val SECRET_FOR_PROVIDER =
    "clientSecret is required for another issuer or clientId: the stored secret is never sent to another one"

/** What became of one of the two stored client secrets at a start. */
enum class SettledSsoSecret { ABSENT, KEPT, REWRITTEN, UNREADABLE }

/** What became of the secret as entered and of the one in use. */
class SettledSsoSecrets(val entered: SettledSsoSecret, val inUse: SettledSsoSecret)

/** How single sign-on stands, for the one line of a start: nothing of it is a secret. */
sealed interface SsoStanding {
    /** Not switched on. */
    data object Off : SsoStanding

    class InEffect(
        /** The host of the issuer in use, never its URL. */
        val issuerHost: String?,
        val autoProvision: Boolean,
        /** Some domains only are admitted. */
        val domainsRestricted: Boolean,
    ) : SsoStanding

    /** Switched on, with a copy in use that cannot be used: its secret does not open, or this mode does not allow its values. */
    class NotInEffect(val secretUnreadable: Boolean) : SsoStanding
}

/** What a save left and changed, for the audit trail: which, never what to. */
class SsoSettingsSaved(
    /** The revision the save wrote. */
    val revision: Long,
    val enabled: Boolean,
    val autoProvision: Boolean,
    /** No domain is named, so every one is admitted. */
    val anyDomain: Boolean,
    val enabledChanged: Boolean,
    val autoProvisionChanged: Boolean,
    /** Issuer, client ID or scopes as entered, or a stored secret that did not open for them was replaced. */
    val connectionChanged: Boolean,
    val secretChanged: Boolean,
    val labelChanged: Boolean,
    val domainsChanged: Boolean,
)

/** The columns of the copy in use, all there or none (`ck_sso_settings_in_use`). */
private class StoredInUse(
    val issuer: String,
    val clientId: String,
    val secretEnc: String,
    val scopes: String,
    val redirectUri: String,
    val testedAt: Long,
) {
    val seal get() = ssoInUseSeal(issuer, clientId, scopes, redirectUri)
}

private class Stored(
    val enabled: Boolean,
    val label: String,
    val autoProvision: Boolean,
    val domains: String,
    val issuer: String?,
    val clientId: String?,
    val secretEnc: String?,
    val scopes: String,
    val inUse: StoredInUse?,
    val revision: Long,
) {
    val admittedDomains: Set<String> get() = ssoEmailDomains(domains.split(','))

    /** The seal of the secret as entered, or null where the row does not say enough to make one. */
    val seal: String? get() = if (issuer == null || clientId == null) null else ssoSecretSeal(issuer, clientId)
}

private fun Row.stored() = Stored(
    enabled = bool("enabled"),
    label = text("label"),
    autoProvision = bool("auto_provision"),
    domains = text("allowed_email_domains"),
    issuer = textOrNull("issuer"),
    clientId = textOrNull("client_id"),
    secretEnc = textOrNull("client_secret_enc"),
    scopes = text("scopes"),
    inUse = textOrNull("used_issuer")?.let { issuer ->
        StoredInUse(
            issuer,
            text("used_client_id"),
            text("used_client_secret_enc"),
            text("used_scopes"),
            text("used_redirect_uri"),
            long("tested_at"),
        )
    },
    revision = long("revision"),
)

/** A save as it would be stored; [SsoSettingsService] judges what is new in it under the row lock. */
private class Wanted(
    val label: String,
    val issuer: String?,
    val clientId: String?,
    val clientSecret: String?,
    val scopes: String,
    val domains: Set<String>,
    val autoProvision: Boolean,
    val enabled: Boolean,
    val revision: Long,
)

private class Accounts(val passwordAdministrators: Int, val passwordless: Int, val linked: Int)

private fun refuseIf(member: String, problem: String?) {
    if (problem != null) throw BadRequestException("$member $problem")
}

/** The trimmed text, or null where [value] is blank. */
private fun typed(value: String?): String? = value?.trim()?.ifEmpty { null }

private fun textProblem(value: String, maxLength: Int): String? =
    if (value.length > maxLength || value.any(Char::isISOControl)) {
        "must be at most $maxLength characters without control characters"
    } else {
        null
    }

private fun scopesProblem(scopes: String): String? = ssoScopesProblem(ssoScopeTokens(scopes))
    ?: if (scopes.length > MAX_SSO_SCOPES_LENGTH) "must be at most $MAX_SSO_SCOPES_LENGTH characters" else null

private fun domainsProblem(domains: Set<String>): String? = when {
    domains.size > MAX_SSO_EMAIL_DOMAINS -> "must have at most $MAX_SSO_EMAIL_DOMAINS domains"
    domains.any { it.length > MAX_SSO_EMAIL_DOMAIN_LENGTH || !isSsoEmailDomain(it) } -> "has an invalid domain entry"
    else -> null
}

/** [value] as a parameter, or `NULL`. */
private fun SqlText.bindOrNull(value: String?): SqlText = if (value == null) sql("NULL") else bind(value)

/**
 * The one row of `sso_settings`: the settings as entered and the copy in use, which [recordTest] alone writes and [current] alone
 * hands to a sign-in. The client secret is encrypted by [cipher] here, under another seal in each copy, and decrypted only into an
 * [SsoConnection], to be compared, or to be encrypted anew under another key. Nothing read here is kept: each use reads the row.
 */
class SsoSettingsService(
    private val database: R2dbcDatabase,
    private val cipher: FieldCipher,
    private val developmentMode: Boolean,
) {
    private suspend fun <T> transaction(block: suspend R2dbcTransaction.() -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }

    /** A transaction that writes: a lock that is not had in time is a `409`, and nothing is written. */
    private suspend fun <T> writing(block: suspend R2dbcTransaction.() -> T): T = transaction {
        SqlText("SET LOCAL lock_timeout = $WRITE_WAIT_MILLIS").execute()
        try {
            block()
        } catch (failure: R2dbcException) {
            if (!failure.isLockNotAvailable()) throw failure
            throw DatabaseBusyException(
                "The single sign-on settings or their account are being written. Nothing was changed; try again shortly",
                emptyList(),
            )
        }
    }

    /** Null where the row is gone, which only a hand in the database does: sign-in and the start take that as off. */
    private suspend fun storedOrNull(forUpdate: Boolean = false): Stored? =
        SqlText("SELECT $STORED_COLUMNS FROM sso_settings WHERE id = 1" + if (forUpdate) " FOR UPDATE" else "")
            .rows { it.stored() }.singleOrNull()

    private suspend fun stored(forUpdate: Boolean = false): Stored = checkNotNull(storedOrNull(forUpdate)) { "sso_settings has no row" }

    /** The redirect address that the public address of the mail settings makes now; [forShare] keeps it so until the commit. */
    private suspend fun redirectUriNow(forShare: Boolean = false): String? {
        val lock = if (forShare) " FOR SHARE" else ""
        val publicUrl = SqlText("SELECT COALESCE(public_url, '') AS public_url FROM mail_settings WHERE id = 1$lock")
            .rows { it.text("public_url") }.single()
        return ssoRedirectUriFrom(publicUrl, developmentMode)
    }

    private suspend fun accounts(): Accounts =
        SqlText("SELECT count(*) FILTER (WHERE \"role\" = ").bind(UserRole.ADMIN.name)
            .sql(" AND password_hash IS NOT NULL) AS administrators, count(*) FILTER (WHERE password_hash IS NULL) AS passwordless, ")
            .sql("count(*) FILTER (WHERE sso_issuer IS NOT NULL) AS linked FROM users ")
            .sql("WHERE NOT marked_as_deleted AND NOT service_account")
            .rows { Accounts(it.int("administrators"), it.int("passwordless"), it.int("linked")) }.single()

    /** The settings as an administrator is told of them: never a client secret. */
    suspend fun state(): SsoSettingsState = transaction {
        val accounts = accounts()
        val redirectUri = redirectUriNow()
        SqlText(
            "SELECT $STORED_COLUMNS, updated_at, (SELECT name FROM users WHERE users.id = s.updated_by) AS updated_by_name, " +
                "(SELECT name FROM users WHERE users.id = s.tested_by) AS tested_by_name FROM sso_settings s WHERE s.id = 1",
        ).rows { row ->
            val stored = row.stored()
            val inUse = stored.inUse
            SsoSettingsState(
                enabled = stored.enabled,
                // The judgement of [current], so that the two never disagree.
                inEffect = stored.enabled && inUse != null && usable(inUse) != null,
                label = stored.label,
                issuer = stored.issuer,
                clientId = stored.clientId,
                hasClientSecret = stored.secretEnc != null,
                clientSecretUnreadable = stored.secretEnc != null && !opens(stored.secretEnc, stored.seal),
                scopes = stored.scopes,
                allowedEmailDomains = stored.admittedDomains.toList(),
                autoProvision = stored.autoProvision,
                redirectUri = redirectUri,
                postLogoutRedirectUri = redirectUri?.let(::ssoPostLogoutRedirectUri),
                httpAllowed = developmentMode,
                tested = tested(stored, redirectUri),
                inUse = inUse?.let {
                    SsoInUse(
                        issuer = it.issuer,
                        clientId = it.clientId,
                        scopes = it.scopes,
                        redirectUri = it.redirectUri,
                        testedAt = it.testedAt,
                        testedByName = row.text("tested_by_name"),
                        unreadable = !opens(it.secretEnc, it.seal),
                    )
                },
                passwordAdministrators = accounts.passwordAdministrators,
                passwordlessAccounts = accounts.passwordless,
                linkedAccounts = accounts.linked,
                revision = stored.revision,
                updatedAt = row.longOrNull("updated_at"),
                updatedByName = row.textOrNull("updated_by_name"),
            )
        }.single()
    }

    private fun tested(stored: Stored, redirectUri: String?): Boolean {
        val inUse = stored.inUse ?: return false
        val sameValues = inUse.issuer == stored.issuer && inUse.clientId == stored.clientId && inUse.scopes == stored.scopes &&
            inUse.redirectUri == redirectUri
        val entered = openOrNull(stored.secretEnc, stored.seal)
        return sameValues && entered != null && entered == openOrNull(inUse.secretEnc, inUse.seal)
    }

    /** What to sign in with now, from the row as it is, or null where single sign-on is off or cannot be used. */
    suspend fun current(): SsoNow? {
        val stored = transaction { storedOrNull() } ?: return null
        val connection = stored.inUse?.takeIf { stored.enabled }?.let(::usable) ?: return null
        return SsoNow(connection, stored.label, stored.admittedDomains, stored.autoProvision)
    }

    /** How single sign-on stands now, judged as [current] judges it; a row that is gone is off. */
    suspend fun standing(): SsoStanding {
        val stored = transaction { storedOrNull() }
        if (stored == null || !stored.enabled) return SsoStanding.Off
        val inUse = stored.inUse
        return if (inUse == null || usable(inUse) == null) {
            SsoStanding.NotInEffect(secretUnreadable = inUse != null && !opens(inUse.secretEnc, inUse.seal))
        } else {
            SsoStanding.InEffect(URI(inUse.issuer).host, stored.autoProvision, stored.admittedDomains.isNotEmpty())
        }
    }

    /**
     * The settings as entered, for a test sign-in: with the client secret, the redirect address of now, and judged again, for the
     * row may have been written outside, or in another mode.
     */
    suspend fun entered(): SsoEntered = transaction { asEntered(stored(), redirectUriNow()) }

    private fun asEntered(stored: Stored, redirectUri: String?): SsoEntered {
        val issuer = stored.issuer
        val clientId = stored.clientId
        val secret = openOrNull(stored.secretEnc, stored.seal)
        val problem = when {
            issuer == null || clientId == null || stored.secretEnc == null -> SsoTestProblem.INCOMPLETE
            ssoIssuerProblem(issuer, developmentMode) != null || callableAddressProblem(issuer) != null -> SsoTestProblem.HOST_NOT_ALLOWED
            clientId.isBlank() || ssoScopesProblem(ssoScopeTokens(stored.scopes)) != null -> SsoTestProblem.INCOMPLETE
            redirectUri == null -> SsoTestProblem.NO_PUBLIC_ADDRESS
            secret == null -> SsoTestProblem.SECRET_UNREADABLE
            else -> null
        }
        if (problem != null) return SsoEntered.Unusable(stored.revision, problem, issuer)
        val connection = SsoConnection(
            checkNotNull(issuer),
            checkNotNull(clientId),
            checkNotNull(secret),
            stored.scopes,
            checkNotNull(redirectUri),
        )
        return SsoEntered.Ready(stored.revision, connection, stored.admittedDomains)
    }

    /** The copy in use as a connection, judged again at every use: the row may have been written outside, or in another mode. */
    private fun usable(inUse: StoredInUse): SsoConnection? {
        val valuesOk = ssoIssuerProblem(inUse.issuer, developmentMode) == null &&
            ssoRedirectUriProblem(inUse.redirectUri, developmentMode) == null &&
            inUse.clientId.isNotBlank() && ssoScopesProblem(ssoScopeTokens(inUse.scopes)) == null
        val secret = if (valuesOk) openOrNull(inUse.secretEnc, inUse.seal) else null
        return secret?.let { SsoConnection(inUse.issuer, inUse.clientId, it, inUse.scopes, inUse.redirectUri) }
    }

    /**
     * Writes the settings as entered, never the copy in use, for `409` when [SsoSettingsRequest.revision] is not the stored one.
     * Switching on is refused without a copy in use that can be used, and while no active administrator has a password; a save that
     * leaves it on or switches it off is held to neither, so that what is wrong can be put right.
     */
    suspend fun save(request: SsoSettingsRequest, actingUserId: UInt?): SsoSettingsSaved {
        val wanted = wanted(request)
        return writing { write(wanted, actingUserId) }
    }

    /** The request as it would be stored. Only the secret is judged here: it is never sent back, so what arrives is always new. */
    private fun wanted(request: SsoSettingsRequest): Wanted {
        val issuer = typed(request.issuer)
        val clientId = typed(request.clientId)
        val clientSecret = typed(request.clientSecret)
        refuseIf("clientSecret", clientSecret?.let { textProblem(it, MAX_SSO_CLIENT_SECRET_LENGTH) })
        if (clientSecret != null && (issuer == null || clientId == null)) {
            throw BadRequestException("clientSecret needs an issuer and a clientId: without them there is nothing it belongs to")
        }
        return Wanted(
            label = typed(request.label) ?: DEFAULT_SSO_LABEL,
            issuer = issuer,
            clientId = clientId,
            clientSecret = clientSecret,
            scopes = ssoScopeTokens(request.scopes.orEmpty()).joinToString(" "),
            domains = ssoEmailDomains(request.allowedEmailDomains),
            autoProvision = request.autoProvision,
            enabled = request.enabled,
            revision = request.revision,
        )
    }

    /**
     * Judges what is new. A value sent back as it is stored is not judged again: the mode may have changed since it was saved (an
     * `http` issuer of development), and the row must still be possible to save and to switch off. Nothing is signed in with it
     * unjudged, [usable] judging the copy in use at every use.
     */
    private fun judgeChanges(stored: Stored, wanted: Wanted) {
        if (wanted.label != stored.label) refuseIf("label", ssoLabelProblem(wanted.label))
        if (wanted.issuer != stored.issuer) {
            // An issuer written as an address is also held to the address rule here; a name is judged when it is called.
            refuseIf("issuer", wanted.issuer?.let { ssoIssuerProblem(it, developmentMode) ?: callableAddressProblem(it) })
        }
        if (wanted.clientId != stored.clientId) {
            refuseIf("clientId", wanted.clientId?.let { textProblem(it, MAX_SSO_CLIENT_ID_LENGTH) })
        }
        if (wanted.scopes != stored.scopes) refuseIf("scopes", scopesProblem(wanted.scopes))
        if (wanted.domains != stored.admittedDomains) refuseIf("allowedEmailDomains", domainsProblem(wanted.domains))
    }

    private suspend fun write(wanted: Wanted, actingUserId: UInt?): SsoSettingsSaved {
        val stored = stored(forUpdate = true)
        if (stored.revision != wanted.revision) throw SsoSettingsChanged()
        judgeChanges(stored, wanted)
        val secretEnc = secretToStore(stored, wanted)
        if (wanted.enabled && !stored.enabled) {
            if (stored.inUse?.let(::usable) == null) throw SsoNotTested()
            if (accounts().passwordAdministrators == 0) throw SsoNeedsPasswordAdministrator()
        }
        // A stored secret that did not open for its row (changed outside the application, or another key) and is replaced now.
        val replacedUnopened = stored.secretEnc != null && secretEnc != stored.secretEnc && !opens(stored.secretEnc, stored.seal)
        val connectionChanged = replacedUnopened || wanted.issuer != stored.issuer || wanted.clientId != stored.clientId ||
            wanted.scopes != stored.scopes
        val revision = stored.revision + 1
        SqlText("UPDATE sso_settings SET enabled = ").bind(wanted.enabled)
            .sql(", label = ").bind(wanted.label)
            .sql(", auto_provision = ").bind(wanted.autoProvision)
            .sql(", allowed_email_domains = ").bind(wanted.domains.joinToString(","))
            .sql(", issuer = ").bindOrNull(wanted.issuer)
            .sql(", client_id = ").bindOrNull(wanted.clientId)
            .sql(", client_secret_enc = ").bindOrNull(secretEnc)
            .sql(", scopes = ").bind(wanted.scopes)
            .sql(", revision = ").bind(revision)
            .sql(", updated_at = ").bind(System.currentTimeMillis())
            .sql(", updated_by = ").sql(actingUserId?.toString() ?: "NULL")
            .sql(" WHERE id = 1")
            .execute()
        return SsoSettingsSaved(
            revision = revision,
            enabled = wanted.enabled,
            autoProvision = wanted.autoProvision,
            anyDomain = wanted.domains.isEmpty(),
            enabledChanged = wanted.enabled != stored.enabled,
            autoProvisionChanged = wanted.autoProvision != stored.autoProvision,
            connectionChanged = connectionChanged,
            secretChanged = wanted.clientSecret != null || (stored.secretEnc != null && secretEnc == null),
            labelChanged = wanted.label != stored.label,
            domainsChanged = wanted.domains != stored.admittedDomains,
        )
    }

    /**
     * The ciphertext the form is to hold. A blank secret keeps the stored one for the same issuer and client ID only; without one of
     * the two there is nothing it could belong to, and it is forgotten.
     */
    private fun secretToStore(stored: Stored, wanted: Wanted): String? = when {
        wanted.issuer == null || wanted.clientId == null -> null
        wanted.clientSecret != null -> cipher.encrypt(wanted.clientSecret, ssoSecretSeal(wanted.issuer, wanted.clientId))
        stored.secretEnc == null -> null
        stored.issuer != wanted.issuer || stored.clientId != wanted.clientId -> throw BadRequestException(SECRET_FOR_PROVIDER)
        else -> stored.secretEnc
    }

    /**
     * Writes the values a passed test sign-in ran with as the copy in use, and one more revision. Under the lock of the row: only
     * while the revision is the one the test read, whoever started it is still the same active administrator in the same session and
     * the public address still makes the redirect address the test ran with. What is written is [tested], never anything read from
     * the row.
     *
     * Locks: the settings, then the public address, then the account, then the session (an account is locked before its session
     * everywhere). Not the account before the address: a mail save holds the address and shares the account it writes as
     * `updated_by`, which a demotion may hold while it waits for this one.
     */
    suspend fun recordTest(tested: SsoTested): SsoTestRecord = writing {
        val stored = stored(forUpdate = true)
        val redirectUri = redirectUriNow(forShare = true)
        when {
            stored.revision != tested.revision -> SsoTestRecord.SettingsChanged
            !holdsAdministrator(tested.adminId, tested.adminAuthVersion) -> SsoTestRecord.NotAdministrator
            !holdsSession(tested) -> SsoTestRecord.NotAdministrator
            redirectUri != tested.connection.redirectUri -> SsoTestRecord.AddressChanged
            else -> writeInUse(stored, tested)
        }
    }

    /** Whether the account is still that active administrator, its row shared so that it stays one until the commit. */
    private suspend fun holdsAdministrator(id: UInt, authVersion: Long): Boolean =
        SqlText("SELECT id FROM users WHERE id = ").bind(id)
            .sql(" AND \"role\" = ").bind(UserRole.ADMIN.name)
            .sql(" AND auth_version = ").bind(authVersion)
            .sql(" AND NOT marked_as_deleted AND NOT service_account FOR SHARE")
            .rows { true }.isNotEmpty()

    /** Whether that session is still there, its row shared so that no sign-out ends it before the commit. */
    private suspend fun holdsSession(tested: SsoTested): Boolean =
        SqlText("SELECT id FROM auth_sessions WHERE id = ").bind(tested.sessionId)
            .sql(" AND user_id = ").bind(tested.adminId)
            .sql(" AND auth_version = ").bind(tested.adminAuthVersion)
            .sql(" AND expires_at > ").bind(System.currentTimeMillis())
            .sql(" FOR SHARE")
            .rows { true }.isNotEmpty()

    private suspend fun writeInUse(stored: Stored, tested: SsoTested): SsoTestRecord.Recorded {
        val connection = tested.connection
        val seal = ssoInUseSeal(connection.issuer, connection.clientId, connection.scopes, connection.redirectUri)
        val inUseChanged = differs(stored.inUse, connection)
        val revision = stored.revision + 1
        SqlText("UPDATE sso_settings SET used_issuer = ").bind(connection.issuer)
            .sql(", used_client_id = ").bind(connection.clientId)
            .sql(", used_client_secret_enc = ").bind(cipher.encrypt(connection.clientSecret, seal))
            .sql(", used_scopes = ").bind(connection.scopes)
            .sql(", used_redirect_uri = ").bind(connection.redirectUri)
            .sql(", tested_at = ").bind(System.currentTimeMillis())
            .sql(", tested_by = ").bind(tested.adminId)
            .sql(", revision = ").bind(revision)
            .sql(" WHERE id = 1")
            .execute()
        return SsoTestRecord.Recorded(revision, inUseChanged)
    }

    /** Whether the row holds anything else than [connection]: its columns, and its secret as its own seal opens it. */
    private fun differs(inUse: StoredInUse?, connection: SsoConnection): Boolean = inUse == null ||
        listOf(inUse.issuer, inUse.clientId, inUse.scopes, inUse.redirectUri) !=
        listOf(connection.issuer, connection.clientId, connection.scopes, connection.redirectUri) ||
        openOrNull(inUse.secretEnc, inUse.seal) != connection.clientSecret

    private fun opens(enc: String, seal: String?): Boolean = seal != null && cipher.opens(enc, seal)

    private fun openOrNull(enc: String?, seal: String?): String? = try {
        if (enc == null || seal == null) null else cipher.decrypt(enc, seal)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    /**
     * Run at every start, as `MailSettingsService.settlePassword` is, for both secrets. Says whether each opens, and with [rewrite]
     * (a previous encryption key is configured) writes one that does under the current key, the row locked so that a write of
     * another instance is read as it is after it. One that does not open is left as it is.
     */
    suspend fun settleSecrets(rewrite: Boolean): SettledSsoSecrets = transaction {
        val stored = storedOrNull(forUpdate = rewrite)
        SettledSsoSecrets(
            entered = settle("client_secret_enc", stored?.secretEnc, stored?.seal, rewrite),
            inUse = settle("used_client_secret_enc", stored?.inUse?.secretEnc, stored?.inUse?.seal, rewrite),
        )
    }

    /** [column] is one of the two names above, never input. */
    private suspend fun settle(column: String, enc: String?, seal: String?, rewrite: Boolean): SettledSsoSecret {
        if (enc == null) return SettledSsoSecret.ABSENT
        val secret = openOrNull(enc, seal)
        return when {
            seal == null || secret == null -> SettledSsoSecret.UNREADABLE
            !rewrite -> SettledSsoSecret.KEPT
            else -> {
                val written = SqlText("UPDATE sso_settings SET $column = ").bind(cipher.encrypt(secret, seal))
                    .sql(" WHERE id = 1 AND $column = ").bind(enc).sql(" RETURNING id")
                    .rows { true }.isNotEmpty()
                if (written) SettledSsoSecret.REWRITTEN else SettledSsoSecret.KEPT
            }
        }
    }
}
