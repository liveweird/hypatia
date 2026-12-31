package ch.nokillswit.infra

/** Variables that set what an administrator now sets on the Settings page, in the card [card]. */
private class Removed(val card: String, val variables: List<String>)

/** Mail until 0.34.0, agent access and telemetry until 0.35.0. Nothing reads them: a start says which are still set. */
private val REMOVED_VARIABLES = listOf(
    Removed(
        "Outgoing mail",
        listOf("MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL"),
    ),
    Removed("Agent access (MCP)", listOf("INTEGRATION_ENABLED")),
    Removed("Telemetry", listOf("TELEMETRY_ENABLED")),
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
