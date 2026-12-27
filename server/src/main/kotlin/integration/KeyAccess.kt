package ch.nokillswit.integration

import io.ktor.server.plugins.BadRequestException

/** The most databases one list of a key may name. */
internal const val MAX_KEY_DATABASES = 1000

/**
 * What an administrator gives a key: the kind of change ([scope]) and its two lists. A list that is "all" names no database; a
 * chosen one may name none, and then it reaches nothing.
 */
data class KeyAccess(
    val scope: IntegrationScope,
    val seesAll: Boolean,
    val seesDatabaseIds: List<UInt>,
    val changesAll: Boolean,
    val changesDatabaseIds: List<UInt>,
) {
    companion object {
        /** Sees every database, new ones too, and may change all it sees. */
        fun toEverything(scope: IntegrationScope) =
            KeyAccess(scope, seesAll = true, seesDatabaseIds = emptyList(), changesAll = true, changesDatabaseIds = emptyList())
    }
}

/** Each database once and in id order, so that two that give the same access are equal. */
internal fun KeyAccess.normalized(): KeyAccess =
    copy(seesDatabaseIds = seesDatabaseIds.distinct().sorted(), changesDatabaseIds = changesDatabaseIds.distinct().sorted())

/** Every database either list names. */
internal fun KeyAccess.databaseIds(): Set<UInt> = seesDatabaseIds.toSet() + changesDatabaseIds

/** The rules of the two lists, for a [normalized] access; a `400` says which is broken. Whether the databases exist is not asked here. */
internal fun KeyAccess.requireValid() {
    if (seesAll && seesDatabaseIds.isNotEmpty()) throw BadRequestException("A key that sees all databases names none it sees")
    if (changesAll && changesDatabaseIds.isNotEmpty()) {
        throw BadRequestException("A key that changes everything it sees names no database it changes")
    }
    if (maxOf(seesDatabaseIds.size, changesDatabaseIds.size) > MAX_KEY_DATABASES) {
        throw BadRequestException("A list of a key names at most $MAX_KEY_DATABASES databases")
    }
    if (!seesAll && !seesDatabaseIds.toSet().containsAll(changesDatabaseIds)) {
        throw BadRequestException("A key may change only databases it sees")
    }
}
