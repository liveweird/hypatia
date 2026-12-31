package ch.nokillswit.auth.sso

import ch.nokillswit.authz.TypedConflictException
import kotlinx.serialization.Serializable

/** What a call to the provider needs. [clientSecret] is a secret: [toString] shows nothing of the connection. */
class SsoConnection(
    /** Exactly as stored: the discovered and the token `iss` must equal it byte for byte. */
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    /** Space-separated scope tokens. */
    val scopes: String,
    val redirectUri: String,
    /** The `sso.postLogoutRedirectUri` of the configuration; the stored settings have none. */
    private val configuredPostLogoutRedirectUri: String? = null,
) {
    /** Where the provider sends the browser after ending its session. */
    val postLogoutRedirectUri: String get() = configuredPostLogoutRedirectUri ?: ssoPostLogoutRedirectUri(redirectUri)

    override fun toString(): String = "SsoConnection(clientSecret=***)"
}

/** Single sign-on as it is in effect now. */
class SsoNow(
    val connection: SsoConnection,
    val label: String,
    /** Empty: any domain. */
    val allowedEmailDomains: Set<String>,
    val autoProvision: Boolean,
)

/** What a test sign-in ran with, and who started it. The copy in use is written from these values and no others. */
class SsoTested(
    /** The revision the values were read at. */
    val revision: Long,
    val connection: SsoConnection,
    val adminId: UInt,
    /** The starter's credential epoch at the start: a change of it since ends the test. */
    val adminAuthVersion: Long,
)

/** What became of a test sign-in that passed. Only [Recorded] wrote anything. */
sealed interface SsoTestRecord {
    /** [inUseChanged]: what people sign in with is another than before. */
    class Recorded(val revision: Long, val inUseChanged: Boolean) : SsoTestRecord

    /** The settings were saved, or another test passed, since the test started. */
    data object SettingsChanged : SsoTestRecord

    /** The public address is another one now than the test ran with. */
    data object AddressChanged : SsoTestRecord

    /** Whoever started the test is no longer the same active administrator. */
    data object NotAdministrator : SsoTestRecord
}

/** The settings that sign-in reads, as an administrator is told of them. */
@Serializable
data class SsoInUse(
    val issuer: String,
    val clientId: String,
    val scopes: String,
    val redirectUri: String,
    val testedAt: Long,
    val testedByName: String,
    /** The secret of this copy does not open: single sign-on is not in effect. */
    val unreadable: Boolean,
)

/** The single sign-on settings as an administrator is told of them: everything but the client secret. */
@Serializable
data class SsoSettingsState(
    val enabled: Boolean,
    /** Switched on and the copy in use can be used. */
    val inEffect: Boolean,
    val label: String,
    val issuer: String?,
    val clientId: String?,
    val hasClientSecret: Boolean,
    /** The secret as entered does not open: the encryption key or the stored issuer or client ID changed. */
    val clientSecretUnreadable: Boolean,
    val scopes: String,
    val allowedEmailDomains: List<String>,
    val autoProvision: Boolean,
    /** As the public address makes it now; null without one. */
    val redirectUri: String?,
    val postLogoutRedirectUri: String?,
    val httpAllowed: Boolean,
    /** What is entered, with the redirect address of now, is what is in use: no change waits for a test. */
    val tested: Boolean,
    val inUse: SsoInUse?,
    /** Active administrators with a password. */
    val passwordAdministrators: Int,
    /** Active accounts of people without a password: they sign in by single sign-on only. */
    val passwordlessAccounts: Int,
    /** Active accounts linked to an identity of a provider. */
    val linkedAccounts: Int,
    val revision: Long,
    val updatedAt: Long?,
    val updatedByName: String?,
)

/** A save. [clientSecret] is a secret: [toString] does not show it, nor any address. */
@Serializable
class SsoSettingsRequest(
    val label: String?,
    val issuer: String?,
    val clientId: String?,
    val clientSecret: String? = null,
    val scopes: String?,
    val allowedEmailDomains: List<String>,
    val autoProvision: Boolean,
    val enabled: Boolean,
    /** `revision` as the form was loaded with it. */
    val revision: Long,
) {
    override fun toString(): String =
        "SsoSettingsRequest(enabled=$enabled, clientSecret=${clientSecret?.let { "***" }}, revision=$revision)"
}

/** The settings were saved, or a test sign-in passed, since the form was loaded. */
class SsoSettingsChanged : TypedConflictException(
    "The single sign-on settings were changed meanwhile. Nothing was changed; load them again",
    "urn:hypatia:sso-settings-changed",
)

/** Single sign-on cannot be switched on: there is no copy in use that can be used. */
class SsoNotTested : TypedConflictException(
    "Single sign-on can be switched on only after a test sign-in has passed, with a client secret that can still be read. " +
        "Nothing was changed",
    "urn:hypatia:sso-not-tested",
)

/** Single sign-on cannot be switched on: nobody could get in without it. */
class SsoNeedsPasswordAdministrator : TypedConflictException(
    "Single sign-on can be switched on only while an administrator has a password. Nothing was changed",
    "urn:hypatia:sso-needs-password-administrator",
)
