package ch.nokillswit.auth.sso

import kotlinx.serialization.Serializable

/** The sign-in button the SPA shows when SSO is on. */
@Serializable
data class SsoOption(val label: String)

/**
 * `GET /api/v1/login/options`: what the sign-in page may offer besides the password form. `sso` is null while single sign-on is off
 * (a hint at most 5 s old, as `mailEnabled` is).
 * `mailEnabled` is whether this deployment sends mail at all (the mail settings; a hint at most 5 s old): the one place the SPA learns it,
 * for whatever is offered only where mail can go out (the switch for the mail about suggestions).
 */
@Serializable
data class LoginOptionsResponse(val sso: SsoOption?, val mailEnabled: Boolean)

/** `POST /api/v1/login/sso/exchange`: the one-time code the callback put in the redirect fragment. */
@Serializable
data class SsoExchangeRequest(val code: String)
