package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.effectiveOwner
import ch.nokillswit.query.MAX_QUERY_LENGTH
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The owner that a team of Toadie gives (`catalog/ToadieOwners.kt`), as the filters and the query language find it: the owner in
 * effect (`ownerInEffect`) and the property `toadieOwner`.
 */
class ToadieOwnerTest {
    private val fixture = ToadieOwnerFixture()

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** The database `shop` with its schema `public` and three tables, and the ids of them by the names below the database. */
    private class Tree(val db: DatabaseResponse, private val ids: Map<String, UInt>) {
        fun id(path: String = "") = ids.getValue(if (path.isEmpty()) db.name else "${db.name}.$path")
    }

    private suspend fun HttpClient.tree(): Tree {
        val db = shopDatabase()
        return Tree(db, assetsByPath(db.id).mapValues { it.value.id })
    }

    /** The database, the schema and the three tables by their path below the database, each with the key of its owner in effect. */
    private fun everything(database: OwnerResponse?, below: OwnerResponse? = database, orders: OwnerResponse? = below) = mapOf(
        "" to database?.key,
        "public" to below?.key,
        "public.customers" to below?.key,
        "public.order_totals" to below?.key,
        "public.orders" to orders?.key,
    )

    /**
     * What the list filters `owner` and `unowned` and the query property `owner` say of the database, the schema and the tables: the
     * three must agree, and so must what the asset's own answer shows; every asset must be in exactly one answer, and every column
     * must have its table's.
     */
    private suspend fun HttpClient.effective(tree: Tree, vararg owners: OwnerResponse): Map<String, String?> = with(fixture) {
        val found = mutableMapOf<String, String?>()
        val columns = mutableMapOf<String, String?>()
        for (kind in AssetKind.entries) {
            for (owner in owners.toList() + null) {
                val filter = owner?.let { "owner=${it.key}" } ?: "unowned=true"
                val paths = listed(tree.db.id, kind, filter)
                val condition = owner?.let { "x.owner = '${it.key}'" } ?: "x.owner IS NULL"
                assertEquals(paths, asked(tree.db.name, kind, condition), "the query language, $kind, $filter")
                val into = if (kind == AssetKind.COLUMN) columns else found
                for (path in paths) {
                    val below = path.removePrefix(tree.db.name).removePrefix(".")
                    assertEquals(false, below in into, "$below is in two answers")
                    into[below] = owner?.key
                }
            }
        }
        for ((column, owner) in columns) assertEquals(found[column.substringBeforeLast('.')], owner, "column $column")
        assertEquals(8, columns.size, "every column is in an answer")
        for ((path, owner) in found) {
            val shown = assetDetail(tree.id(path)).asset
            assertEquals(owner, effectiveOwner(shown.owner, shown.toadieOwner, shown.inheritedOwner)?.key, "the answer of '$path'")
        }
        found
    }

    /** The paths below the database that Toadie gives [owner] themselves. */
    private suspend fun HttpClient.toadieOwned(tree: Tree, owner: OwnerResponse): Set<String> = with(fixture) {
        listOf(AssetKind.DATABASE, AssetKind.SCHEMA, AssetKind.TABLE)
            .flatMap { asked(tree.db.name, it, "x.toadieOwner = '${owner.key}'") }
            .map { it.removePrefix(tree.db.name).removePrefix(".") }.toSet()
    }

    @Test
    fun `one team follows, for the asset and everything below it`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            assertEquals(everything(null), admin.effective(tree, owner), "tied, and nothing says it is the entity")

            admin.say(tree.id(), store)

            assertEquals(everything(owner), admin.effective(tree, owner))
            assertEquals(setOf(""), admin.toadieOwned(tree, owner), "only the database has it itself")
            assertEquals(emptySet(), admin.asked(tree.db.name, AssetKind.TABLE, "x.toadieOwner IS NOT NULL"))
            assertEquals(emptySet(), admin.asked(tree.db.name, AssetKind.DATABASE, "x.ownOwner IS NOT NULL"), "nothing is written")
        }
    }

    @Test
    fun `two entities of one team follow, and several teams give nothing and leave the owner above`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val first = entity("first", payments)
            val second = entity("second", payments)
            val other = entity("other", retail)
            val shared = entity("shared", payments, retail)
            val nobodys = entity("nobodys")
            toadieSays(payments, retail, first, second, other, shared, nobodys)
            val paid = admin.tiedOwner(payments)
            val sold = admin.tiedOwner(retail)
            val above = admin.createOwner()
            val tree = admin.tree()
            admin.setOwner(tree.id(), above.id)
            admin.say(tree.id("public.orders"), first)
            admin.say(tree.id("public.orders"), second)

            assertEquals(everything(above, orders = paid), admin.effective(tree, paid, sold, above), "two of one team")

            admin.say(tree.id("public.orders"), nobodys)
            assertEquals(everything(above, orders = paid), admin.effective(tree, paid, sold, above), "one without a team says nothing")

            admin.say(tree.id("public.orders"), other)
            assertEquals(everything(above), admin.effective(tree, paid, sold, above), "two entities of two teams")

            admin.say(tree.id("public.customers"), shared)
            assertEquals(everything(above), admin.effective(tree, paid, sold, above), "one entity of two teams")
            assertEquals(emptySet(), admin.toadieOwned(tree, paid) + admin.toadieOwned(tree, sold))
        }
    }

    @Test
    fun `only a team that an owner is tied to gives one, spelled exactly, and untying takes it away at once`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val store = entity("store", payments)
            val spelled = entity("spelled", retail.copy(identifier = retail.identifier.uppercase()))
            toadieSays(payments, retail, store, spelled)
            val sold = admin.tiedOwner(retail)
            val tree = admin.tree()
            admin.say(tree.id(), store)
            admin.say(tree.id("public.orders"), spelled)
            assertEquals(everything(null), admin.effective(tree, sold), "nobody is tied to the one, the other is spelled otherwise")

            val paid = admin.tiedOwner(payments)
            assertEquals(everything(paid), admin.effective(tree, sold, paid))

            // As an accepted reading leaves a tie that it cannot tell the team of.
            ScheduledCopyDatabase.sql(
                "UPDATE owners SET toadie_team_id = NULL, toadie_team_last_id = ${payments.id}, " +
                    "toadie_team_last_identifier = '${payments.identifier}', toadie_team_last_title = '' WHERE id = ${paid.id}",
            )
            assertEquals(everything(null), admin.effective(tree, sold, paid), "set aside")
            ScheduledCopyDatabase.sql(
                "UPDATE owners SET toadie_team_id = ${payments.id}, toadie_team_last_id = NULL, toadie_team_last_identifier = NULL, " +
                    "toadie_team_last_title = NULL WHERE id = ${paid.id}",
            )
            ScheduledCopyDatabase.sql("UPDATE owners SET marked_as_deleted = TRUE WHERE id = ${paid.id}")
            assertEquals(everything(null), admin.effective(tree, sold), "a deleted owner is nobody's")
            ScheduledCopyDatabase.sql("UPDATE owners SET marked_as_deleted = FALSE WHERE id = ${paid.id}")

            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${paid.id}/toadie-team").status)

            assertEquals(everything(null), admin.effective(tree, sold, paid))
            assertEquals(emptySet(), admin.toadieOwned(tree, paid))
        }
    }

    @Test
    fun `removing the reference takes the owner away, and USED_BY gives none`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            val checkout = entity("checkout", payments, blueprint = "service")
            toadieSays(payments, store, checkout)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            admin.say(tree.id(), checkout, ToadieReferenceKind.USED_BY)
            assertEquals(everything(null), admin.effective(tree, owner), "who uses it does not answer for it")

            val reference = admin.say(tree.id(), store)
            assertEquals(everything(owner), admin.effective(tree, owner))
            val removed = admin.delete("/api/v1/toadie-references/${reference.id}")
            assertEquals(HttpStatusCode.NoContent, removed.status, removed.bodyAsText())

            assertEquals(everything(null), admin.effective(tree, owner))
        }
    }

    @Test
    fun `an entity that Toadie no longer has gives nothing, and neither does a team that it no longer has`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            val ledger = entity("ledger", payments)
            toadieSays(payments, store, ledger)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            admin.say(tree.id("public.orders"), store)
            admin.say(tree.id("public.customers"), ledger)
            val both = everything(null) + ("public.orders" to owner.key) + ("public.customers" to owner.key)
            assertEquals(both, admin.effective(tree, owner))

            toadieSays(payments, ledger)
            assertEquals(everything(null) + ("public.customers" to owner.key), admin.effective(tree, owner), "the store is gone")

            toadieSays(ledger)
            assertEquals(everything(null), admin.effective(tree, owner), "the team is gone")
        }
    }

    @Test
    fun `an asset that left its database keeps the owner Toadie gives it`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            admin.say(tree.id("public.orders"), store)

            val left = shopSchema().let { it.copy(tables = it.tables.filter { table -> table.name == "customers" }) }
            admin.importSchemas(tree.db.id, left, complete = true)

            val orders = setOf("${tree.db.name}.public.orders")
            assertEquals(orders, admin.listed(tree.db.id, AssetKind.TABLE, "state=REMOVED&owner=${owner.key}"))
            assertEquals(3, admin.listed(tree.db.id, AssetKind.COLUMN, "state=REMOVED&owner=${owner.key}").size)
            assertEquals(emptySet(), admin.listed(tree.db.id, AssetKind.TABLE, "owner=${owner.key}"), "it is no longer active")
            assertEquals(owner.key, admin.assetDetail(tree.id("public.orders")).asset.toadieOwner?.owner?.key)
        }
    }

    @Test
    fun `the nearest level wins, and at its level a hand-set owner wins over Toadie's`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val retail = team("retail")
            val billing = team("billing")
            val server = entity("server", payments)
            val space = entity("space", retail)
            val store = entity("store", billing)
            toadieSays(payments, retail, billing, server, space, store)
            val ofDatabase = admin.tiedOwner(payments)
            val ofSchema = admin.tiedOwner(retail)
            val ofTable = admin.tiedOwner(billing)
            val hand = admin.createOwner()
            val owners = arrayOf(ofDatabase, ofSchema, ofTable, hand)
            val tree = admin.tree()
            admin.say(tree.id(), server)
            admin.setOwner(tree.id("public"), hand.id)
            assertEquals(everything(ofDatabase, below = hand), admin.effective(tree, *owners), "the schema's own is nearer")

            admin.say(tree.id("public"), space)
            assertEquals(everything(ofDatabase, below = hand), admin.effective(tree, *owners), "the schema's own wins over Toadie's")
            admin.say(tree.id("public.orders"), store)
            assertEquals(everything(ofDatabase, below = hand, orders = ofTable), admin.effective(tree, *owners))

            admin.setOwner(tree.id("public.orders"), hand.id)
            assertEquals(everything(ofDatabase, below = hand), admin.effective(tree, *owners), "the table's own wins over Toadie's")
            assertEquals(setOf("public.orders"), admin.toadieOwned(tree, ofTable), "Toadie says it all the same")
            val orders = setOf("${tree.db.name}.public.orders")
            assertEquals(orders, admin.asked(tree.db.name, AssetKind.TABLE, "x.toadieOwner <> x.ownOwner"))

            admin.setOwner(tree.id("public.orders"), null)
            admin.setOwner(tree.id("public"), null)
            assertEquals(everything(ofDatabase, below = ofSchema, orders = ofTable), admin.effective(tree, *owners))

            admin.setOwner(tree.id(), hand.id)
            assertEquals(everything(hand, below = ofSchema, orders = ofTable), admin.effective(tree, *owners), "Toadie's is nearer")
        }
    }

    @Test
    fun `while the connection is off Toadie gives no owner, and gives them again when it is on`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val hand = admin.createOwner()
            val tree = admin.tree()
            admin.say(tree.id(), store)
            admin.setOwner(tree.id("public.orders"), hand.id)
            val on = everything(owner, orders = hand)
            assertEquals(on, admin.effective(tree, owner, hand))

            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(everything(null, orders = hand), admin.effective(tree, owner, hand))
            assertEquals(emptySet(), admin.toadieOwned(tree, owner))

            connections().saveForTest()
            ScheduledCopyDatabase.postponeClock()
            assertEquals(on, admin.effective(tree, owner, hand))
        }
    }

    /** A copy that holds two teams of one identifier must not make every read of an owner fail on two answers. */
    @Test
    fun `of two teams of one identifier the lowest id is the team, as for a tie`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val twin = team("payments")
            val store = entity("store", payments)
            toadieSays(twin, payments, store)
            val owner = admin.tiedOwner(payments)
            val other = admin.createOwner()
            ScheduledCopyDatabase.sql("UPDATE owners SET toadie_team_id = ${twin.id} WHERE id = ${other.id}")
            val tree = admin.tree()

            admin.say(tree.id(), store)

            assertEquals(everything(owner), admin.effective(tree, owner, other))
        }
    }

    /** Over the whole catalog the filter is written another way than over one database (`asHashedSet`): both must find the same. */
    @Test
    fun `a list of the whole catalog finds Toadie's owner as a list of one database does`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            admin.say(tree.id("public.orders"), store)

            for (kind in listOf(AssetKind.TABLE, AssetKind.COLUMN)) {
                val response = admin.get("/api/v1/assets?kind=$kind&owner=${owner.key}&pageSize=100")
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val everywhere = response.body<AssetPage>().items.map { it.path }.toSet()

                assertEquals(admin.listed(tree.db.id, kind, "owner=${owner.key}"), everywhere, "$kind")
                assertTrue(everywhere.isNotEmpty(), "$kind")
            }
        }
    }

    /** The longest query is one PostgreSQL takes and answers. That it builds the map of owners once is pinned by [SharedQueryTest]. */
    @Test
    fun `a query that asks for the owner as often as its text has room for is answered`() = testApplication {
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val tree = admin.tree()
            admin.say(tree.id(), store)
            val start = "MATCH (d:Database) WHERE d.name = '${tree.db.name}' AND (d.owner = '${owner.key}' "
            val end = ") RETURN d"
            // Each mention with a value of its own: PostgreSQL drops an OR arm that repeats another one.
            val mentions = generateSequence(0) { it + 1 }.map { "OR d.owner<'$it'" }.runningReduce(String::plus)
                .takeWhile { start.length + it.length + end.length <= MAX_QUERY_LENGTH }.toList()
            assertTrue(mentions.size > 100, "${mentions.size}")

            val found = admin.queryPage(start + mentions.last() + end)

            assertEquals(listOf(tree.db.name), found.items.map { it.path })
        }
    }
}
