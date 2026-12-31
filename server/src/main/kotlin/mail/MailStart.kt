package ch.nokillswit.mail

import io.ktor.server.application.Application
import io.ktor.server.application.log

/**
 * What a start does for the mail settings, called from the bootstrap: a stored password is re-encrypted while a previous encryption
 * key is configured, one that does not open is said (and never stops the start), and so is mail that goes to the log.
 */
suspend fun Application.settleMailSettings() {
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
