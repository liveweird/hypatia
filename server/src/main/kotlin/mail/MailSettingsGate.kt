package ch.nokillswit.mail

import ch.nokillswit.infra.mail.LogMailer
import ch.nokillswit.infra.mail.MailGate
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.SmtpMailer

/**
 * The gate of the application: the row of the settings, read at every use ([MailSettingsService.current], whose transaction is over
 * when it answers, so none is open while a message is sent). A message that is on its way keeps what it began with.
 */
internal fun mailSettingsGate(settings: MailSettingsService): MailGate {
    val logMailer = LogMailer()
    return MailGate {
        when (val now = settings.current()) {
            MailSettingsNow.Off, MailSettingsNow.Unusable -> null
            is MailSettingsNow.Log -> MailNow(logMailer, now.publicUrl)
            is MailSettingsNow.Smtp -> MailNow(
                SmtpMailer(
                    host = now.server.host,
                    port = now.server.port,
                    user = now.server.username.orEmpty(),
                    password = now.server.password,
                    from = now.from,
                    encryption = now.server.encryption,
                ),
                now.publicUrl,
            )
        }
    }
}
