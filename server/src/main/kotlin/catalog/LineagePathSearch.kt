package ch.nokillswit.catalog

/*
 * The search behind the list of paths (`LineagePaths.kt`). Pure: no SQL and no coroutines, so that it is tested and its heap is
 * pinned on its own (`LineagePathMemoryTest`). A node is an id of a table or of a column, a pair says that data goes from one node
 * to another. What is held for a search is arrays of primitives, one place per node or per pair, and no object for either:
 * any signed-in person can start one, and the heap is small (`.claude/docs/security.md` "Heap layout").
 */

/** One pair as the loader reads it: data goes from [from] to [to], and [facts] says what the links behind the pair say. */
internal class PairRow(val from: Int, val to: Int, val facts: PairFacts)

/**
 * Two sets of bits and two numbers in one: which transformations (one bit each in the order of the enumeration, and one more for a
 * link that does not say) and which provenances the links behind a pair have, and how many links join the tables and their columns.
 */
@JvmInline
internal value class PairFacts(val packed: Long) {
    val transformations: Int get() = (packed and TRANSFORMATION_MASK).toInt()
    val provenances: Int get() = ((packed ushr TRANSFORMATION_BITS) and PROVENANCE_MASK).toInt()
    val tableLinks: Int get() = ((packed ushr TABLE_LINKS_AT) and TABLE_LINKS_MASK).toInt()
    val columnLinks: Int get() = (packed ushr COLUMN_LINKS_AT).toInt()

    companion object {
        private const val TRANSFORMATION_BITS = 4
        private const val PROVENANCE_BITS = 3
        private const val TABLE_LINKS_AT = TRANSFORMATION_BITS + PROVENANCE_BITS
        private const val COLUMN_LINKS_AT = 32
        private const val TRANSFORMATION_MASK = (1L shl TRANSFORMATION_BITS) - 1
        private const val PROVENANCE_MASK = (1L shl PROVENANCE_BITS) - 1
        private const val TABLE_LINKS_MASK = (1L shl (COLUMN_LINKS_AT - TABLE_LINKS_AT)) - 1

        fun of(tableLinks: Int, columnLinks: Int, transformations: Int, provenances: Int) = PairFacts(
            (columnLinks.toLong() shl COLUMN_LINKS_AT) or (tableLinks.toLong() shl TABLE_LINKS_AT) or
                (provenances.toLong() shl TRANSFORMATION_BITS) or transformations.toLong(),
        )
    }
}

/** The loaded pairs as arrays, one place per pair: what is kept of the rows while a search runs. */
internal class PathPairs(val from: IntArray, val to: IntArray, val facts: LongArray)

internal fun packPairs(rows: List<PairRow>): PathPairs = PathPairs(
    IntArray(rows.size) { rows[it].from },
    IntArray(rows.size) { rows[it].to },
    LongArray(rows.size) { rows[it].facts.packed },
)

/** The neighbours of every node on one side, each list in the order of the ids and each neighbour once. */
internal class Adjacency(private val start: IntArray, private val next: IntArray) {
    fun first(node: Int): Int = start[node]

    fun end(node: Int): Int = start[node + 1]

    fun count(node: Int): Int = start[node + 1] - start[node]

    fun at(edge: Int): Int = next[edge]
}

/**
 * The pairs `from[i] to to[i]` as a graph. Inside, a node is its place among the sorted ids, so that the order of places is the
 * order of ids.
 */
internal class PathGraph(private val from: IntArray, private val to: IntArray) {
    private val ids: IntArray = distinct(from, to)
    val down: Adjacency = adjacency(ids.size, places(from), places(to))

    /** Made when first asked for: an overview needs it only once the search, which holds the most, is over. */
    val up: Adjacency by lazy { adjacency(ids.size, places(to), places(from)) }
    val size: Int get() = ids.size

    private fun places(ends: IntArray): IntArray = IntArray(ends.size) { ids.binarySearch(ends[it]) }

    fun idAt(node: Int): UInt = ids[node].toUInt()

    /** The place of the node [id], or a negative number when no pair names it. */
    fun indexOf(id: UInt): Int = ids.binarySearch(id.toInt())

    /** How many nodes the node [id] feeds among these pairs. */
    fun linksOut(id: UInt): Int = indexOf(id).let { if (it < 0) 0 else down.count(it) }

    /** How many nodes feed the node [id] among these pairs. */
    fun linksIn(id: UInt): Int = indexOf(id).let { if (it < 0) 0 else up.count(it) }
}

private fun distinct(first: IntArray, second: IntArray): IntArray {
    val all = IntArray(first.size + second.size)
    first.copyInto(all)
    second.copyInto(all, first.size)
    all.sort()
    var kept = 0
    for (place in all.indices) {
        if (place == 0 || all[place] != all[place - 1]) all[kept++] = all[place]
    }
    return all.copyOf(kept)
}

private fun adjacency(nodes: Int, near: IntArray, far: IntArray): Adjacency {
    val start = IntArray(nodes + 1)
    for (node in near) start[node + 1]++
    for (node in 1..nodes) start[node] += start[node - 1]
    val next = IntArray(near.size)
    val cursor = start.copyOf()
    for (pair in near.indices) next[cursor[near[pair]]++] = far[pair]
    var kept = 0
    var from = 0
    for (node in 0 until nodes) {
        val to = start[node + 1]
        next.sort(from, to)
        start[node] = kept
        for (edge in from until to) {
            if (edge == from || next[edge] != next[edge - 1]) next[kept++] = next[edge]
        }
        from = to
    }
    start[nodes] = kept
    return Adjacency(start, next)
}

/**
 * Which strongly connected component each node is in: Tarjan without recursion, as a chain may be as long as what was loaded. A
 * node whose component is closed keeps its number where its low link was, and an order that no low link is taken from, so that no
 * array of its own is needed for either.
 */
private class Components(private val down: Adjacency, private val nodes: Int) {
    private val order = IntArray(nodes) { -1 }
    private val low = IntArray(nodes)

    /** The nodes visited whose component is not closed yet. */
    private val waiting = IntArray(nodes)
    private val calls = IntArray(nodes)
    private val cursor = IntArray(nodes)
    private var visited = 0
    private var waits = 0
    private var depth = 0
    private var closed = 0

    fun find(): IntArray {
        for (root in 0 until nodes) {
            if (order[root] >= 0) continue
            visit(root)
            while (depth > 0) step()
        }
        return low
    }

    private fun visit(node: Int) {
        order[node] = visited
        low[node] = visited++
        cursor[node] = down.first(node)
        waiting[waits++] = node
        calls[depth++] = node
    }

    private fun step() {
        val node = calls[depth - 1]
        if (cursor[node] < down.end(node)) {
            val next = down.at(cursor[node]++)
            if (order[next] < 0) visit(next) else low[node] = minOf(low[node], order[next])
            return
        }
        depth--
        if (depth > 0) low[calls[depth - 1]] = minOf(low[calls[depth - 1]], low[node])
        if (low[node] == order[node]) close(node)
    }

    private fun close(root: Int) {
        do {
            val node = waiting[--waits]
            order[node] = Int.MAX_VALUE
            low[node] = closed
        } while (node != root)
        closed++
    }
}

/** Where a flow starts (no link enters the component of the node) and where it ends (none leaves it). */
private class FlowEnds(val starts: BooleanArray, val ends: BooleanArray)

private fun flowEnds(graph: PathGraph): FlowEnds {
    val component = Components(graph.down, graph.size).find()
    val entered = BooleanArray(graph.size)
    val left = BooleanArray(graph.size)
    for (node in 0 until graph.size) {
        for (edge in graph.down.first(node) until graph.down.end(node)) {
            val next = graph.down.at(edge)
            if (component[next] == component[node]) continue
            left[component[node]] = true
            entered[component[next]] = true
        }
    }
    return FlowEnds(BooleanArray(graph.size) { !entered[component[it]] }, BooleanArray(graph.size) { !left[component[it]] })
}

/** Which paths are asked for. The nodes of an end are its [roots]: more than one when a table stands for its columns. */
internal sealed interface PathQuestion {
    data object Everything : PathQuestion

    class From(val roots: List<UInt>) : PathQuestion

    class To(val roots: List<UInt>) : PathQuestion

    class Between(val from: List<UInt>, val to: List<UInt>) : PathQuestion
}

/**
 * A path from the source of the data to the result. [open] says that the walk stopped at its last step on a node where the flow does
 * not end (the first node of the path when the walk went against the flow).
 */
internal class FoundPath(val nodes: List<UInt>, val ways: Int, val waysCut: Boolean, val open: Boolean)

/** [truncated]: there are more paths than are listed, or the search stopped at its limit of work before it had them all. */
internal class FoundPaths(val paths: List<FoundPath>, val truncated: Boolean)

/** The same graph and question give the same paths in the same order: starts and neighbours are taken in the order of the ids. */
internal fun findPaths(graph: PathGraph, question: PathQuestion, limits: LineagePathLimits): FoundPaths = when (question) {
    PathQuestion.Everything -> {
        val flow = flowEnds(graph)
        val walk = Walk(graph, limits, downstream = true, far = flow.ends)
        for (node in 0 until graph.size) {
            if (flow.starts[node]) walk.from(node)
        }
        walk.found()
    }
    is PathQuestion.From -> walked(graph, question.roots, Walk(graph, limits, downstream = true, far = flowEnds(graph).ends))
    is PathQuestion.To -> walked(graph, question.roots, Walk(graph, limits, downstream = false, far = flowEnds(graph).starts))
    is PathQuestion.Between -> Ways(graph, limits).between(places(graph, question.from), places(graph, question.to))
}

private fun walked(graph: PathGraph, roots: List<UInt>, walk: Walk): FoundPaths {
    for (root in roots) {
        val node = graph.indexOf(root)
        if (node >= 0) walk.from(node)
    }
    return walk.found()
}

/** The places of the nodes [ids] that a pair names, in the order of the ids. */
private fun places(graph: PathGraph, ids: List<UInt>): List<Int> = ids.map(graph::indexOf).filter { it >= 0 }.distinct().sorted()

/**
 * Walks from one node after another, along the flow or against it: breadth-first for the rows and their paths, which are therefore
 * the shortest, then depth-first for how many ways lead to each. A row is a node the walk reaches that is one of [far], or one it
 * reaches at its last step. Marks carry the number of the walk, so that nothing is cleared between walks.
 */
private class Walk(
    private val graph: PathGraph,
    private val limits: LineagePathLimits,
    private val downstream: Boolean,
    private val far: BooleanArray,
) {
    private class Row(val nodes: List<UInt>, val end: Int, val open: Boolean, var ways: Int = 0, var cut: Boolean = false)

    private val links = if (downstream) graph.down else graph.up
    private val rows = ArrayList<Row>()
    private var truncated = false
    private var work = 0

    private val seen = IntArray(graph.size)
    private val parent = IntArray(graph.size)
    private val queue = IntArray(graph.size)
    private var mark = 0
    private var tail = 0

    /** One more than the row that ends at the node; what an earlier walk left is below the first row of this one. */
    private val rowOf = IntArray(graph.size)
    private var firstRow = 0
    private val onPath = BooleanArray(graph.size)
    private var waysWork = 0
    private var budget = 0

    fun from(origin: Int) {
        if (truncated) return
        mark++
        val first = rows.size
        spread(origin)
        if (rows.size > first) countWays(origin, first)
    }

    fun found() = FoundPaths(rows.map { FoundPath(it.nodes, it.ways, it.cut, it.open) }, truncated)

    private fun spread(origin: Int) {
        seen[origin] = mark
        queue[0] = origin
        tail = 1
        var head = 0
        var step = 0
        while (head < tail && step < limits.steps) {
            step++
            val levelEnd = tail
            while (head < levelEnd) {
                if (!expand(origin, queue[head++], step)) return
            }
        }
    }

    /** Takes the walk on from [node]; false when it is over. */
    private fun expand(origin: Int, node: Int, step: Int): Boolean {
        for (edge in links.first(node) until links.end(node)) {
            if (work >= limits.work) {
                truncated = true
                return false
            }
            work++
            val next = links.at(edge)
            if (seen[next] == mark) continue
            seen[next] = mark
            parent[next] = node
            queue[tail++] = next
            if ((far[next] || step == limits.steps) && !add(origin, next)) return false
        }
        return true
    }

    private fun add(origin: Int, reached: Int): Boolean {
        if (rows.size >= limits.paths) {
            truncated = true
            return false
        }
        val path = generateSequence(reached) { if (it == origin) null else parent[it] }.map(graph::idAt).toList()
        // Told from the source of the data to the result, whichever way the walk went.
        rows += Row(if (downstream) path.asReversed() else path, reached, open = !far[reached])
        return true
    }

    /** How many ways lead from [origin] to each of its rows, which are those from [first] on. */
    private fun countWays(origin: Int, first: Int) {
        firstRow = first
        for (place in first until rows.size) rowOf[rows[place].end] = place + 1
        val allowed = minOf(limits.waysWork, limits.work - waysWork)
        budget = allowed
        val complete = count(origin, limits.steps)
        waysWork += allowed - budget
        for (place in first until rows.size) {
            rows[place].ways = maxOf(1, rows[place].ways)
            rows[place].cut = !complete
        }
    }

    /** Follows every simple path from [node] of at most [left] steps; false when the budget ran out first. */
    private fun count(node: Int, left: Int): Boolean {
        onPath[node] = true
        var complete = true
        var edge = links.first(node)
        while (complete && edge < links.end(node)) {
            if (budget <= 0) {
                complete = false
            } else {
                budget--
                val next = links.at(edge++)
                if (!onPath[next]) complete = arrive(next, left)
            }
        }
        onPath[node] = false
        return complete
    }

    private fun arrive(node: Int, left: Int): Boolean {
        if (rowOf[node] > firstRow) rows[rowOf[node] - 1].ways++
        return left == 1 || count(node, left - 1)
    }
}

/** Every way from one set of nodes to another, the shortest first and then by ids: each is a row. */
private class Ways(private val graph: PathGraph, private val limits: LineagePathLimits) {
    /** How many steps lead from the node to the nearest target, or -1: more than a path may have, or none at all. */
    private val distance = IntArray(graph.size) { -1 }
    private val onPath = BooleanArray(graph.size)
    private val path = IntArray(limits.steps + 1)
    private val paths = ArrayList<FoundPath>()
    private var truncated = false
    private var work = 0

    fun between(from: List<Int>, to: List<Int>): FoundPaths {
        measure(to)
        var length = shortest(from)
        while (length <= limits.steps && !truncated) {
            for (source in from) {
                path[0] = source
                if (!descend(source, 0, length)) break
            }
            length++
        }
        return FoundPaths(paths, truncated)
    }

    /** The distances to [targets], walking against the flow from all of them at once. */
    private fun measure(targets: List<Int>) {
        val queue = IntArray(graph.size)
        var tail = 0
        for (target in targets) {
            distance[target] = 0
            queue[tail++] = target
        }
        var head = 0
        while (head < tail) {
            val node = queue[head++]
            if (distance[node] >= limits.steps) continue
            for (edge in graph.up.first(node) until graph.up.end(node)) {
                if (!follow()) return
                val next = graph.up.at(edge)
                if (distance[next] >= 0) continue
                distance[next] = distance[node] + 1
                queue[tail++] = next
            }
        }
    }

    /** The length of the shortest path there is, or more than any may have. */
    private fun shortest(from: List<Int>): Int {
        var shortest = limits.steps + 1
        for (source in from) {
            for (edge in graph.down.first(source) until graph.down.end(source)) {
                val next = distance[graph.down.at(edge)]
                if (next >= 0) shortest = minOf(shortest, next + 1)
            }
        }
        return shortest
    }

    private fun follow(): Boolean {
        if (work >= limits.work) truncated = true else work++
        return !truncated
    }

    /**
     * The paths of exactly [length] steps that go on from [node], [depth] steps along: only a node from which a target is still
     * within the steps left is entered. False when the search is over.
     */
    private fun descend(node: Int, depth: Int, length: Int): Boolean {
        onPath[node] = true
        var going = true
        var edge = graph.down.first(node)
        while (going && edge < graph.down.end(node)) {
            going = follow()
            val next = graph.down.at(edge++)
            if (going && !onPath[next] && distance[next] in 0 until length - depth) {
                path[depth + 1] = next
                going = if (depth + 1 == length) add(length) else descend(next, depth + 1, length)
            }
        }
        onPath[node] = false
        return going
    }

    private fun add(length: Int): Boolean {
        if (paths.size >= limits.paths) {
            truncated = true
            return false
        }
        paths += FoundPath(List(length + 1) { graph.idAt(path[it]) }, ways = 1, waysCut = false, open = false)
        return true
    }
}
