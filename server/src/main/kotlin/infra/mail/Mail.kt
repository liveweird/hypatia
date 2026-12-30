package ch.nokillswit.infra.mail

import ch.nokillswit.plugins.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.util.AttributeKey

/**
 * How mail leaves at one moment: the [mailer] and the deployment's public URL, for the links in a message (null when there is none).
 * A consumer takes both from ONE answer of the [MailGate].
 */
class MailNow(val mailer: Mailer, val publicUrl: String?)

/**
 * Whether this deployment sends mail, asked at the moment of use and never kept: null when mail is off or unusable, and then the
 * consumers (password reset, email MFA, the mail about suggestions and about imports) treat email features as unavailable. The
 * application's own gate reads the mail settings (`mail/MailSettingsGate.kt`) and is published by the database module. No
 * database transaction is open while a message of the answer is sent. It may throw where the settings cannot be read.
 */
fun interface MailGate {
    suspend fun now(): MailNow?
}

internal val MailGateKey = AttributeKey<MailGate>("MailGate")

/** The test seam: a gate put here is asked instead of the one of the settings. It is read at every use. */
internal val MailGateOverrideKey = AttributeKey<MailGate>("MailGateOverride")

/** The gate to ask. Call it where a message is about to be sent or refused, not when a module is configured. */
fun Application.mail(): MailGate = attributes.getOrNull(MailGateOverrideKey) ?: attributes[MailGateKey]

/** The uniform 503 for email-dependent features while mail is off or unusable. */
suspend fun ApplicationCall.respondMailUnavailable(feature: String) =
    respondProblem(
        HttpStatusCode.ServiceUnavailable,
        "This deployment cannot send email — $feature is unavailable",
    )
