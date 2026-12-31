package ch.nokillswit.auth.sso

import ch.nokillswit.auth.resetAppUrl
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.Base64

/*
 * What the single sign-on settings are made of and what they are held to, whether they are configuration (`SsoConfig`) or the row of
 * `sso_settings`, and what the two stored client secrets are sealed with. A `...Problem` function answers with what is wrong, as words
 * that follow the name of what holds the value, or null. Nothing here quotes a value.
 */

internal const val DEFAULT_SSO_LABEL = "Okta"
private const val DEFAULT_SSO_SCOPES = "openid email profile"

/** The SPA's sign-in page: where the provider returns the browser after its session ended. */
private const val POST_LOGOUT_PATH = "/login"

internal const val MAX_SSO_LABEL_LENGTH = 50
internal const val MAX_SSO_URL_LENGTH = 2048

/** `users.sso_issuer` is VARCHAR(512): a longer issuer could never be stored on an account. */
internal const val MAX_SSO_ISSUER_LENGTH = 512
internal const val MAX_SSO_CLIENT_ID_LENGTH = 255
internal const val MAX_SSO_CLIENT_SECRET_LENGTH = 1_000
internal const val MAX_SSO_SCOPES_LENGTH = 500
internal const val MAX_SSO_EMAIL_DOMAINS = 100
internal const val MAX_SSO_EMAIL_DOMAIN_LENGTH = 253
private const val MAX_URL_PORT = 65535

// RFC 6749 section 3.3: a scope token is one or more printable ASCII characters other than space, '"' and '\'.
private val SCOPE_TOKEN = Regex("""[\x21\x23-\x5B\x5D-\x7E]+""")
private val EMAIL_DOMAIN = Regex("""[a-z0-9]([a-z0-9.-]*[a-z0-9])?""")

private const val SECRET_SEAL_VERSION = "sso-v1"
private const val IN_USE_SEAL_VERSION = "sso-used-v1"
private const val CONNECTION_MARK_VERSION = "sso-conn-v1"

internal fun ssoLabelProblem(label: String): String? =
    if (label.length > MAX_SSO_LABEL_LENGTH || label.any { it.isISOControl() }) {
        "must be at most $MAX_SSO_LABEL_LENGTH characters without control characters"
    } else {
        null
    }

/** https always; http only in development; no userinfo, query or fragment (an issuer or callback is a bare location). */
internal fun ssoUrlProblem(value: String, development: Boolean): String? {
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        return "is not a valid URL"
    }
    val schemeOk = uri.scheme == "https" || (development && uri.scheme == "http")
    val shapeOk = !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && uri.port in -1..MAX_URL_PORT && value.length <= MAX_SSO_URL_LENGTH
    return when {
        !schemeOk -> "must be an https URL" + if (development) " (http is allowed in development)" else ""
        !shapeOk -> "must be an absolute URL without credentials, query or fragment"
        else -> null
    }
}

internal fun ssoIssuerProblem(issuer: String, development: Boolean): String? = ssoUrlProblem(issuer, development)
    ?: if (issuer.length > MAX_SSO_ISSUER_LENGTH) "must be at most $MAX_SSO_ISSUER_LENGTH characters" else null

/**
 * The path is EQUAL to the callback path, not a suffix: the attempt cookie is `Path=/` and the callback's Location is root-relative,
 * so a sub-path deployment cannot work (the same no-sub-path rule as `resetAppUrl`).
 */
internal fun ssoRedirectUriProblem(redirectUri: String, development: Boolean): String? = ssoUrlProblem(redirectUri, development)
    ?: if (URI(redirectUri).rawPath.orEmpty() != SSO_CALLBACK_PATH) "must have exactly the path $SSO_CALLBACK_PATH" else null

/** The redirect address that the public address of the mail settings makes, or null where there is none that may be used. */
internal fun ssoRedirectUriFrom(publicUrl: String?, development: Boolean): String? =
    resetAppUrl(publicUrl, development)?.plus(SSO_CALLBACK_PATH)?.takeIf { ssoRedirectUriProblem(it, development) == null }

/** `scheme://authority` of [redirectUri] (which [ssoRedirectUriProblem] has passed: it has a host and no userinfo) plus `/login`. */
internal fun ssoPostLogoutRedirectUri(redirectUri: String): String =
    URI(redirectUri).let { "${it.scheme}://${it.rawAuthority}$POST_LOGOUT_PATH" }

/** The scope tokens of [scopes], the default ones where it is blank. */
internal fun ssoScopeTokens(scopes: String): List<String> = scopes.trim().ifEmpty { DEFAULT_SSO_SCOPES }.split(Regex("\\s+"))

internal fun ssoScopesProblem(tokens: List<String>): String? =
    if ("openid" !in tokens || tokens.any { !SCOPE_TOKEN.matches(it) }) "must be space-separated scope tokens including openid" else null

/** The admitted domains of [entries] as they compare: trimmed, without a leading `@`, in lower case, the blank ones left out. */
internal fun ssoEmailDomains(entries: List<String>): Set<String> =
    entries.map { it.trim().removePrefix("@").lowercase() }.filter { it.isNotEmpty() }.toSet()

internal fun isSsoEmailDomain(domain: String): Boolean = EMAIL_DOMAIN.matches(domain)

/** True when the canonical (lower-cased) [email] belongs to one of the admitted [domains]; none = any. */
internal fun ssoEmailAllowed(email: String, domains: Set<String>): Boolean =
    domains.isEmpty() || email.substringAfterLast('@', "") in domains

/** [parts] behind their lengths, so that no two lists of values give one text, whatever characters they hold. */
private fun seal(version: String, vararg parts: String): String =
    parts.joinToString(separator = "", prefix = version) { "\n${it.length}:$it" }

/**
 * What the client secret as entered is sealed with, the associated data of its ciphertext: it opens only for the issuer (byte for
 * byte) and the client ID it was entered with, so a row where one of them was changed in the database sends nothing. It must not
 * change between versions: every stored secret would no longer open.
 */
internal fun ssoSecretSeal(issuer: String, clientId: String): String = seal(SECRET_SEAL_VERSION, issuer, clientId)

/**
 * What the client secret in use is sealed with: the four values a test sign-in passed with. It is another seal than
 * [ssoSecretSeal], so that a ciphertext moved from the form to the copy in use does not open. It must not change between versions.
 */
internal fun ssoInUseSeal(issuer: String, clientId: String, scopes: String, redirectUri: String): String =
    seal(IN_USE_SEAL_VERSION, issuer, clientId, scopes, redirectUri)

/**
 * What an attempt cookie remembers of the settings it began with: a callback that finds others in use ends. The client secret is left
 * out, so that a new secret of the same client disturbs nobody.
 */
internal fun ssoConnectionMark(connection: SsoConnection): String {
    val told = seal(CONNECTION_MARK_VERSION, connection.issuer, connection.clientId, connection.scopes, connection.redirectUri)
    val digest = MessageDigest.getInstance("SHA-256").digest(told.toByteArray(Charsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}
