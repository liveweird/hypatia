package ch.nokillswit.connectors

import ch.nokillswit.catalog.LinkTransformation

/** A column of a table or view a query names. */
internal data class ColumnName(val table: TableName, val column: String)

/** Where the value of an expression comes from, and what became of it on the way. [T] is how an engine names a column. */
internal typealias Origins<T> = Map<T, LinkTransformation>

/** The query of a view is not in a form this code knows; what it would have said of the view's columns is left out. */
internal class UnreadableQueryException(message: String) : RuntimeException(message)

/** The most sources the reading of one view may add up, over every step on the way: a short query can ask for very many. */
private const val MAX_STEPS = 100_000

/** What the readers of view queries share: putting origins together, as much as one view may take. */
internal abstract class OriginReader<T> {
    private var steps = 0

    /** One value made of several: the more was done to a column on any way, the more it counts ([LinkTransformation] is in that order). */
    protected fun List<Origins<T>>.merged(): Origins<T> {
        val parts = filter { it.isNotEmpty() }
        if (parts.size < 2) return parts.firstOrNull().orEmpty()
        return buildMap {
            parts.forEach { part ->
                spend(part.size)
                part.forEach { (column, how) -> merge(column, how, ::maxOf) }
            }
        }
    }

    protected fun Origins<T>.atLeast(how: LinkTransformation): Origins<T> {
        if (values.all { it >= how }) return this
        spend(size)
        return mapValues { maxOf(it.value, how) }
    }

    private fun spend(sources: Int) {
        steps += sources
        if (steps > MAX_STEPS) throw UnreadableQueryException("more sources than one view may have")
    }
}

/** What [read] finds, or [nothing] when the query is none it can read: too deep for the stack is one way not to be. */
internal fun <R> readingQuery(nothing: R, read: () -> R): R = try {
    read()
} catch (_: UnreadableQueryException) {
    nothing
} catch (_: StackOverflowError) {
    nothing
}
