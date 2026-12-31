package ch.nokillswit.auth.sso

import io.ktor.server.config.ApplicationConfig
import java.net.URI

internal const val SSO_PATH_PREFIX = "/api/v1/login/sso"
internal const val SSO_START_PATH = "$SSO_PATH_PREFIX/start"
internal const val SSO_CALLBACK_PATH = "$SSO_PATH_PREFIX/callback"
internal const val SSO_EXCHANGE_PATH = "$SSO_PATH_PREFIX/exchange"
internal const val LOGIN_OPTIONS_PATH = "/api/v1/login/options"

/** Thrown at module start when the SSO configuration is incomplete or unsafe — the app refuses to boot. */
class SsoConfigException(message: String) : IllegalStateException(message)

/**
 * The validated `sso:` configuration (`application.yaml`). Only ever built when `sso.enabled=true`;
 * with the flag off nothing here is read. [clientSecret] is deliberately absent from [toString].
 */
class SsoConfig internal constructor(
    val label: String,
    /** Exactly as configured (whitespace trimmed): the discovered and the token `iss` must equal it byte for byte. */
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUri: String,
    /**
     * Where the provider sends the browser after ending its session (`post_logout_redirect_uri`): the origin of [redirectUri] plus
     * `/login`, or the validated `sso.postLogoutRedirectUri`. Must be registered at the provider as a sign-out redirect URI.
     */
    val postLogoutRedirectUri: String,
    val scopes: String,
    val allowedEmailDomains: Set<String>,
    /** Development mode only: lets the issuer, the redirect URI and the discovered endpoints be plain http. */
    val allowHttp: Boolean,
) {
    /** True when the canonical (lower-cased) [email] belongs to an admitted domain; blank list = any. */
    fun isEmailAllowed(email: String): Boolean =
        allowedEmailDomains.isEmpty() || email.substringAfterLast('@', "") in allowedEmailDomains

    /** Boot-time WARN lines [configureSso] logs; empty when nothing needs the operator's attention. */
    fun bootWarnings(): List<String> = buildList {
        if (allowedEmailDomains.isEmpty()) {
            add(
                "sso.allowedEmailDomains is blank: any identity the provider authenticates may create an account; " +
                    "restrict who can sign in with the provider's own app assignment (SSO_ALLOWED_EMAIL_DOMAINS narrows it here)",
            )
        }
    }

    /** Label and issuer HOST only: no secret, and never a full URL in a log line. */
    override fun toString(): String = "SsoConfig(label=$label, issuerHost=${URI(issuer).host})"

    companion object {
        /**
         * Reads `sso.*`; null when the flag is off. Every violation throws [SsoConfigException] naming the
         * property, never its value (the client secret above all). The redirect URI is always configured: it is
         * never derived from a setting of the database, and never from the Host header.
         */
        fun fromConfig(config: ApplicationConfig, development: Boolean): SsoConfig? {
            fun read(key: String): String = config.propertyOrNull("sso.$key")?.getString().orEmpty()
            if (!read("enabled").trim().toBoolean()) return null

            val label = read("label").trim().ifEmpty { DEFAULT_SSO_LABEL }
            refuseIf("sso.label", ssoLabelProblem(label))
            val issuer = read("issuer").trim()
            val clientId = read("clientId").trim()
            val clientSecret = read("clientSecret").trim()
            if (issuer.isEmpty()) throw SsoConfigException("sso.issuer is required when SSO is enabled (SSO_ISSUER)")
            if (clientId.isEmpty()) throw SsoConfigException("sso.clientId is required when SSO is enabled (SSO_CLIENT_ID)")
            if (clientSecret.isBlank()) {
                throw SsoConfigException("sso.clientSecret is required when SSO is enabled (SSO_CLIENT_SECRET)")
            }
            refuseIf("sso.issuer", ssoIssuerProblem(issuer, development))

            val redirectUri = redirectUriOf(read("redirectUri").trim(), development)
            val postLogoutRedirectUri = read("postLogoutRedirectUri").trim().ifEmpty { null }
                ?.also { refuseIf("sso.postLogoutRedirectUri", ssoUrlProblem(it, development)) }
                ?: ssoPostLogoutRedirectUri(redirectUri)
            val scopes = ssoScopeTokens(read("scopes"))
            refuseIf("sso.scopes", ssoScopesProblem(scopes))
            return SsoConfig(
                label = label,
                issuer = issuer,
                clientId = clientId,
                clientSecret = clientSecret,
                redirectUri = redirectUri,
                postLogoutRedirectUri = postLogoutRedirectUri,
                scopes = scopes.joinToString(" "),
                allowedEmailDomains = allowedDomainsOf(read("allowedEmailDomains")),
                allowHttp = development,
            )
        }

        private fun redirectUriOf(configured: String, development: Boolean): String {
            if (configured.isEmpty()) {
                throw SsoConfigException("sso.redirectUri is required when SSO is enabled (SSO_REDIRECT_URI)")
            }
            refuseIf("sso.redirectUri", ssoRedirectUriProblem(configured, development))
            return configured
        }

        private fun allowedDomainsOf(raw: String): Set<String> = ssoEmailDomains(raw.split(',')).onEach {
            if (!isSsoEmailDomain(it)) throw SsoConfigException("sso.allowedEmailDomains has an invalid domain entry")
        }

        private fun refuseIf(property: String, problem: String?) {
            if (problem != null) throw SsoConfigException("$property $problem")
        }
    }
}
