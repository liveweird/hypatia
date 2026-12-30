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
 * consumers (password reset, email MFA, the mail about suggestions and about imports) treat email features as unavailable. No
 * database transaction is open while a message of the answer is sent.
 */
fun interface MailGate {
    suspend fun now(): MailNow?
}

private val MailGateKey = AttributeKey<MailGate>("MailGate")

/** The test seam: a gate put here is asked instead of the one of the configuration. It is read at every use. */
internal val MailGateOverrideKey = AttributeKey<MailGate>("MailGateOverride")

/** The gate to ask. Call it where a message is about to be sent or refused, not when a module is configured. */
fun Application.mail(): MailGate = attributes.getOrNull(MailGateOverrideKey) ?: attributes[MailGateKey]

/** The uniform 503 for email-dependent features on a `mail.transport=disabled` deployment. */
suspend fun ApplicationCall.respondMailUnavailable(feature: String) =
    respondProblem(
        HttpStatusCode.ServiceUnavailable,
        "This deployment cannot send email — $feature is unavailable",
    )

/**
 * Selects the outbound-email transport from the `mail:` config block and publishes the [MailGate]
 * that answers with it and with `mail.appUrl`. Registered in application.yaml at the top of the
 * infrastructure group, before the feature modules that will consume it.
 *
 * Transports:
 *  - `log` (dev default) — messages go to the `ch.nokillswit.mail` logger instead of being sent.
 *    Message bodies can contain freshly reset links and MFA codes, so production mode REFUSES this
 *    transport at startup (same fail-closed family as the JWT-secret and seed-password checks).
 *  - `smtp` — real delivery via `mail.smtp.*`; a blank host refuses startup in ANY mode (it
 *    cannot possibly work, and failing late would drop transactional emails silently).
 *  - `disabled` (the Docker image default) — email features off; the gate answers null.
 */
fun Application.configureMail() {
    val transport = environment.config.property("mail.transport").getString().trim().lowercase()
    val mailer: Mailer? = when (transport) {
        "disabled" -> null
        "log" -> {
            val message =
            "mail.transport=log writes outbound email (including reset links and MFA codes) to the " +
                    "application log. Set MAIL_TRANSPORT=smtp with real SMTP settings, or disabled."
            if (developmentMode) log.warn("$message (permitted in development only)")
            else error(message)
            LogMailer()
        }
        "smtp" -> {
            val host = environment.config.property("mail.smtp.host").getString()
            if (host.isBlank()) {
                error("mail.transport=smtp requires a non-blank SMTP_HOST (mail.smtp.host).")
            }
            val startTls = environment.config.property("mail.smtp.startTls").getString().toBoolean()
            SmtpMailer(
                host = host,
                port = environment.config.property("mail.smtp.port").getString().toInt(),
                user = environment.config.property("mail.smtp.user").getString(),
                password = environment.config.property("mail.smtp.password").getString(),
                from = environment.config.property("mail.from").getString(),
                encryption = if (startTls) MailEncryption.STARTTLS else MailEncryption.NONE,
            )
        }
        else -> error("Unknown mail.transport '$transport' — expected log, smtp, or disabled.")
    }
    val publicUrl = environment.config.propertyOrNull("mail.appUrl")?.getString()?.takeIf { it.isNotBlank() }
    val now = mailer?.let { MailNow(it, publicUrl) }
    attributes.put(MailGateKey, MailGate { now })
}
