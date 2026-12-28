package ch.nokillswit.toadie

/**
 * Where the copy of Toadie is read from. A reading is streamed: one page is in memory at a time, and the [ToadieSink] keeps it.
 * Every failure of the source is a [ToadieReadException]; whatever the sink throws passes through unchanged.
 */
interface ToadieSource {
    /** Toadie's ontology revision now, in one request: unchanged means that a reading would bring nothing new. */
    suspend fun revision(): Long

    /** Reads every entity except users, giving [sink] a page at a time. Nothing handed over counts until this returns. */
    suspend fun read(sink: ToadieSink): ToadieReading
}

/** Takes the pages of one reading. */
interface ToadieSink {
    /** A page of entities, never empty, each judged: its texts fit the columns of V27. An entity is handed over once. */
    suspend fun accept(entities: List<ToadieEntity>)

    /** Toadie changed while it was read, and the reading starts again: everything [accept] was given must be forgotten. */
    suspend fun forget()
}

/** One entity of Toadie. [teams] and [relations] hold each value once. */
data class ToadieEntity(
    val id: UInt,
    val blueprint: String,
    val identifier: String,
    val title: String,
    val teams: List<String>,
    val relations: List<ToadieRelationEnd>,
)

/** One target of one relation. The target is named as Toadie names it (byte exact), and may not exist. */
data class ToadieRelationEnd(val relation: String, val targetBlueprint: String, val targetIdentifier: String)

/** What a whole reading handed over, and what it left out. */
data class ToadieReading(
    val revision: Long,
    val entities: Int,
    val relationEnds: Int,
    /**
     * What was left out because it cannot be stored or means nothing: teams, relation values, and whole entities whose blueprint or
     * identifier holds a control or invisible character. Users are left out by design and not counted.
     */
    val skippedValues: Int,
)

/** Why a reading failed: the values of `toadie_status.problem`. */
enum class ToadieProblem {
    AUTHENTICATION_FAILED,
    RATE_LIMITED,
    UPSTREAM_UNAVAILABLE,
    TIMEOUT,
    GRAPHQL_ERROR,
    INVALID_RESPONSE,
    SOURCE_CHANGED,
    LIMIT_EXCEEDED,

    /** Never thrown by a source: whoever compares the revision with the stored one records it. */
    REVISION_WENT_BACK,

    /** Never thrown by a source: the stored copy came from another address, where its ids may mean other entities. */
    SOURCE_IS_ANOTHER,

    /** Never thrown by a source: Hypatia itself failed, in practice its database. */
    INTERNAL_FAILURE,
}

/** A failed reading. The code and nothing else: no cause, no text of Toadie, no address and no key. */
class ToadieReadException(val problem: ToadieProblem) : RuntimeException("Reading Toadie failed: ${problem.name}")

internal fun toadieFailure(problem: ToadieProblem): Nothing = throw ToadieReadException(problem)
