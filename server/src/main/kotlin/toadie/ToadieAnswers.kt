package ch.nokillswit.toadie

import ch.nokillswit.infra.StringPool
import ch.nokillswit.infra.validation.isInvisibleCodePoint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * What an answer of Toadie means, judged before anything is handed over. One rule decides what a bad item does. What Toadie keeps
 * in a column of its own (id, blueprint, identifier, title, the definitions of a blueprint) is checked by it on every write, so a bad
 * one means a broken or hostile answer and fails the reading. What it keeps inside a JSON document (teams and relation values) may
 * be stale or odd in a sound Toadie, and must not stop every later reading: it is left out and counted.
 *
 * A control, bidirectional or invisible character is not such a sign either: a title loses it, and a name that holds one (an
 * entity's blueprint or identifier, a team, a relation, its target) is left out and counted, so that none of them is ever stored.
 */

private const val MAX_BLUEPRINT_NAME = 100
private const val MAX_RELATION_NAME = 100
private const val MAX_IDENTIFIER = 200
private const val MAX_TITLE = 200
private const val MAX_TEAM = 200

/** Toadie's system blueprint of its users: never requested, and nothing that points at one is handed over. */
private const val USER_BLUEPRINT = "_user"

/** A blueprint as far as a reading needs it: its name and, for each of its relations, the blueprint the targets belong to. */
internal class ToadieBlueprint(val identifier: String, val targets: Map<String, String>)

internal fun isUserBlueprint(identifier: String): Boolean = identifier.equals(USER_BLUEPRINT, ignoreCase = true)

/** Toadie's blueprint of teams. */
internal const val TEAM_BLUEPRINT = "_team"

/** Whether an entity of the blueprint is a team or a person, of which an integration key is told nothing. */
internal fun isTeamOrUserBlueprint(identifier: String): Boolean =
    isUserBlueprint(identifier) || identifier.equals(TEAM_BLUEPRINT, ignoreCase = true)

/** The same of a [blueprint] in SQL, an expression that is never NULL. */
internal fun teamOrUserBlueprintSql(blueprint: String): String = "LOWER($blueprint) IN ('$TEAM_BLUEPRINT', '$USER_BLUEPRINT')"

/**
 * No half of a pair, which PostgreSQL does not store, and at most [max] characters as PostgreSQL counts them. NUL, which it does
 * not store either, is a control character: [isHidden] keeps it out.
 */
private fun String.fits(max: Int): Boolean =
    codePointCount(0, length) <= max && codePoints().noneMatch { it in SURROGATES }

private val SURROGATES = Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code

/** A character that is not seen, or changes how what is around it is shown. */
private fun isHidden(codePoint: Int): Boolean = Character.isISOControl(codePoint) || isInvisibleCodePoint(codePoint)

private fun String.holdsHidden(): Boolean = codePoints().anyMatch(::isHidden)

private fun String.withoutHidden(): String =
    buildString { this@withoutHidden.codePoints().filter { !isHidden(it) }.forEach { appendCodePoint(it) } }

private fun invalid(): Nothing = toadieFailure(ToadieProblem.INVALID_RESPONSE)

internal fun JsonElement?.asObject(): JsonObject = this as? JsonObject ?: invalid()

internal fun JsonElement?.asArray(): JsonArray = this as? JsonArray ?: invalid()

private fun JsonElement?.textOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonElement?.asText(): String = textOrNull() ?: invalid()

/** A JSON number that is a whole one, not a text that looks like it. */
internal fun JsonElement?.asNumber(): Long {
    val primitive = this as? JsonPrimitive ?: invalid()
    if (primitive.isString) invalid()
    return primitive.content.toLongOrNull() ?: invalid()
}

/** `revision` travels as decimal text. */
internal fun JsonElement?.asRevision(): Long {
    val text = asText()
    val value = text.toLongOrNull() ?: invalid()
    if (value < 0 || value.toString() != text) invalid()
    return value
}

private fun JsonElement?.asId(): UInt {
    val text = asText()
    val value = text.toUIntOrNull() ?: invalid()
    if (value == 0u || value.toString() != text) invalid()
    return value
}

private fun JsonElement?.asName(max: Int): String = asText().also { if (it.isBlank() || !it.fits(max)) invalid() }

/** An entity's identifier: one that holds a hidden character is left out by the caller, blank or not, and fails nothing. */
private fun JsonElement?.asIdentifier(): String =
    asText().also { if (!it.fits(MAX_IDENTIFIER) || (it.isBlank() && !it.holdsHidden())) invalid() }

/**
 * The definitions of a page of blueprints are held while their entities are read, beside whatever else the server holds, so equal
 * names are one in [names]: every definition names its target, and there are far fewer blueprints than definitions.
 */
internal fun toadieBlueprint(node: JsonElement, names: StringPool): ToadieBlueprint {
    val fields = node.asObject()
    val targets = fields["relations"].asObject().entries.associate { (relation, definition) ->
        if (relation.isBlank() || !relation.fits(MAX_RELATION_NAME)) invalid()
        names.shared(relation) to names.shared(definition.asObject()["target"].asName(MAX_BLUEPRINT_NAME))
    }
    return ToadieBlueprint(fields["identifier"].asName(MAX_BLUEPRINT_NAME), targets)
}

/** What was left out, by [toadieEntity]. */
internal class LeftOut {
    var values = 0
}

/** One row of a page: what the checks of the paging need, and the entity, or null when the whole of it is left out. */
internal class ToadieItem(val id: UInt, val identifier: String, val entity: ToadieEntity?)

internal fun toadieEntity(node: JsonElement, blueprint: ToadieBlueprint, leftOut: LeftOut): ToadieItem {
    val fields = node.asObject()
    // Above all: an entity of another blueprint, a user among them, is never taken.
    if (fields["blueprint"].asText() != blueprint.identifier) invalid()
    val title = fields["title"].asText()
    if (!title.fits(MAX_TITLE)) invalid()
    val id = fields["id"].asId()
    val identifier = fields["identifier"].asIdentifier()
    // Judged whether or not the entity is taken: a broken answer is one all the same.
    val own = LeftOut()
    val teams = teams(fields["team"], own)
    val relations = relationEnds(fields["relations"].asObject(), blueprint, own)
    if (blueprint.identifier.holdsHidden() || identifier.holdsHidden()) {
        leftOut.values++
        return ToadieItem(id, identifier, null)
    }
    leftOut.values += own.values
    val shown = title.withoutHidden().ifBlank { identifier }
    return ToadieItem(id, identifier, ToadieEntity(id, blueprint.identifier, identifier, shown, teams, relations))
}

/** `team` is nothing, a text or a list of texts: Toadie refuses any other shape on every write. */
private fun teams(node: JsonElement?, leftOut: LeftOut): List<String> {
    val entries = when (node) {
        null, JsonNull -> emptyList()
        is JsonArray -> node
        else -> listOf(node)
    }
    val teams = LinkedHashSet<String>()
    for (entry in entries) {
        val team = entry.asText()
        if (team.isBlank() || !team.fits(MAX_TEAM) || team.holdsHidden()) leftOut.values++ else teams += team
    }
    return teams.toList()
}

/**
 * The targets of the declared relations. A relation that the blueprint no longer declares has no target blueprint, and a value may
 * be left over from before the relation changed from one to many or back, so both shapes are read whatever the definition says.
 */
private fun relationEnds(relations: JsonObject, blueprint: ToadieBlueprint, leftOut: LeftOut): List<ToadieRelationEnd> {
    val ends = LinkedHashSet<ToadieRelationEnd>()
    for ((relation, value) in relations) {
        if (value is JsonNull) continue
        val target = blueprint.targets[relation]
        if (target == null || relation.holdsHidden() || target.holdsHidden()) {
            leftOut.values++
        } else if (!isUserBlueprint(target)) {
            (value as? JsonArray ?: listOf(value)).forEach { addEnd(ends, relation, target, it, leftOut) }
        }
    }
    return ends.toList()
}

private fun addEnd(
    ends: MutableSet<ToadieRelationEnd>,
    relation: String,
    targetBlueprint: String,
    entry: JsonElement,
    leftOut: LeftOut,
) {
    val identifier = entry.textOrNull()
    if (identifier == null || identifier.isBlank() || !identifier.fits(MAX_IDENTIFIER) || identifier.holdsHidden()) {
        leftOut.values++
    } else {
        ends += ToadieRelationEnd(relation, targetBlueprint, identifier)
    }
}
