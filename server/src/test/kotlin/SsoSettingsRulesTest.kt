package ch.nokillswit

import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.isSsoEmailDomain
import ch.nokillswit.auth.sso.ssoEmailAllowed
import ch.nokillswit.auth.sso.ssoEmailDomains
import ch.nokillswit.auth.sso.ssoIssuerProblem
import ch.nokillswit.auth.sso.ssoLabelProblem
import ch.nokillswit.auth.sso.ssoPostLogoutRedirectUri
import ch.nokillswit.auth.sso.ssoRedirectUriFrom
import ch.nokillswit.auth.sso.ssoRedirectUriProblem
import ch.nokillswit.auth.sso.ssoScopeTokens
import ch.nokillswit.auth.sso.ssoScopesProblem
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CALLBACK_PATH = "/api/v1/login/sso/callback"

/**
 * What a value of the single sign-on settings is held to (`auth/sso/SsoSettings.kt`), as pure functions; that a save, a test and
 * each use apply them is `SsoSettingsServiceTest`. Rules: `.claude/docs/security.md` "SSO login (OIDC)".
 */
class SsoSettingsRulesTest {

    private fun issuer(value: String, development: Boolean = true) = ssoIssuerProblem(value, development)

    private fun redirect(value: String, development: Boolean = true) = ssoRedirectUriProblem(value, development)

    @Test
    fun `production requires an https issuer and redirect address, development allows http`() {
        assertContains(assertNotNull(issuer("http://tenant.okta.com/oauth2/default", development = false)), "https")
        assertContains(assertNotNull(redirect("http://hypatia.example.com$CALLBACK_PATH", development = false)), "https")
        assertNull(issuer("https://tenant.okta.com/oauth2/default", development = false))
        assertNull(redirect("https://hypatia.example.com$CALLBACK_PATH", development = false))
        assertNull(issuer("http://127.0.0.1:9000/realms/x"))
        assertContains(assertNotNull(issuer("ftp://tenant.okta.com/x")), "https")
    }

    @Test
    fun `credentials, a query, a fragment or a redirect off the callback path are refused, and no value is quoted`() {
        listOf(
            "https://user:pw@tenant.okta.com/x",
            "https://tenant.okta.com/x?a=b",
            "https://tenant.okta.com/x#f",
            "https:///nohost",
            "https://tenant.okta.com:99999/x",
            "https://bad host/x",
        ).forEach { assertFalse("tenant" in assertNotNull(issuer(it), it), it) }
        assertNotNull(redirect("https://hypatia.example.com$CALLBACK_PATH?x=1"))
        // The path must EQUAL the callback path: no proxy prefix (the cookie is Path=/ and the Location root-relative), no slash after.
        listOf("/elsewhere", "/hypatia$CALLBACK_PATH", "$CALLBACK_PATH/", "$CALLBACK_PATH/extra").forEach {
            assertContains(assertNotNull(redirect("https://hypatia.example.com$it"), it), CALLBACK_PATH)
        }
        assertNull(ssoRedirectUriFrom("https://hypatia.example.com/path", development = true))
        assertNull(ssoRedirectUriFrom("http://hypatia.example.com", development = false))
        assertNull(ssoRedirectUriFrom(null, development = true))
        assertEquals("https://hypatia.example.com$CALLBACK_PATH", ssoRedirectUriFrom("https://hypatia.example.com", false))
    }

    @Test
    fun `an issuer over the 512 characters of the column is refused, one at the limit is not`() {
        val prefix = "https://tenant.okta.com/"
        assertContains(assertNotNull(issuer(prefix + "x".repeat(513 - prefix.length))), "512")
        assertNull(issuer(prefix + "x".repeat(512 - prefix.length)))
    }

    @Test
    fun `the post-logout address is the login page at the origin of the redirect address`() {
        assertEquals("http://localhost:8092/login", ssoPostLogoutRedirectUri("http://localhost:8092$CALLBACK_PATH"))
        assertEquals(
            "https://hypatia.example.com:8443/login",
            ssoPostLogoutRedirectUri("https://hypatia.example.com:8443$CALLBACK_PATH"),
        )
    }

    @Test
    fun `scopes are tokens including openid, blank ones the default, and a label is short and plain`() {
        assertEquals(listOf("openid", "email", "profile"), ssoScopeTokens("  "))
        assertNull(ssoScopesProblem(ssoScopeTokens("  openid   profile email groups ")))
        listOf("email profile", "openid \"quoted\"", "openid back\\slash").forEach {
            assertNotNull(ssoScopesProblem(ssoScopeTokens(it)), it)
        }
        assertNull(ssoLabelProblem("x".repeat(50)))
        assertNotNull(ssoLabelProblem("x".repeat(51)))
        assertNotNull(ssoLabelProblem("Line\nBreak"))
    }

    @Test
    fun `admitted domains are normalised, must look like domains, and admit themselves only`() {
        val domains = ssoEmailDomains(listOf(" @Example.com", " ", "corp.example.com "))
        assertEquals(setOf("example.com", "corp.example.com"), domains)
        assertTrue(ssoEmailAllowed("a@example.com", domains) && ssoEmailAllowed("a@corp.example.com", domains))
        listOf("a@evil.com", "a@sub.example.com", "noat").forEach { assertFalse(ssoEmailAllowed(it, domains), it) }
        assertTrue(ssoEmailAllowed("anyone@anywhere.test", emptySet()))
        assertFalse(isSsoEmailDomain("not a domain"))
        assertFalse(isSsoEmailDomain("-bad.example"))
    }

    @Test
    fun `the client secret is in no string form of a connection`() {
        val connection = SsoConnection("https://idp.test", "client", "super-secret-value", "openid", "https://h.test$CALLBACK_PATH")
        assertFalse("super-secret-value" in connection.toString())
    }
}
