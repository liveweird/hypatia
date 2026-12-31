package ch.nokillswit.auth.sso

import io.ktor.server.application.Application
import io.ktor.server.application.log

/**
 * What a start does for the single sign-on settings, called from the bootstrap: the stored client secrets are re-encrypted while a
 * previous encryption key is configured, and one that does not open is said. It never stops the start.
 */
suspend fun Application.settleSsoSettings() {
    val rotating = environment.config.propertyOrNull("security.encryption.previousKey")?.getString()?.isNotBlank() == true
    val settled = attributes[SsoSettingsServiceKey].settleSecrets(rewrite = rotating)
    val secrets = listOf(settled.entered, settled.inUse)
    if (SettledSsoSecret.REWRITTEN in secrets) {
        log.info(
            "Bootstrap: re-encrypted the single sign-on client secret under the current key; DATA_ENCRYPTION_KEY_PREVIOUS can be " +
                "removed now",
        )
    }
    if (SettledSsoSecret.UNREADABLE in secrets) {
        log.warn(
            "Bootstrap: a stored single sign-on client secret cannot be read (as entered: {}, in use: {}): it was stored for other " +
                "settings or with another key. Enter it again in the single sign-on settings and run the test sign-in",
            settled.entered == SettledSsoSecret.UNREADABLE,
            settled.inUse == SettledSsoSecret.UNREADABLE,
        )
    }
}
