package ch.nokillswit.auth.sso

import io.ktor.server.application.Application
import io.ktor.server.application.log

/**
 * What a start does for the single sign-on settings, called from the bootstrap: the stored client secrets are re-encrypted while a
 * previous encryption key is configured, one that does not open is said, and one line says whether single sign-on is in effect.
 * Nothing stored stops the start.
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
    sayHowSsoStands()
}

/** The one line of a start about single sign-on. A secret that does not open was said just before, so it is not said again. */
private suspend fun Application.sayHowSsoStands() {
    when (val standing = attributes[SsoSettingsServiceKey].standing()) {
        SsoStanding.Off -> log.info("Single sign-on is off")
        is SsoStanding.InEffect ->
            if (standing.autoProvision && !standing.domainsRestricted) {
                log.warn(
                    "Single sign-on is on (issuer host {}) and any identity that the provider authenticates gets an account at its " +
                        "first sign-in: admit some e-mail domains only in the single sign-on settings, or assign the application at " +
                        "the provider to those who may use it",
                    standing.issuerHost,
                )
            } else {
                log.info("Single sign-on is on (issuer host {})", standing.issuerHost)
            }
        is SsoStanding.NotInEffect ->
            if (standing.secretUnreadable) {
                log.info("Single sign-on is switched on and not in effect")
            } else {
                log.warn(
                    "Single sign-on is switched on and not in effect: what passed the last test sign-in may not be used here (an http " +
                        "address outside development mode, for one). Set it right in the single sign-on settings and run the test again",
                )
            }
    }
}
