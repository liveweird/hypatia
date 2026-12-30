package ch.nokillswit

import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.suggestions.SUGGESTION_DEFAULT_SORT
import ch.nokillswit.suggestions.SuggestedAs
import ch.nokillswit.suggestions.SuggestedReference
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.suggestions.SuggestionStatus
import ch.nokillswit.toadie.ToadieEntity
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import java.security.MessageDigest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * A waiting suggestion to add a reference to Toadie goes on meaning the entity it meant when it was made: through a rename, never to
 * another entity, and only while the copy's ids are those it was taken from. What such a suggestion is otherwise is
 * `SuggestionReferenceTest`, how it is approved `SuggestionReferenceApprovalTest`.
 */
class SuggestionReferenceRenameTest {
    private val fixture = ToadieOwnerFixture()
    private val same = ToadieReferenceKind.SAME

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private fun shop(block: suspend ToadieOwnerFixture.(ReferenceShop) -> Unit) = fixture.referenceShop(block = block)

    /** [this] under another name, and the same entity: its id stays. */
    private fun ToadieEntity.renamed(to: String = "renamed") = copy(identifier = "$to-${fixture.tag}")

    private fun md5(text: String) = MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** What the row remembers: the hash of the entity it meant, and that entity's id with the era of the id. */
    private data class Kept(val baseHash: String?, val id: Long?, val era: Long?)

    private suspend fun keptBy(suggestion: UInt): Kept = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT base_hash, toadie_id, toadie_ids_era FROM suggestions WHERE id = ").bind(suggestion)
            .rows { Kept(it.textOrNull("base_hash"), it.longOrNull("toadie_id"), it.longOrNull("toadie_ids_era")) }.single()
    }

    private suspend fun era(): Long = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT ids_era FROM toadie_status WHERE id = 1").rows { it.longOrNull("ids_era")!! }.single()
    }

    private fun meaning(entity: ToadieEntity, era: Long) = Kept(md5(entity.id.toString()), entity.id.toLong(), era)

    /** The names that the reference of [asset] is stored with, which a reading never changes. */
    private suspend fun storedNames(asset: UInt): List<String> = suspendTransaction(ScheduledCopyDatabase.database) {
        SqlText("SELECT identifier FROM asset_toadie_references WHERE asset_id = ").bind(asset).rows { it.text("identifier") }
    }

    private suspend fun ReferenceShop.decided(key: McpAgent) =
        service.listOwn(
            key.clientId, SuggestionFilter(status = SuggestionStatus.APPROVED), PageRequest(1, 100, SUGGESTION_DEFAULT_SORT),
            Reach.EVERYTHING,
        ).items

    @Test
    fun `a renamed entity is still the one meant, people read its new names and approving writes them`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val agent = key()
            agent.suggest(adding(orders.id, store, note = "In its README"))
            assertEquals(meaning(store, era()), keptBy(only().id))
            val renamed = store.renamed().copy(title = "The store")

            toadieSays(renamed)

            val row = only()
            assertEquals(SuggestionCondition.OK, row.condition)
            val people = SuggestedReference(
                same, "resource", renamed.identifier, null, "The store", ToadieState.CURRENT, null,
                suggestedAs = SuggestedAs("resource", store.identifier),
            )
            assertEquals(people, row.reference)
            // The key is told what it wrote, waiting and decided, and nothing of the new name or the title.
            val written = "reference:SAME:resource/${store.identifier}"
            assertEquals(listOf(written), agent.own().map { it.fact })
            assertEquals(listOf(written), service.aboutAsset(agent.clientId, orders.id, 10, Reach.EVERYTHING).own.map { it.fact })

            assertEquals(1, approve(row.id).decided)

            assertEquals(listOf(renamed.identifier), storedNames(orders.id))
            assertEquals(renamed.identifier, admin.lastEvent(orders.id).params["identifier"])
            assertEquals(listOf("The store"), references(orders.id).map { it.title })
            val approved = list("&status=APPROVED").items.single().reference
            val named = listOf(approved?.identifier, approved?.suggestedAs)
            assertEquals(listOf(renamed.identifier, SuggestedAs("resource", store.identifier)), named, "also once it is decided")
            assertEquals(listOf(written), decided(agent).map { it.fact })
        }
    }

    @Test
    fun `names the agent wrote in another case are said beside the entity's spelling, and the same spelling is not`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val shouted = store.copy(identifier = store.identifier.uppercase())
            val agent = key()
            agent.suggest(adding(asset("orders").id, shouted), adding(asset("customers").id, store))

            val rows = list().items.associate { it.asset.name to (it.reference?.identifier to it.reference?.suggestedAs) }

            val expected = mapOf(
                "orders" to (store.identifier to SuggestedAs("resource", shouted.identifier)),
                "customers" to (store.identifier to null),
            )
            assertEquals(expected, rows)
            assertEquals(2, approveAll().decided)
            assertEquals(listOf(store.identifier), storedNames(asset("orders").id))
        }
    }

    @Test
    fun `an entity that takes the old name is not meant, the renamed one still is`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val renamed = store.renamed()

            toadieSays(renamed, entity("store").copy(title = "The heir"))

            val row = only()
            assertEquals(SuggestionCondition.OK, row.condition)
            assertEquals(listOf(renamed.identifier, null), listOf(row.reference?.identifier, row.reference?.title))
            assertEquals(1, approve(row.id).decided)
            assertEquals(listOf(renamed.identifier), storedNames(orders.id))
            assertNull(references(orders.id).single().title, "not the heir's")
        }
    }

    @Test
    fun `an entity that is gone is changed since, renamed or not, also when another takes its name`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val stays = entity("stays")
            toadieSays(store, stays)
            // So that the copy keeps the entity once it is gone.
            admin.say(asset("customers").id, store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            toadieSays(store.renamed(), stays)
            assertEquals(SuggestionCondition.OK, list("&assetId=${orders.id}").items.single().condition)

            toadieSays(stays)

            val gone = only()
            assertEquals(SuggestionCondition.CHANGED_SINCE, gone.condition)
            assertEquals(SuggestedReference(same, "resource", store.identifier, null, null, ToadieState.UNKNOWN, null), gone.reference)

            toadieSays(stays, entity("store").copy(title = "The heir"))
            val taken = only()
            assertEquals(SuggestionCondition.CHANGED_SINCE, taken.condition)
            assertEquals("The heir", taken.reference?.title, "what the names mean, for the person to see")
            assertEquals(listOf(SuggestionSkip(taken.id, SuggestionSkipReason.CHANGED_SINCE)), approve(taken.id).skipped)
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `the id of another Toadie never means its entity of the same number`() = shop { shop ->
        with(shop) { colliding(shop) { anotherToadie(it) } }
    }

    @Test
    fun `the id of a restored Toadie never means its entity of the same number`() = shop { shop ->
        with(shop) { colliding(shop) { toadieRestored(it) } }
    }

    private suspend fun ToadieOwnerFixture.colliding(shop: ReferenceShop, accepted: suspend (ToadieEntity) -> Unit) = with(shop) {
        val store = entity("store")
        toadieSays(store)
        val orders = asset("orders")
        key().suggest(adding(orders.id, store))
        val before = era()

        accepted(store.renamed("stranger"))

        assertEquals(before + 1, era())
        val row = only()
        assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
        assertEquals(SuggestedReference(same, "resource", store.identifier, null, null, ToadieState.UNKNOWN, null), row.reference)
        assertEquals(0, approve(row.id).decided)
        assertEquals(emptyList(), references(orders.id))
        assertEquals(meaning(store, before), keptBy(row.id), "a publish writes no suggestion")
        // An ordinary reading begins no era.
        toadieSays(store)
        assertEquals(before + 1, era())
        assertEquals(SuggestionCondition.OK, only().condition, "the names mean the entity of that number again")
    }

    @Test
    fun `a reference that was taken off under the new name is changed since`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val renamed = store.renamed()
            toadieSays(renamed, other)
            admin.unsay(admin.say(orders.id, other).id)
            admin.unsay(admin.say(orders.id, renamed, ToadieReferenceKind.USED_BY).id)
            assertEquals(SuggestionCondition.OK, only().condition, "another entity, another kind")

            admin.unsay(admin.say(orders.id, renamed).id)

            assertEquals(SuggestionCondition.CHANGED_SINCE, only().condition)
            assertEquals(0, approve(only().id).decided)
            // Forced, it means what the row means: the renamed entity.
            val forced = force(only().id)
            assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
            assertEquals(listOf(renamed.identifier), storedNames(orders.id))
            assertEquals(listOf(ToadieState.CURRENT), references(orders.id).map { it.toadieState })
        }
    }

    @Test
    fun `two keys that named one entity before and after its rename make one reference`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "same"))
            val renamed = store.renamed()
            toadieSays(renamed)
            two.suggest(adding(orders.id, renamed, note = "same"))
            assertEquals(List(2) { SuggestionCondition.OK }, list().items.map { it.condition })
            val events = admin.eventCount(orders.id)

            val decision = approveAll()

            assertEquals(listOf(2, 1, 0), listOf(decision.decided, decision.changed, decision.skipped.size))
            assertEquals(listOf(renamed.identifier), storedNames(orders.id))
            assertEquals(events + 1, admin.eventCount(orders.id))
            assertEquals("${one.name}, ${two.name}", admin.lastEvent(orders.id).params["suggestedBy"])
        }
    }

    @Test
    fun `a key that names the entity anew has a second row, which the approval of the first leaves already so`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store))
            val renamed = store.renamed()
            toadieSays(renamed)
            assertEquals(1, agent.suggest(adding(orders.id, renamed)).suggested)
            val (first, second) = list().items.map { it.id }.sorted()

            assertEquals(1, approve(second).changed)

            assertEquals(first to SuggestionCondition.ALREADY_SO, only().let { it.id to it.condition })
        }
    }

    @Test
    fun `what a renamed row means is what the asset says already, what disputes a removal and what gives an owner`() = shop { shop ->
        with(shop) {
            val payments = team("payments")
            val store = entity("store", payments)
            val other = entity("other")
            toadieSays(payments, store, other)
            // By id: a tied owner takes the team's title as its name, at its own time.
            val paid = admin.tiedOwner(payments).id
            val orders = asset("orders")
            val customers = asset("customers")
            val adds = key()
            val removes = key()
            adds.suggest(adding(orders.id, store), adding(customers.id, store))
            val renamed = store.renamed()
            toadieSays(payments, renamed, other)
            suspend fun added(asset: UInt) = list("&assetId=$asset&clientId=${adds.clientId}").items.single()
                .let { it.condition to it.reference?.ownerEffect?.toadieOwnerThen?.id }
            assertEquals<Pair<SuggestionCondition?, UInt?>>(SuggestionCondition.OK to paid, added(orders.id))

            val said = admin.say(customers.id, renamed)
            assertEquals<Pair<SuggestionCondition?, UInt?>>(SuggestionCondition.ALREADY_SO to null, added(customers.id), "by the entity")
            removes.suggest(SuggestedReferenceRemoval(said.id))
            assertEquals(SuggestionCondition.RIVAL, of(removes).condition)
        }
    }

    @Test
    fun `a reference that was typed with the new name while the copy had not found it is already so`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store))
            val renamed = store.renamed()
            toadieSays(renamed)
            // Never found, as one entered while Toadie was away: it goes by its typed names until the next reading.
            ScheduledCopyDatabase.sql(
                "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_by, created_at) " +
                    "VALUES (${orders.id}, 'SAME', 'resource', '${renamed.identifier}', $adminId, ${Long.MAX_VALUE / 2})",
            )

            assertEquals(SuggestionCondition.ALREADY_SO, only().condition)
            assertEquals(0, approve(only().id).changed)
            assertEquals(listOf(renamed.identifier), storedNames(orders.id))
        }
    }

    @Test
    fun `while a reading is held back or Toadie is not read, a kept id means nothing`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            key().suggest(adding(asset("orders").id, store))
            val renamed = store.renamed()
            toadieSays(renamed)
            suspend fun now() = only().let { listOf(it.condition, it.reference?.toadieState, it.reference?.identifier) }
            val unknown = listOf(SuggestionCondition.CHANGED_SINCE, ToadieState.NOT_READ, store.identifier)

            hold("REVISION_WENT_BACK")
            assertEquals(unknown, now(), "held back")
            hold(null)
            assertEquals(listOf(SuggestionCondition.OK, ToadieState.CURRENT, renamed.identifier), now())
            connections().saveForTest(apiKey = null, enabled = false)
            assertEquals(unknown, now(), "not read")
        }
    }

    @Test
    fun `a row that kept no id, as one from before ids were kept, is judged by its names`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            key().suggest(adding(asset("orders").id, store))
            ScheduledCopyDatabase.sql("UPDATE suggestions SET toadie_id = NULL, toadie_ids_era = NULL")
            assertEquals(SuggestionCondition.OK, only().condition)

            toadieSays(store.renamed())

            val row = only()
            assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
            assertEquals(SuggestedReference(same, "resource", store.identifier, null, null, ToadieState.UNKNOWN, null), row.reference)
        }
    }

    @Test
    fun `a replaced row keeps the id with its base while its names mean that entity or cannot say`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store, note = "one"))
            val taken = era()

            assertEquals(1, agent.suggest(adding(orders.id, store, note = "two")).suggested)
            assertEquals(meaning(store, taken), keptBy(only().id), "the same entity")
            hold("REVISION_WENT_BACK")
            assertEquals(1, agent.suggest(adding(orders.id, store, note = "three")).suggested)
            assertEquals(meaning(store, taken), keptBy(only().id), "a held back reading says nothing")
            hold(null)
            // The same entity under the same number, in another era: the old era stays beside the old base.
            toadieRestored(store)
            assertEquals(1, agent.suggest(adding(orders.id, store, note = "four")).suggested)

            assertEquals(meaning(store, taken), keptBy(only().id), "never the new reading's era beside the old base")
            assertEquals(SuggestionCondition.OK, only().condition, "by the names")
        }
    }

    @Test
    fun `a replaced row whose names mean another entity by now drops the id and reads as changed`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store, note = "one"))
            val first = only()
            toadieSays(store.renamed(), entity("store").copy(title = "The heir"))
            assertEquals(SuggestionCondition.OK, only().condition, "until the key speaks of the names again")

            assertEquals(1, agent.suggest(adding(orders.id, store, note = "two")).suggested)

            val row = only()
            assertEquals(Kept(md5(store.id.toString()), null, null), keptBy(row.id))
            assertEquals(first.createdAt, row.createdAt)
            assertEquals(SuggestionCondition.CHANGED_SINCE, row.condition)
            assertEquals("The heir", row.reference?.title, "what the names mean, for the person to see")
            assertEquals(0, approve(row.id).decided)
        }
    }

    @Test
    fun `a replaced row whose names meant none takes the base, the id and the era of the new reading`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val late = entity("late")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            hold("REVISION_WENT_BACK")
            agent.suggest(adding(orders.id, late, note = "one"))
            hold(null)
            assertEquals(Kept(md5(""), null, null), keptBy(only().id))
            toadieRestored(store, late)

            assertEquals(1, agent.suggest(adding(orders.id, late, note = "two")).suggested)

            assertEquals(meaning(late, era()), keptBy(only().id))
            toadieSays(store, late.renamed("later"))
            assertEquals(SuggestionCondition.OK, only().condition, "and so it follows that one")
        }
    }

    @Test
    fun `a decided suggestion says which names it was made with`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            key().suggest(adding(asset("orders").id, store), adding(asset("customers").id, store))
            val (first, second) = list().items.sortedBy { it.id }
            reject(first.id)
            assertEquals(1, approve(second.id).decided)
            val renamed = store.renamed()
            toadieSays(renamed)

            val decided = listOf("REJECTED", "APPROVED").map { list("&status=$it").items.single().reference }

            val said = renamed.identifier to SuggestedAs(store.blueprint, store.identifier)
            assertEquals(List(2) { said }, decided.map { it?.identifier to it?.suggestedAs })
        }
    }

    @Test
    fun `a rerun with the old names of what waits is not refused for them`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            val customers = asset("customers")
            agent.suggest(adding(orders.id, store, note = "one"))
            val first = only()
            val kept = keptBy(first.id)
            toadieSays(store.renamed())

            val rerun = agent.suggest(adding(orders.id, store, note = "one"))

            assertEquals(listOf(0, 1), listOf(rerun.suggested, rerun.alreadyWaiting))
            assertEquals(first.id, only().id)
            assertEquals(1, agent.suggest(adding(orders.id, store, note = "two")).suggested)
            val row = only()
            assertEquals(kept, keptBy(row.id))
            assertEquals(first.createdAt, row.createdAt)
            assertEquals(SuggestionCondition.OK, row.condition)
            assertEquals(store.renamed().identifier, row.reference?.identifier)
            // Only what this key has waiting: another asset and another key are refused as before, and so is the whole call.
            assertFailsWith<BadRequestException> { key().suggest(adding(orders.id, store)) }
            assertFailsWith<BadRequestException> {
                agent.suggest(adding(orders.id, store, note = "three"), adding(customers.id, store))
            }
            assertEquals(row.id, only().id)
        }
    }

    // --- Rows that mean one entity under two names ----------------------------------------------------------------------------

    @Test
    fun `two keys with other notes for one entity under its old and new name are rivals and neither is picked`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val other = entity("other")
            toadieSays(store, other)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "first"))
            val renamed = store.renamed()
            toadieSays(renamed, other)
            two.suggest(
                adding(orders.id, renamed, note = "second"),
                // No rivals: the same entity in another relation, another entity, and the same entity on another asset.
                adding(orders.id, renamed, ToadieReferenceKind.USED_BY, "second"),
                adding(orders.id, other, note = "second"),
                adding(asset("customers").id, renamed, note = "second"),
            )

            val rivals = list().items.filter { it.condition == SuggestionCondition.RIVAL }
            assertEquals(setOf("first", "second"), rivals.map { it.text }.toSet())
            assertEquals(2, rivals.size)
            assertEquals(List(3) { SuggestionCondition.OK }, list().items.minus(rivals.toSet()).map { it.condition })
            val told = (one.own() + two.own()).map { it.condition }.toSet()
            assertEquals(setOf<SuggestionCondition?>(SuggestionCondition.OK), told, "no key learns of a rival")

            val decision = approveAll()

            assertEquals(3, decision.decided)
            assertEquals(List(2) { SuggestionSkipReason.RIVAL }, decision.skipped.map { it.why })
            assertEquals(listOf(renamed.identifier), list("&assetId=${orders.id}").items.map { it.reference?.identifier }.distinct())
        }
    }

    @Test
    fun `a row whose entity took the name another was written under is no rival of that other`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            val spare = entity("spare")
            toadieSays(store, spare)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "first"))
            two.suggest(adding(orders.id, spare, note = "second"))
            toadieSays(store.renamed(), spare.copy(identifier = store.identifier))

            assertEquals(List(2) { SuggestionCondition.OK }, list().items.map { it.condition })
        }
    }

    @Test
    fun `no note and a note are rivals also for one key, and the person's pick leaves the other already so`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val agent = key()
            val orders = asset("orders")
            agent.suggest(adding(orders.id, store))
            val renamed = store.renamed()
            toadieSays(renamed)
            agent.suggest(adding(orders.id, renamed, note = "new words"))
            val (first, second) = list().items.sortedBy { it.id }
            assertEquals(List(2) { SuggestionCondition.RIVAL }, listOf(first, second).map { it.condition })

            val forced = force(second.id)

            assertEquals(HttpStatusCode.NoContent, forced.status, forced.bodyAsText())
            assertEquals(listOf("new words"), references(orders.id).map { it.note })
            assertEquals(first.id to SuggestionCondition.ALREADY_SO, only().let { it.id to it.condition })
        }
    }

    @Test
    fun `a rival that arrives under another name is told to a forced approval by its stamp`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            key().suggest(adding(orders.id, store, note = "first"))
            val id = only().id
            val renamed = store.renamed()
            toadieSays(renamed)
            key().suggest(adding(orders.id, renamed, note = "second"))
            val before = list().items.single { it.id == id }
            assertEquals(SuggestionCondition.RIVAL, before.condition)

            // A third one: the condition keeps its name, the rivals are others.
            toadieSays(store.renamed("again"))
            key().suggest(adding(orders.id, store.renamed("again"), note = "third"))

            val now = list().items.single { it.id == id }
            assertEquals(SuggestionCondition.RIVAL, now.condition)
            assertNotEquals(before.conditionStamp, now.conditionStamp)
            val stale = SuggestionApproveOneRequest(force = true, revision = now.assetRevision, conditionStamp = before.conditionStamp)
            approveOne(id, stale).assertConflict("condition-changed")
            assertEquals(emptyList(), references(orders.id))
        }
    }

    @Test
    fun `a row that kept no id and means the entity by its names is a rival of the one that kept it`() = shop { shop ->
        with(shop) {
            val store = entity("store")
            toadieSays(store)
            val orders = asset("orders")
            val one = key()
            val two = key()
            one.suggest(adding(orders.id, store, note = "first"))
            val renamed = store.renamed()
            toadieSays(renamed)
            hold("REVISION_WENT_BACK")
            two.suggest(adding(orders.id, renamed, note = "second"))
            hold(null)
            assertNull(keptBy(of(two).id).id)

            assertEquals(SuggestionCondition.RIVAL, of(one).condition, "the other is found by its names")
            assertEquals(SuggestionCondition.RIVAL, of(two).condition, "the other is found by its id")
        }
    }
}
