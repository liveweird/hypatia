package ch.nokillswit.infra.db

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.auth.passwordValidationError
import ch.nokillswit.auth.sso.settleSsoSettings
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.infra.StartEnvironmentKey
import ch.nokillswit.infra.crypto.LocalKeysKey
import ch.nokillswit.infra.removedVariablesWarning
import ch.nokillswit.mail.settleMailSettings
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchServiceKey
import ch.nokillswit.switches.agentAccessAtStart
import ch.nokillswit.sync.SyncServiceKey
import ch.nokillswit.toadie.settleToadieConnection
import ch.nokillswit.users.UserServiceKey
import io.ktor.server.application.*

/** The V3 seed account's well-known bcrypt hash (plaintext "changeme"). */
internal const val SEED_PASSWORD_HASH = "\$2y\$12\$VD60LjzPo00G5MtaWE3h9OrqYUid.MVxc5D7oHsM8oErnD9wuIvya"

internal const val SEED_ADMIN_EMAIL = "admin@hypatia.local"

private val BURNED_BOOTSTRAP_PASSWORDS = setOf("changeme", "CHANGE-ME")

private fun validateBootstrapPassword(password: String) {
    if (password in BURNED_BOOTSTRAP_PASSWORDS) {
        error("ADMIN_INITIAL_PASSWORD must not use a well-known seed or template password")
    }
    passwordValidationError(password)?.let { error("ADMIN_INITIAL_PASSWORD is invalid: $it") }
}

/**
 * Post-migration bootstrap that neutralizes the template seed credentials outside development.
 * Runs after [configureDatabase] (needs [UserServiceKey]); registered in application.yaml.
 *
 * - `ADMIN_INITIAL_PASSWORD` (config `bootstrap.adminInitialPassword`), when set, rotates the V3
 *   bootstrap admin's password — but only while it still carries the well-known seed hash, so a
 *   password the admin chose later is never overwritten.
 * - Outside development mode startup **fails closed** (mirroring the JWT-secret check in
 *   plugins/Security.kt) if any active account still carries the well-known seed hash — a
 *   deployment cannot boot with the `changeme` backdoor present.
 */
suspend fun Application.configureBootstrap() {
    val userService = attributes[UserServiceKey]
    removedVariablesWarning(attributes.getOrNull(StartEnvironmentKey) ?: System.getenv())?.let { log.warn(it) }
    settleCatalog()
    settleToadieConnection()
    settleMailSettings()
    settleSsoSettings()
    log.info(agentAccessAtStart(attributes[AppSwitchServiceKey].isOn(AppSwitch.AGENT_ACCESS)))

    val adminInitialPassword = environment.config
        .propertyOrNull("bootstrap.adminInitialPassword")?.getString()?.takeIf { it.isNotBlank() }
    val seedNeedsRotation = userService.findWithIdByEmail(SEED_ADMIN_EMAIL)?.second?.passwordHash == SEED_PASSWORD_HASH
    if (adminInitialPassword != null && seedNeedsRotation) {
        // Ignore obsolete bootstrap configuration once the seed has already been rotated.
        // Validate applicable plaintext before spending bcrypt work or attempting the compare-and-set.
        // In particular, a fresh salted hash must not disguise the public seed/template value.
        validateBootstrapPassword(adminInitialPassword)
        val rotated = userService.rotatePasswordIfHashMatches(
            email = SEED_ADMIN_EMAIL,
            expectedHash = SEED_PASSWORD_HASH,
            newHash = hashPassword(adminInitialPassword),
        )
        if (rotated > 0) log.info("Bootstrap: rotated the seed admin password from ADMIN_INITIAL_PASSWORD")
    }

    if (!developmentMode) {
        val remaining = userService.countActiveWithPasswordHash(SEED_PASSWORD_HASH)
        if (remaining > 0) {
            error(
                "$remaining active account(s) still use the well-known seed password 'changeme' — " +
                    "set ADMIN_INITIAL_PASSWORD (or rotate them manually) before starting outside development."
            )
        }
    }
}

/** What the last shutdown may have left behind: imports cut off halfway, and passwords under a key that is being replaced. */
private suspend fun Application.settleCatalog() {
    val interrupted = attributes[SyncServiceKey].failInterruptedRuns()
    if (interrupted > 0) log.warn("Bootstrap: marked {} interrupted schema import(s) as failed", interrupted)
    val rotating = environment.config.propertyOrNull("security.encryption.previousKey")?.getString()?.isNotBlank() == true
    // At every start, with a previous key or without, and never stopped by what it finds: a password stored by an older version, for
    // other settings than the row has now or with another key does not open, and has to be entered again, which needs an app that
    // starts. (A start used to refuse when not one opened, to catch a wrong previous key; it would turn the upgrade of anybody who
    // still has an old previous key set into a crash loop that blames the key. The line below says what the key can be, instead.)
    val passwords = attributes[DatabaseServiceKey].settlePasswords(rewrite = rotating)
    if (rotating && passwords.rewritten > 0) {
        log.info(
            "Bootstrap: re-encrypted {} connection password(s) under the current key; DATA_ENCRYPTION_KEY_PREVIOUS can be removed now",
            passwords.rewritten,
        )
    }
    if (passwords.unreadable.isNotEmpty()) {
        val shown = passwords.unreadable.take(MAX_LOGGED_IDS)
        val more = passwords.unreadable.size - shown.size
        val wrongKey = when {
            rotating && passwords.rewritten == 0 ->
                " DATA_ENCRYPTION_KEY_PREVIOUS opens none of them: if a rotation was meant, it is not the key they were encrypted with."
            // Two causes of a generated key meeting passwords sealed with another one: a database kept from before keys were generated
            // (sealed with a key that was in the repository), and a database that the other runner made (compose app vs :server:run).
            !rotating && attributes.getOrNull(LocalKeysKey)?.dataEncryptionKey != null ->
                " The data encryption key is one Hypatia generated: they may have been stored with the built-in key of an older " +
                    "version (start once more with DATA_ENCRYPTION_KEY_PREVIOUS set to that key) or with the key of the other runner " +
                    "(the compose app and ./gradlew :server:run each generate their own: use the same key files for both). " +
                    "README, \"Keys\"."
            else -> ""
        }
        log.warn(
            "Bootstrap: {} stored connection password(s) cannot be read (databases {}{}): they were stored by an older version, " +
                "for other settings than the connection has now or with another key, and must be entered again.{}",
            passwords.unreadable.size, shown, if (more > 0) " and $more more" else "", wrongKey,
        )
    }
}

/** How many ids of databases one line of the log names; the rest are counted. */
private const val MAX_LOGGED_IDS = 20
