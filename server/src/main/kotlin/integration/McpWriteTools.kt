package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.catalog.AssetMetadata
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_DESCRIPTION_LENGTH
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.MetadataEdit
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.optionalText
import ch.nokillswit.catalog.sanitized
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.sync.SchemaDocumentRequest
import io.ktor.server.plugins.BadRequestException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

private const val MAX_ITEMS = 100
private const val MAX_SCHEMAS_PER_CALL = 100

/** The tools that need a `write` key. What they enter is marked as coming from an agent, under the key's own account. */
internal fun Server.registerWriteTools(context: McpToolContext, services: IntegrationServices) {
    addAnnotateAssets(context, services)
    addAddLinks(context, services)
    addRemoveLink(context, services)
    addImportSchema(context, services)
}

@Serializable
internal data class Annotation(
    val path: String,
    val description: String? = null,
    val origin: String? = null,
    val originNote: String? = null,
    val addClassifications: List<String> = emptyList(),
    val removeClassifications: List<String> = emptyList(),
)

@Serializable
internal data class NewLink(
    val kind: LinkKind,
    val source: String,
    val target: String,
    val transformation: LinkTransformation? = null,
    val note: String? = null,
)

/** The decoder quotes the value it refused, which can be as long as the request. */
private const val MAX_DECODER_MESSAGE = 300
private val PACKAGE = Regex("""\b(?:[a-z]\w*\.)+(?=[A-Z])""")

/** Decodes tool arguments into [T]; what does not fit is the caller's mistake and said in the decoder's words, less our package names. */
private inline fun <reified T> decode(value: JsonObject, what: String): T = try {
    Json.decodeFromJsonElement<T>(value)
} catch (expected: IllegalArgumentException) { // a SerializationException is one too
    throw BadRequestException("$what: ${expected.message?.take(MAX_DECODER_MESSAGE)?.lineSequence()?.first()?.replace(PACKAGE, "")}")
}

private inline fun <reified T> CallToolRequest.items(name: String, max: Int): List<T> =
    argObjects(name, min = 1, max = max).mapIndexed { index, item -> decode(item, "$name[$index]") }

private fun Server.addAnnotateAssets(context: McpToolContext, services: IntegrationServices) = addTool(
    name = "annotate_assets",
    description = "Describe and classify databases, schemas, tables and columns, up to $MAX_ITEMS in one call; all are changed or none. " +
        "A field you leave out stays as it is; an empty text clears it. What a schema or table carries also applies to everything in it, " +
        "so classify at the highest level where it is true.",
    inputSchema = objectSchema(
        mapOf(
            "items" to arrayProp(
                "The assets to change",
                objectProp(
                    mapOf(
                        "path" to stringProp(PATH_HELP),
                        "description" to stringProp("What the data means, in plain words (at most $MAX_DESCRIPTION_LENGTH characters)"),
                        "origin" to stringProp("Where the data comes from", DataOrigin.entries.map { it.name } + ""),
                        "originNote" to stringProp("Detail on the origin, such as the job (at most $MAX_NOTE_LENGTH characters)"),
                        "addClassifications" to arrayProp("Classification keys to add", stringProp("From list_classifications"), 0, 50),
                        "removeClassifications" to arrayProp("Classification keys to remove", stringProp("A key"), 0, 50),
                    ),
                    required = listOf("path"),
                ),
                1,
                MAX_ITEMS,
            ),
        ),
        required = listOf("items"),
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true),
) { request ->
    context.guarded("annotate_assets", write = true) {
        val items = request.items<Annotation>("items", MAX_ITEMS)
        val ids = services.assets.resolve(items.map { it.path })
        val keys = items.flatMapTo(linkedSetOf()) { it.addClassifications + it.removeClassifications }
        val classifications = services.classifications.idsByKey(keys)
        (keys - classifications.keys).firstOrNull()?.let { throw BadRequestException("There is no classification '$it'") }
        val edits = items.zip(ids) { item, id -> item.edit(id, classifications) }
        val changed = services.assets.editMetadata(edits, context.principal.accountId())
        context.auditWrite("asset.metadata_bulk_updated", "assets" to ids.distinct().size, "changed" to changed)
        toolResult(
            buildJsonObject {
                put("changed", changed)
                put("unchanged", ids.distinct().size - changed)
            },
        )
    }
}

private fun Annotation.edit(assetId: UInt, classifications: Map<String, UInt>): MetadataEdit {
    val text = optionalText(description, "description", MAX_DESCRIPTION_LENGTH)
    val note = optionalText(originNote, "originNote", MAX_NOTE_LENGTH)
    val source = origin?.takeIf { it.isNotEmpty() }?.let { enumOf<DataOrigin>(it, "origin") }
    addClassifications.firstOrNull { it in removeClassifications }?.let {
        throw BadRequestException("$path: '$it' is in addClassifications and in removeClassifications")
    }
    val added = addClassifications.map(classifications::getValue)
    val removed = removeClassifications.map(classifications::getValue).toSet()
    return MetadataEdit(assetId) { current: AssetMetadata ->
        current.copy(
            description = if (description == null) current.description else text,
            origin = if (origin == null) current.origin else source,
            originNote = if (originNote == null) current.originNote else note,
            classificationIds = current.classificationIds + added - removed,
        )
    }
}

private fun Server.addAddLinks(context: McpToolContext, services: IntegrationServices) = addTool(
    name = "add_links",
    description = "Record how tables or columns relate, up to $MAX_ITEMS links in one call; all are stored or none. " +
        "DERIVED_FROM is lineage, from the copy or result to its source. DUPLICATES says two hold the same data. " +
        "REFERENCES is a relationship the database does not declare itself. A link that is already there is left as it is.",
    inputSchema = objectSchema(
        mapOf(
            "links" to arrayProp(
                "The links to add",
                objectProp(
                    mapOf(
                        "kind" to stringProp("Kind of link", LinkKind.entries.map { it.name }),
                        "source" to stringProp("A table or a column. $PATH_HELP"),
                        "target" to stringProp("The same kind of asset as the source"),
                        "transformation" to stringProp("How data changes, for DERIVED_FROM", LinkTransformation.entries.map { it.name }),
                        "note" to stringProp("How you know, or what the link does not say by itself (at most $MAX_NOTE_LENGTH characters)"),
                    ),
                    required = listOf("kind", "source", "target"),
                ),
                1,
                MAX_ITEMS,
            ),
        ),
        required = listOf("links"),
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
) { request ->
    context.guarded("add_links", write = true) {
        val links = request.items<NewLink>("links", MAX_ITEMS)
        val ends = services.assets.resolve(links.flatMap { listOf(it.source, it.target) }).chunked(2)
        val requests = links.zip(ends) { link, (source, target) -> LinkRequest(link.kind, source, target, link.transformation, link.note) }
        val added = services.links.create(requests, LinkProvenance.AGENT, context.principal.accountId(), skipExisting = true)
        added.forEach { context.auditWrite("link.created", "linkId" to it.toLong()) }
        toolResult(
            buildJsonObject {
                put("added", added.size)
                put("alreadyThere", links.size - added.size)
            },
        )
    }
}

private fun Server.addRemoveLink(context: McpToolContext, services: IntegrationServices) = addTool(
    name = "remove_link",
    description = "Remove a link a person or an agent added. Links the database declares itself cannot be removed.",
    inputSchema = objectSchema(mapOf("linkId" to intProp("linkId from get_asset", 1, Int.MAX_VALUE)), required = listOf("linkId")),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
) { request ->
    context.guarded("remove_link", write = true) {
        val id = request.argInt("linkId", default = 0, min = 1, max = Int.MAX_VALUE)
        if (id == 0) throw BadRequestException("linkId is required")
        services.links.delete(id.toUInt(), context.principal.accountId())
        context.auditWrite("link.deleted", "linkId" to id.toLong())
        toolResult(buildJsonObject { put("removed", true) })
    }
}

private fun Server.addImportSchema(context: McpToolContext, services: IntegrationServices) = addTool(
    name = "import_schema",
    description = "Import the structure of a database Hypatia cannot connect to: Redis key patterns, or a schema you read from " +
        "migrations or code. Creates the database when it is new. Structure only: never send rows, values or samples. " +
        "Set preview to see what would change. A database that is imported over its connection is refused.",
    inputSchema = objectSchema(
        mapOf(
            "database" to stringProp("Name of the database in the catalog"),
            "engine" to stringProp("Its engine; required when the database is new", DatabaseEngine.entries.map { it.name }),
            "preview" to boolProp("Only report what would change (default false)"),
            "complete" to boolProp("The document holds the whole database, so what it leaves out is gone (default false)"),
            "schemas" to arrayProp(
                "The schemas; one named 'default' for an engine without schemas, or a Redis logical database such as 'db0'",
                SCHEMA_PROP,
                1,
                MAX_SCHEMAS_PER_CALL,
            ),
        ),
        required = listOf("database", "schemas"),
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true),
) { request ->
    context.guarded("import_schema", write = true) {
        val document = SchemaDocumentRequest(
            preview = request.argBool("preview"),
            complete = request.argBool("complete"),
            schemas = request.items<SchemaSnapshot>("schemas", MAX_SCHEMAS_PER_CALL),
        )
        val engine = request.argEnum<DatabaseEngine>("engine")
        val databaseId = context.databaseFor(services, request.requireString("database").trim(), engine, document)
        val detail = checkNotNull(services.sync.importDocument(databaseId, document, context.principal.accountId()))
        context.auditWrite(
            "database.schema_import_started",
            "databaseId" to databaseId.toLong(),
            "runId" to detail.run.id.toLong(),
            "source" to detail.run.source.name,
            "preview" to detail.run.preview,
        )
        toolResult(
            buildJsonObject {
                put("status", detail.run.status.name)
                put("preview", detail.run.preview)
                put("summary", Json.encodeToJsonElement(detail.run.summary))
                put("changes", Json.encodeToJsonElement(detail.changes) as JsonArray)
                put("changesTotal", detail.changesTotal)
            },
        )
    }
}

/**
 * The catalogued database called [name]; a new one when there is none and the caller said which engine it has. What a connection
 * reads is complete and current, so a document does not compete with it.
 */
private suspend fun McpToolContext.databaseFor(
    services: IntegrationServices,
    name: String,
    engine: DatabaseEngine?,
    document: SchemaDocumentRequest,
): UInt {
    services.databases.findByName(name)?.let { found ->
        if (engine != null && engine != found.engine) throw BadRequestException("The engine of ${found.name} is ${found.engine}")
        if (found.hasConnection) throw ConflictException("${found.name} is imported over its connection: ask an administrator to import it")
        return found.id
    }
    engine ?: throw BadRequestException("There is no database '$name': give its engine to create it")
    services.sync.requireImportable(document, name, engine)
    if (document.preview) throw BadRequestException("There is no database '$name' yet, so the whole document would be new")
    val id = services.databases.create(DatabaseRequest(name, engine).sanitized(), principal.accountId())
    auditWrite("database.created", "databaseId" to id.toLong())
    return id
}

private fun McpToolContext.auditWrite(event: String, vararg fields: Pair<String, Any?>) =
    audit(event, "byUserId" to principal.accountId().toLong(), "clientId" to principal.clientId.toLong(), *fields)

private val SCHEMA_PROP = objectProp(
    mapOf(
        "name" to stringProp("Schema name"),
        "comment" to stringProp("Comment in the database"),
        "tables" to arrayProp(
            "Its tables, views or key patterns",
            objectProp(
                mapOf(
                    "name" to stringProp("Table name, or a key pattern such as session:{id}"),
                    "type" to stringProp("Default TABLE", TableType.entries.map { it.name }),
                    "comment" to stringProp("Comment in the database"),
                    "rowEstimate" to intProp("Estimated rows", 0, Int.MAX_VALUE),
                    "columns" to arrayProp(
                        "Its columns, or the fields of a hash",
                        objectProp(
                            mapOf(
                                "name" to stringProp("Column name"),
                                "dataType" to stringProp("Type as declared, e.g. varchar(20)"),
                                "comment" to stringProp("Comment in the database"),
                                "nullable" to boolProp("Default true"),
                                "defaultExpression" to stringProp("Default value expression"),
                                "generated" to boolProp("The database computes it"),
                                "allowedValues" to
                                    arrayProp("Values of an enumeration, when the type does not list them", stringProp("A value"), 0, 500),
                                "byteLength" to intProp("Bytes per value, when the type does not say", 0, Int.MAX_VALUE),
                                "derivedFrom" to arrayProp(
                                    "Columns it is copied or computed from, as a view's are",
                                    objectProp(
                                        mapOf(
                                            "schema" to stringProp("Default: the same schema"),
                                            "table" to stringProp("Table name"),
                                            "column" to stringProp("Column name"),
                                            "transformation" to
                                                stringProp("What became of it", LinkTransformation.entries.map { it.name }),
                                        ),
                                        required = listOf("table", "column"),
                                    ),
                                    0,
                                    1_000,
                                ),
                            ),
                            required = listOf("name", "dataType"),
                        ),
                        0,
                        10_000,
                    ),
                    "keys" to arrayProp(
                        "Keys and indexes",
                        objectProp(
                            mapOf(
                                "kind" to stringProp("Kind", KeyKind.entries.map { it.name }),
                                "name" to stringProp("Name"),
                                "columns" to arrayProp("Columns in order", stringProp("Column name"), 0, 100),
                                "definition" to stringProp("Expression, for a check or an index"),
                            ),
                            required = listOf("kind", "name", "columns"),
                        ),
                        0,
                        1_000,
                    ),
                    "references" to arrayProp(
                        "Foreign keys",
                        objectProp(
                            mapOf(
                                "name" to stringProp("Constraint name"),
                                "columns" to arrayProp("Columns in order", stringProp("Column name"), 1, 100),
                                "targetSchema" to stringProp("Default: the same schema"),
                                "targetTable" to stringProp("Table referred to"),
                                "targetColumns" to arrayProp("Its columns, in the same order", stringProp("Column name"), 1, 100),
                            ),
                            required = listOf("columns", "targetTable", "targetColumns"),
                        ),
                        0,
                        1_000,
                    ),
                    "derivedFrom" to arrayProp(
                        "Tables a view reads",
                        objectProp(
                            mapOf("schema" to stringProp("Default: the same schema"), "table" to stringProp("Table name")),
                            required = listOf("table"),
                        ),
                        0,
                        1_000,
                    ),
                ),
                required = listOf("name"),
            ),
            0,
            10_000,
        ),
    ),
    required = listOf("name"),
)
