package ch.nokillswit.integration

import ch.nokillswit.catalog.AddedToadieReference
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.MAX_TOADIE_BLUEPRINT_LENGTH
import ch.nokillswit.catalog.MAX_TOADIE_IDENTIFIER_LENGTH
import ch.nokillswit.catalog.MAX_TOADIE_REFERENCES_PER_ASSET
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceToAdd
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import io.ktor.server.plugins.BadRequestException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The write tools for references to Toadie, registered with the others (`McpWriteTools.kt`, whose rules hold here). What an agent may
 * not say, a reference to a team or a person among it, is judged behind [KeyCatalog], for both scopes alike.
 */

@Serializable
internal data class NewToadieReference(
    val path: String,
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val note: String? = null,
)

internal fun Server.addAddToadieReferences(context: McpToolContext, catalog: KeyCatalog) = addTool(
    name = "add_toadie_references",
    description = "Say that tables, schemas or databases are entities of Toadie, the organisation's catalogue of services and teams, " +
        "or are used by them, up to $MAX_ITEMS in one call; all are taken or none. kind SAME: the asset is that entity; USED_BY: " +
        "that entity uses the asset. Spell blueprint and identifier as Toadie does. A SAME reference can decide who owns the asset " +
        "and everything below it, wherever Toadie names one team for the entity, so say SAME only of the entity that is the asset. " +
        "A column takes none: say it of its table. An asset takes at most $MAX_TOADIE_REFERENCES_PER_ASSET of its own. Teams and " +
        "people of Toadie (blueprints _team and _user) are not taken. An entity that Hypatia's copy of Toadie does not have is " +
        "refused and named: check the spelling, or try again after the next reading if the entity is new. While the copy cannot be " +
        "asked, the names are taken as you wrote them. A reference that is already there is left as it is, its note too; the same " +
        "one twice in one call is taken once, the first as you wrote it. To change the note of one that is there, remove the " +
        "reference and add it again; with a write key only once a person has approved the removal, for until then the reference is " +
        "there, the addition is not stored and the approval would leave none. " +
        "$SUGGESTING_HELP The answer then has mode \"suggested\" and the counts annotate_assets gives. $REFUSED_HELP A rejection " +
        "covers the reference whatever its note. With a trusted key they are added at once: mode \"applied\", added (path, id, " +
        "kind, blueprint, identifier, state as in get_asset) and unchanged, the number already there. A key may be allowed to " +
        "change only some of the databases it sees; one path outside them refuses the whole call with FORBIDDEN.",
    inputSchema = objectSchema(
        mapOf(
            "items" to arrayProp(
                "The references to add",
                objectProp(
                    mapOf(
                        "path" to stringProp("A database, a schema or a table. $PATH_HELP"),
                        "kind" to stringProp(
                            "SAME: the asset is the entity; USED_BY: the entity uses the asset",
                            ToadieReferenceKind.entries.map { it.name },
                        ),
                        "blueprint" to stringProp(
                            "The entity's blueprint in Toadie, such as service (at most $MAX_TOADIE_BLUEPRINT_LENGTH characters)",
                        ),
                        "identifier" to stringProp(
                            "The entity's identifier in Toadie, not its title (at most $MAX_TOADIE_IDENTIFIER_LENGTH characters)",
                        ),
                        "note" to stringProp("How you know (at most $MAX_NOTE_LENGTH characters)"),
                    ),
                    required = listOf("path", "kind", "blueprint", "identifier"),
                ),
                1,
                MAX_ITEMS,
            ),
        ),
        required = listOf("items"),
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
) { request ->
    context.guarded("add_toadie_references", needs = IntegrationScope.WRITE) {
        val items = request.items<NewToadieReference>("items", MAX_ITEMS)
        val paths = items.map { it.path }
        val ids = catalog.assetIdsToChange(paths)
        val references = items.zip(ids) { item, id ->
            ToadieReferenceToAdd(id, ToadieReferenceRequest(item.kind, item.blueprint, item.identifier, item.note))
        }
        if (context.principal.appliesAtOnce()) {
            val done = catalog.addToadieReferences(references)
            val added = paths.zip(done).mapNotNull { (path, reference) -> reference?.let { path to it } }
            ids.zip(done).forEach { (asset, reference) ->
                reference?.let { context.auditReference("toadie_reference.created", it.id, asset) }
            }
            toolResult(
                buildJsonObject {
                    put("mode", MODE_APPLIED)
                    put("added", JsonArray(added.map { (path, reference) -> reference.toJson(path) }))
                    put("unchanged", done.size - added.size)
                },
            )
        } else {
            context.suggest(catalog, references.map { SuggestedReferenceAddition(it.assetId, it.reference) }, Names(ids.zip(paths).toMap()))
        }
    }
}

/** With the asset too: a reference that is taken away is nowhere any more, and it may have decided whose the asset is. */
private fun McpToolContext.auditReference(event: String, id: UInt, asset: UInt) =
    auditWrite(event, "referenceId" to id.toLong(), "assetId" to asset.toLong())

/** A reference that was just added, on the asset at [path] as the call spelled it, in the words of `get_asset`. */
private fun AddedToadieReference.toJson(path: String): JsonObject = buildJsonObject {
    put("path", path)
    put("id", id.toLong())
    put("kind", kind.name)
    put("blueprint", blueprint)
    put("identifier", identifier)
    put("state", toadieState.name)
}

internal fun Server.addRemoveToadieReference(context: McpToolContext, catalog: KeyCatalog) = addTool(
    name = "remove_toadie_reference",
    description = "Remove one reference to Toadie from the asset it was said of, whoever added it: referenceId is the id it has among " +
        "the toadieReferences of get_asset. One that has from instead was said of the asset at that path, and is removed there: ask " +
        "get_asset for that path to get its id. Removing a SAME reference can change who owns the asset and everything below it. " +
        "$SUGGESTING_HELP The answer then has mode \"suggested\" and the counts annotate_assets gives, and the reference stays until " +
        "a person approves. $REFUSED_HELP With a trusted key it is removed at once: mode \"applied\" and removed true. A key may be " +
        "allowed to change only some of the databases it sees; a reference said in another of them is then FORBIDDEN.",
    inputSchema = objectSchema(
        mapOf("referenceId" to intProp("id of one of the toadieReferences of get_asset", 1, Int.MAX_VALUE)),
        required = listOf("referenceId"),
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = false),
) { request ->
    context.guarded("remove_toadie_reference", needs = IntegrationScope.WRITE) {
        val id = request.argInt("referenceId", default = 0, min = 1, max = Int.MAX_VALUE).toUInt()
        if (id == 0u) throw BadRequestException("referenceId is required")
        if (context.principal.appliesAtOnce()) {
            context.auditReference("toadie_reference.deleted", id, catalog.removeToadieReference(id))
            toolResult(
                buildJsonObject {
                    put("mode", MODE_APPLIED)
                    put("removed", true)
                },
            )
        } else {
            val asset = catalog.assetOfToadieReference(id)
            context.suggest(catalog, listOf(SuggestedReferenceRemoval(id)), Names(mapOf(asset.id to asset.path)))
        }
    }
}
