package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

@Serializable
data class DuplicateCandidate(
    val name: String,
    val dataType: String,
    val count: Int,
    /** The first of them; those nobody has linked yet come first. */
    val columns: List<AssetRef>,
    /** Which of [columns] have a link to another one of the group. */
    val linkedIds: List<UInt>,
)

val DuplicateCandidateServiceKey = AttributeKey<DuplicateCandidateService>("DuplicateCandidateService")

private const val MAX_LISTED_PER_GROUP = 20
private const val MAX_CANDIDATES_PER_COLUMN = 50

/** The longest name or data type, in bytes, that the duplicates page and its index consider; the same number is in V21. */
private const val MAX_INDEXED_BYTES = 600

/**
 * The form of a column name in which `customerId`, `customer_id` and `CUSTOMER_ID` are one. Spelled exactly as the expression of
 * `idx_assets_duplicate_group` (V21) and with the same conditions as its predicate ([notAKey], a column that is ACTIVE), or the
 * index is not used.
 */
private fun foldedName(a: String) = "REPLACE(LOWER($a.name), '_', '')"

/**
 * An `id` in every table is not a duplicate, and repeating a key is what a foreign key is for. A name or a type of more than
 * [MAX_INDEXED_BYTES] bytes is not a candidate either: the entry of a btree index may not pass about 2.7 kB, and a column
 * whose name or type is a thousand characters of Chinese must not fail an import or the migration, so `idx_assets_duplicate_group`
 * (V21) leaves those columns out and so does every statement that reads the groups, as its partial predicate must be implied.
 */
private fun notAKey(a: String) =
    "NOT $a.in_primary_key AND NOT $a.in_foreign_key AND octet_length($a.name) <= $MAX_INDEXED_BYTES " +
        "AND COALESCE(octet_length($a.data_type), 0) <= $MAX_INDEXED_BYTES"

/**
 * The columns with a link of any kind to another one of their own group: how the two relate is known. Only a link with both ends
 * in databases [reach] sees says so: one to or through a column that is not seen tells nothing, so two seen columns that relate
 * only through a hidden one count as not linked.
 */
private fun linkedColumns(reach: Reach): SqlText {
    val statement = SqlText(
        """
    WITH pairs AS (
        SELECT s.id AS one, t.id AS other FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id
         WHERE l.active AND ${linkEndsSound("l")} AND s.data_type = t.data_type AND ${foldedName("s")} = ${foldedName("t")}""",
    )
    for (end in listOf("s", "t")) reach.seen("$end.database_id")?.let { statement.sql(" AND ").add(it) }
    return statement.sql(
        """)
    SELECT one FROM pairs UNION ALL SELECT other FROM pairs""",
    )
}

/**
 * Columns that look like the same data kept twice: same folded name, same type. It is a hint computed from names and types alone
 * (Hypatia never reads values), confirmed by a person or an agent as a DUPLICATES link.
 */
class DuplicateCandidateService(private val database: R2dbcDatabase) {
    /**
     * The groups, largest first. One is listed until each of its columns is linked to another of them, and then always whole: to see
     * which column is still missing, one has to see the others. What [reach] does not see is not there: groups, their counts and
     * what is linked are judged among the seen columns only.
     */
    suspend fun list(search: String?, databaseId: UInt?, paging: PageRequest, reach: Reach): PageResponse<DuplicateCandidate> =
        suspendTransaction(database) {
            val total = SqlText("SELECT count(*) FROM (").add(groups(search, databaseId, reach)).sql(") g").long()
            val groups = groups(search, databaseId, reach)
                .sql(" ORDER BY members DESC, folded, a.data_type").page(paging)
                .rows { Triple(it.text("folded"), it.text("data_type"), it.int("members")) }
            paging.toPage(describe(groups, search, databaseId, reach), total)
        }

    private fun candidates(search: String?, databaseId: UInt?, reach: Reach): SqlText {
        val where = SqlText("a.kind = 'COLUMN' AND a.state = 'ACTIVE' AND ${inSoundDatabase("a")} AND ${notAKey("a")}")
        databaseId?.let { where.sql(" AND a.database_id = ").bind(it) }
        search?.let { where.sql(" AND ").containsAssetText("a.name", it) }
        reach.seen("a.database_id")?.let { where.sql(" AND ").add(it) }
        return where
    }

    internal fun groups(search: String?, databaseId: UInt?, reach: Reach): SqlText =
        SqlText("SELECT ${foldedName("a")} AS folded, a.data_type, count(*) AS members FROM assets a WHERE ")
            .add(candidates(search, databaseId, reach))
            .sql(" GROUP BY folded, a.data_type HAVING count(DISTINCT a.table_id) > 1")
            .sql(" AND count(*) FILTER (WHERE a.id NOT IN (").add(linkedColumns(reach)).sql(")) > 0")

    /** The groups of one page with their first columns: two statements whatever the number of groups, not two for each. */
    private suspend fun describe(
        groups: List<Triple<String, String, Int>>,
        search: String?,
        databaseId: UInt?,
        reach: Reach,
    ): List<DuplicateCandidate> {
        if (groups.isEmpty()) return emptyList()
        val listed = listed(groups, search, databaseId, reach)
        val refs = assetRefs(listed.values.flatMap { members -> members.map { it.first } })
        return groups.mapIndexed { place, (folded, dataType, members) ->
            val own = listed[place].orEmpty()
            val columns = own.mapNotNull { refs[it.first] }
            DuplicateCandidate(columns.firstOrNull()?.name ?: folded, dataType, members, columns, own.filter { it.second }.map { it.first })
        }
    }

    /**
     * For each group of the page (by its place in it) the first [MAX_LISTED_PER_GROUP] of its columns, those nobody has linked yet
     * first, then by path, and whether each is linked. The groups travel as one JSON parameter and the columns of all of them are
     * read once and ranked within their group, so the cost of a page does not grow with its number of groups. [BY_PATH] ends with the
     * id, so which columns are the first is always the same.
     */
    private suspend fun listed(
        groups: List<Triple<String, String, Int>>,
        search: String?,
        databaseId: UInt?,
        reach: Reach,
    ): Map<Int, List<Pair<UInt, Boolean>>> {
        val page = JsonArray(
            groups.mapIndexed { place, (folded, dataType, _) ->
                buildJsonObject {
                    put("place", place)
                    put("folded", folded)
                    put("data_type", dataType)
                }
            },
        )
        val members = membersStatement(page.toString(), search, databaseId, reach)
            .rows { Triple(it.int("place"), it.id("id"), it.bool("linked")) }
        return members.groupBy({ it.first }, { it.second to it.third })
    }

    /** The statement of [listed]; [page] is its groups as JSON. */
    internal fun membersStatement(page: String, search: String?, databaseId: UInt?, reach: Reach): SqlText =
        SqlText(
            """SELECT x.place, x.id, x.linked FROM (
                 SELECT m.place, m.id, m.linked, row_number() OVER (PARTITION BY m.place ORDER BY m.linked, $BY_PATH) AS nth
                   FROM (SELECT g.place, a.id, a.id IN (""",
        ).add(linkedColumns(reach)).sql(
            """) AS linked
                           FROM jsonb_to_recordset(CAST(""",
        ).bind(page).sql(
            """ AS jsonb)) AS g(place bigint, folded text, data_type text)
                           JOIN assets a ON ${foldedName("a")} = g.folded AND a.data_type = g.data_type AND """,
        ).add(candidates(search, databaseId, reach)).sql(
            """) m, $ASSET_WITH_PARENTS WHERE a.id = m.id) x
               WHERE x.nth <= $MAX_LISTED_PER_GROUP ORDER BY x.place, x.nth""",
        )

    /** Columns of other tables that may hold the same data as the column [id]; null when there is no such asset. */
    suspend fun listFor(id: UInt): AssetList? = suspendTransaction(database) {
        val asset = assetRefs(listOf(id))[id] ?: return@suspendTransaction null
        if (asset.kind != AssetKind.COLUMN || asset.state != AssetState.ACTIVE) return@suspendTransaction AssetList(emptyList())
        val ids = sameGroupAs(id).rows { it.id("id") }
        AssetList(assets(ids))
    }

    /**
     * The ids of the columns that may hold the same data as the column [id], as a statement: the group is read first, on its own,
     * because asked for `ORDER BY a.id LIMIT` in one statement, PostgreSQL walks the primary key in order looking for the first 50
     * members, which in a large catalog is most of the table.
     */
    internal fun sameGroupAs(id: UInt): SqlText =
        SqlText(
            """WITH same AS MATERIALIZED (
                 SELECT a.id, x.id AS from_id FROM assets x JOIN assets a ON a.kind = 'COLUMN' AND a.state = 'ACTIVE' AND a.table_id <> x.table_id
                   AND ${inSoundDatabase("a")} AND a.data_type = x.data_type AND ${foldedName("a")} = ${foldedName("x")}
                   AND ${notAKey("a")} AND ${notAKey("x")}
                 WHERE x.id = """,
        ).bind(id).sql(
            """)
               SELECT s.id FROM same s
                WHERE NOT EXISTS (SELECT 1 FROM asset_links l
                                   WHERE (l.source_id = s.from_id AND l.target_id = s.id) OR (l.source_id = s.id AND l.target_id = s.from_id))
                ORDER BY s.id LIMIT $MAX_CANDIDATES_PER_COLUMN""",
        )
}
