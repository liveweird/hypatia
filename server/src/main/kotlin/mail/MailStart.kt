package ch.nokillswit.mail

import io.ktor.server.application.Application
import io.ktor.server.application.log

/** What mail was set with before 0.34.0. Nothing reads them: a start says which are still set. */
private val REMOVED_MAIL_VARIABLES = listOf(
    "MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL",
)

/** The warning for those of them that [environment] still has, or null where it has none. Names only, never a value. */
internal fun removedMailVariablesWarning(environment: Map<String, String>): String? {
    val left = REMOVED_MAIL_VARIABLES.filter { it in environment }
    if (left.isEmpty()) return null
    return "These environment variables are no longer read, remove them: ${left.joinToString()}. An administrator sets the mail " +
        "settings in the app."
}

/**
 * What a start does for the mail settings, called from the bootstrap: variables that are no longer read are named, a stored password
 * is re-encrypted while a previous encryption key is configured, one that does not open is said (and never stops the start), and so
 * is mail that goes to the log.
 */
suspend fun Application.settleMailSettings() {
    removedMailVariablesWarning(System.getenv())?.let { log.warn(it) }
    val settings = attributes[MailSettingsServiceKey]
    val rotating = environment.config.propertyOrNull("security.encryption.previousKey")?.getString()?.isNotBlank() == true
    when (settings.settlePassword(rewrite = rotating)) {
        SettledMailPassword.REWRITTEN -> log.info(
            "Bootstrap: re-encrypted the mail password under the current key; DATA_ENCRYPTION_KEY_PREVIOUS can be removed now",
        )
        SettledMailPassword.UNREADABLE -> log.warn(
            "Bootstrap: the stored mail password cannot be read: it was stored for another server or with another key. Enter it " +
                "again in the mail settings (where the server needs no sign-in, save them again)",
        )
        SettledMailPassword.ABSENT, SettledMailPassword.KEPT -> Unit
    }
    // Development only (the settings never answer it otherwise): the bodies hold reset links and sign-in codes.
    if (settings.current() is MailSettingsNow.Log) {
        log.warn("Mail is written to the application log and not sent, reset links and sign-in codes included (development mode only)")
    }
}
