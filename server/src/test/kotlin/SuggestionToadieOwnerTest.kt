package ch.nokillswit

import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedOwner
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionKind
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * What the list says about the owner that Toadie gives the asset of a suggestion about an owner (`current.toadieOwner`), so that a
 * person sees before approving that another owner becomes a question. For people only: a key reads nothing of it.
 */
class SuggestionToadieOwnerTest {
    private val fixture = ToadieOwnerFixture()

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private fun shop(block: suspend ToadieOwnerFixture.(ReferenceShop) -> Unit) = fixture.referenceShop(block = block)

    private fun OwnerResponse.ref() = OwnerRef(id, key, name, contact)

    @Test
    fun `a waiting owner to set or to take away says the owner that Toadie gives the asset itself`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments).ref()
            val hand = admin.createOwner()
            val orders = asset("orders")
            val customers = asset("customers")
            val totals = asset("order_totals")
            admin.say(orders.id, store)
            admin.say(customers.id, store)
            admin.say(totals.id, store)
            admin.setOwner(customers.id, hand.id)
            key().suggest(
                SuggestedOwner(orders.id, hand.id),
                SuggestedOwner(customers.id, null),
                // Toadie's own is said as well: the person may pick another one before approving.
                SuggestedOwner(totals.id, paid.id),
            )

            val rows = list().items.associateBy { it.asset.id }

            assertEquals(SuggestionAction.CLEAR, rows.getValue(customers.id).action)
            assertEquals(
                listOf(paid, paid, paid),
                listOf(orders, customers, totals).map { rows.getValue(it.id).current.toadieOwner },
            )
            assertEquals(hand.ref(), rows.getValue(customers.id).current.owner, "the owner given by hand is said apart from it")
            assertNull(rows.getValue(orders.id).current.owner)
        }
    }

    @Test
    fun `it is null where Toadie gives the asset none itself, for a decided row and for another kind`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            admin.tiedOwner(payments)
            val owner = admin.createOwner()
            val schema = admin.assetAt(database.id, "${database.name}.public")
            val orders = asset("orders")
            val customers = asset("customers")
            val totals = asset("order_totals")
            // Toadie gives the schema an owner, which the tables only inherit, and `order_totals` one of its own.
            admin.say(schema.id, store)
            admin.say(totals.id, store)
            key().suggest(
                SuggestedOwner(orders.id, owner.id),
                SuggestedOwner(customers.id, owner.id),
                SuggestedDescription(totals.id, "Totals"),
                SuggestedOwner(totals.id, owner.id),
            )
            suspend fun said(query: String = "") = list(query).items.map { it.asset.id to it.current.toadieOwner }

            assertEquals(
                listOf(null, null),
                list().items.filter { it.asset.id != totals.id }.map { it.current.toadieOwner },
                "nothing on the asset itself names a team",
            )
            val ofTotals = list("&assetId=${totals.id}").items.associateBy { it.kind }
            assertNull(ofTotals.getValue(SuggestionKind.DESCRIPTION).current.toadieOwner)

            approve(ofTotals.getValue(SuggestionKind.OWNER).id)
            reject(list("&assetId=${orders.id}").items.single().id)
            assertEquals(listOf(totals.id to null), said("&status=APPROVED"))
            assertEquals(listOf(orders.id to null), said("&status=REJECTED"))
        }
    }

    @Test
    fun `a key reads nothing of it`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments)
            val owner = admin.createOwner()
            val orders = asset("orders")
            admin.say(orders.id, store)
            val agent = key()
            agent.suggest(SuggestedOwner(orders.id, owner.id))
            assertEquals(paid.ref(), only().current.toadieOwner)

            val answer = agent.answer("list_suggestions")

            assertFalse("toadieOwner" in answer, answer)
            assertFalse(paid.key in answer, answer)
        }
    }
}
