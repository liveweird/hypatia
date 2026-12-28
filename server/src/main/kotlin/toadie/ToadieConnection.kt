package ch.nokillswit.toadie

import ch.nokillswit.catalog.ToadieAddressException
import ch.nokillswit.catalog.toadieAddress
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.requireConnectableHost
import ch.nokillswit.infra.crypto.sha256Hex
import io.ktor.server.plugins.BadRequestException
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/*
 * What a connection to Toadie is made of and what it is held to: the server address, the key, and the two forms of the address that
 * are stored as digests or associated data (`.claude/docs/security.md` "Reading Toadie"). Nothing here quotes a value.
 */

private const val MIN_REFRESH_SECONDS = 60

/** The floor in development mode only: a test stack must not wait a minute for a change in Toadie to arrive. */
private const val MIN_REFRESH_SECONDS_DEVELOPMENT = 1
internal const val MAX_TOADIE_REFRESH_SECONDS = 3_600
private const val MAX_API_KEY_LENGTH = 512

/** Printable ASCII, no whitespace: a bearer value that can never split or smuggle a header. */
private val API_KEY_SHAPE = Regex("[\\u0021-\\u007E]+")

/**
 * A last label that makes a host read as a number, to Java, the resolver or a browser: digits, or `0x` and hex digits. No name of
 * a host ends in one.
 */
private val NUMERIC_LABEL = Regex("""\d+|0[xX][0-9A-Fa-f]*""")

/** The one spelling of an IPv4 address that is taken: four decimal numbers without leading zeros. */
private const val OCTET = """(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"""
private val DOTTED_QUAD = Regex("""($OCTET\.){3}$OCTET""")

private const val BASE_URL = "baseUrl"
private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443
private const val SEAL_VERSION = "toadie-v1"

/**
 * What a call to Toadie needs. [apiKey] is a secret: [toString] masks it, and no message, log or audit line ever holds it.
 */
class ToadieConnection(
    /** Toadie as the server reaches it, validated and without a trailing slash: a request path is appended to it. */
    val baseUrl: String,
    val apiKey: String,
) {
    /** The host only: never a full address in a log line. */
    override fun toString(): String = "ToadieConnection(host=${URI(baseUrl).host}, apiKey=***)"
}

internal fun minToadieRefreshSeconds(developmentMode: Boolean): Int =
    if (developmentMode) MIN_REFRESH_SECONDS_DEVELOPMENT else MIN_REFRESH_SECONDS

/**
 * Refuses an address that a request cannot be sent to: one that the client cannot parse, a host that is a number written another
 * way than [DOTTED_QUAD] (`2852039166` is `169.254.169.254` to Java, which the client would call without asking the resolver that
 * judges), or a host written as an address that the reading would refuse every time. A name is not looked up here: the reading
 * judges what it resolves to. An IPv6 address is known by its colons, which no name has.
 */
private fun requireCallable(baseUrl: String) {
    val host = baseUrl.toHttpUrlOrNull()?.host ?: throw ToadieAddressException("$BASE_URL must be an address that can be called")
    if (':' !in host) {
        if (!NUMERIC_LABEL.matches(host.removeSuffix(".").substringAfterLast('.'))) return
        if (!DOTTED_QUAD.matches(host)) {
            throw ToadieAddressException("$BASE_URL must write an IP address as four decimal numbers from 0 to 255")
        }
    }
    try {
        requireConnectableHost(host)
    } catch (_: ConnectorException) {
        throw ToadieAddressException("$BASE_URL must not be a link-local, unspecified, multicast or cloud metadata address")
    }
}

/**
 * A server address as it may be stored and called, or null where [configured] is blank: the shape of [toadieAddress], `https`
 * (`http` in [developmentMode] only) and [requireCallable]. A refusal is a [ToadieAddressException] that never holds the value.
 */
internal fun toadieServerAddress(configured: String?, developmentMode: Boolean): String? {
    val address = toadieAddress(configured, BASE_URL) ?: return null
    if (!developmentMode && !address.startsWith("https://")) {
        throw ToadieAddressException("$BASE_URL must be an https address (http is allowed in development only)")
    }
    requireCallable(address)
    return address
}

/** The key as it is stored, or null where [value] is blank, which keeps the stored one. */
internal fun toadieApiKey(value: String?): String? {
    val key = value?.trim().orEmpty()
    if (key.isEmpty()) return null
    if (key.length > MAX_API_KEY_LENGTH || !API_KEY_SHAPE.matches(key)) {
        throw BadRequestException("apiKey must be printable ASCII without spaces, at most $MAX_API_KEY_LENGTH characters")
    }
    return key
}

/**
 * [baseUrl], which has the shape of [toadieAddress], as two addresses of one server compare: the scheme and host in lower case, no
 * default port, no trailing slash. It must not change between versions: every stored copy would read as another source, and every
 * stored key would no longer open.
 */
internal fun toadieNormalisedAddress(baseUrl: String): String {
    val uri = URI(baseUrl)
    val scheme = uri.scheme.lowercase()
    val usual = if (scheme == "https") HTTPS_PORT else HTTP_PORT
    val port = uri.port.takeIf { it != -1 && it != usual }
    val suffix = port?.let { ":$it" }.orEmpty() + uri.rawPath.orEmpty().trimEnd('/')
    return "$scheme://${uri.host.lowercase()}$suffix"
}

/** What `toadie_status.source_address_sha256` holds. */
internal fun toadieSourceDigest(baseUrl: String): String = sha256Hex(toadieNormalisedAddress(baseUrl))

/**
 * What the stored key is sealed with, the associated data of its ciphertext: it opens only for the server address it was entered
 * with, so an address changed in the database makes it unreadable instead of sending it elsewhere.
 */
internal fun toadieKeySeal(baseUrl: String): String = "$SEAL_VERSION\n${toadieNormalisedAddress(baseUrl)}"
