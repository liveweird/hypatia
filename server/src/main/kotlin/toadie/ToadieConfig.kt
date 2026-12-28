package ch.nokillswit.toadie

import ch.nokillswit.catalog.ToadieConfigException
import ch.nokillswit.catalog.toadieAddress
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.requireConnectableHost
import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.AttributeKey
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MIN_REFRESH_SECONDS = 60

/** The floor in development mode only: a test stack must not wait a minute for a change in Toadie to arrive. */
private const val MIN_REFRESH_SECONDS_DEVELOPMENT = 1
private const val MAX_REFRESH_SECONDS = 3_600
private const val MAX_API_KEY_LENGTH = 512

/** Printable ASCII, no whitespace: a bearer value that can never split or smuggle a header. */
private val API_KEY_SHAPE = Regex("[\\u0021-\\u007E]+")

/** An IPv4 address written as one. An IPv6 address is known by its colons, which no name has. */
private val IPV4_LITERAL = Regex("""(\d{1,3}\.){3}\d{1,3}""")

private const val BASE_URL = "toadie.baseUrl (TOADIE_BASE_URL)"
private const val API_KEY = "toadie.apiKey (TOADIE_API_KEY)"

val ToadieConfigKey = AttributeKey<ToadieConfig>("ToadieConfig")

/**
 * What a call to Toadie needs, present only when reading Toadie is enabled, so that nothing can read a half-set connection.
 * [apiKey] is a secret: [toString] masks it, and no message, log or audit line ever holds it.
 */
class ToadieConnection(
    /** `TOADIE_BASE_URL` as the server reaches Toadie, validated and without a trailing slash: a request path is appended to it. */
    val baseUrl: String,
    val apiKey: String,
) {
    /** The host only: never a full address in a log line. */
    override fun toString(): String = "ToadieConnection(host=${URI(baseUrl).host}, apiKey=***)"
}

/** The validated settings of reading Toadie (`.claude/docs/security.md` "Reading Toadie"); [connection] is null when it is off. */
class ToadieConfig(
    val connection: ToadieConnection?,
    /** Seconds between two readings; 0 = this instance does not read, another one does. */
    val refreshSeconds: Int,
) {
    override fun toString(): String = "ToadieConfig(connection=$connection, refreshSeconds=$refreshSeconds)"
}

/**
 * Refuses an address that a request cannot be sent to: one that the client cannot parse, or a host written as an address that the
 * reading would refuse every time. A name is not looked up here: the reading judges what it resolves to.
 */
private fun requireCallable(baseUrl: String) {
    val host = baseUrl.toHttpUrlOrNull()?.host ?: throw ToadieConfigException("$BASE_URL must be an address that can be called")
    if (':' !in host && !IPV4_LITERAL.matches(host)) return
    try {
        requireConnectableHost(host)
    } catch (_: ConnectorException) {
        throw ToadieConfigException("$BASE_URL must not be a link-local, unspecified, multicast or cloud metadata address")
    }
}

/**
 * Reads and validates `toadie.*` but `toadie.browserUrl`, which is the links' own (`catalog/ToadieBrowserUrl.kt`). The switch, the
 * refresh interval (0, or 60..3600; in [developmentMode] 1..3600) and a non-blank `baseUrl` (`https`; `http` in development only; a path
 * prefix is fine, as for the browser's address; [requireCallable]) are validated on every boot, enabled or not. When enabled, the address
 * and the key must also be there. A refusal is a [ToadieConfigException] that names the setting and never a value.
 */
fun readToadieConfig(config: ApplicationConfig, developmentMode: Boolean): ToadieConfig {
    fun read(key: String): String = config.property("toadie.$key").getString().trim()

    val enabled = read("enabled").lowercase().toBooleanStrictOrNull()
        ?: throw ToadieConfigException("toadie.enabled (TOADIE_ENABLED) must be true or false")
    val floor = if (developmentMode) MIN_REFRESH_SECONDS_DEVELOPMENT else MIN_REFRESH_SECONDS
    val refresh = read("refreshSeconds").toIntOrNull()?.takeIf { it == 0 || it in floor..MAX_REFRESH_SECONDS }
        ?: throw ToadieConfigException(
            "toadie.refreshSeconds (TOADIE_REFRESH_SECONDS) must be 0 or between $floor and $MAX_REFRESH_SECONDS",
        )
    val baseUrl = toadieAddress(read("baseUrl"), BASE_URL)
    if (baseUrl != null && !developmentMode && !baseUrl.startsWith("https://")) {
        throw ToadieConfigException("$BASE_URL must be an https address (http is allowed in development only)")
    }
    if (baseUrl != null) requireCallable(baseUrl)
    if (!enabled) return ToadieConfig(null, refresh)

    val apiKey = read("apiKey")
    if (baseUrl == null) throw ToadieConfigException("$BASE_URL is required when reading Toadie is enabled")
    if (apiKey.isEmpty()) throw ToadieConfigException("$API_KEY is required when reading Toadie is enabled")
    if (apiKey.length > MAX_API_KEY_LENGTH || !API_KEY_SHAPE.matches(apiKey)) {
        throw ToadieConfigException("$API_KEY must be printable ASCII without spaces, at most $MAX_API_KEY_LENGTH characters")
    }
    return ToadieConfig(ToadieConnection(baseUrl, apiKey), refresh)
}

/** Validates the settings at start, before anything is migrated, and publishes them; a bad one stops the app. */
fun Application.configureToadie() {
    val config = readToadieConfig(environment.config, developmentMode)
    // Only development mode gets this far with such an address.
    if (config.connection?.baseUrl?.startsWith("http://") == true) {
        log.warn("$BASE_URL is a plain http address: the key is sent unencrypted (permitted in development only)")
    }
    attributes.put(ToadieConfigKey, config)
}
