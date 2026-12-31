package ch.nokillswit

import ch.nokillswit.infra.removedVariablesWarning
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemovedVariablesTest {
    private val mail = listOf(
        "MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL",
    )

    private val sso = listOf(
        "SSO_ENABLED", "SSO_LABEL", "SSO_ISSUER", "SSO_CLIENT_ID", "SSO_CLIENT_SECRET", "SSO_REDIRECT_URI",
        "SSO_POST_LOGOUT_REDIRECT_URI", "SSO_SCOPES", "SSO_ALLOWED_EMAIL_DOMAINS",
    )

    private val removed = mail + sso + "INTEGRATION_ENABLED" + "TELEMETRY_ENABLED"

    @Test
    fun `the configuration reads none of them`() {
        val yaml = Path.of("src/main/resources/application.yaml").readText()
        removed.forEach { assertFalse("\$$it" in yaml, it) }
    }

    @Test
    fun `no code but the warning names them`() {
        val sources = Path.of("src/main/kotlin").walk().filter { it.extension == "kt" && it.name != "RemovedVariables.kt" }.toList()
        assertTrue(sources.size > 100, "the sources were found: ${sources.size}")
        val named = sources.flatMap { file ->
            val text = file.readText()
            removed.filter { "\"$it\"" in text }.map { "$it in ${file.name}" }
        }
        assertEquals(emptyList(), named)
    }

    @Test
    fun `no variable that is still read is named`() {
        val read = listOf(
            "POSTGRES_USER", "SUGGESTION_MAIL_TICK_SECONDS", "TELEMETRY_SAMPLE_INTERVAL_SECONDS", "TELEMETRY_STORAGE_INTERVAL_SECONDS",
        )
        assertNull(removedVariablesWarning(read.associateWith { "1" }))
    }

    @Test
    fun `every removed variable is named in one warning with its card on the Settings page, never its value`() {
        val old = mail + "INTEGRATION_ENABLED" + "TELEMETRY_ENABLED" + sso
        val warning = assertNotNull(removedVariablesWarning(old.associateWith { "secret-value-of-$it" }))
        old.forEach { assertContains(warning, it) }
        assertContains(warning, "Settings page")
        assertContains(warning, "${mail.joinToString()} (under \"Outgoing mail\")")
        assertContains(warning, "INTEGRATION_ENABLED (under \"Agent access (MCP)\")")
        assertContains(warning, "TELEMETRY_ENABLED (under \"Telemetry\")")
        assertContains(warning, "${sso.joinToString()} (under \"Single sign-on\")")
        assertFalse("secret-value" in warning, warning)
    }

    @Test
    fun `a variable set to nothing is still set, and only what is set is named`() {
        val blank = assertNotNull(removedVariablesWarning(mapOf("SMTP_USER" to "")))
        assertContains(blank, "SMTP_USER")
        assertFalse("SMTP_HOST" in blank, blank)
        assertFalse("Agent access" in blank, blank)
        assertFalse("Telemetry" in blank, blank)
        assertFalse("Single sign-on" in blank, blank)
    }
}
