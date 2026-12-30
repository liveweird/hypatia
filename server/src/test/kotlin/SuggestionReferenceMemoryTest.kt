package ch.nokillswit

import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.toadie.ToadieEntity
import io.ktor.http.HttpStatusCode
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What a person said no to, when the entity of Toadie is renamed or another takes its name: a suggestion to add a reference that
 * keeps an entity is told apart by that entity, not by the names it was written with (`sameContent`, `SuggestionMemory.kt`).
 */
class SuggestionReferenceMemoryTest {
    private val fixture = ToadieOwnerFixture()

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private fun shop(block: suspend ToadieOwnerFixture.(ReferenceShop) -> Unit) = fixture.referenceShop(block = block)

    private fun ToadieEntity.renamed(to: String = "renamed") = copy(identifier = "$to-${fixture.tag}")

    @Test
    fun `a rejection follows its entity through a rename and leaves the old name to a newcomer`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store, note = "one"))
            reject(only().id, "not this one")
            val renamed = store.renamed()
            val heir = entity("store").copy(title = "The heir")
            toadieSays(renamed, heir)

            val again = agent.suggest(adding(orders.id, renamed, note = "two"))
            val another = key().suggest(adding(orders.id, renamed))

            assertEquals(listOf("not this one"), again.refused.map { it.reason })
            assertEquals(listOf("not this one"), another.refused.map { it.reason })
            assertEquals(listOf(0, 0), listOf(again.suggested, another.suggested))
            val newcomer = agent.suggest(adding(orders.id, heir, note = "three"))
            assertEquals(listOf(1, 0), listOf(newcomer.suggested, newcomer.refused.size))
            val row = only()
            assertEquals(SuggestionCondition.OK, row.condition)
            assertNull(row.earlierRejection)
            assertEquals(1, approve(row.id).decided)
        }
    }

    @Test
    fun `of the rows that wait, a rejection marks the one of its entity and not the one of its name`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            val three = key()
            one.suggest(adding(orders.id, store, note = "same"))
            val renamed = store.renamed()
            val heir = entity("store").copy(title = "The heir")
            toadieSays(renamed, heir)
            two.suggest(adding(orders.id, renamed, note = "same"))
            three.suggest(adding(orders.id, heir, note = "of the heir"))
            // The same names with another note, of another entity: no rivals.
            assertEquals(List(3) { SuggestionCondition.OK }, list().items.map { it.condition })

            reject(of(one).id, "not the store")

            assertEquals(SuggestionCondition.REJECTED_BEFORE, of(two).condition)
            assertEquals("not the store", of(two).earlierRejection?.reason)
            assertEquals(SuggestionCondition.OK, of(three).condition)
            assertNull(of(three).earlierRejection)
            assertEquals(1, approveAll().decided)
            assertEquals(listOf("of the heir"), references(orders.id).map { it.note })
        }
    }

    @Test
    fun `an approval of the entity under another name outweighs its rejection`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store))
            val renamed = store.renamed()
            toadieSays(renamed)
            two.suggest(adding(orders.id, renamed))
            reject(of(one).id)
            val forced = force(of(two).id)
            assertEquals(HttpStatusCode.NoContent, forced.status)
            admin.unsay(references(orders.id).single().id)

            val again = key().suggest(adding(orders.id, renamed, ToadieReferenceKind.SAME))

            assertEquals(listOf(1, 0), listOf(again.suggested, again.refused.size))
        }
    }

    @Test
    fun `a rejection of a row whose entity left counts for the names, so also for the newcomer the person saw`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store))
            val heir = entity("store").copy(title = "The heir")
            toadieSays(heir)
            assertEquals("The heir", only().reference?.title)
            reject(only().id, "not the heir")

            val again = key().suggest(adding(orders.id, heir))

            assertEquals(listOf("not the heir"), again.refused.map { it.reason })
        }
    }

    @Test
    fun `a rejection while the copy cannot be asked still follows its entity`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store))
            hold("REVISION_WENT_BACK")
            reject(only().id)
            hold(null)
            val renamed = store.renamed()
            toadieSays(renamed)

            assertEquals(1, agent.suggest(adding(orders.id, renamed)).refused.size)
        }
    }

    @Test
    fun `a rejection without an entity goes by its names`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            // As a row from before ids were kept: while the reading is held back none is taken.
            hold("REVISION_WENT_BACK")
            agent.suggest(adding(orders.id, store))
            reject(only().id)
            hold(null)

            assertEquals(1, agent.suggest(adding(orders.id, store)).refused.size)

            val renamed = store.renamed()
            val heir = entity("store")
            toadieSays(renamed, heir)
            assertEquals(1, agent.suggest(adding(orders.id, heir)).refused.size, "the name is all the rejection has")
            assertEquals(1, agent.suggest(adding(orders.id, renamed)).suggested)
        }
    }

    @Test
    fun `a rejection of another era goes by its names, whatever entity has its number now`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store))
            reject(only().id)
            // The number of the rejected entity goes by another name in the restored Toadie, and its name is another's.
            val renamed = store.renamed()
            val heir = entity("store")
            toadieRestored(renamed, heir)

            assertEquals(1, agent.suggest(adding(orders.id, heir)).refused.size, "by the names")
            assertEquals(1, agent.suggest(adding(orders.id, renamed)).suggested, "and not by the number")
        }
    }
}
