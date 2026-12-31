package ch.nokillswit.infra

import io.ktor.util.AttributeKey

/** The test seam: the environment a start looks through for the removed variables; production never sets it. */
internal val StartEnvironmentKey = AttributeKey<Map<String, String>>("StartEnvironment")

/** Variables that set what an administrator now sets on the Settings page, in the card [card]. */
private class Removed(val card: String, val variables: List<String>)

/** Mail until 0.34.0, agent access and telemetry until 0.35.0, single sign-on until 0.36.0. Nothing reads them: a start says which. */
private val REMOVED_VARIABLES = listOf(
    Removed(
        "Outgoing mail",
        listOf("MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL"),
    ),
    Removed("Agent access (MCP)", listOf("INTEGRATION_ENABLED")),
    Removed("Telemetry", listOf("TELEMETRY_ENABLED")),
    Removed(
        "Single sign-on",
        listOf(
            "SSO_ENABLED", "SSO_LABEL", "SSO_ISSUER", "SSO_CLIENT_ID", "SSO_CLIENT_SECRET", "SSO_REDIRECT_URI",
            "SSO_POST_LOGOUT_REDIRECT_URI", "SSO_SCOPES", "SSO_ALLOWED_EMAIL_DOMAINS",
        ),
    ),
)

/** The one warning for those of them that [environment] still has, or null where it has none. Names only, never a value. */
internal fun removedVariablesWarning(environment: Map<String, String>): String? {
    val left = REMOVED_VARIABLES.mapNotNull { removed ->
        val set = removed.variables.filter { it in environment }
        if (set.isEmpty()) null else "${set.joinToString()} (under \"${removed.card}\")"
    }
    if (left.isEmpty()) return null
    return "These environment variables are no longer read, remove them. An administrator sets what they set on the Settings page of " +
        "the app: ${left.joinToString("; ")}."
}
