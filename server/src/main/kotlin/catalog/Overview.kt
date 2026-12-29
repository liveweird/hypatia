package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.text
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.recentRuns
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val OverviewServiceKey = AttributeKey<OverviewService>("OverviewService")

private const val RECENT_IMPORTS = 5

@Serializable
data class ClassificationUsage(val classification: ClassificationRef, val tables: Int, val columns: Int)

@Serializable
data class RecentSync(val databaseName: String, val run: SyncRunResponse)

@Serializable
data class OverviewResponse(
    val databases: Int,
    val counts: AssetCounts,
    val describedTables: Int,
    val describedColumns: Int,
    val ownedTables: Int,
    val classifiedColumns: Int,
    val columnsWithOrigin: Int,
    val references: Int,
    val lineage: Int,
    val duplicates: Int,
    val removed: Int,
    val classifications: List<ClassificationUsage>,
    val recentSyncs: List<RecentSync>,
)

/** The catalog in numbers: how much there is and how much of it somebody has annotated. */
class OverviewService(private val database: R2dbcDatabase) {

    private class KindCount(val total: Int, val described: Int, val withOrigin: Int)

    suspend fun read(): OverviewResponse = suspendTransaction(database, readOnly = true) {
        noticeDamagedDatabases()
        val kinds = SqlText(
            """SELECT a.kind, count(*) AS total, count(${description("a")}) AS described, count(a.origin) FILTER (WHERE ${known<DataOrigin>("a.origin")}) AS with_origin
                 FROM assets a WHERE a.state = 'ACTIVE' AND ${inSoundDatabase("a")} GROUP BY a.kind""",
        ).rows { AssetKind.valueOf(it.text("kind")) to KindCount(it.int("total"), it.int("described"), it.int("with_origin")) }.toMap()
        val links = SqlText("SELECT kind, count(*) AS number FROM asset_links l WHERE l.active AND ${linkEndsSound("l")} GROUP BY kind")
            .rows { LinkKind.valueOf(it.text("kind")) to it.int("number") }.toMap()
        val classified = SqlText("SELECT count(*) FROM assets a WHERE a.state = 'ACTIVE' AND a.kind = 'COLUMN' AND ")
            .sql("${inSoundDatabase("a")} AND ")
            .add(classified("a") { SqlText("TRUE") }).long()
        val owned = SqlText("SELECT count(*) FROM assets a WHERE a.state = 'ACTIVE' AND a.kind = 'TABLE' AND ")
            // A table's own row has the whole answer: no join of the table with itself, as `ownedBy` needs for a column.
            .sql("${inSoundDatabase("a")} AND ${ownerInEffect("a")} IS NOT NULL").long()
        val removed = SqlText(
            """SELECT count(*) FROM assets a WHERE a.state = 'REMOVED' AND ${inSoundDatabase("a")}
                  AND (a.description IS NOT NULL OR a.origin IS NOT NULL
                  OR a.owner_id IS NOT NULL OR a.id IN (SELECT asset_id FROM asset_classifications))""",
        ).long()
        OverviewResponse(
            databases = kinds[AssetKind.DATABASE]?.total ?: 0,
            counts = kinds.map { (kind, count) -> countOf(kind, count.total) }.fold(AssetCounts(), AssetCounts::plus),
            describedTables = kinds[AssetKind.TABLE]?.described ?: 0,
            describedColumns = kinds[AssetKind.COLUMN]?.described ?: 0,
            ownedTables = owned.toInt(),
            classifiedColumns = classified.toInt(),
            columnsWithOrigin = kinds[AssetKind.COLUMN]?.withOrigin ?: 0,
            references = links[LinkKind.REFERENCES] ?: 0,
            lineage = links[LinkKind.DERIVED_FROM] ?: 0,
            duplicates = links[LinkKind.DUPLICATES] ?: 0,
            removed = removed.toInt(),
            classifications = usage(),
            recentSyncs = recentRuns(RECENT_IMPORTS).map { (name, run) -> RecentSync(name, run) },
        )
    }

    /**
     * How many tables and columns each classification covers: the assets the list filter finds (see [classified]). Only what carries
     * a classification is judged for its database (`carried`); what it covers is in that same database, and a test of it again in the
     * last join made PostgreSQL read every asset for a hash instead of looking up the few.
     */
    private suspend fun usage(): List<ClassificationUsage> = SqlText(
        """WITH carried AS (
             SELECT ac.classification_id, a.id, a.kind, a.table_id, a.database_id
               FROM asset_classifications ac JOIN assets a ON a.id = ac.asset_id AND a.state = 'ACTIVE' AND ${inSoundDatabase("a")}
           ), covered AS (
             SELECT classification_id, id FROM carried
              UNION SELECT c.classification_id, a.id FROM carried c JOIN assets a ON a.table_id = c.id WHERE c.kind = 'TABLE'
              UNION SELECT c.classification_id, a.id FROM carried c JOIN assets a ON a.schema_id = c.id WHERE c.kind = 'SCHEMA'
              UNION SELECT c.classification_id, a.id FROM carried c JOIN assets a ON a.database_id = c.database_id WHERE c.kind = 'DATABASE'
              UNION SELECT classification_id, table_id FROM carried WHERE kind = 'COLUMN'
           )
           SELECT c.id, c.key, c.name, c.category, c.color,
                  count(*) FILTER (WHERE a.kind = 'TABLE') AS tables, count(*) FILTER (WHERE a.kind = 'COLUMN') AS columns
             FROM classifications c LEFT JOIN covered v ON v.classification_id = c.id
             LEFT JOIN assets a ON a.id = v.id AND a.state = 'ACTIVE'
            WHERE NOT c.marked_as_deleted GROUP BY c.id ORDER BY c.position, LOWER(c.name)""",
    ).rows { row -> row.toClassificationRef()?.let { ClassificationUsage(it, row.int("tables"), row.int("columns")) } }
}
