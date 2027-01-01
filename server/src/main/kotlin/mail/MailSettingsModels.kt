package ch.nokillswit.mail

import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.MailProblem
import kotlinx.serialization.Serializable

/** The active accounts of people who are sent a code by mail when they sign in with a password: they need mail that works. */
@Serializable
data class CodeByMail(val people: Int, val administrators: Int)

/** The mail settings as an administrator is told of them: everything but the password. */
@Serializable
data class MailSettingsState(
    /** As in effect: what was never chosen, and a stored [MailTransport.LOG] outside development, read as they act. */
    val transport: MailTransport,
    val host: String?,
    val port: Int?,
    val encryption: MailEncryption?,
    val username: String?,
    /** A password of a sign-in is stored. */
    val hasPassword: Boolean,
    /**
     * What is stored does not open: the encryption key changed, the stored server, sender or public address was changed outside the
     * application, or version 0.36.0 or older stored it. Nothing is sent by the mail server.
     */
    val passwordUnreadable: Boolean,
    /**
     * A mail server is chosen and nothing can be sent by it, whatever the reason: the password does not open, or a stored value may
     * not be used. False where mail is off or goes to the log.
     */
    val unusable: Boolean,
    val from: String?,
    val publicUrl: String?,
    val logAllowed: Boolean,
    val codeByMail: CodeByMail,
    val revision: Long,
    val updatedAt: Long?,
    val updatedByName: String?,
)

/** A save. [password] is a secret: [toString] does not show it, nor any address. */
@Serializable
class MailSettingsRequest(
    val transport: MailTransport,
    val host: String?,
    val port: Int?,
    val encryption: MailEncryption?,
    val username: String?,
    val password: String? = null,
    val from: String?,
    val publicUrl: String?,
    /** `revision` as the form was loaded with it. */
    val revision: Long,
) {
    override fun toString(): String =
        "MailSettingsRequest(transport=$transport, password=${password?.let { "***" }}, revision=$revision)"
}

/** A test of settings that are not saved. Masked as [MailSettingsRequest]. */
@Serializable
class MailSettingsTestRequest(
    val host: String,
    val port: Int,
    val encryption: MailEncryption,
    val username: String?,
    val password: String? = null,
    val from: String,
) {
    override fun toString(): String = "MailSettingsTestRequest(password=${password?.let { "***" }})"
}

/** What a test found: [ok], or one [problem] and never a word of the mail server's. */
@Serializable
data class MailSettingsTestResponse(val ok: Boolean, val problem: MailProblem?)

/** The settings were saved by somebody else since the form was loaded. */
class MailSettingsChanged : TypedConflictException(
    "The mail settings were saved meanwhile. Nothing was changed; load them again",
    "urn:hypatia:mail-settings-changed",
)
