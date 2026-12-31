package ch.nokillswit

import ch.nokillswit.auth.sso.MAX_SSO_PROVIDERS
import ch.nokillswit.auth.sso.SsoConnection
import ch.nokillswit.auth.sso.SsoProviders
import ch.nokillswit.auth.sso.SsoStateCookie
import ch.nokillswit.auth.sso.ssoConnectionMark
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The pure pieces of the settings that change at run time: the bounded map of issuers and the mark in the attempt cookie. */
class SsoProvidersTest {

    private class Kept(val issuer: String)

    @Test
    fun `an issuer keeps its entry, and one too many drops the least recently used one`() {
        val made = AtomicInteger()
        val providers = SsoProviders { issuer -> Kept(issuer).also { made.incrementAndGet() } }
        val issuers = (1..MAX_SSO_PROVIDERS).map { "https://idp-$it.test" }
        val entries = issuers.map(providers::of)
        assertEquals(4, providers.size)
        assertSame(entries[0], providers.of(issuers[0]), "asking again makes nothing")
        assertEquals(4, made.get())

        providers.of("https://idp-5.test")
        assertEquals(4, providers.size)
        assertNull(providers.find(issuers[1]), "the one not used for the longest is dropped, not the one that came first")
        listOf(0, 2, 3).forEach { assertSame(entries[it], providers.find(issuers[it])) }
        assertNull(providers.find("https://never-asked.test"))
        assertEquals(4, providers.size, "a look makes no entry")
    }

    @Test
    fun `an entry that is dropped is made anew, and the others stay`() {
        val providers = SsoProviders(::Kept)
        val one = providers.of("https://one.test")
        val two = providers.of("https://two.test")
        providers.forget("https://one.test")
        providers.forget("https://never-asked.test")
        assertEquals(1, providers.size)
        assertNull(providers.find("https://one.test"))
        assertNotSame(one, providers.of("https://one.test"))
        assertSame(two, providers.find("https://two.test"))
    }

    @Test
    fun `the entry in use survives four others while it is used in between`() {
        val providers = SsoProviders(::Kept)
        val inUse = providers.of("https://in-use.test")
        repeat(MAX_SSO_PROVIDERS) { other ->
            providers.of("https://tried-$other.test")
            assertSame(inUse, providers.of("https://in-use.test"), "after $other")
        }
        assertEquals(4, providers.size)
        assertNull(providers.find("https://tried-0.test"))
    }

    @Test
    fun `many callers at once get the entry of their own issuer and the map stays at its bound`() {
        val providers = SsoProviders(::Kept)
        val threads = Executors.newFixedThreadPool(8)
        try {
            val callers = (0 until 8).map { caller ->
                Callable {
                    repeat(2_000) { round ->
                        val issuer = "https://idp-${(round + caller) % 11}.test"
                        assertEquals(issuer, providers.of(issuer).issuer)
                        assertTrue(providers.size <= MAX_SSO_PROVIDERS)
                    }
                }
            }
            threads.invokeAll(callers, 30, TimeUnit.SECONDS).forEach { it.get() }
        } finally {
            threads.shutdownNow()
        }
        assertEquals(MAX_SSO_PROVIDERS, providers.size)
    }

    private fun mark(
        issuer: String = "https://idp.test",
        clientId: String = "client",
        secret: String = "secret",
        scopes: String = "openid",
        redirectUri: String = REDIRECT_URI,
    ) = ssoConnectionMark(SsoConnection(issuer, clientId, secret, scopes, redirectUri))

    @Test
    fun `the mark of a connection tells its issuer, client ID, scopes and redirect address apart, and not its secret`() {
        assertEquals(mark(), mark(secret = "another"))
        val others = listOf(
            mark(issuer = "https://idp.test/"),
            mark(clientId = "another"),
            mark(scopes = "openid email"),
            mark(redirectUri = "https://other.test/api/v1/login/sso/callback"),
            // The same characters in all, split differently between two values.
            mark(issuer = "https://idp.testc", clientId = "lient"),
            mark(issuer = "https://idp.test\n6:client", clientId = ""),
        )
        assertEquals(others.size + 1, (others + mark()).toSet().size)
    }

    @Test
    fun `the mark travels in the signed cookie and cannot be changed there`() {
        val cookie = SsoStateCookie("a-secret")
        val sealed = cookie.seal(cookie.newAttempt(mark()))
        assertEquals(mark(), assertNotNull(cookie.open(sealed)).conn)
        val (payload, signature) = sealed.split('.')
        val edited = String(Base64.getUrlDecoder().decode(payload)).replace(mark(), mark(clientId = "another"))
        assertNotEquals(String(Base64.getUrlDecoder().decode(payload)), edited)
        assertNull(cookie.open(Base64.getUrlEncoder().withoutPadding().encodeToString(edited.toByteArray()) + "." + signature))
    }
}
