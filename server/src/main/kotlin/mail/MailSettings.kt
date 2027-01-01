package ch.nokillswit.mail

import ch.nokillswit.auth.resetAppUrl
import ch.nokillswit.connectors.isHostSyntax
import ch.nokillswit.infra.mail.MailEncryption
import io.ktor.server.plugins.BadRequestException
import jakarta.mail.internet.AddressException
import jakarta.mail.internet.InternetAddress

/*
 * What the mail settings are made of and what they are held to: the server, the sign-in, the sender, the public address and what the
 * stored password is sealed with. Nothing here quotes a value.
 */

internal const val MAX_SMTP_HOST_LENGTH = 253
internal const val MAX_SMTP_PORT = 65_535
internal const val MAX_SMTP_USERNAME_LENGTH = 320
internal const val MAX_SMTP_PASSWORD_LENGTH = 1_000
internal const val MAX_MAIL_FROM_LENGTH = 254

private const val SEAL_VERSION = "mail-v2"

/** Where mail goes, as it is stored and chosen: nowhere, to a mail server, or to the application log (development only). */
enum class MailTransport { OFF, SMTP, LOG }

/**
 * What sending needs of a mail server. [password] is a secret, empty where there is no sign-in ([username] null): [toString] masks it,
 * and no message, log or audit line ever holds it.
 */
class MailServer(
    val host: String,
    val port: Int,
    val encryption: MailEncryption,
    val username: String?,
    val password: String,
) {
    override fun toString(): String = "MailServer(host=$host, port=$port, encryption=$encryption, password=***)"
}

/** Whether [host] is a host name or an IP address as it may be stored. Its addresses are judged by whoever connects to it. */
internal fun isSmtpHost(host: String): Boolean = host.length <= MAX_SMTP_HOST_LENGTH && isHostSyntax(host)

/** The host as it is stored, or null where [value] is blank. */
internal fun smtpHost(value: String?): String? {
    val host = value?.trim()?.ifEmpty { null } ?: return null
    if (!isSmtpHost(host)) {
        throw BadRequestException("host must be a host name or an IP address and nothing else, at most $MAX_SMTP_HOST_LENGTH characters")
    }
    return host
}

internal fun smtpPort(value: Int?): Int? {
    if (value != null && value !in 1..MAX_SMTP_PORT) throw BadRequestException("port must be between 1 and $MAX_SMTP_PORT")
    return value
}

/** The username as it is stored, or null where [value] is blank, which means no sign-in. */
internal fun smtpUsername(value: String?): String? {
    val name = value?.trim()?.ifEmpty { null } ?: return null
    if (name.length > MAX_SMTP_USERNAME_LENGTH || name.any { it.isISOControl() }) {
        throw BadRequestException("username must be at most $MAX_SMTP_USERNAME_LENGTH characters without control characters")
    }
    return name
}

/** The password as typed, never trimmed, or null where [value] is blank, which keeps the stored one. */
internal fun smtpPassword(value: String?): String? {
    if (value.isNullOrBlank()) return null
    if (value.length > MAX_SMTP_PASSWORD_LENGTH || value.any { it.isISOControl() }) {
        throw BadRequestException("password must be at most $MAX_SMTP_PASSWORD_LENGTH characters without control characters")
    }
    return value
}

/**
 * Whether [value] is one address and nothing else: no display name, no comment, no list and no group. Printable ASCII without spaces
 * only: the mail is offered without `SMTPUTF8`, so a server refuses any other sender.
 */
internal fun isMailAddress(value: String): Boolean {
    if (value.length > MAX_MAIL_FROM_LENGTH || value.any { it !in '!'..'~' }) return false
    val parsed = try {
        InternetAddress(value, true).apply { validate() }
    } catch (_: AddressException) {
        return false
    }
    return !parsed.isGroup && parsed.address == value
}

/** The sender as it is stored, or null where [value] is blank. */
internal fun mailFrom(value: String?): String? {
    val from = value?.trim()?.ifEmpty { null } ?: return null
    if (!isMailAddress(from)) {
        throw BadRequestException(
            "from must be one e-mail address of ASCII characters without a name, at most $MAX_MAIL_FROM_LENGTH characters",
        )
    }
    return from
}

/** The public address as it is stored, held to [resetAppUrl] since reset links start with it, or null where [value] is blank. */
internal fun mailPublicUrl(value: String?, developmentMode: Boolean): String? {
    val address = value?.trim()?.ifEmpty { null } ?: return null
    return resetAppUrl(address, developmentMode) ?: throw BadRequestException(
        "publicUrl must be an https address (http is allowed in development only) with nothing after the host and the port",
    )
}

/**
 * What the stored password is sealed with, the associated data of its ciphertext: it opens only for the host, port, encryption and
 * username it was entered with, and for the sender and the public address that were saved with it. So a row where one of them was
 * changed in the database sends nothing: neither the password to another server, nor a mail whose links lead elsewhere. Each part
 * stands behind its length, so that no value can pass for two. It must not change between versions: every stored password would no
 * longer open. (`mail-v1`, up to 0.36.0, left out the last two and opens nowhere: what the row says of them could not be trusted.)
 */
internal fun mailPasswordSeal(
    host: String,
    port: Int,
    encryption: MailEncryption,
    username: String?,
    from: String?,
    publicUrl: String?,
): String = listOf(host.lowercase(), port.toString(), encryption.name, username, from, publicUrl)
    .joinToString(separator = "", prefix = SEAL_VERSION) { if (it == null) "\n-" else "\n${it.length}:$it" }
