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

/**
 * A `400` for a list of more than [MAX_KEY_DATABASES] entries, naming the list. The routes ask it of the lists as sent, the service
 * of the [normalized] ones, each database once. Judged before any database is shared: `setAccess` shares the old list and both new
 * ones before the rules are judged, so this bounds what one change locks to three times [MAX_KEY_DATABASES] rows.
 */
internal fun KeyAccess.requireListLengths() {
    requireListLength(seesDatabaseIds, "sees")
    requireListLength(changesDatabaseIds, "changes")
}

private fun requireListLength(databaseIds: List<UInt>, does: String) {
    if (databaseIds.size > MAX_KEY_DATABASES) {
        throw BadRequestException("The list a key $does names at most $MAX_KEY_DATABASES databases")
    }
}

/** Every database either list names. */
internal fun KeyAccess.databaseIds(): Set<UInt> = seesDatabaseIds.toSet() + changesDatabaseIds

/** The rules of the two lists, for a [normalized] access; a `400` says which is broken. Whether the databases exist is not asked here. */
internal fun KeyAccess.requireValid() {
    if (seesAll && seesDatabaseIds.isNotEmpty()) throw BadRequestException("A key that sees all databases names none it sees")
    if (changesAll && changesDatabaseIds.isNotEmpty()) {
        throw BadRequestException("A key that changes everything it sees names no database it changes")
    }
    requireListLengths()
    if (!seesAll && !seesDatabaseIds.toSet().containsAll(changesDatabaseIds)) {
        throw BadRequestException("A key may change only databases it sees")
    }
}
