package ch.nokillswit.catalog

import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.known

/*
 * A database whose engine or TLS mode is none of ours (written past this service) cannot be told as a database, so it is left out of
 * the catalog altogether: its assets are in no list, search, graph, query or count, whatever asks. Every statement that reads or
 * counts assets says so with one of the two conditions below, so that what is counted and what is listed agree; `noticeDamagedDatabases`
 * names the databases in the log. See `.claude/docs/persistence.md` "A damaged row".
 */

/** SQL: the database [alias] has an engine and a TLS mode that are values of ours. */
internal fun soundDatabase(alias: String): String =
    "(${known<DatabaseEngine>("$alias.engine")} AND ${known<TlsMode>("$alias.tls", nullable = true)})"

/**
 * SQL: the asset [a] is in a sound database. The subquery does not depend on [a], so PostgreSQL evaluates it once and hashes what it
 * finds, which is nothing in a catalog that has no damaged row.
 */
internal fun inSoundDatabase(a: String): String =
    "$a.database_id NOT IN (SELECT x.id FROM databases x WHERE NOT ${soundDatabase("x")})"

/**
 * SQL: neither end of the link [l] is in a damaged database. Links are counted and walked with this, so that a path never goes through
 * an asset that is left out and no number counts a link that no list shows. Like [inSoundDatabase], what it finds is nothing in a
 * catalog without a damaged row, and PostgreSQL evaluates it once.
 *
 * [probed] is for a query that looks up a few links by an index and asks about each of them (the walk of a graph around one asset):
 * there the damaged tables are not collected again for every round of the walk, which cost about as much as the walk itself, but
 * each link visited is looked at on its own. Measured on 200 000 assets and 10 000 links, that was 8 ms against 30 ms for a walk,
 * and 120 ms against 50 ms for a list of every linked asset, which is why the other queries keep the first.
 */
internal fun linkEndsSound(l: String, probed: Boolean = false): String {
    if (probed) {
        return "NOT EXISTS (SELECT 1 FROM assets lt JOIN databases lx ON lx.id = lt.database_id " +
            "WHERE lt.id IN ($l.source_table_id, $l.target_table_id) AND NOT ${soundDatabase("lx")})"
    }
    val damaged = "SELECT t.id FROM assets t WHERE t.kind = 'TABLE' AND t.database_id IN " +
        "(SELECT x.id FROM databases x WHERE NOT ${soundDatabase("x")})"
    return "$l.source_table_id NOT IN ($damaged) AND $l.target_table_id NOT IN ($damaged)"
}

/** The census is asked again after this long at the soonest: one more statement on a request is cheap, one on every request is not. */
private const val CENSUS_EVERY_MILLIS = 10_000L

/**
 * Names, in the log, the databases that are left out because their engine or TLS mode is damaged: each once (`DamagedRows`). Asked in
 * the transaction of a read of assets, and at most every few seconds; a database damaged since is named by the next after that.
 */
internal suspend fun noticeDamagedDatabases(now: Long = System.currentTimeMillis()) {
    if (!DamagedRows.due("databases", CENSUS_EVERY_MILLIS, now)) return
    SqlText("SELECT x.id, ${known<DatabaseEngine>("x.engine")} AS engine_known FROM databases x WHERE NOT x.marked_as_deleted AND NOT ")
        .sql(soundDatabase("x")).sql(" ORDER BY x.id LIMIT $CENSUS_LIMIT").rows { it.id("id") to it.bool("engine_known") }
        .forEach { (id, engineKnown) ->
            DamagedRows.report(StoredRow("Database", id), if (engineKnown) "tls" else "engine", leftOut = true)
        }
}

private const val CENSUS_LIMIT = 100
