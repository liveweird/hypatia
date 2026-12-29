package ch.nokillswit

import ch.nokillswit.catalog.SAME_REFERENCE_SQL
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.toadieOwned
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.toadieEntityMeant
import io.ktor.client.HttpClient
import io.ktor.server.testing.testApplication
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The rules about references to Toadie as a statement over many rows asks them, with the values in columns: the entity that names
 * mean ([toadieEntityMeant]), whether the asset says so already ([SAME_REFERENCE_SQL]) and the owner that Toadie would give after a
 * change ([toadieOwned]). What they say of one reference at a time is pinned by the tests of adding one and of the owners.
 */
class ToadieSharedSqlTest {
    private val fixture = ToadieOwnerFixture()
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private suspend fun <T> asked(block: suspend () -> T): T = suspendTransaction(ScheduledCopyDatabase.database) { block() }

    private fun holdBack() = ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")

    /** The entity each of [identifiers] means, all asked in one statement. */
    private suspend fun meant(vararg identifiers: String): List<UInt?> {
        val names = identifiers.withIndex().joinToString { (n, identifier) -> "($n, 'resource', '$identifier')" }
        val found = asked {
            SqlText(
                "SELECT w.n, ${toadieEntityMeant("w.of_blueprint", "w.named")} AS entity " +
                    "FROM (VALUES $names) AS w(n, of_blueprint, named)",
            ).rows { it.int("n") to it.idOrNull("entity") }.toMap()
        }
        return identifiers.indices.map(found::getValue)
    }

    /** What an asset might say. */
    private class Saying(val asset: UInt, val kind: ToadieReferenceKind, val identifier: String)

    /** Whether each of [sayings] is said already, all asked in one statement, which also finds the entities meant. */
    private suspend fun said(vararg sayings: Saying): List<Boolean> {
        val rows = sayings.withIndex().joinToString { (n, it) -> "($n, ${it.asset}, '${it.kind}', 'resource', '${it.identifier}')" }
        val found = asked {
            SqlText(
                "SELECT w.n, $SAME_REFERENCE_SQL AS said FROM (SELECT v.*, ${toadieEntityMeant("v.blueprint", "v.identifier")} AS entity " +
                    "FROM (VALUES $rows) AS v(n, asset_id, kind, blueprint, identifier)) w",
            ).rows { it.int("n") to it.bool("said") }.toMap()
        }
        return sayings.indices.map(found::getValue)
    }

    /** A reference to add to [asset], or the id of one to take away from it. */
    private class Change(
        val asset: UInt,
        val adds: ToadieEntity? = null,
        val removes: UInt? = null,
        val kind: ToadieReferenceKind = ToadieReferenceKind.SAME,
    )

    /** The id of the owner that Toadie would give after each of [changes] alone, null for none; all asked in one statement. */
    private suspend fun ownersAfter(vararg changes: Change): List<UInt?> {
        val rows = changes.withIndex().joinToString { (n, it) ->
            "($n, ${it.asset}, '${it.kind}', CAST(${it.adds?.id ?: "NULL"} AS bigint), CAST(${it.removes ?: "NULL"} AS bigint))"
        }
        val after = "(SELECT c.n AS asset_id, r.kind, r.toadie_id FROM changes c " +
            "JOIN asset_toadie_references r ON r.asset_id = c.asset_id AND r.id IS DISTINCT FROM c.removes " +
            "UNION ALL SELECT c.n, c.kind, c.adds FROM changes c)"
        val given = asked {
            SqlText("WITH changes(n, asset_id, kind, adds, removes) AS (VALUES $rows) SELECT * FROM (${toadieOwned(after)}) g")
                .rows { it.int("asset_id") to it.id("owner_id") }
        }
        assertEquals(given.size, given.toMap().size, "at most one owner for a change")
        return changes.indices.map(given.toMap()::get)
    }

    private suspend fun HttpClient.ordersOfShop(): UInt {
        val db = shopDatabase()
        return assetAt(db.id, "${db.name}.public.orders").id
    }

    private suspend fun HttpClient.ownerNow(asset: UInt): String? = assetDetail(asset).asset.toadieOwner?.owner?.key

    // --- The entity meant ------------------------------------------------------------------------------------------------------

    @Test
    fun `every row gets the entity its own names mean, the exact spelling first, then the lowest id`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val low = entity("Twin")
            val high = entity("TWIN")
            val leaves = entity("leaves")
            toadieSays(high, low, leaves)
            admin.say(admin.ordersOfShop(), leaves)
            toadieSays(high, low)

            val found = meant("Twin-$tag", "TWIN-$tag", "twin-$tag", "nobody-$tag", leaves.identifier)

            assertEquals(listOf(low.id, high.id, low.id, null, null), found, "neither one it never had nor one that is gone")
        }
    }

    @Test
    fun `no row gets an entity while a reading is held back`() = testApplication {
        with(fixture) {
            readingToadie()
            val store = entity("store")
            val ledger = entity("ledger")
            toadieSays(store, ledger)
            assertEquals(listOf<UInt?>(store.id, ledger.id), meant(store.identifier, ledger.identifier))

            holdBack()

            assertEquals(listOf<UInt?>(null, null), meant(store.identifier, ledger.identifier))
        }
    }

    // --- The same reference ----------------------------------------------------------------------------------------------------

    @Test
    fun `every row is judged by its own asset, kind and names, without case`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val store = entity("store")
            val ahead = entity("ahead")
            toadieSays(store)
            val orders = admin.ordersOfShop()
            val other = admin.ordersOfShop()
            admin.say(orders, store)
            admin.say(orders, ahead, usedBy)

            val found = said(
                Saying(orders, same, store.identifier.uppercase()),
                Saying(orders, usedBy, ahead.identifier.uppercase()),
                Saying(orders, usedBy, store.identifier),
                Saying(orders, same, ahead.identifier),
                Saying(other, same, store.identifier),
                Saying(other, usedBy, ahead.identifier),
                Saying(orders, same, "nobody-$tag"),
            )

            assertEquals(listOf(true, true, false, false, false, false, false), found)
        }
    }

    @Test
    fun `a row is the same by the entity it means, and by the names that has now while a reading is held back`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val store = entity("store")
            val leaves = entity("leaves")
            toadieSays(store, leaves)
            val orders = admin.ordersOfShop()
            admin.say(orders, store)
            admin.say(orders, leaves)
            val renamed = store.copy(identifier = "renamed-$tag")
            val heir = entity("leaves")
            toadieSays(renamed, heir)
            val sayings = arrayOf(renamed.identifier.uppercase(), store.identifier, heir.identifier).map { Saying(orders, same, it) }
                .toTypedArray()

            assertEquals(listOf(true, false, false), said(*sayings), "the new name; the old one; one that took the name of a gone one")

            holdBack()

            assertEquals(listOf(true, false, false), said(*sayings), "held back")
        }
    }

    // --- The owner after a change ----------------------------------------------------------------------------------------------

    @Test
    fun `adding a reference would give the owner of its team`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val shop = entity("shop", retail)
            val nobodys = entity("nobodys")
            toadieSays(payments, retail, store, shop, nobodys)
            val paid = admin.tiedOwner(payments)
            val sold = admin.tiedOwner(retail)
            val orders = admin.ordersOfShop()

            val owners = ownersAfter(
                Change(orders, adds = store),
                Change(orders, adds = shop),
                Change(orders, adds = nobodys),
                Change(orders, adds = store, kind = usedBy),
            )

            assertEquals(listOf(paid.id, sold.id, null, null), owners, "each change of the one asset by itself")
            assertEquals(null, admin.ownerNow(orders), "nothing was added")
        }
    }

    @Test
    fun `adding a reference of another team would take the owner away`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val ledger = entity("ledger", payments)
            val shop = entity("shop", retail)
            toadieSays(payments, retail, store, ledger, shop)
            val paid = admin.tiedOwner(payments)
            admin.tiedOwner(retail)
            val orders = admin.ordersOfShop()
            admin.say(orders, store)

            val owners = ownersAfter(Change(orders, adds = shop), Change(orders, adds = ledger))

            assertEquals(listOf(null, paid.id), owners, "two teams give none, a second entity of the one team changes nothing")
            assertEquals(paid.key, admin.ownerNow(orders))
        }
    }

    @Test
    fun `removing a reference would give the owner of the team that is left, or take the only one away`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val shop = entity("shop", retail)
            toadieSays(payments, retail, store, shop)
            val paid = admin.tiedOwner(payments)
            val sold = admin.tiedOwner(retail)
            val orders = admin.ordersOfShop()
            val other = admin.ordersOfShop()
            val ofStore = admin.say(orders, store)
            val ofShop = admin.say(orders, shop)
            val only = admin.say(other, store)

            val owners = ownersAfter(
                Change(orders, removes = ofShop.id), Change(orders, removes = ofStore.id), Change(other, removes = only.id),
            )

            assertEquals(listOf(paid.id, sold.id, null), owners)
            assertEquals(null, admin.ownerNow(orders), "two teams")
            assertEquals(paid.key, admin.ownerNow(other))
        }
    }

    @Test
    fun `no change would give an owner while Toadie is not read`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val shop = entity("shop", retail)
            toadieSays(payments, retail, store, shop)
            val paid = admin.tiedOwner(payments)
            val orders = admin.ordersOfShop()
            val other = admin.ordersOfShop()
            admin.say(orders, store)
            val ofShop = admin.say(orders, shop)
            val changes = arrayOf(Change(orders, removes = ofShop.id), Change(other, adds = store))
            assertEquals(listOf<UInt?>(paid.id, paid.id), ownersAfter(*changes))

            connections().saveForTest(apiKey = null, enabled = false)

            assertEquals(listOf<UInt?>(null, null), ownersAfter(*changes))
        }
    }
}
