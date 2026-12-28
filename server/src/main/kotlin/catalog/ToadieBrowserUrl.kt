package ch.nokillswit.catalog

import java.net.URI
import java.net.URISyntaxException

private const val MAX_BROWSER_URL_LENGTH = 2048
private const val MAX_PORT = 65535

/** An address of Toadie that cannot be used. Its message names the member and why, never the value. */
class ToadieAddressException(message: String) : IllegalStateException(message)

/**
 * The shape both addresses of Toadie share, the one its links start at and the server's own (`toadie/ToadieConnection.kt`): null
 * when blank, else absolute `http` or `https` with a host, a port that exists, no user info, no query and no fragment, a path prefix
 * allowed, and no trailing slash. [member] is how a refusal names what is wrong; it says why, never the value.
 */
internal fun toadieAddress(given: String?, member: String): String? {
    fun refuse(why: String): Nothing = throw ToadieAddressException("$member $why")
    val raw = given?.trim().orEmpty()
    if (raw.isEmpty()) return null
    if (raw.length > MAX_BROWSER_URL_LENGTH) refuse("must be at most $MAX_BROWSER_URL_LENGTH characters")
    if (raw.any { it.isWhitespace() || it.isISOControl() }) refuse("must not contain a space or a control character")
    val uri = try {
        URI(raw)
    } catch (_: URISyntaxException) {
        refuse("must be an absolute http or https address")
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") refuse("must be an absolute http or https address")
    if (uri.rawAuthority.isNullOrEmpty() || uri.host.isNullOrEmpty()) refuse("must name a host")
    if (uri.port != -1 && uri.port !in 1..MAX_PORT) refuse("must have a port between 1 and $MAX_PORT")
    if (uri.rawUserInfo != null) refuse("must not carry a user name or a password")
    if ('?' in raw || '#' in raw) refuse("must not have a query or a fragment")
    return "$scheme://${uri.rawAuthority}${uri.rawPath.orEmpty().trimEnd('/')}"
}
