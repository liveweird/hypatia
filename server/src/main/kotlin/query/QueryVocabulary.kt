package ch.nokillswit.query

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ownerInEffect
import ch.nokillswit.catalog.toadieOwnerOf
import ch.nokillswit.catalog.toadieReferenced
import ch.nokillswit.catalog.toadieUsed
import ch.nokillswit.infra.db.SqlText

/*
 * What a query may name: labels, relationships and properties, each property with its type and the SQL that reads it. One
 * declaration serves the binder, the compiler, completion in the editor and the MCP tool that explains the language.
 */

/**
 * [sql] reads the property from the row the alias names. [values] are the only ones it can have, when they are few and fixed. [items]
 * is for a list that is not one of classifications: the rows to look through, each with its text in `v.item`. [ofOwners] is a text
 * that holds the key of an owner: the keys are the live ones, as a classification's, and not a fixed vocabulary. [toadie] is a list of
 * entities of Toadie ([ToadieList]), each item `blueprint identifier`, which every comparison reads without case; its items are open,
 * like the ones of [items].
 */
internal class QueryProperty(
    val name: String,
    val type: PropertyType,
    val description: String,
    val values: List<String>? = null,
    val items: ((alias: String) -> String)? = null,
    val ofOwners: Boolean = false,
    val toadie: ToadieList? = null,
    val sql: (alias: String) -> String,
)

/**
 * A list of entities of Toadie that bears on an asset (`catalog/ToadieReferenceConditions.kt`): whether the asset [on] has an item
 * that `matching` holds for, or any item at all. The statement it gives reads `asset_toadie_references` as `x`. Without `teams` the
 * teams and people of Toadie are left out ([BoundBlock.teams]).
 */
internal fun interface ToadieList {
    fun on(alias: String, teams: Boolean, matching: ((item: SqlText) -> SqlText)?): SqlText
}

private inline fun <reified E : Enum<E>> names(): List<String> = enumValues<E>().map { it.name }

private fun text(name: String, description: String, values: List<String>? = null, sql: (String) -> String) =
    QueryProperty(name, PropertyType.STRING, description, values, sql = sql)

private fun number(name: String, description: String, sql: (String) -> String) =
    QueryProperty(name, PropertyType.NUMBER, description, sql = sql)

private fun flag(name: String, description: String, column: String) =
    QueryProperty(name, PropertyType.BOOLEAN, description) { "$it.$column" }

/** How many active children an asset has. */
private fun children(name: String, description: String) = number(name, description) {
    "(SELECT count(*) FROM assets k WHERE k.parent_id = $it.id AND k.state = 'ACTIVE')"
}

/** The classifications that bear on an asset, the way every filter and badge counts them. */
internal const val CLASSIFICATIONS = "classifications"

/** Only the classifications put on the asset itself. */
internal const val OWN_CLASSIFICATIONS = "ownClassifications"

/** The owner in effect: the asset's own or Toadie's, else the nearest above it (`ownerInEffect`). */
private const val OWNER = "owner"

/** The references to Toadie in effect: `SAME` ("is") and `USED_BY`. */
internal const val TOADIE_SAME_AS = "toadieSameAs"
internal const val TOADIE_USED_BY = "toadieUsedBy"

/** Who uses, according to Toadie's relations, what the `SAME` references in effect mean. */
internal const val TOADIE_USERS = "toadieUsers"

/** The owner of the asset itself. */
internal const val OWN_OWNER = "ownOwner"

/** The owner that Toadie's team gives the asset itself. */
internal const val TOADIE_OWNER = "toadieOwner"

/** The owner an asset has itself: its key, or null. */
private val OWN_OWNER_PROPERTY = QueryProperty(
    OWN_OWNER, PropertyType.STRING, "Key of the owner put on the asset itself; a column has none.", ofOwners = true,
) { "(SELECT o.key FROM owners o WHERE o.id = $it.owner_id)" }

/** The owner Toadie gives an asset itself, whether or not it also has one of its own: its key, or null. */
private val TOADIE_OWNER_PROPERTY = QueryProperty(
    TOADIE_OWNER, PropertyType.STRING,
    "Key of the owner that the team in Toadie of what the asset itself is said to be the same as gives it, also where it has an " +
        "owner of its own; a column has none.",
    ofOwners = true,
) { "(SELECT o.key FROM owners o WHERE o.id = ${toadieOwnerOf("$it.id")})" }

private fun classificationList(name: String, description: String) = QueryProperty(name, PropertyType.LIST, description) {
    error("A list is read through its IN condition")
}

private fun toadieList(name: String, description: String, list: ToadieList) =
    QueryProperty(name, PropertyType.LIST, description, toadie = list) { error("A list is read through its IN condition") }

private val EVERY_ASSET = listOf(
    number("id", "Hypatia's own number of the asset.") { "$it.id" },
    text("name", "Name in the database.") { "$it.name" },
    text("description", "Description in Hypatia, or the comment in the database when there is none.") {
        "COALESCE($it.description, $it.db_comment)"
    },
    text("comment", "Comment in the database.") { "$it.db_comment" },
    text("origin", "Where the data comes from.", names<DataOrigin>()) { "$it.origin" },
    text("originNote", "Note about the origin.") { "$it.origin_note" },
    classificationList(
        CLASSIFICATIONS,
        "Keys of its classifications: its own, inherited ones and, for a table, its columns'. A text operator asks whether any key fits.",
    ),
    classificationList(OWN_CLASSIFICATIONS, "Keys of the classifications put on the asset itself."),
    QueryProperty(
        OWNER, PropertyType.STRING,
        "Key of the owner in effect: the asset's own, else the one Toadie's team gives it, else the same of its table, schema or " +
            "database, the nearest first. A column has its table's.",
        ofOwners = true,
    ) { "(SELECT o.key FROM owners o WHERE o.id = ${ownerInEffect(it)})" },
    toadieList(
        TOADIE_SAME_AS,
        "The entities of Toadie it is said to be the same as, its table's, schema's and database's too: each is its blueprint, a space " +
            "and its identifier, as in 'resource orders-db'. Every comparison ignores case.",
    ) { alias, teams, matching -> toadieReferenced(alias, ToadieReferenceKind.SAME, teams, matching) },
    toadieList(
        TOADIE_USED_BY,
        "The entities of Toadie that are said to use it, its table's, schema's and database's too: each is its blueprint, a space " +
            "and its identifier, as in 'service checkout'. Every comparison ignores case.",
    ) { alias, teams, matching -> toadieReferenced(alias, ToadieReferenceKind.USED_BY, teams, matching) },
    toadieList(
        TOADIE_USERS,
        "The entities that use, by Toadie's own relations, what it or its table, schema or database is said to be the same as: each " +
            "is its blueprint, a space and its identifier, as in 'service checkout'. Empty while Toadie is not read. Every comparison " +
            "ignores case.",
        ::toadieUsed,
    ),
)
private val ENGINE =
    text("engine", "Database engine.", names<DatabaseEngine>()) { "(SELECT b.engine FROM databases b WHERE b.id = $it.database_id)" }
private val DATABASE = text("database", "Name of its database.") { "(SELECT b.name FROM databases b WHERE b.id = $it.database_id)" }
private val SCHEMA = text("schema", "Name of its schema.") { "(SELECT b.name FROM assets b WHERE b.id = $it.schema_id)" }
private val TABLE = text("table", "Name of its table.") { "(SELECT b.name FROM assets b WHERE b.id = $it.table_id)" }

private val PROPERTIES: Map<AssetKind, List<QueryProperty>> = mapOf(
    AssetKind.DATABASE to EVERY_ASSET + listOf(
        OWN_OWNER_PROPERTY,
        TOADIE_OWNER_PROPERTY,
        ENGINE,
        children("schemaCount", "Number of schemas."),
    ),
    AssetKind.SCHEMA to EVERY_ASSET + listOf(
        OWN_OWNER_PROPERTY,
        TOADIE_OWNER_PROPERTY,
        DATABASE,
        ENGINE,
        children("tableCount", "Number of tables and views."),
    ),
    AssetKind.TABLE to EVERY_ASSET + listOf(
        OWN_OWNER_PROPERTY,
        TOADIE_OWNER_PROPERTY,
        DATABASE,
        ENGINE,
        SCHEMA,
        text("tableType", "Table, view, or what else the engine has.", names<TableType>()) { "$it.table_type" },
        number("rowEstimate", "The database's own estimate of its rows.") { "$it.row_estimate" },
        children("columnCount", "Number of columns."),
    ),
    AssetKind.COLUMN to EVERY_ASSET + listOf(
        DATABASE,
        ENGINE,
        SCHEMA,
        TABLE,
        number("position", "Place in the table, from 0.") { "$it.position" },
        text("dataType", "Data type as declared, e.g. varchar(20).") { "$it.data_type" },
        text("typeName", "Data type without its length or precision, e.g. varchar.") { "$it.type_name" },
        number("byteLength", "Bytes one value takes: exact for a fixed-size type, the most for text with a limit, none without.") {
            "$it.byte_length"
        },
        number("charLength", "Declared length in characters.") { "$it.char_length" },
        number("precision", "Digits of a decimal number.") { "$it.numeric_precision" },
        number("scale", "Digits after the decimal point.") { "$it.numeric_scale" },
        flag("nullable", "Whether it may be NULL.", "nullable"),
        text("default", "Default value expression.") { "$it.default_expression" },
        QueryProperty(
            "allowedValues", PropertyType.LIST, "The values an enumeration allows.",
            items = { "jsonb_array_elements_text(CAST($it.allowed_values AS jsonb)) AS v(item)" },
        ) { error("A list is read through its IN condition") },
        flag("generated", "Whether the database computes it.", "generated"),
        flag("primaryKey", "Whether it is in the primary key.", "in_primary_key"),
        flag("foreignKey", "Whether it is in a foreign key.", "in_foreign_key"),
        flag("unique", "Whether it is in a unique key.", "in_unique"),
        flag("indexed", "Whether it is in an index.", "in_index"),
    ),
)

internal fun label(kind: AssetKind): String = kind.name.lowercase().replaceFirstChar { it.uppercase() }

internal val LABELS: List<String> = AssetKind.entries.map(::label)

internal fun kindOf(label: String): AssetKind? = AssetKind.entries.firstOrNull { it.name.equals(label, ignoreCase = true) }

/** The property [name] when any of [kinds] has it: on the others it is NULL, whatever their rows hold in its column. */
internal fun property(kinds: Set<AssetKind>, name: String): QueryProperty? {
    val having = kinds.filter { kind -> PROPERTIES.getValue(kind).any { it.name == name } }
    val property = having.firstOrNull()?.let(PROPERTIES::getValue)?.first { it.name == name } ?: return null
    if (having.size == kinds.size) return property
    return QueryProperty(
        property.name, property.type, property.description, property.values, property.items, property.ofOwners, property.toadie,
    ) { alias ->
        "CASE WHEN $alias.kind IN (${having.joinToString { "'$it'" }}) THEN ${property.sql(alias)} END"
    }
}

internal fun propertyNames(kinds: Set<AssetKind>): Set<String> =
    kinds.flatMapTo(linkedSetOf()) { kind -> PROPERTIES.getValue(kind).map { it.name } }

/** The containment relationship; the others are the link kinds. */
internal const val HAS = "HAS"

internal val RELATIONSHIPS: List<String> = listOf(HAS) + LinkKind.entries.map { it.name }

internal val LINK_PROPERTIES: List<QueryProperty> = listOf(
    text("provenance", "Who entered it: the database, a person or an agent.", names<LinkProvenance>()) { "$it.provenance" },
    text("transformation", "How the data changes on its way; lineage only.", names<LinkTransformation>()) { "$it.transformation" },
    text("name", "Name of the foreign key.") { "NULLIF($it.constraint_name, '')" },
    text("note", "Note about the link.") { "$it.note" },
)

/** Ids the UI translates, with the query each stands for. The first is the simplest. */
internal val EXAMPLES: List<QueryExample> = listOf(
    QueryExample(
        "tablesWithColumn",
        "MATCH (t:Table)-[:HAS]->(c:Column)\nWHERE c.name =~ '(?i).*email.*'\nRETURN t",
    ),
    QueryExample(
        "shortIdentifiers",
        "MATCH (c:Column)\nWHERE c.name =~ '.*_id' AND c.byteLength < 8\nRETURN c",
    ),
    QueryExample(
        "referencingTables",
        "MATCH (t:Table)-[:REFERENCES]->(target:Table {name: 'customers'})\nRETURN t",
    ),
    QueryExample(
        "personalDataFlow",
        "MATCH (copy:Column)-[:DERIVED_FROM*]->(source:Column)\nWHERE source.classifications STARTS WITH 'gdpr'\nRETURN copy",
    ),
    QueryExample(
        "unclassifiedCopies",
        "MATCH (a:Column)-[:DUPLICATES]-(b:Column)\n" +
            "WHERE a.classifications STARTS WITH 'gdpr' AND NOT b.classifications STARTS WITH 'gdpr'\nRETURN b",
    ),
    QueryExample(
        "sameNameOtherType",
        "MATCH (a:Column), (b:Column)\nWHERE a.name = b.name AND a.schema = b.schema AND a.dataType <> b.dataType\nRETURN a, b",
    ),
    QueryExample(
        "tablesWithoutKey",
        "MATCH (t:Table {tableType: 'TABLE'})\nWHERE NOT EXISTS { (t)-[:HAS]->(c:Column) WHERE c.primaryKey }\nRETURN t",
    ),
    QueryExample(
        "undescribed",
        "MATCH (s:Schema)-[:HAS]->(t:Table)\nWHERE s.name = 'public' AND t.description IS NULL\nRETURN t\nLIMIT 100",
    ),
    QueryExample("unowned", "MATCH (t:Table)\nWHERE t.owner IS NULL\nRETURN t"),
    QueryExample("usedByService", "MATCH (t:Table)\nWHERE 'service checkout' IN t.toadieUsedBy\nRETURN t"),
)

private fun QueryProperty.toResponse(classificationKeys: List<String>, ownerKeys: List<String>?) = QueryPropertyResponse(
    name,
    type,
    description,
    when {
        type == PropertyType.LIST && items == null && toadie == null -> classificationKeys
        ofOwners -> ownerKeys
        else -> values
    },
)

/** [ownerKeys] null leaves the keys of the owners out, as the description an agent reads does: up to 500 of them. */
internal fun vocabulary(classificationKeys: List<String>, ownerKeys: List<String>?) = QueryVocabularyResponse(
    labels = AssetKind.entries.map { kind ->
        QueryLabelResponse(label(kind), kind, PROPERTIES.getValue(kind).map { it.toResponse(classificationKeys, ownerKeys) })
    },
    relationships = listOf(
        QueryRelationshipResponse(HAS, "Contains: a database its schemas, a schema its tables, a table its columns.", emptyList()),
    ) + LinkKind.entries.map { kind ->
        val description = when (kind) {
            LinkKind.REFERENCES -> "Refers to, as a foreign key does: from the referring side to the referred-to one."
            LinkKind.DERIVED_FROM -> "Gets its data from: from the copy or result to its source."
            LinkKind.DUPLICATES -> "Holds the same data as; has no direction."
        }
        QueryRelationshipResponse(kind.name, description, LINK_PROPERTIES.map { it.toResponse(classificationKeys, ownerKeys) })
    },
    examples = EXAMPLES,
)
