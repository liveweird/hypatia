package ch.nokillswit.auth.sso

import ch.nokillswit.infra.fetch.OperatorHttp
import io.ktor.http.URLBuilder

// The paths of the flow, and the two requests of the authorization code flow, the same for a sign-in (`SsoFlow`) and for a test of
// the settings (`SsoSettingsTest`), so that what a test proves is what people then sign in with.

internal const val SSO_PATH_PREFIX = "/api/v1/login/sso"
internal const val SSO_START_PATH = "$SSO_PATH_PREFIX/start"
internal const val SSO_CALLBACK_PATH = "$SSO_PATH_PREFIX/callback"
internal const val SSO_EXCHANGE_PATH = "$SSO_PATH_PREFIX/exchange"
internal const val LOGIN_OPTIONS_PATH = "/api/v1/login/options"

/** The IdP location for [attempt]: code flow, query response mode, PKCE S256, the scopes of [connection]. */
internal fun ssoAuthorizationUrl(authorizationEndpoint: String, attempt: SsoAttempt, connection: SsoConnection): String =
    URLBuilder(authorizationEndpoint).apply {
        parameters.append("response_type", "code")
        parameters.append("response_mode", "query")
        parameters.append("client_id", connection.clientId)
        parameters.append("redirect_uri", connection.redirectUri)
        parameters.append("scope", connection.scopes)
        parameters.append("state", attempt.state)
        parameters.append("nonce", attempt.nonce)
        parameters.append("code_challenge", pkceChallenge(attempt.verifier))
        parameters.append("code_challenge_method", "S256")
    }.buildString()

/**
 * The token endpoint exchange (`client_secret_basic` + the PKCE verifier of [attempt]): the raw `id_token`, or null where the
 * provider answered anything but a success that holds one.
 */
internal suspend fun OperatorHttp.exchangeSsoCode(
    tokenEndpoint: String,
    code: String,
    attempt: SsoAttempt,
    connection: SsoConnection,
): String? {
    val response = postForm(
        tokenEndpoint,
        mapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to connection.redirectUri,
            "code_verifier" to attempt.verifier,
        ),
        basicAuth = connection.clientId to connection.clientSecret,
    )
    return if (response.status == 200) parseObject(response.body)?.string("id_token") else null
}
