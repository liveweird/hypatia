package ch.nokillswit.infra.crypto

import io.ktor.server.application.*
import io.ktor.util.AttributeKey

val FieldCipherKey = AttributeKey<FieldCipher>("FieldCipher")

/**
 * SHA-256 fingerprints of the two data encryption keys that used to be committed (the default of application.yaml and the demo value of
 * docker-compose.yaml). Both were public, so both are burned: production refuses them, and a key set to one in development is warned
 * about. The keys themselves are no longer in the code, so that nothing in the repository is a working secret; a key is recognised by
 * the fingerprint of its lower-case text. `CryptoBootTest` pins this list.
 */
internal val BURNED_DATA_KEY_FINGERPRINTS = setOf(
    "7b2cd7ca462350b016bdc5738dea9b7889a6f552231543005677a6b5e7a0a519",
    "f4b6707f924f9ea3482273b20130d5585753e9f6620c9e730bfddc86f68fec60",
)

/**
 * The fingerprints [isBurnedDataKey] checks. A TEST SEAM: the tests stand in for a published key with one they generate and put its
 * fingerprint here for the length of one test (never the real keys, which are not in the repository any more); nothing else writes it.
 */
@Volatile
internal var burnedDataKeyFingerprints: Set<String> = BURNED_DATA_KEY_FINGERPRINTS

/** Whether [key] is one of the published keys ([burnedDataKeyFingerprints]), however it is spelled in case. */
internal fun isBurnedDataKey(key: String): Boolean = sha256Hex(key.lowercase()) in burnedDataKeyFingerprints

/**
 * Builds the [FieldCipher] used for application-level encryption of sensitive columns at rest
 * (a catalogued database's connection password) and publishes it as [FieldCipherKey]. Registered in
 * application.yaml right after configureMail and BEFORE configureDatabase, so the composition
 * root can hand it to any service owning encrypted columns.
 *
 * Mirrors the JWT-secret fail-closed check in plugins/Security.kt (one check per concern file):
 * in development a blank key is replaced by one Hypatia generated on its first start ([localKeys]), and a publicly known key (one
 * that used to be committed) is allowed with a loud warning; production never generates, and refuses a blank or publicly known key.
 * A malformed key (wrong length / not hex) fails startup in ANY mode — it cannot encrypt at all — which is also what the k8s template
 * placeholder `CHANGE-ME-openssl-rand-hex-32` does by construction (it is not 64 hex characters).
 */
fun Application.configureCrypto() {
    val generated = localKeys().dataEncryptionKey
    val keyHex = generated ?: environment.config.property("security.encryption.key").getString()
    val previousKeyHex = environment.config
        .propertyOrNull("security.encryption.previousKey")?.getString()?.takeIf { it.isNotBlank() }

    if (keyHex.isBlank() || isBurnedDataKey(keyHex)) {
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
    if (previousKeyHex != null && isBurnedDataKey(previousKeyHex)) {
        log.warn(
            "DATA_ENCRYPTION_KEY_PREVIOUS is a publicly known value: anything encrypted with it is readable by anybody who reads " +
                "the database. It is only for rotating away from it; remove it once this start has re-encrypted the stored passwords.",
        )
    }
    attributes.put(FieldCipherKey, FieldCipher(keyHex, previousKeyHex))
}
