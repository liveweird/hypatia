package ch.nokillswit.toadie

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.plugins.isLockNotAvailable
import ch.nokillswit.plugins.isQueryCanceled
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/*
 * Which entity a reference means (`.claude/docs/persistence.md` "Toadie copy"). A reference is in one of three states, which a CHECK
 * of `asset_toadie_references` holds:
 *
 *  - never found: no `toadie_id` and no `toadie_last_*`; it is looked for by the names a person typed.
 *  - found: `toadie_id`; it follows that entity through renames.
 *  - set aside: `toadie_last_id`, `toadie_last_blueprint`, `toadie_last_identifier` and `toadie_last_title`: the entity it meant
 *    and what Hypatia knew it by. It reads as gone and comes back only when an entity that is there has that id and those names.
 *
 * Every function here runs in the caller's transaction, which holds or shares the status row, or gave up sharing it
 * ([shareToadieStatusOrGiveUp]).
 */

/** How long a new reference or tie waits for one lock that a publish holds. */
private const val PUBLISH_WAIT_MILLIS = 5_000L

private const val SHARE_OR_GIVE_UP = "DO 'BEGIN PERFORM id FROM toadie_status WHERE id = 1 FOR SHARE; " +
    "EXCEPTION WHEN lock_not_available OR query_canceled THEN NULL; END'"

private const val NEVER_FOUND = "x.toadie_id IS NULL AND x.toadie_last_id IS NULL"

/** The entities still there that have the names `w.blueprint` and `w.identifier` without case: the exact spelling, then lowest id. */
private fun namesake(but: SqlText = SqlText("TRUE")) = SqlText(
    "CROSS JOIN LATERAL (SELECT p.id, p.blueprint, p.identifier, p.title, " +
        "p.blueprint = w.blueprint AND p.identifier = w.identifier AS exact FROM toadie_entities p WHERE p.gone_since IS NULL " +
        "AND LOWER(p.blueprint) = LOWER(w.blueprint) AND LOWER(p.identifier) = LOWER(w.identifier) AND ",
).add(but).sql(" ORDER BY exact DESC, p.id LIMIT 1) e")

/**
 * The id of the entity that the names [blueprint] and [identifier] (SQL this codebase wrote, a column of any statement) mean in the
 * copy, the one definition, as an SQL value: NULL when the copy has none, or while a reading is held back, since the copy is then
 * not what a person sees in Toadie. It binds no value. Whether Toadie is read at all is not asked here ([toadieIsRead]).
 */
internal fun toadieEntityMeant(blueprint: String, identifier: String): String =
    "(SELECT e.id FROM (SELECT $blueprint AS blueprint, $identifier AS identifier) w " +
        "${namesake(SqlText("NOT EXISTS (SELECT 1 FROM toadie_status WHERE id = 1 AND held_back IS NOT NULL)"))})"

/** [toadieEntityMeant], and NULL also while Toadie is not read, when the copy is only what is left of its last reading. */
internal fun toadieEntityNow(blueprint: String, identifier: String): String =
    "CASE WHEN $TOADIE_IS_READ THEN ${toadieEntityMeant(blueprint, identifier)} END"

/**
 * Shares the status row, so that no publish writes before the caller's transaction commits. Where that cannot be had in time, because
 * a publish is running, the caller goes on without it and sees the copy from before.
 */
internal suspend fun shareToadieStatusOrGiveUp() {
    SqlText("SET LOCAL lock_timeout = $PUBLISH_WAIT_MILLIS").execute()
    SqlText(SHARE_OR_GIVE_UP).execute()
    SqlText("SET LOCAL lock_timeout TO DEFAULT").execute()
}

/**
 * The entity that a new reference of these names means, in the copy as it can be seen ([toadieEntityMeant]). The caller shares the
 * status row first, once for all it adds, so that no publish prunes or renames until the references are in
 * ([shareToadieStatusOrGiveUp]). Without the share this looks all the same: the publish does not see the new reference, whose id
 * then follows the entity.
 */
internal suspend fun toadieEntityToMean(blueprint: String, identifier: String): Long? =
    SqlText("SELECT ${toadieEntityMeant("typed.blueprint", "typed.identifier")} AS id FROM (SELECT CAST(").bind(blueprint)
        .sql(" AS text) AS blueprint, CAST(").bind(identifier).sql(" AS text) AS identifier) typed")
        .rows { it.longOrNull("id") }.singleOrNull()

/**
 * The lock that whoever adds a reference takes before it judges and inserts it, so that it waits for a publish that is writing
 * references and then sees what that committed. Not for ever: then a `409`, and nothing was changed.
 */
internal suspend fun lockToadieReferencesToAdd() {
    SqlText("SET LOCAL lock_timeout = $PUBLISH_WAIT_MILLIS").execute()
    try {
        SqlText("LOCK TABLE asset_toadie_references IN ROW EXCLUSIVE MODE").execute()
    } catch (failure: R2dbcException) {
        if (!failure.isLockNotAvailable() && !failure.isQueryCanceled()) throw failure
        throw DatabaseBusyException("A reading of Toadie is being published. Nothing was changed; try again shortly", emptyList())
    }
    SqlText("SET LOCAL lock_timeout TO DEFAULT").execute()
}

/** A reference, an entity that it may mean, its names and title; [exact]: the names are the reference's byte for byte. */
internal class ToadieMeant(
    val reference: Long,
    val entity: Long,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val exact: Boolean,
)

/** A found reference as the copy had it before an accepted publish. [gone]: its entity was not there. */
internal class ToadieWasFound(
    val reference: Long,
    val entity: Long,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val gone: Boolean,
)

private fun Row.toadieMeant() =
    ToadieMeant(long("reference"), id("entity").toLong(), text("blueprint"), text("identifier"), text("title"), bool("exact"))

/**
 * Which entity each reference that was never found means by its typed names, in the copy as it is. Only a reference that is not
 * newer than the copy: one entered later, while Toadie was away or not read, waits for the next reading, since an entity may have
 * been renamed in between and another have its name.
 */
private suspend fun namesakes(): List<ToadieMeant> = SqlText(
    "SELECT w.id AS reference, e.id AS entity, e.blueprint, e.identifier, e.title, e.exact " +
        "FROM (SELECT x.id, x.blueprint, x.identifier " +
        "FROM asset_toadie_references x WHERE $NEVER_FOUND " +
        "AND x.created_at <= (SELECT last_success_at FROM toadie_status WHERE id = 1)) w ",
).add(namesake()).rows { it.toadieMeant() }

/**
 * The set aside references whose entity is there again, with the id and the names (without case) they were set aside with, and of
 * which their asset has no reference of that kind. Never by names alone.
 *
 * Who has which entity is a window over one reading of the references, not a NOT EXISTS: an accepted publish has just taken the
 * entity from every one of them, so the planner expects none that has one and would walk the whole index of ids for each.
 */
private suspend fun returning(): List<ToadieMeant> = SqlText(
    """SELECT c.reference, c.entity, c.blueprint, c.identifier, c.title, c.exact FROM (
           SELECT b.*, bool_or(b.held) OVER (PARTITION BY b.asset_id, b.kind, b.entity) AS taken FROM (
               SELECT x.id AS reference, x.asset_id, x.kind, e.id AS entity, e.blueprint, e.identifier, e.title,
                      e.blueprint = x.toadie_last_blueprint AND e.identifier = x.toadie_last_identifier AS exact, FALSE AS held
                 FROM asset_toadie_references x JOIN toadie_entities e ON e.id = x.toadie_last_id AND e.gone_since IS NULL
                      AND LOWER(e.blueprint) = LOWER(x.toadie_last_blueprint)
                      AND LOWER(e.identifier) = LOWER(x.toadie_last_identifier)
                WHERE x.toadie_last_id IS NOT NULL
               UNION ALL
               SELECT o.id, o.asset_id, o.kind, o.toadie_id, NULL, NULL, NULL, NULL, TRUE
                 FROM asset_toadie_references o WHERE o.toadie_id IS NOT NULL
           ) b
       ) c WHERE NOT c.taken""",
).rows { it.toadieMeant() }

/** What a publish has to know of the references before it writes the entities: the copy of before is there only until then. */
internal class ToadieBefore(
    /** Ordinary publish: what the references that were never found mean in the copy of before. */
    val meant: List<ToadieMeant>,
    /** Accepted publish: the references that were found. */
    val found: List<ToadieWasFound>,
    /** Accepted `REVISION_WENT_BACK`: the ids that the copy had under other names, which are somebody else after a restore. */
    val renumbered: List<UInt>,
)

internal suspend fun beforeOrdinaryPublish() = ToadieBefore(namesakes(), emptyList(), emptyList())

/** For the accepted [hold] of the reading staged under [reading]. */
internal suspend fun beforeAcceptedPublish(reading: Long, hold: ToadieProblem): ToadieBefore {
    val found = SqlText(
        "SELECT x.id AS reference, x.toadie_id AS entity, COALESCE(e.blueprint, x.blueprint) AS blueprint, " +
            "COALESCE(e.identifier, x.identifier) AS identifier, COALESCE(e.title, '') AS title, " +
            "e.id IS NULL OR e.gone_since IS NOT NULL AS gone " +
            "FROM asset_toadie_references x LEFT JOIN toadie_entities e ON e.id = x.toadie_id WHERE x.toadie_id IS NOT NULL",
    ).rows {
        ToadieWasFound(
            it.long("reference"), it.long("entity"), it.text("blueprint"), it.text("identifier"), it.text("title"), it.bool("gone"),
        )
    }
    if (hold != ToadieProblem.REVISION_WENT_BACK) return ToadieBefore(emptyList(), found, emptyList())
    val renumbered = SqlText(
        "SELECT o.id FROM toadie_entities o JOIN toadie_staged_entities s ON s.id = o.id AND s.reading = ",
    ).bind(reading).sql(" WHERE (LOWER(o.blueprint), LOWER(o.identifier)) <> (LOWER(s.blueprint), LOWER(s.identifier))")
        .rows { it.id("id") }
    return ToadieBefore(emptyList(), found, renumbered)
}

/**
 * The references of a publish, after its entities: nothing, and no lock, when there is none to change. The table lock keeps whoever
 * adds or removes a reference waiting until the commit, so that no two writers take the rows in different orders (the removal of a
 * database takes many) and none comes between these statements.
 *
 * In an accepted publish every found reference is first set aside under the names [before] noted. Then, like every other one that
 * is set aside, it is the same entity where one that is there has its id and those names; else, where its entity was not gone, it
 * takes the one its names find that is not among [ToadieBefore.renumbered].
 */
internal suspend fun writeToadieReferences(before: ToadieBefore) {
    if (before.meant.isEmpty() && before.found.isEmpty() && returning().isEmpty()) return
    SqlText("LOCK TABLE asset_toadie_references IN SHARE ROW EXCLUSIVE MODE").execute()
    setAside(before.found)
    val byName = byNames(before.found.filterNot { it.gone }, before.renumbered)
    // One entity for a reference: the one with its id comes last and so counts.
    val meant = (before.meant + byName + returning()).associateBy { it.reference }
    giveToadieIds(meant.values, skipLocked = false)
}

/** What the references that were never found mean in the copy as it is now; one somebody holds is left for the next time. */
internal suspend fun findNeverFoundReferences() = giveToadieIds(namesakes(), skipLocked = true)

private suspend fun byNames(found: List<ToadieWasFound>, but: List<UInt>): List<ToadieMeant> {
    if (found.isEmpty()) return emptyList()
    val wanted = json(found) {
        put("reference", it.reference)
        put("blueprint", it.blueprint)
        put("identifier", it.identifier)
    }
    return SqlText("SELECT w.reference, e.id AS entity, e.blueprint, e.identifier, e.title, e.exact FROM jsonb_to_recordset(CAST(")
        .bind(wanted).sql(" AS jsonb)) AS w(reference bigint, blueprint text, identifier text) ")
        .add(namesake(SqlText("NOT p.id = ").bindAnyId(but)))
        .rows { it.toadieMeant() }
}

private suspend fun setAside(found: List<ToadieWasFound>) {
    if (found.isEmpty()) return
    val names = json(found) {
        put("reference", it.reference)
        put("entity", it.entity)
        put("blueprint", it.blueprint)
        put("identifier", it.identifier)
        put("title", it.title)
    }
    SqlText(
        "UPDATE asset_toadie_references x SET toadie_id = NULL, toadie_last_id = k.entity, toadie_last_blueprint = k.blueprint, " +
            "toadie_last_identifier = k.identifier, toadie_last_title = k.title FROM jsonb_to_recordset(CAST(",
    ).bind(names)
        .sql(" AS jsonb)) AS k(reference bigint, entity bigint, blueprint text, identifier text, title text) WHERE x.id = k.reference")
        .execute()
}

/**
 * Gives each reference of [meant] that has no id the entity it means. Of those of one asset and kind that mean one entity the exact
 * spelling wins, then the oldest, and none when the asset has that entity already. A loser is set aside with that entity's id,
 * names and title (one that was set aside keeps what it had), so that a later rename cannot move it to another. [skipLocked]: a reference
 * somebody holds is left for the next time instead of waited for.
 */
private suspend fun giveToadieIds(meant: Collection<ToadieMeant>, skipLocked: Boolean) {
    if (meant.isEmpty()) return
    // Older statistics may say that the table is empty (autovacuum took them while many were being inserted) or that every reference
    // has an entity (this transaction set them all aside since): the planner then expects one row and reads the whole table for
    // every reference, which does not end within the statement timeout.
    SqlText("ANALYZE asset_toadie_references").execute()
    val wanted = json(meant) {
        put("reference", it.reference)
        put("entity", it.entity)
        put("blueprint", it.blueprint)
        put("identifier", it.identifier)
        put("title", it.title)
        put("exact", it.exact)
    }
    val update = SqlText(
        "WITH taken AS (SELECT x.id, x.asset_id, x.kind, x.created_at, p.entity, p.blueprint, p.identifier, p.title, p.exact " +
            "FROM jsonb_to_recordset(CAST(",
    ).bind(wanted)
        .sql(" AS jsonb)) AS p(reference bigint, entity bigint, blueprint text, identifier text, title text, exact boolean) ")
        .sql("JOIN asset_toadie_references x ON x.id = p.reference WHERE x.toadie_id IS NULL FOR UPDATE OF x")
    if (skipLocked) update.sql(" SKIP LOCKED")
    update.sql(
        """), ranked AS (
               SELECT t.*, ROW_NUMBER() OVER (PARTITION BY t.asset_id, t.kind, t.entity ORDER BY t.exact DESC, t.created_at, t.id) = 1
                          AND NOT EXISTS (SELECT 1 FROM asset_toadie_references o
                              WHERE o.asset_id = t.asset_id AND o.kind = t.kind AND o.toadie_id = t.entity) AS wins
                 FROM taken t
           )
           UPDATE asset_toadie_references x SET toadie_id = CASE WHEN r.wins THEN r.entity END,
                  toadie_last_id = CASE WHEN NOT r.wins THEN COALESCE(x.toadie_last_id, r.entity) END,
                  toadie_last_blueprint = CASE WHEN NOT r.wins THEN COALESCE(x.toadie_last_blueprint, r.blueprint) END,
                  toadie_last_identifier = CASE WHEN NOT r.wins THEN COALESCE(x.toadie_last_identifier, r.identifier) END,
                  toadie_last_title = CASE WHEN NOT r.wins THEN COALESCE(x.toadie_last_title, r.title) END
             FROM ranked r WHERE x.id = r.id""",
    ).execute()
}

internal fun <T> json(items: Collection<T>, fields: JsonObjectBuilder.(T) -> Unit): String =
    buildJsonArray { items.forEach { item -> addJsonObject { fields(item) } } }.toString()
