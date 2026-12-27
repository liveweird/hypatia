package ch.nokillswit.suggestions

import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * The SQL of the mail about suggestions that wait (`SuggestionMail.kt`): who is due, the claim on them and what is told. It lives in
 * this package because it names the suggestions table (`SuggestionSeparationTest`); it touches the `users` columns that `V22` added
 * for this mail and no other column of that table.
 */

/** A person claimed for a mail: whom to write to, and what to put back if the mail does not leave. */
internal class MailClaim(
    val userId: UInt,
    val name: String,
    val email: String,
    val language: String,
    /** The time of the claim; the person's `told_until` equals it until another change of their choice. */
    val claimedAt: Long,
    val previousNextAt: Long,
    val previousToldUntil: Long,
)

/** One database and how many suggestions wait in it. */
internal class WaitingInDatabase(val name: String, val count: Long)

/** What waits at one moment: [total] as the list of suggestions counts it, the [largest] databases, and in how many there are some. */
internal class WaitingNow(val total: Long, val largest: List<WaitingInDatabase>, val databases: Long)

/** How many databases a mail names; the rest are counted ("and 3 more"). */
internal const val MAIL_DATABASES = 20

/** A suggestion must have waited this long before it is news: a run that is still bringing suggestions must not trigger a mail. */
internal const val MAIL_SETTLE_MILLIS = 60 * 60 * 1000L

/** At most one mail to a person in this time. */
internal const val MAIL_INTERVAL_MILLIS = 24 * 60 * 60 * 1000L

/**
 * How far ahead of this instance's clock a stored time may lie and still be right: instances share the work and their clocks differ
 * a little, so a claim another one just made lies slightly after our now. Only what lies further ahead was set by a clock that was wrong.
 */
private const val CLOCK_TOLERANCE_MILLIS = 60 * 60 * 1000L

// Open so that a test can say what waits (nothing, after a decision that came between the claim and the mail).
internal open class SuggestionMailStore(private val database: R2dbcDatabase) {
    /**
     * Claims the next person (by id, after [afterId]) who chose the mail, whose time has come and for whom something is news: a
     * pending suggestion, counted as the list counts it, first made after the last mail and at least [MAIL_SETTLE_MILLIS] ago. ONE
     * statement: the row is locked and skipped by whoever finds it locked, and the same statement moves its time a day on and
     * marks everything up to [now] as told of, so that two instances never claim one person. Nothing is sent here: a mail that is
     * lost after the claim is lost, never sent twice. A service account and a deleted person are never due.
     *
     * A clock that was AHEAD when the last claim was made must not silence a person until the real time catches up. A next time that
     * lies more than [MAIL_INTERVAL_MILLIS] and [CLOCK_TOLERANCE_MILLIS] after [now] cannot have been set by a right clock (it is a
     * day after the claim) and counts as due. A time up to which suggestions were told that lies more than the tolerance after [now]
     * counts as [now] minus two settling times, so that what has waited an hour but not two is news again, once (the claim puts the
     * true time back).
     */
    suspend fun claimNext(now: Long, afterId: UInt): MailClaim? = suspendTransaction(database) {
        val unannounced = SqlText("sg.created_at > CASE WHEN u.suggestion_mail_told_until > ").bind(now + CLOCK_TOLERANCE_MILLIS)
            .sql(" THEN ").bind(now - 2 * MAIL_SETTLE_MILLIS).sql(" ELSE u.suggestion_mail_told_until END")
        val settled = SqlText("sg.created_at <= ").bind(now - MAIL_SETTLE_MILLIS)
        val news = (listOf(unannounced, settled) + SuggestionFilter().conditions(Reach.EVERYTHING)).joined(" AND ")
        SqlText(
            """WITH due AS (
                 SELECT u.id, u.suggestion_mail_next_at AS previous_next_at, u.suggestion_mail_told_until AS previous_told_until
                   FROM users u
                  WHERE u.suggestion_mail AND NOT u.marked_as_deleted AND NOT u.service_account AND u.id > """,
        ).bind(afterId).sql(" AND (u.suggestion_mail_next_at <= ").bind(now)
            .sql(" OR u.suggestion_mail_next_at > ").bind(now + MAIL_INTERVAL_MILLIS + CLOCK_TOLERANCE_MILLIS)
            .sql(") AND EXISTS (SELECT 1 FROM assets a $SUGGESTION_JOINS WHERE ").add(news)
            .sql(") ORDER BY u.id LIMIT 1 FOR UPDATE OF u SKIP LOCKED) UPDATE users SET suggestion_mail_next_at = ")
            .bind(now + MAIL_INTERVAL_MILLIS).sql(", suggestion_mail_told_until = ").bind(now)
            .sql(
                """ FROM due WHERE users.id = due.id
                 RETURNING users.id, users.name, users.email, users.language, due.previous_next_at, due.previous_told_until""",
            ).rows {
                MailClaim(
                    userId = it.id("id"),
                    name = it.text("name"),
                    email = it.text("email"),
                    language = it.text("language"),
                    claimedAt = now,
                    previousNextAt = it.long("previous_next_at"),
                    previousToldUntil = it.long("previous_told_until"),
                )
            }.singleOrNull()
    }

    /**
     * Gives the claim back: what was news is news again, and the next mail may come at [nextAt]. Only while the claim is still the
     * person's last word: one whose choice was turned on afresh meanwhile (which starts what is news again) keeps that.
     */
    suspend fun release(claim: MailClaim, nextAt: Long) = suspendTransaction(database) {
        SqlText("UPDATE users SET suggestion_mail_next_at = ").bind(nextAt).sql(", suggestion_mail_told_until = ")
            .bind(claim.previousToldUntil).sql(" WHERE id = ").bind(claim.userId)
            .sql(" AND suggestion_mail_told_until = ").bind(claim.claimedAt).execute()
    }

    /**
     * What waits now: the very number the list of suggestions shows (`SuggestionFilter().conditions(Reach.EVERYTHING)`, the list's
     * own predicate), in total and in the [limit] databases with the most ([MAIL_DATABASES] in a mail; a test asks for more).
     * Every pending suggestion counts, not only the news.
     */
    open suspend fun waitingNow(limit: Int = MAIL_DATABASES): WaitingNow = suspendTransaction(database, readOnly = true) {
        noticeDamagedSuggestions()
        val rows = SqlText(
            """SELECT d.name AS name, count(*) AS waiting, CAST(sum(count(*)) OVER () AS bigint) AS total, count(*) OVER () AS databases
                 FROM assets a $SUGGESTION_JOINS JOIN databases d ON d.id = a.database_id WHERE """,
        ).add(SuggestionFilter().conditions(Reach.EVERYTHING).joined(" AND "))
            .sql(" GROUP BY d.id, d.name ORDER BY waiting DESC, d.name, d.id LIMIT $limit")
            .rows { Triple(WaitingInDatabase(it.text("name"), it.long("waiting")), it.long("total"), it.long("databases")) }
        if (rows.isEmpty()) return@suspendTransaction WaitingNow(0, emptyList(), 0)
        WaitingNow(rows.first().second, rows.map { it.first }, rows.first().third)
    }
}
