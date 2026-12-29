package ch.nokillswit.catalog

import ch.nokillswit.infra.db.EventLogTable
import ch.nokillswit.users.UserService
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable

/*
 * The catalog's tables and closed vocabularies (migration V6). Every enum's constants are the stored text and the wire text.
 * Reads whose shape depends on the request go through raw SQL (`AssetReads.kt`, `Graph.kt`, `query/QuerySql.kt`); these
 * objects serve the writes and the simple reads.
 */

enum class DatabaseEngine {
    POSTGRESQL, CLICKHOUSE, REDIS, MYSQL, MARIADB, SQL_SERVER, ORACLE, MONGODB, CASSANDRA, ELASTICSEARCH, SNOWFLAKE, BIGQUERY, OTHER
}

enum class TlsMode { DISABLED, REQUIRED, VERIFIED }

/** The levels of the catalog, outermost first: the ordinal is the depth. */
enum class AssetKind { DATABASE, SCHEMA, TABLE, COLUMN }

/** [DELETED] never leaves the server: the asset's database was removed from the catalog. */
enum class AssetState { ACTIVE, REMOVED, DELETED }

enum class TableType { TABLE, PARTITIONED_TABLE, VIEW, MATERIALIZED_VIEW, FOREIGN_TABLE, DICTIONARY, KEY_PATTERN, OTHER }

enum class DataOrigin { MANUAL_INPUT, API_IMPORT, FILE_IMPORT, EVENT_STREAM, CALCULATED, COPIED, SYSTEM_GENERATED, OTHER }

enum class KeyKind { PRIMARY_KEY, UNIQUE, CHECK, INDEX, SORTING_KEY, PARTITION_KEY }

enum class LinkKind { REFERENCES, DERIVED_FROM, DUPLICATES }

enum class LinkProvenance { DATABASE, USER, AGENT }

enum class LinkTransformation { COPY, TRANSFORMED, AGGREGATED }

/** What a person says about an asset and an entity of Toadie: it is the same thing, or the entity uses it. */
enum class ToadieReferenceKind { SAME, USED_BY }

enum class ClassificationCategory { CONFIDENTIALITY, REGULATION, OTHER }

enum class AssetEventType {
    REMOVED, RESTORED, RENAMED, STRUCTURE_CHANGED, METADATA_CHANGED, LINK_ADDED, LINK_CHANGED, LINK_REMOVED, REFERENCE_ADDED,
    REFERENCE_REMOVED, EXEMPTION_ADDED, EXEMPTION_REMOVED, OWNER_KEPT
}

object Databases : UIntIdTable("databases") {
    val name = varchar("name", 100)
    val engine = enumerationByName<DatabaseEngine>("engine", 20)
    val host = varchar("host", 255).nullable()
    val port = integer("port").nullable()
    val databaseName = varchar("database_name", 255).nullable()
    val username = varchar("username", 255).nullable()
    val passwordEnc = text("password_enc").nullable()
    val tls = enumerationByName<TlsMode>("tls", 12).nullable()
    val passwordToUnverified = bool("password_to_unverified").default(false)
    val trustedCertificates = text("trusted_certificates").nullable()
    val certificateExpiryNoticed = text("certificate_expiry_noticed").nullable()
    val scanMaxKeys = integer("scan_max_keys").nullable()
    val scanMaxSeconds = integer("scan_max_seconds").nullable()
    val schemas = text("schemas")
    val importEveryHours = integer("import_every_hours").nullable()
    val importMail = bool("import_mail").default(false)
    val importSetBy = reference("import_set_by", UserService.Users).nullable()
    val importAnchorAt = long("import_anchor_at").nullable()
    val importTimeZone = varchar("import_time_zone", 64).nullable()
    val nextImportAt = long("next_import_at").nullable()
    val importRetryAt = long("import_retry_at").nullable()
    val importFailureMailed = bool("import_failure_mailed").default(false)
    val createdBy = reference("created_by", UserService.Users)
    val createdAt = long("created_at")
    val markedAsDeleted = bool("marked_as_deleted").default(false)
}

/** Only what the single-row writes touch; the sync writes the structural columns in bulk (`sync/SyncWrites.kt`). */
object Assets : UIntIdTable("assets") {
    val kind = enumerationByName<AssetKind>("kind", 10)
    val databaseId = reference("database_id", Databases)
    val name = varchar("name", 500)
    val state = enumerationByName<AssetState>("state", 10)
    val stateChangedAt = long("state_changed_at")
    val createdAt = long("created_at")
    val tableId = reference("table_id", Assets).nullable()
    val ownerId = reference("owner_id", Owners).nullable()
    val description = text("description").nullable()
    val origin = enumerationByName<DataOrigin>("origin", 20).nullable()
    val originNote = text("origin_note").nullable()
    val annotatedBy = reference("annotated_by", UserService.Users).nullable()
    val annotatedAt = long("annotated_at").nullable()
    val revision = long("revision").default(0)
}

object AssetLinks : UIntIdTable("asset_links") {
    val kind = enumerationByName<LinkKind>("kind", 20)
    val sourceId = reference("source_id", Assets)
    val targetId = reference("target_id", Assets)
    val sourceTableId = reference("source_table_id", Assets)
    val targetTableId = reference("target_table_id", Assets)
    val provenance = enumerationByName<LinkProvenance>("provenance", 10)
    val constraintName = varchar("constraint_name", 500).default("")
    val position = integer("position").default(0)
    val transformation = enumerationByName<LinkTransformation>("transformation", 20).nullable()
    val note = text("note").nullable()
    val createdBy = reference("created_by", UserService.Users).nullable()
    val createdAt = long("created_at")
    val active = bool("active").default(true)
}

object Classifications : UIntIdTable("classifications") {
    val key = varchar("key", 63)
    val name = varchar("name", 100)
    val category = enumerationByName<ClassificationCategory>("category", 20)
    val description = text("description").nullable()
    val color = varchar("color", 20)
    val position = integer("position")
    val markedAsDeleted = bool("marked_as_deleted").default(false)
}

object Owners : UIntIdTable("owners") {
    val key = varchar("key", 63)
    val name = varchar("name", 100)
    val contact = varchar("contact", 200).nullable()
    val description = text("description").nullable()
    val markedAsDeleted = bool("marked_as_deleted").default(false)

    /** The team of Toadie the owner is tied to; the three `toadieTeamLast*` are what a tie that was set aside meant (V30). */
    val toadieTeamId = long("toadie_team_id").nullable()
    val toadieTeamLastId = long("toadie_team_last_id").nullable()
    val toadieTeamLastIdentifier = varchar("toadie_team_last_identifier", 200).nullable()
    val toadieTeamLastTitle = varchar("toadie_team_last_title", 200).nullable()
}

object AssetClassifications : Table("asset_classifications") {
    val assetId = reference("asset_id", Assets)
    val classificationId = reference("classification_id", Classifications)
    val addedBy = reference("added_by", UserService.Users)
    val addedAt = long("added_at")
    override val primaryKey = PrimaryKey(assetId, classificationId)
}

object AssetEvents : EventLogTable("asset_events", "asset_id", Assets)
