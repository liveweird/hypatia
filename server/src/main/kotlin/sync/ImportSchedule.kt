package ch.nokillswit.sync

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.DueImport
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.infra.mail.mailer
import ch.nokillswit.plugins.safeForLog
import ch.nokillswit.users.UserServiceKey
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

val ImportScheduleKey = AttributeKey<ImportSchedule>("ImportSchedule")

/** When people import themselves, a scheduled import steps back for this long. */
private val RETRY_AFTER = 5.minutes

/** Longer than an import can wait and take (`SyncService`): by then one that has not been settled was cut off. */
internal val CUT_OFF_AFTER = RUN_LIFETIME

/**
 * Imports the databases whose time has come. One after the other, so that schedules never take both places for imports in an
 * instance. Several instances share the work: whoever moves the due time first has the import.
 */
class ImportSchedule(private val databases: DatabaseService, private val sync: SyncService, private val notices: ImportNotices) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** Runs everything due at [now] and returns how many imports that were. */
    suspend fun runDue(now: Long = System.currentTimeMillis()): Int {
        var count = 0
        while (true) {
            val due = databases.takeDueImport(now, retryAt = now + CUT_OFF_AFTER.inWholeMilliseconds) ?: return count
            try {
                val run = sync.importOnSchedule(due.databaseId, due.setBy)
                count++
                val told = notices.tell(due, run)
                databases.settleImport(due.databaseId, failureMailed = told && run.run.status == SyncStatus.FAILED)
                warnOfCertificates(due, now)
            } catch (_: TooManyRequestsException) {
                databases.settleImport(due.databaseId, retryAt = now + RETRY_AFTER.inWholeMilliseconds)
                return count
            } catch (e: ConflictException) {
                // Somebody is importing it at this moment; but that may be a preview, or fail.
                databases.settleImport(due.databaseId, retryAt = now + RETRY_AFTER.inWholeMilliseconds)
                logger.info("Scheduled import of database {} put off: {}", due.databaseId, e.message)
            }
        }
    }

    /**
     * A certificate that comes within a month of its end is written about once, before an import fails on it. It is only a courtesy:
     * whatever goes wrong here, the round of imports goes on, and the log gets the class of the failure and no text of it.
     */
    @Suppress("TooGenericExceptionCaught") // A notice that cannot be prepared must never stop the schedule.
    private suspend fun warnOfCertificates(due: DueImport, now: Long) {
        if (!due.mail) return
        try {
            val running = databases.certificatesRunningOut(due.databaseId, now)
            if (running.isNotEmpty() && notices.tellExpiring(due, running)) {
                databases.settleCertificatesTold(due.databaseId, running.map { it.sha256 })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("The notice about certificates of database {} could not be prepared ({})", due.databaseId, e.javaClass.simpleName)
        }
    }
}

/** Starts the clock of the schedules; `imports.scheduleTickSeconds: 0` leaves them to another instance. */
fun Application.configureImportSchedule() {
    val notices = ImportNotices(attributes[UserServiceKey], mailer(), mailAppUrl())
    val schedule = ImportSchedule(attributes[DatabaseServiceKey], attributes[SyncServiceKey], notices)
    attributes.put(ImportScheduleKey, schedule)
    val tick = environment.config.property("imports.scheduleTickSeconds").getString().toInt()
    require(tick >= 0) { "imports.scheduleTickSeconds must not be negative" }
    if (tick == 0) return
    val clock = launch {
        while (isActive) {
            delay(tick.seconds)
            tickOf(schedule)
        }
    }
    monitor.subscribe(ApplicationStopping) { clock.cancel() }
}

/** A round that fails, because our own database is away for a moment, must not be the last one. */
@Suppress("TooGenericExceptionCaught")
private suspend fun Application.tickOf(schedule: ImportSchedule) {
    try {
        schedule.runDue()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("Scheduled imports could not run", e.safeForLog())
    }
}
