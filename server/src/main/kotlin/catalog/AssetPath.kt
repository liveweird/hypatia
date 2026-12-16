package ch.nokillswit.catalog

import io.ktor.server.plugins.BadRequestException

/**
 * The address of an asset by name, from its database down: `shop.public.orders.customer_id`. A name holding a dot, a double
 * quote or surrounding whitespace is written in double quotes with inner quotes doubled, as in SQL. The catalog addresses by id;
 * paths are for people and agents.
 */
object AssetPath {
    fun format(names: List<String>): String = names.joinToString(".", transform = ::quote)

    /** The 1 to 4 names of [path]; `400` when it is not a path. */
    fun parse(path: String): List<String> {
        val names = ArrayList<String>()
        var index = 0
        while (true) {
            val (name, next) = if (path.getOrNull(index) == '"') readQuoted(path, index) else readPlain(path, index)
            if (name.isEmpty()) malformed(path)
            names += name
            if (next >= path.length) break
            if (path[next] != '.') malformed(path)
            index = next + 1
        }
        if (names.size > AssetKind.entries.size) throw BadRequestException("Asset path has more than four parts: ${path.take(SHOWN)}")
        return names
    }

    private fun quote(name: String): String =
        if (name.any { it == '.' || it == '"' } || name != name.trim()) "\"${name.replace("\"", "\"\"")}\"" else name

    private fun readPlain(path: String, start: Int): Pair<String, Int> {
        val end = path.indexOf('.', start).let { if (it < 0) path.length else it }
        return path.substring(start, end) to end
    }

    private fun readQuoted(path: String, start: Int): Pair<String, Int> {
        val name = StringBuilder()
        var index = start + 1
        while (index < path.length) {
            if (path[index] != '"') {
                name.append(path[index++])
            } else if (path.getOrNull(index + 1) == '"') {
                name.append('"')
                index += 2
            } else {
                return name.toString() to index + 1
            }
        }
        malformed(path)
    }

    private fun malformed(path: String): Nothing =
        throw BadRequestException("Malformed asset path: ${path.take(SHOWN)} (expected database.schema.table.column)")

    private const val SHOWN = 200
}
