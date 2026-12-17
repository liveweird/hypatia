package ch.nokillswit.infra.crypto

import io.ktor.server.application.*
import io.ktor.util.AttributeKey

val FieldCipherKey = AttributeKey<FieldCipher>("FieldCipher")

/**
 * The committed dev-only default for `security.encryption.key` (must match the literal in
 * application.yaml). Public, thus burned: production startup refuses it.
 */
internal const val DEV_DATA_ENCRYPTION_KEY =
    "74cac6cd39265bc2856fe7bdd43e638908908fef21f129ba2237f394b7064bd9"

/** The docker-compose.yaml demo value — likewise committed, likewise burned. */
internal const val COMPOSE_DATA_ENCRYPTION_KEY =
    "1d1bec6ec2a4695f8cfd0ec5fa84c3ba226ba73ceff6e24dd20fb9f12a819184"

/**
 * Builds the [FieldCipher] used for application-level encryption of sensitive columns at rest
 * (a catalogued database's connection password) and publishes it as [FieldCipherKey]. Registered in
 * application.yaml right after configureMail and BEFORE configureDatabase, so the composition
 * root can hand it to any service owning encrypted columns.
 *
 * Mirrors the JWT-secret fail-closed check in plugins/Security.kt (one check per concern file):
 * a blank or publicly known (repo-committed) key is allowed with a loud warning in development
 * and refuses to start in production. A malformed key (wrong length / not hex) fails startup
 * in ANY mode — it cannot encrypt at all — which is also what the k8s template placeholder
 * `CHANGE-ME-openssl-rand-hex-32` does by construction (it is not 64 hex characters).
 */
fun Application.configureCrypto() {
    val keyHex = environment.config.property("security.encryption.key").getString()
    val previousKeyHex = environment.config
        .propertyOrNull("security.encryption.previousKey")?.getString()?.takeIf { it.isNotBlank() }

    val burnedKeys = setOf(DEV_DATA_ENCRYPTION_KEY, COMPOSE_DATA_ENCRYPTION_KEY)
    if (keyHex.isBlank() || keyHex.lowercase() in burnedKeys) {
        val message =
            "Data encryption key is unset or a publicly known value — stored credentials are not " +
                "confidential against a database-level attacker. Set a strong, private " +
                "DATA_ENCRYPTION_KEY (openssl rand -hex 32)."
        if (developmentMode) log.warn("$message (permitted in development only)")
        else error(message)
    }
    // Rotating away from a burned key may leave it as previousKey: decrypt-only, so acceptable in any mode, and needed once by
    // whoever started with a demo key and now rotates away from it (the start re-encrypts every stored password under the current
    // key). Refusing it in production would shut exactly that person out. It is a published key, though, so while it is set it opens
    // whatever it encrypted for anybody who reads the database: say so, and say to remove it once that start has run.
    if (previousKeyHex?.lowercase() in burnedKeys) {
        log.warn(
            "DATA_ENCRYPTION_KEY_PREVIOUS is a publicly known value: anything encrypted with it is readable by anybody who reads " +
                "the database. It is only for rotating away from it; remove it once this start has re-encrypted the stored passwords.",
        )
    }
    attributes.put(FieldCipherKey, FieldCipher(keyHex, previousKeyHex))
}
