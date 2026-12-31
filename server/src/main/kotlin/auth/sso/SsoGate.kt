package ch.nokillswit.auth.sso

import io.ktor.server.application.Application
import io.ktor.util.AttributeKey

/**
 * Single sign-on as it is in effect, asked at every use and never kept: null when it is off or cannot be used. One request asks once
 * and uses that answer throughout. It may throw where that cannot be told, and whoever asks then treats the request as failed.
 *
 * [now] bounds its own waiting, and gives up with an ordinary exception, never with a cancellation or a coroutine timeout of its own
 * (`TimeoutCancellationException` is a `CancellationException`). Those who ask let a cancellation pass, as they must for their own
 * (`catchingFailures`): one that came from in here would be a `500` for the person signing in, and at a logout, where the session is
 * already revoked, the `logout` audit event would be lost.
 */
fun interface SsoGate {
    suspend fun now(): SsoNow?
}

internal val SsoGateKey = AttributeKey<SsoGate>("SsoGate")

/** The test seam: a gate put here is asked instead of the application's own. It is read at every use. */
internal val SsoGateOverrideKey = AttributeKey<SsoGate>("SsoGateOverride")

/** The gate to ask. Call it where a request needs the answer, not when a module is configured. */
fun Application.sso(): SsoGate = attributes.getOrNull(SsoGateOverrideKey) ?: attributes[SsoGateKey]

/**
 * The gate of the application: the row of the settings, read at every use ([SsoSettingsService.current], whose transaction is over
 * when it answers). Nothing here sets a deadline: the read is bounded as every read is, by the pool and the database's own limits
 * (`.claude/docs/persistence.md`), whose failures are ordinary exceptions.
 */
internal fun storedSsoGate(settings: SsoSettingsService): SsoGate = SsoGate { settings.current() }
