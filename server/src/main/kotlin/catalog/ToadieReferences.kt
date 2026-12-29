package ch.nokillswit.catalog

import ch.nokillswit.infra.validation.isInvisibleCodePoint
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.isTeamOrUserBlueprint
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/** What one asset itself may say about Toadie: its own references, not those it shows from above. */
const val MAX_TOADIE_REFERENCES_PER_ASSET = 50

/** The longest blueprint identifier Toadie stores (`blueprints.identifier`), and the longest entity identifier (`entities.identifier`). */
const val MAX_TOADIE_BLUEPRINT_LENGTH = 100
const val MAX_TOADIE_IDENTIFIER_LENGTH = 200

/** The longest name of a relation in Toadie, and how many of them may be said to mean use. */
const val MAX_TOADIE_RELATION_LENGTH = 100
const val MAX_TOADIE_USAGE_RELATIONS = 20

@Serializable
data class ToadieReferenceRequest(
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val note: String? = null,
)

/** What Hypatia's copy of Toadie says of the entity of a reference. */
enum class ToadieState {
    /** The entity is in Toadie. */
    CURRENT,

    /** The entity it meant is no longer in Toadie, it cannot be told which it is, or the asset has another reference to it. */
    GONE,

    /** Toadie has been read and has no such entity. */
    UNKNOWN,

    /** The server does not read Toadie, or has not read it since the reference was entered: nothing is known. */
    NOT_READ,
}

/**
 * A reference, with the asset it is said on: [asset] is the one asked about when it is not [inherited]. [blueprint] and
 * [identifier] are the last Hypatia knew for its entity, which after a rename are not those a person typed.
 */
@Serializable
data class ToadieReferenceResponse(
    val id: UInt,
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
    /** An agent added it at once; one that a person approved is that person's. */
    val byAgent: Boolean,
    val asset: AssetRef,
    val inherited: Boolean,
    val title: String?,
    val toadieState: ToadieState,
    /** Since when the entity is gone, where the copy still knows. */
    val goneSince: Long?,
    /** Who uses the entity, according to Toadie (`ToadieUsage.kt`): the first of them; empty where [usedByTotal] is null or 0. */
    val usedBy: List<ToadieUser>,
    /** How many use it; 0 is nobody, null that nothing is known. */
    val usedByTotal: Int?,
    /** The teams the entity of a `SAME` reference names (`ToadieReferenceTeams.kt`): the first of them; empty where it has none to say. */
    val teams: List<ToadieReferenceTeam>,
)

/** A team that the entity of a reference names, and the owner tied to it; null where none is. [inToadie]: Toadie has that team now. */
@Serializable
data class ToadieReferenceTeam(val identifier: String, val title: String?, val owner: OwnerRef?, val inToadie: Boolean)

/** An entity of Toadie that uses another: its names, the teams it belongs to and the relations by which it uses it. */
@Serializable
data class ToadieUser(
    val blueprint: String,
    val identifier: String,
    val title: String?,
    val teams: List<ToadieUserTeam>,
    val relations: List<String>,
)

/** A team by its identifier, with the title of the `_team` entity of that identifier where Toadie has one. */
@Serializable
data class ToadieUserTeam(val identifier: String, val title: String?)

/** One reference to an entity of Toadie, with the asset it is said on as the asset list shows it. */
@Serializable
data class ToadieMatch(
    val id: UInt,
    val kind: ToadieReferenceKind,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
    val asset: AssetResponse,
)

/** The entity that a lookup names, as the copy knows it: the names as asked unless the copy has them. */
@Serializable
data class ToadieEntityState(
    val blueprint: String,
    val identifier: String,
    val title: String?,
    val toadieState: ToadieState,
    val goneSince: Long?,
)

/** A page of the references to one entity, with what is known of the entity itself, linked or not. */
@Serializable
data class ToadieMatchPage(
    val items: List<ToadieMatch>,
    val page: Int,
    val pageSize: Int,
    val total: Long,
    val entity: ToadieEntityState,
)

@Serializable
data class ToadieReferenceList(val items: List<ToadieReferenceResponse>)

/**
 * What the SPA needs of Toadie: the address its links start at, null where no administrator has set one, and what is known about
 * reading it.
 */
@Serializable
data class ToadieSettings(val browserUrl: String?, val reading: ToadieReadingState = ToadieReadingState())

/** A reference that an agent has just added, by the names its entity has now ([ToadieReferenceService.createForKey]). */
internal class AddedToadieReference(
    val id: UInt,
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val toadieState: ToadieState,
)

private const val NO_TEAM_REFERENCES = "references to teams and people of Toadie (blueprints _team and _user) are not taken from an agent"

/**
 * The request with its note cleaned up, and `400` when it cannot be a reference. The blueprint and the identifier are two separate
 * values wherever they are judged; neither is trimmed, and what was typed is kept as it was (both compare without case, as Toadie's do).
 * The note of an agent's [entry] is judged as an agent's text. A refusal starts with [at], which says the item where there are several.
 *
 * An agent's reference to a team or a person is refused here, by its words alone, whether or not there is such an entity: every way an
 * agent's reference takes goes through here before the entity, the asset's references or a suggestion is looked for, so no answer
 * tells which teams and people Toadie has.
 */
internal fun ToadieReferenceRequest.normalized(entry: ToadieReferenceEntry, at: String): ToadieReferenceRequest {
    if (entry == ToadieReferenceEntry.AGENT && isTeamOrUserBlueprint(blueprint)) throw BadRequestException(at + NO_TEAM_REFERENCES)
    return copy(
        blueprint = toadieName(blueprint, "${at}blueprint", MAX_TOADIE_BLUEPRINT_LENGTH),
        identifier = toadieName(identifier, "${at}identifier", MAX_TOADIE_IDENTIFIER_LENGTH),
        note = when (entry) {
            ToadieReferenceEntry.PERSON -> optionalText(note, "${at}note", MAX_NOTE_LENGTH)
            ToadieReferenceEntry.AGENT -> optionalAgentText(note, "${at}note", MAX_NOTE_LENGTH)
        },
    )
}

/**
 * A name is not checked against Toadie, so it is held to what Toadie cannot hold itself: a length, no space, control or invisible
 * character (none of Toadie's identifiers has one), and no half of a character. A refusal names the [field] and never the value.
 */
internal fun toadieName(value: String, field: String, limit: Int): String {
    if (value.isEmpty()) throw BadRequestException("$field must not be empty")
    if (value.length > limit) throw BadRequestException("$field must be at most $limit characters")
    if (value.any { it.isWhitespace() || it.isISOControl() } || value.codePoints().anyMatch(::isInvisibleCodePoint)) {
        throw BadRequestException("$field must not contain a space, a control character or an invisible character")
    }
    if (value.hasUnpairedSurrogate()) throw BadRequestException("$field must not contain a character that is cut in two")
    return value
}

/**
 * The entity a lookup asks for: only what could not be compared (blank, too long, a NUL or half a character, which PostgreSQL cannot
 * hold) is `400`. A space or a control character cannot be in any reference, so it finds nothing, which is an answer too.
 */
fun lookupName(value: String?, field: String, limit: Int): String {
    if (value.isNullOrBlank()) throw BadRequestException("$field is required")
    if (value.length > limit) throw BadRequestException("$field must be at most $limit characters")
    if (value.contains('\u0000') || value.hasUnpairedSurrogate()) {
        throw BadRequestException("$field must not contain a character that cannot be stored")
    }
    return value
}
