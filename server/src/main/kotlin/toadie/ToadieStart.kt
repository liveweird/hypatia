package ch.nokillswit.toadie

import io.ktor.server.application.Application
import io.ktor.server.application.log

/**
 * What a start does for the connection to Toadie, called from the bootstrap: a stored key is re-encrypted while a previous
 * encryption key is configured, and one that does not open is said (and never stops the start).
 */
suspend fun Application.settleToadieConnection() {
    val connections = attributes[ToadieConnectionServiceKey]
    val rotating = environment.config.propertyOrNull("security.encryption.previousKey")?.getString()?.isNotBlank() == true
    when (connections.settleKey(rewrite = rotating)) {
        SettledToadieKey.REWRITTEN -> log.info(
            "Bootstrap: re-encrypted the Toadie API key under the current key; DATA_ENCRYPTION_KEY_PREVIOUS can be removed now",
        )
        SettledToadieKey.UNREADABLE -> log.warn(
            "Bootstrap: the stored Toadie API key cannot be read: it was stored for another server address or with another key, " +
                "and must be entered again. Nothing is read from Toadie meanwhile",
        )
        SettledToadieKey.ABSENT, SettledToadieKey.KEPT -> Unit
    }
}
