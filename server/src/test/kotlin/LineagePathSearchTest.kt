package ch.nokillswit

import ch.nokillswit.catalog.FoundPaths
import ch.nokillswit.catalog.LineagePathLimits
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.PairFacts
import ch.nokillswit.catalog.PairRow
import ch.nokillswit.catalog.PathGraph
import ch.nokillswit.catalog.PathQuestion
import ch.nokillswit.catalog.findPaths
import ch.nokillswit.catalog.packPairs
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A link of data as the tests state it: from the first node to the second. */
private typealias Edge = Pair<Int, Int>

private fun graph(edges: Collection<Edge>): PathGraph {
    val facts = PairFacts.of(tableLinks = 1, columnLinks = 0, transformations = 1, provenances = 2)
    val pairs = packPairs(edges.map { PairRow(it.first, it.second, facts) })
    return PathGraph(pairs.from, pairs.to)
}

private fun graph(vararg edges: Edge): PathGraph = graph(edges.toList())

private fun chain(vararg nodes: Int): List<Edge> = nodes.toList().zipWithNext()

private fun nodes(vararg ids: Int): List<UInt> = ids.map(Int::toUInt)

private fun PathGraph.search(question: PathQuestion, limits: LineagePathLimits = LineagePathLimits()) = findPaths(this, question, limits)

private fun PathGraph.all(limits: LineagePathLimits = LineagePathLimits()) = search(PathQuestion.Everything, limits)

private fun PathGraph.from(vararg roots: Int) = search(PathQuestion.From(nodes(*roots)))

private fun PathGraph.to(vararg roots: Int) = search(PathQuestion.To(nodes(*roots)))

private fun PathGraph.between(from: Int, to: Int) = search(PathQuestion.Between(nodes(from), nodes(to)))

private fun FoundPaths.told(): List<List<Int>> = paths.map { path -> path.nodes.map(UInt::toInt) }

/** Every path of 1 to [steps] steps from [start] that holds no node twice, written the slow and obvious way. */
private fun simplePaths(edges: Collection<Edge>, start: Int, steps: Int): List<List<Int>> {
    val found = ArrayList<List<Int>>()
    fun go(path: List<Int>) {
        if (path.size > steps) return
        for ((from, to) in edges) {
            if (from != path.last() || to in path) continue
            found += path + to
            go(path + to)
        }
    }
    go(listOf(start))
    return found
}

private val BY_LENGTH_THEN_IDS = Comparator<List<Int>> { a, b ->
    if (a.size != b.size) a.size - b.size else a.indices.firstNotNullOfOrNull { (a[it] - b[it]).takeIf { d -> d != 0 } } ?: 0
}

private fun randomEdges(random: Random, nodes: Int): List<Edge> {
    val all = (1..nodes).flatMap { from -> (1..nodes).filter { it != from }.map { from to it } }
    return all.filter { random.nextInt(4) == 0 }
}

/** The search behind the list of paths, on graphs of a few nodes and on the shapes that would break a careless one. */
class LineagePathSearchTest {

    @Test
    fun `a chain is one path from its start to its end, and from or to a node in it`() {
        val graph = graph(chain(1, 2, 3, 4))
        val found = graph.all()
        assertEquals(listOf(listOf(1, 2, 3, 4)), found.told())
        assertFalse(found.truncated)
        val path = found.paths.single()
        assertEquals(1, path.ways)
        assertFalse(path.waysCut)
        assertFalse(path.open)
        assertEquals(listOf(listOf(2, 3, 4)), graph.from(2).told())
        assertEquals(listOf(listOf(1, 2, 3)), graph.to(3).told())
        assertEquals(emptyList(), graph.from(4).told(), "nothing is fed by the last")
        assertEquals(emptyList(), graph.to(1).told())
        assertEquals(emptyList(), graph.from(99).told(), "a node no pair names")
        assertEquals(emptyList(), graph().all().told())
    }

    @Test
    fun `a diamond is one row that says in how many ways, and its path goes by the lower id`() {
        val found = graph(1 to 3, 1 to 2, 3 to 4, 2 to 4).all()
        assertEquals(listOf(listOf(1, 2, 4)), found.told())
        assertEquals(2, found.paths.single().ways)
    }

    @Test
    fun `a circle that nothing else feeds starts a flow, and one that feeds nothing ends it`() {
        val starting = graph(1 to 2, 2 to 1, 2 to 3).all()
        assertEquals(listOf(listOf(1, 2, 3), listOf(2, 3)), starting.told())
        val ending = graph(1 to 2, 2 to 3, 3 to 2).all()
        assertEquals(listOf(listOf(1, 2), listOf(1, 2, 3)), ending.told())
        // A circle in the middle neither starts nor ends it.
        assertEquals(listOf(listOf(1, 2, 3, 4)), graph(1 to 2, 2 to 3, 3 to 2, 3 to 4).all().told())
    }

    @Test
    fun `a ring of its own gives each member a row to each other member`() {
        val ring = graph(1 to 2, 2 to 3, 3 to 1).all()
        val expected = listOf(listOf(1, 2), listOf(1, 2, 3), listOf(2, 3), listOf(2, 3, 1), listOf(3, 1), listOf(3, 1, 2))
        assertEquals(expected, ring.told())
    }

    @Test
    fun `the eleventh node of a chain is not reached, and the path says that it is open`() {
        val ten = graph(chain(*IntArray(11) { it + 1 }))
        assertEquals(listOf(10), ten.all().paths.map { it.nodes.size - 1 })
        assertFalse(ten.all().paths.single().open)

        val eleven = graph(chain(*IntArray(12) { it + 1 }))
        for (found in listOf(eleven.all(), eleven.from(1))) {
            assertEquals(listOf((1..11).toList()), found.told())
            assertTrue(found.paths.single().open)
            assertFalse(found.truncated, "ten steps are what a path is, not a limit of the search")
        }
        val backwards = eleven.to(12)
        assertEquals(listOf((2..12).toList()), backwards.told())
        assertTrue(backwards.paths.single().open)
    }

    @Test
    fun `past the cap of rows the same ones are kept, however the pairs came`() {
        val edges = (2..502).map { 1 to it }
        val found = graph(edges).all()
        assertEquals(500, found.paths.size)
        assertTrue(found.truncated)
        assertEquals((2..501).map { listOf(1, it) }, found.told())
        assertEquals(found.told(), graph(edges.shuffled(Random(7))).all().told())
        assertFalse(graph(edges.dropLast(1)).all().truncated, "500 are not more than 500")
        // The cap ends the whole search, not the walk from one start.
        val starts = graph((1..600).map { it to 1000 + it }).all()
        assertEquals(500, starts.paths.size)
        assertTrue(starts.truncated)
    }

    @Test
    fun `a search stops after so many links, and says that it did`() {
        val graph = graph(1 to 2, 2 to 3, 3 to 4, 1 to 5)
        val found = graph.all(LineagePathLimits(work = 2))
        assertTrue(found.truncated)
        assertEquals(listOf(listOf(1, 5)), found.told(), "what was found before it stopped")
        assertFalse(graph.all(LineagePathLimits(work = 4)).truncated)
        val between = graph.search(PathQuestion.Between(nodes(1), nodes(4)), LineagePathLimits(work = 3))
        assertTrue(between.truncated)
        assertEquals(emptyList(), between.told())
    }

    @Test
    fun `the count of ways stops at its limit, for one start and for all of them`() {
        // Two starts over the same nine ways to one end.
        val layers = listOf(2, 3, 4).flatMap { middle -> listOf(5, 6, 7).map { middle to it } }
        val one = layers + listOf(1 to 2, 1 to 3, 1 to 4, 5 to 8, 6 to 8, 7 to 8)
        assertEquals(9, graph(one).all().paths.single().ways)

        val cut = graph(one).all(LineagePathLimits(waysWork = 5)).paths.single()
        assertTrue(cut.waysCut)
        assertTrue(cut.ways >= 1, "a row has the way it shows")

        val two = one + listOf(9 to 2, 9 to 3, 9 to 4)
        // A walk follows 15 links from a start and the count 21: enough for both walks and one count.
        val found = graph(two).all(LineagePathLimits(work = 32))
        assertFalse(found.truncated, "the rows are all there")
        assertEquals(listOf(9 to false), listOf(found.paths.first().let { it.ways to it.waysCut }))
        assertTrue(found.paths.last().waysCut)
    }

    @Test
    fun `several roots are walked in the order given, whether or not they start a flow`() {
        val graph = graph(1 to 2, 2 to 3, 4 to 3)
        assertEquals(listOf(listOf(4, 3), listOf(2, 3)), graph.from(4, 2, 99).told())
        assertEquals(listOf(listOf(4, 3), listOf(1, 2, 3), listOf(1, 2)), graph.to(3, 2).told())
    }

    @Test
    fun `between two ends every way is a row, the shortest first`() {
        val graph = graph(1 to 4, 1 to 3, 3 to 4, 1 to 2, 2 to 4, 2 to 3)
        val found = graph.between(1, 4)
        assertEquals(listOf(listOf(1, 4), listOf(1, 2, 4), listOf(1, 3, 4), listOf(1, 2, 3, 4)), found.told())
        assertTrue(found.paths.all { it.ways == 1 && !it.waysCut && !it.open })
        assertEquals(emptyList(), graph.between(4, 1).told(), "data flows one way")
        assertEquals(emptyList(), graph.between(1, 1).told())
        val capped = graph.search(PathQuestion.Between(nodes(1), nodes(4)), LineagePathLimits(paths = 2))
        assertEquals(listOf(listOf(1, 4), listOf(1, 2, 4)), capped.told())
        assertTrue(capped.truncated)
        // A table that stands for several columns, one of which is also the other end.
        val many = graph.search(PathQuestion.Between(nodes(2, 3), nodes(3, 4)))
        assertEquals(listOf(listOf(2, 3), listOf(2, 4), listOf(3, 4), listOf(2, 3, 4)), many.told())
    }

    @Test
    fun `the paths of small random graphs are those of a search that tries everything`() {
        val random = Random(3)
        repeat(300) { round ->
            val steps = 2 + random.nextInt(4)
            val edges = randomEdges(random, 7)
            val graph = graph(edges)
            val limits = LineagePathLimits(steps = steps, paths = 10_000)
            val told = "round $round, $steps steps: $edges"

            val between = graph.search(PathQuestion.Between(nodes(1), nodes(2)), limits)
            assertEquals(simplePaths(edges, 1, steps).filter { it.last() == 2 }.sortedWith(BY_LENGTH_THEN_IDS), between.told(), told)

            // From a node: a row for each end it reaches, with the shortest way and the number of ways.
            val from = graph.search(PathQuestion.From(nodes(1)), limits)
            val ways = simplePaths(edges, 1, steps).groupBy { it.last() }
            for (path in from.paths) {
                val all = ways.getValue(path.nodes.last().toInt())
                assertEquals(all.size, path.ways, told)
                assertEquals(all.minOf { it.size }, path.nodes.size, told)
                assertTrue(path.nodes.map(UInt::toInt) in all, told)
            }
            fun reaches(a: Int, b: Int) = simplePaths(edges, a, 7).any { it.last() == b }
            fun ends(node: Int) = (1..7).none { other -> other != node && reaches(node, other) && !reaches(other, node) }
            val expected = ways.filter { (end, all) -> ends(end) || all.minOf { it.size } - 1 == steps }.keys
            assertEquals(expected, from.paths.map { it.nodes.last().toInt() }.toSet(), told)
            assertTrue(from.paths.all { it.open == !ends(it.nodes.last().toInt()) }, told)

            // Against the flow is along it on the graph turned round.
            val turned = graph(edges.map { it.second to it.first }).search(PathQuestion.From(nodes(1)), limits)
            val to = graph.search(PathQuestion.To(nodes(1)), limits)
            assertEquals(turned.paths.map { it.nodes.map(UInt::toInt).reversed() }.toSet(), to.paths.map { p -> p.nodes.map(UInt::toInt) }
                .toSet(), told)
            assertEquals(turned.paths.map { it.ways to it.open }, to.paths.map { it.ways to it.open }, told)
        }
    }

    @Test
    fun `a chain and a ring of two hundred thousand nodes do not overflow the stack`() {
        val length = 200_000
        val long = graph((1 until length).map { it to it + 1 })
        val found = long.all()
        assertEquals(listOf((1..11).toList()), found.told())
        assertTrue(found.paths.single().open)

        val ring = graph((1..length).map { it to it % length + 1 })
        val round = ring.all()
        assertEquals(500, round.paths.size)
        assertTrue(round.truncated)
    }

    @Test
    fun `the facts of a pair come back as they were packed`() {
        // Four bits hold the transformations and "not stated", three the provenances: another value of either needs another bit.
        assertEquals(3 to 3, LinkTransformation.entries.size to LinkProvenance.entries.size)
        val facts = PairFacts.of(tableLinks = 3, columnLinks = 2_560_000, transformations = 15, provenances = 7)
        assertEquals(listOf(3, 2_560_000, 15, 7), listOf(facts.tableLinks, facts.columnLinks, facts.transformations, facts.provenances))
        val none = PairFacts.of(tableLinks = 0, columnLinks = 0, transformations = 8, provenances = 1)
        assertEquals(listOf(0, 0, 8, 1), listOf(none.tableLinks, none.columnLinks, none.transformations, none.provenances))
    }
}
