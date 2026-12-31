package ch.nokillswit

import ch.nokillswit.infra.removedVariablesWarning
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RemovedVariablesTest {
    private val mail = listOf(
        "MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL",
    )

    @Test
    fun `no variable that is still read is named`() {
        val read = listOf(
            "POSTGRES_USER", "SUGGESTION_MAIL_TICK_SECONDS", "TELEMETRY_SAMPLE_INTERVAL_SECONDS", "TELEMETRY_STORAGE_INTERVAL_SECONDS",
        )
        assertNull(removedVariablesWarning(read.associateWith { "1" }))
    }

    @Test
    fun `every removed variable is named in one warning with its card on the Settings page, never its value`() {
        val old = mail + "INTEGRATION_ENABLED" + "TELEMETRY_ENABLED"
        val warning = assertNotNull(removedVariablesWarning(old.associateWith { "secret-value-of-$it" }))
        old.forEach { assertContains(warning, it) }
        assertContains(warning, "Settings page")
        assertContains(warning, "${mail.joinToString()} (under \"Outgoing mail\")")
        assertContains(warning, "INTEGRATION_ENABLED (under \"Agent access (MCP)\")")
        assertContains(warning, "TELEMETRY_ENABLED (under \"Telemetry\")")
        assertFalse("secret-value" in warning, warning)
    }

    @Test
    fun `a variable set to nothing is still set, and only what is set is named`() {
        val blank = assertNotNull(removedVariablesWarning(mapOf("SMTP_USER" to "")))
        assertContains(blank, "SMTP_USER")
        assertFalse("SMTP_HOST" in blank, blank)
        assertFalse("Agent access" in blank, blank)
        assertFalse("Telemetry" in blank, blank)
    }
}
