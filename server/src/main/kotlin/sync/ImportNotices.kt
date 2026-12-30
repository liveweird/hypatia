package ch.nokillswit.sync

import ch.nokillswit.audit.audit
import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.DueImport
import ch.nokillswit.catalog.TrustedCertificate
import ch.nokillswit.infra.mail.LocalizedText
import ch.nokillswit.infra.mail.MailGate
import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.mail.withoutControls
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.slf4j.LoggerFactory

private val GREETING = LocalizedText(en = "Hi", pl = "Cześć")
private val CHANGED_SUBJECT = LocalizedText(en = "Hypatia: the schema of %s changed", pl = "Hypatia: schemat bazy %s się zmienił")
private val CHANGED_INTRO = LocalizedText(
    en = "A scheduled import found changes in the database %s:",
    pl = "Zaplanowany import znalazł zmiany w bazie %s:",
)
private val FAILED_SUBJECT = LocalizedText(en = "Hypatia: the import of %s failed", pl = "Hypatia: import bazy %s się nie powiódł")
private val FAILED_INTRO = LocalizedText(
    en = "A scheduled import of the database %s failed. Hypatia keeps trying and will not write again until an import has succeeded. " +
        "The reason is on the page of the database.",
    pl = "Zaplanowany import bazy %s się nie powiódł. Hypatia będzie próbować dalej i nie napisze ponownie, dopóki import się nie uda. " +
        "Przyczynę podaje strona bazy.",
)
private val EXPIRING_SUBJECT = LocalizedText(
    en = "Hypatia: a certificate of %s runs out soon",
    pl = "Hypatia: certyfikat bazy %s wkrótce wygasa",
)
private val EXPIRING_INTRO = LocalizedText(
    en = "A certificate that the connection to the database %s trusts runs out soon. When it has, the imports of the database fail " +
        "until the connection is given the certificate that replaces it:",
    pl = "Certyfikat, któremu ufa połączenie z bazą %s, wkrótce wygasa. Gdy to nastąpi, importy tej bazy będą się nie udawać, " +
        "dopóki połączenie nie dostanie certyfikatu, który go zastąpi:",
)
private val EXPIRING_LINE = LocalizedText(
    en = "- %s, valid until %s (SHA-256 %s)",
    pl = "- %s, ważny do %s (SHA-256 %s)",
)
private val WHY = LocalizedText(
    en = "You get this message because you scheduled the imports of this database. You can turn it off in the database's settings.",
    pl = "Piszemy do Ciebie, bo importy tej bazy działają według Twojego harmonogramu. Możesz wyłączyć te wiadomości " +
        "w ustawieniach bazy.",
)
private val ADDED = LocalizedText(en = "Added", pl = "Dodane")
private val REMOVED = LocalizedText(en = "Removed", pl = "Usunięte")
private val RESTORED = LocalizedText(en = "Restored", pl = "Przywrócone")
private val RENAMED = LocalizedText(en = "Renamed", pl = "Ze zmienioną nazwą")
private val CHANGED = LocalizedText(en = "Changed", pl = "Zmienione")
private val COUNTS = LocalizedText(en = "schemas %d, tables %d, columns %d", pl = "schematy %d, tabele %d, kolumny %d")

/** What is known of a message that was handed to the mail server (`Mailer.sendOnce`). */
private sealed interface Delivery {
    /** The server took it. */
    data object Sent : Delivery

    /** The server certainly did not take it: trying again is safe. */
    class Refused(val cause: Throwable) : Delivery

    /** The server MAY have taken it (an answer that came too late, a connection that broke after the message was handed over). */
    class Uncertain(val cause: Throwable) : Delivery
}

/** Writes to whoever scheduled an import when it brought something worth knowing: changes, or a failure they do not know of. */
class ImportNotices(private val users: UserService, private val mail: MailGate) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Returns whether the notice is done with: a message left, or MAY have left (a server that answered too late). Only a message that
     * certainly did not leave is tried again with the next import, because a notice that comes twice is worse than one that is lost.
     */
    // Mail-send boundary: a message that cannot be sent must not stop the schedule, and a provider's text is never logged (security.md).
    @Suppress("TooGenericExceptionCaught")
    internal suspend fun tell(due: DueImport, outcome: ScheduledImport): Boolean {
        val news = if (outcome.run.status == SyncStatus.FAILED) due.tellFailure else due.mail && outcome.changed
        if (!news) return false
        return try {
            val now = mail.now() ?: return false
            // The account is gone or no administrator's any more; the schedule goes on until somebody takes it over.
            val user = users.read(due.setBy)?.takeIf { it.role == UserRole.ADMIN } ?: return false
            val subject = if (outcome.run.status == SyncStatus.FAILED) FAILED_SUBJECT else CHANGED_SUBJECT
            val delivery = deliver(
                now.mailer,
                user.email,
                subject.of(user.language).format(due.databaseName),
                importNoticeBody(user.name, due.databaseName, outcome.run, now.publicUrl, user.language),
            )
            settle(delivery, due.setBy, "the notice about import ${outcome.run.id}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            audit("import_notice.send_failed", "userId" to due.setBy.toLong(), "errorType" to e.javaClass.simpleName)
            logger.error("The notice about import {} could not be sent ({})", outcome.run.id, e.javaClass.simpleName)
            false
        }
    }

    /**
     * Writes to whoever scheduled the imports, who asked for mail, that [certificates] of the connection run out soon. Returns whether
     * the notice is done with: the message left or MAY have left. Only then are they counted as told
     * (`DatabaseService.settleCertificatesTold`), so that one that certainly could not be sent is tried again with the next import, and
     * one that was sent, or may have been, is never sent twice.
     */
    // Mail-send boundary, as above.
    @Suppress("TooGenericExceptionCaught")
    internal suspend fun tellExpiring(due: DueImport, certificates: List<TrustedCertificate>): Boolean {
        if (!due.mail || certificates.isEmpty()) return false
        return try {
            val now = mail.now() ?: return false
            val user = users.read(due.setBy)?.takeIf { it.role == UserRole.ADMIN } ?: return false
            val delivery = deliver(
                now.mailer,
                user.email,
                EXPIRING_SUBJECT.of(user.language).format(due.databaseName),
                expiringBody(user.name, due, certificates, now.publicUrl, user.language),
            )
            if (delivery is Delivery.Sent) {
                audit(
                    "import_notice.certificates_sent",
                    "userId" to due.setBy.toLong(),
                    "databaseId" to due.databaseId.toLong(),
                    "count" to certificates.size,
                )
            }
            settle(delivery, due.setBy, "the notice about certificates of database ${due.databaseId}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            audit("import_notice.send_failed", "userId" to due.setBy.toLong(), "errorType" to e.javaClass.simpleName)
            logger.error("The notice about certificates of database {} could not be sent ({})", due.databaseId, e.javaClass.simpleName)
            false
        }
    }

    /** Hands the message over once and says what the answer proves; nothing else is caught, a cancellation least of all. */
    @Suppress("TooGenericExceptionCaught") // Whatever the transport throws after the offer means "may have been taken".
    private suspend fun deliver(mailer: Mailer, to: String, subject: String, body: String): Delivery = try {
        mailer.sendOnce(to, subject, body)
        Delivery.Sent
    } catch (e: CancellationException) {
        throw e
    } catch (e: MailNotSentException) {
        Delivery.Refused(e.cause ?: e)
    } catch (e: Exception) {
        Delivery.Uncertain(e)
    }

    /** Audits and logs what is not a clean send (the class of the failure and none of its text), and says whether the notice is done. */
    private fun settle(delivery: Delivery, userId: UInt, what: String): Boolean = when (delivery) {
        is Delivery.Sent -> true
        is Delivery.Refused -> {
            audit("import_notice.send_failed", "userId" to userId.toLong(), "errorType" to delivery.cause.javaClass.simpleName)
            logger.error("{} could not be sent ({})", what, delivery.cause.javaClass.simpleName)
            false
        }
        is Delivery.Uncertain -> {
            audit("import_notice.send_uncertain", "userId" to userId.toLong(), "errorType" to delivery.cause.javaClass.simpleName)
            logger.error("{} may have been sent ({}), and is not sent again", what, delivery.cause.javaClass.simpleName)
            true
        }
    }
}

/** The day, in UTC, as `2026-12-30`: a mail has no zone of its reader's to count in. */
private val DAY: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)

internal fun importNoticeBody(name: String, database: String, run: SyncRunResponse, appUrl: String?, language: String) = buildString {
    appendLine("${GREETING.of(language)} $name,")
    appendLine()
    if (run.status == SyncStatus.FAILED) {
        appendLine(FAILED_INTRO.of(language).format(database))
    } else {
        appendLine(CHANGED_INTRO.of(language).format(database))
        with(run.summary) {
            listOf(ADDED to added, REMOVED to removed, RESTORED to restored, RENAMED to renamed, CHANGED to changed)
                .filter { (_, counts) -> counts != AssetCounts() }
                .forEach { (what, counts) -> appendLine("- ${what.of(language)}: ${counts.text(language)}") }
        }
    }
    if (appUrl != null) {
        appendLine()
        appendLine("$appUrl/databases/${run.databaseId}")
    }
    appendLine()
    appendLine(WHY.of(language))
}

private fun AssetCounts.text(language: String) = COUNTS.of(language).format(schemas, tables, columns)

internal fun expiringBody(name: String, due: DueImport, certificates: List<TrustedCertificate>, appUrl: String?, language: String) =
    buildString {
        appendLine("${GREETING.of(language)} $name,")
        appendLine()
        appendLine(EXPIRING_INTRO.of(language).format(due.databaseName))
        certificates.forEach {
            val end = DAY.format(Instant.ofEpochMilli(it.notAfter))
            appendLine(EXPIRING_LINE.of(language).format(it.subject.withoutControls(), end, it.sha256))
        }
        if (appUrl != null) {
            appendLine()
            appendLine("$appUrl/databases/${due.databaseId}")
        }
        appendLine()
        appendLine(WHY.of(language))
    }
