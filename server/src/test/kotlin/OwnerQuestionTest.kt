package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.OwnerQuestion
import ch.nokillswit.catalog.OwnerQuestionAnswerRequest
import ch.nokillswit.catalog.OwnerQuestionState
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerTeamRequest
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

private const val CHANGED = "urn:hypatia:owner-question-changed"

/**
 * The question which owner counts, where an asset has one set by hand and a team of Toadie gives it another
 * (`.claude/docs/catalog-model.md` "Owners to decide"): the two answers, the list, the field `ownerQuestion` of an asset, what
 * happens to a Keep when either side changes, and the locks.
 */
class OwnerQuestionTest {
    private val fixture = ToadieOwnerFixture()

    /** Every entity of the questions of a test: a reading replaces what Toadie holds, so each one says all of them. */
    private val asking = mutableListOf<ToadieEntity>()

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /**
     * The table `public.orders` of a new `shop` database with the owner [hand] set on it, which Toadie gives [toadie] through its
     * reference [reference] to [store], an entity of the team [payments]. [hand] has the lower id unless [toadieFirst].
     */
    private class Asked(
        val admin: HttpClient,
        val adminId: UInt,
        val db: DatabaseResponse,
        val asset: UInt,
        val hand: OwnerResponse,
        val toadie: OwnerResponse,
        val payments: ToadieEntity,
        val store: ToadieEntity,
        val reference: UInt,
    ) {
        val pair = OwnerQuestionAnswerRequest(hand.id, toadie.id)
    }

    private suspend fun ApplicationTestBuilder.asked(toadieFirst: Boolean = false, vararg extra: Pair<String, String>): Asked =
        with(fixture) {
            readingToadie(*extra)
            askedAgain(toadieFirst)
        }

    /** Another question, on an application that is already reading. */
    private suspend fun ApplicationTestBuilder.askedAgain(toadieFirst: Boolean = false): Asked = with(fixture) {
        val (admin, adminId) = administratorAndId()
        val payments = team(freshName("payments"))
        val store = entity(freshName("store"), payments)
        asking += listOf(payments, store)
        toadieSays(*asking.toTypedArray())
        val first = if (toadieFirst) admin.tiedOwner(payments) else null
        val hand = admin.createOwner()
        val toadie = first ?: admin.tiedOwner(payments)
        val db = admin.shopDatabase()
        val asset = admin.assetAt(db.id, "${db.name}.public.orders").id
        admin.setOwner(asset, hand.id)
        val reference = admin.say(asset, store).id
        Asked(admin, adminId, db, asset, hand, toadie, payments, store, reference)
    }

    private suspend fun HttpClient.answer(asset: UInt, answer: String, seen: OwnerQuestionAnswerRequest): HttpResponse =
        postJson("/api/v1/assets/$asset/owner-question/$answer", seen)

    private suspend fun HttpClient.keep(asset: UInt, seen: OwnerQuestionAnswerRequest) = answer(asset, "keep", seen)

    private suspend fun HttpClient.follow(asset: UInt, seen: OwnerQuestionAnswerRequest) = answer(asset, "follow", seen)

    private suspend fun Asked.keep() = assertDone(admin.keep(asset, pair))

    private suspend fun assertDone(response: HttpResponse) =
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

    private suspend fun assertChanged(response: HttpResponse, what: String = "") {
        assertEquals(HttpStatusCode.Conflict, response.status, "$what ${response.bodyAsText()}")
        assertEquals(CHANGED, response.body<ProblemDetail>().type, what)
    }

    private suspend fun HttpClient.questions(query: String): AssetPage {
        val response = get("/api/v1/owner-questions?$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.question(asset: UInt): OwnerQuestion? = assetDetail(asset).asset.ownerQuestion

    /** What the asset and the lists of questions say of its question, which must agree. */
    private suspend fun Asked.state(): OwnerQuestionState? {
        val listed = OwnerQuestionState.entries.flatMap { state ->
            val page = admin.questions("state=$state&databaseId=${db.id}&pageSize=100")
            page.items.filter { it.id == asset }.map { state to it.ownerQuestion }
        }
        val read = admin.question(asset)
        assertEquals(listOfNotNull(read?.let { it.state to it }), listed, "the lists and the asset")
        return read?.state
    }

    /** An agent with a key of [scope], made in this application's own database. */
    private suspend fun ApplicationTestBuilder.agent(adminId: UInt, scope: IntegrationScope): McpAgent {
        val name = "agent-${freshName("q")}"
        val created = fixture.app.attributes[IntegrationClientServiceKey].create(name, adminId, KeyAccess.toEverything(scope))
        return McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId)
    }

    /** The pair the stored Keep of the asset names, hand-set owner first; null when there is none. */
    private fun kept(asset: UInt): Pair<UInt, UInt>? = ScheduledCopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT owner_id, toadie_owner_id FROM asset_owner_keeps WHERE asset_id = $asset").use {
                if (it.next()) it.getLong(1).toUInt() to it.getLong(2).toUInt() else null
            }
        }
    }

    private suspend fun Asked.ownOwner() = admin.assetDetail(asset).asset.owner?.id

    @Test
    fun `a hand-set owner that Toadie differs from is a question, and the same owner on both sides is none`() = testApplication {
        val asked = asked()
        with(asked) {
            assertEquals(OwnerQuestionState.OPEN, state())
            assertEquals(OwnerQuestion(OwnerQuestionState.OPEN, null, null), admin.question(asset))
            assertEquals(hand.id, ownOwner(), "the hand-set owner counts meanwhile")
            val column = admin.assetAt(db.id, "${db.name}.public.orders.total").id
            assertNull(admin.question(column))

            admin.setOwner(asset, toadie.id)
            assertNull(state(), "the same owner on both sides")
            assertChanged(admin.keep(asset, OwnerQuestionAnswerRequest(toadie.id, toadie.id)))
            assertChanged(admin.follow(asset, OwnerQuestionAnswerRequest(toadie.id, toadie.id)))
            assertEquals(toadie.id, ownOwner())

            admin.setOwner(asset, null)
            assertNull(state(), "nothing is set by hand")

            // A hand-set owner above and Toadie's on the asset are two levels, not a question.
            val root = admin.assetAt(db.id, db.name).id
            admin.setOwner(root, hand.id)
            assertNull(admin.question(root))
            assertNull(state())
        }
    }

    @Test
    fun `keep leaves the metadata and the revision, says so in the history, and keeping twice is refused`() = testApplication {
        val asked = asked()
        with(asked) {
            val revision = admin.revision(asset)
            val before = System.currentTimeMillis()

            withAuditCapture { capture ->
                keep()
                val event = assertNotNull(
                    capture.awaitEvent { it.message == "asset.owner_kept" && it.hasKeyValue("assetId", asset.toLong()) },
                )
                assertTrue(event.hasKeyValue("byUserId", adminId.toLong()))
                assertTrue(event.hasKeyValue("ownerId", hand.id.toLong()))
                assertTrue(event.hasKeyValue("toadieOwnerId", toadie.id.toLong()))
            }

            assertEquals(OwnerQuestionState.KEPT, state())
            val question = checkNotNull(admin.question(asset))
            assertTrue(checkNotNull(question.keptAt) >= before)
            assertEquals("Test", question.keptByName)
            assertEquals(hand.id to toadie.id, kept(asset))
            assertEquals(hand.id, ownOwner())
            assertEquals(revision, admin.revision(asset))
            val line = admin.lastEvent(asset)
            assertEquals(AssetEventType.OWNER_KEPT, line.type)
            assertEquals(mapOf("owner" to hand.key, "toadieOwner" to toadie.key), line.params)
            assertEquals(adminId, line.userId)

            val events = admin.eventCount(asset)
            assertChanged(admin.keep(asset, pair))
            assertEquals(events, admin.eventCount(asset))
            assertEquals(question, admin.question(asset), "the first Keep stands")
        }
    }

    @Test
    fun `follow takes the hand-set owner away, moves the revision and says whom it followed, also on a kept pair`() =
        testApplication {
            val asked = asked()
            with(asked) {
                keep()
                val revision = admin.revision(asset)

                withAuditCapture { capture ->
                    assertDone(admin.follow(asset, pair))
                    val event = assertNotNull(
                        capture.awaitEvent {
                            it.message == "asset.owner_followed_toadie" && it.hasKeyValue("assetId", asset.toLong())
                        },
                    )
                    assertTrue(event.hasKeyValue("byUserId", adminId.toLong()))
                    assertTrue(event.hasKeyValue("toadieOwnerId", toadie.id.toLong()))
                }

                assertNull(ownOwner())
                assertNull(state())
                assertNull(kept(asset))
                assertEquals(revision + 1, admin.revision(asset))
                val line = admin.lastEvent(asset)
                assertEquals(AssetEventType.METADATA_CHANGED, line.type)
                assertEquals(mapOf("changed" to "owner", "owner.from" to hand.key, "followedToadie" to toadie.key), line.params)
                assertChanged(admin.follow(asset, pair), "there is no question any more")

                // Set by hand again, it is asked again: the Keep went with the Follow.
                admin.setOwner(asset, hand.id)
                assertEquals(OwnerQuestionState.OPEN, state())
                assertDone(admin.follow(asset, pair))
                assertNull(ownOwner(), "an open question can be followed too")
            }
        }

    @Test
    fun `an answer about owners that are no longer the question changes nothing`() = testApplication {
        val asked = asked()
        with(asked) {
            val other = admin.createOwner()
            val revision = admin.revision(asset)
            val events = admin.eventCount(asset)
            val stale = mapOf(
                "another hand-set owner" to OwnerQuestionAnswerRequest(other.id, toadie.id),
                "another owner of Toadie" to OwnerQuestionAnswerRequest(hand.id, other.id),
                "the two the other way round" to OwnerQuestionAnswerRequest(toadie.id, hand.id),
                "owners there are not" to OwnerQuestionAnswerRequest(UInt.MAX_VALUE, UInt.MAX_VALUE - 1u),
            )
            for ((what, seen) in stale) {
                assertChanged(admin.keep(asset, seen), "keep, $what")
                assertChanged(admin.follow(asset, seen), "follow, $what")
            }
            val column = admin.assetAt(db.id, "${db.name}.public.orders.total").id
            assertChanged(admin.keep(column, pair), "a column")
            assertChanged(admin.follow(column, pair), "a column")
            for (answer in listOf("keep", "follow")) {
                assertEquals(HttpStatusCode.NotFound, admin.answer(999_999_999u, answer, pair).status, answer)
            }
            assertEquals(revision, admin.revision(asset))
            assertEquals(events, admin.eventCount(asset))
            assertNull(kept(asset))
            assertEquals(hand.id, ownOwner())
        }
    }

    /** Every way a hand-set owner changes: what is done to the asset, and the owner it then has by hand. */
    private suspend fun ApplicationTestBuilder.waysToChange(asked: Asked, other: OwnerResponse): Map<String, suspend () -> UInt?> =
        with(asked) {
            val path = "${db.name}.public.orders"
            suspend fun HttpClient.bulk(request: AssetBulkMetadataRequest) =
                assertEquals(HttpStatusCode.OK, postJson("/api/v1/assets/metadata", request).status)

            suspend fun McpAgent.owner(key: String) {
                val answer = call("annotate_assets", mcpArgs("items" to listOf(mapOf("path" to path, "owner" to key))))
                assertTrue(!answer.isError, answer.message)
            }
            suspend fun suggestion(key: String): UInt {
                val agent = agent(adminId, IntegrationScope.WRITE)
                agent.owner(key)
                val page: SuggestionPage = admin.get("/api/v1/suggestions?clientId=${agent.clientId}").body()
                return page.items.single().id
            }
            mapOf(
                "an edit" to { admin.setOwner(asset, other.id).let { other.id } },
                "an edit that clears it" to { admin.setOwner(asset, null).let { null } },
                "a bulk edit" to { admin.bulk(AssetBulkMetadataRequest(listOf(asset), ownerId = other.id)).let { other.id } },
                "a bulk edit that clears it" to { admin.bulk(AssetBulkMetadataRequest(listOf(asset), clearOwner = true)).let { null } },
                "a trusted key" to { agent(adminId, IntegrationScope.TRUSTED).owner(other.key).let { other.id } },
                "a trusted key that clears it" to { agent(adminId, IntegrationScope.TRUSTED).owner("").let { null } },
                "approved suggestions" to {
                    val request = SuggestionApproveRequest(listOf(suggestion(other.key)))
                    assertEquals(HttpStatusCode.OK, admin.postJson("/api/v1/suggestions/approve", request).status)
                    other.id
                },
                "an approved clearing" to {
                    val request = SuggestionApproveRequest(listOf(suggestion("")))
                    assertEquals(HttpStatusCode.OK, admin.postJson("/api/v1/suggestions/approve", request).status)
                    null
                },
                "one suggestion approved with another owner" to {
                    val third = admin.createOwner()
                    val id = suggestion(third.key)
                    assertDone(admin.postJson("/api/v1/suggestions/$id/approve", SuggestionApproveOneRequest(ownerId = other.id)))
                    other.id
                },
            )
        }

    @Test
    fun `every change of the hand-set owner forgets the Keep, and changed back it asks again`() = testApplication {
        val asked = asked(extra = arrayOf("integration.enabled" to "true"))
        with(asked) {
            val other = admin.createOwner()
            for ((way, change) in waysToChange(asked, other)) {
                keep()
                assertEquals(hand.id to toadie.id, kept(asset), way)

                val now = change()

                assertEquals(now, ownOwner(), way)
                assertNull(kept(asset), way)
                assertEquals(if (now == null) null else OwnerQuestionState.OPEN, state(), way)
                admin.setOwner(asset, hand.id)
                assertEquals(OwnerQuestionState.OPEN, state(), "$way, and back")
            }
        }
    }

    @Test
    fun `a write that leaves the hand-set owner as it was keeps the Keep`() = testApplication {
        val asked = asked()
        with(asked) {
            keep()
            admin.annotateAsset(admin.assetDetail(asset).asset, description = "Orders")
            val bulk = AssetBulkMetadataRequest(listOf(asset), ownerId = hand.id)
            assertEquals(HttpStatusCode.OK, admin.postJson("/api/v1/assets/metadata", bulk).status)
            val origin = AssetBulkMetadataRequest(listOf(asset), origin = DataOrigin.CALCULATED)
            assertEquals(HttpStatusCode.OK, admin.postJson("/api/v1/assets/metadata", origin).status)

            assertEquals(hand.id to toadie.id, kept(asset))
            assertEquals(OwnerQuestionState.KEPT, state())
        }
    }

    @Test
    fun `Toadie naming another owner asks a new question, the old Keep speaks again when it returns, a new one replaces it`() =
        testApplication {
            val asked = asked()
            with(asked) {
                with(fixture) {
                    val retail = team("retail")
                    val moved = store.copy(teams = listOf(retail.identifier))
                    toadieSays(payments, retail, store)
                    val sold = admin.tiedOwner(retail)
                    keep()
                    val first = admin.question(asset)

                    toadieSays(payments, retail, moved)

                    assertEquals(OwnerQuestionState.OPEN, state(), "another owner of Toadie")
                    assertEquals(hand.id to toadie.id, kept(asset), "the Keep stays and says nothing")
                    assertChanged(admin.keep(asset, pair), "the pair of before")

                    toadieSays(payments, retail, store)
                    assertEquals(first, admin.question(asset), "it speaks again, no new question")
                    assertEquals(OwnerQuestionState.KEPT, state())

                    toadieSays(payments, retail, moved)
                    assertDone(admin.keep(asset, OwnerQuestionAnswerRequest(hand.id, sold.id)))
                    assertEquals(hand.id to sold.id, kept(asset))
                    assertEquals(OwnerQuestionState.KEPT, state())
                    toadieSays(payments, retail, store)
                    assertEquals(OwnerQuestionState.OPEN, state(), "one Keep for an asset: the first one is gone")
                }
            }
        }

    @Test
    fun `a tie that moved to another owner asks a new question, and a renamed team changes nothing`() = testApplication {
        val asked = asked()
        with(asked) {
            with(fixture) {
                keep()
                val first = admin.question(asset)

                toadieSays(payments.copy(title = "Money $tag"), store)
                assertEquals(first, admin.question(asset), "renamed")
                assertEquals(OwnerQuestionState.KEPT, state())

                assertDone(admin.delete("/api/v1/owners/${toadie.id}/toadie-team"))
                val other = admin.tiedOwner(payments)

                assertEquals(OwnerQuestionState.OPEN, state())
                assertEquals(hand.id to toadie.id, kept(asset))
                assertChanged(admin.follow(asset, pair))
                assertDone(admin.follow(asset, OwnerQuestionAnswerRequest(hand.id, other.id)))
            }
        }
    }

    @Test
    fun `while Toadie gives no owner the Keep stays and says nothing, and speaks again with the pair`() = testApplication {
        val asked = asked()
        with(asked) {
            with(fixture) {
                keep()
                val first = admin.question(asset)
                var reference = reference
                suspend fun silent(what: String, restore: suspend () -> Unit) {
                    assertNull(state(), what)
                    assertEquals(hand.id to toadie.id, kept(asset), what)
                    assertChanged(admin.keep(asset, pair), "keep, $what")
                    assertChanged(admin.follow(asset, pair), "follow, $what")
                    restore()
                    assertEquals(first, admin.question(asset), "$what, and back")
                    assertEquals(OwnerQuestionState.KEPT, state(), "$what, and back")
                }

                assertDone(admin.delete("/api/v1/owners/${toadie.id}/toadie-team"))
                silent("untied") {
                    val team = OwnerTeamRequest(payments.identifier)
                    assertDone(admin.putJson("/api/v1/owners/${toadie.id}/toadie-team", team))
                }

                assertDone(admin.delete("/api/v1/toadie-references/$reference"))
                silent("the reference removed") { reference = admin.say(asset, store).id }

                toadieSays(payments)
                silent("the entity gone") { toadieSays(payments, store) }

                val retail = team("retail")
                toadieSays(payments, retail, store.copy(teams = listOf(payments.identifier, retail.identifier)))
                silent("several teams") { toadieSays(payments, retail, store) }

                ScheduledCopyDatabase.sql("UPDATE toadie_connection SET enabled = FALSE")
                silent("the connection off") { ScheduledCopyDatabase.sql("UPDATE toadie_connection SET enabled = TRUE") }

                ScheduledCopyDatabase.sql(
                    "UPDATE owners SET toadie_team_id = NULL, toadie_team_last_id = ${payments.id}, " +
                        "toadie_team_last_identifier = '${payments.identifier}', toadie_team_last_title = '' WHERE id = ${toadie.id}",
                )
                silent("the tie set aside") {
                    ScheduledCopyDatabase.sql(
                        "UPDATE owners SET toadie_team_id = ${payments.id}, toadie_team_last_id = NULL, " +
                            "toadie_team_last_identifier = NULL, toadie_team_last_title = NULL WHERE id = ${toadie.id}",
                    )
                }
            }
        }
    }

    @Test
    fun `deleting the owner Toadie gave takes the Keeps about it without a history line, the hand-set one cannot be deleted`() =
        testApplication {
            val asked = asked()
            with(asked) {
                keep()
                val events = admin.eventCount(asset)
                assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/owners/${hand.id}").status, "an asset has it")
                assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/owners/${toadie.id}").status, "it is tied")
                assertEquals(hand.id to toadie.id, kept(asset), "a refused removal takes nothing")

                assertDone(admin.delete("/api/v1/owners/${toadie.id}/toadie-team"))
                assertDone(admin.delete("/api/v1/owners/${toadie.id}"))

                assertNull(kept(asset))
                assertNull(state())
                assertEquals(events, admin.eventCount(asset))
            }
        }

    @Test
    fun `deleting the database takes its Keeps with it and no other's`() = testApplication {
        val asked = asked()
        val other = askedAgain()
        asked.keep()
        other.keep()

        assertDone(asked.admin.delete("/api/v1/databases/${asked.db.id}"))

        assertNull(kept(asked.asset))
        assertEquals(other.hand.id to other.toadie.id, kept(other.asset))
        assertEquals(emptyList(), asked.admin.questions("databaseId=${asked.db.id}").items)
        assertEquals(emptyList(), asked.admin.questions("state=KEPT&databaseId=${asked.db.id}").items)
    }

    @Test
    fun `an import that loses the table and finds it again leaves the question kept as it was`() = testApplication {
        val asked = asked()
        with(asked) {
            keep()
            val first = checkNotNull(admin.question(asset))

            admin.importSchemas(db.id, schema("public", CUSTOMERS_TABLE))

            assertEquals(AssetState.REMOVED, admin.assetDetail(asset).asset.state)
            assertEquals(first, admin.question(asset), "gone from its database")
            assertEquals(hand.id to toadie.id, kept(asset))

            admin.importSchemas(db.id, shopSchema())

            assertEquals(AssetState.ACTIVE, admin.assetDetail(asset).asset.state, "the same asset is back")
            assertEquals(first, admin.question(asset))
            assertEquals(OwnerQuestionState.KEPT, state())
        }
    }

    @Test
    fun `a question in a damaged database is in no list and takes no answer, and the Keep speaks again after the repair`() =
        testApplication {
            val asked = asked()
            with(asked) {
                val open = admin.assetAt(db.id, "${db.name}.public.customers").id
                admin.setOwner(open, hand.id)
                with(fixture) { admin.say(open, store) }
                keep()
                val first = admin.question(asset)
                suspend fun totals() = OwnerQuestionState.entries.map { state ->
                    val page = admin.questions("state=$state&databaseId=${db.id}")
                    page.total to page.items.map { it.id }
                }
                val sound = listOf(1L to listOf(open), 1L to listOf(asset))
                assertEquals(sound, totals())

                DamagedRows.forget()
                try {
                    ScheduledCopyDatabase.sql("UPDATE databases SET engine = 'NOT_OURS' WHERE id = ${db.id}")
                    assertEquals(List(2) { 0L to emptyList<UInt>() }, totals())
                    for (id in listOf(asset, open)) {
                        assertEquals(HttpStatusCode.NotFound, admin.keep(id, pair).status, "keep $id")
                        assertEquals(HttpStatusCode.NotFound, admin.follow(id, pair).status, "follow $id")
                    }
                } finally {
                    ScheduledCopyDatabase.sql("UPDATE databases SET engine = 'POSTGRESQL' WHERE id = ${db.id}")
                    DamagedRows.forget()
                }

                assertEquals(sound, totals())
                assertEquals(first, admin.question(asset))
                assertEquals(OwnerQuestionState.KEPT, state())
                assertEquals(hand.id, ownOwner(), "nothing was answered meanwhile")
            }
        }

    @Test
    fun `the list is every asset with a question by path, open or kept, a page at a time`() = testApplication {
        val asked = asked()
        val elsewhere = askedAgain()
        with(asked) {
            with(fixture) {
                val root = admin.assetAt(db.id, db.name).id
                val schema = admin.assetAt(db.id, "${db.name}.public").id
                val customers = admin.assetAt(db.id, "${db.name}.public.customers").id
                for (id in listOf(schema, customers, root)) {
                    admin.setOwner(id, hand.id)
                    admin.say(id, store)
                }
                // The path order of the catalog's lists: what has no schema and no table comes by name, `public` before `shop-…`.
                val inOrder = listOf(schema, root, customers, asset)

                val all = admin.questions("databaseId=${db.id}")
                assertEquals(inOrder, all.items.map { it.id }, "by path")
                assertEquals(listOf(1, 20, 4), listOf(all.page, all.pageSize, all.total.toInt()))
                val kinds = all.items.map { it.kind }
                assertEquals(listOf(AssetKind.SCHEMA, AssetKind.DATABASE, AssetKind.TABLE, AssetKind.TABLE), kinds, "not one kind only")
                val first = admin.questions("databaseId=${db.id}&pageSize=3&page=1")
                val second = admin.questions("databaseId=${db.id}&pageSize=3&page=2")
                assertEquals(inOrder.take(3) to inOrder.drop(3), first.items.map { it.id } to second.items.map { it.id })
                assertEquals(listOf(4L, 4L), listOf(first.total, second.total))
                assertEquals(emptyList(), admin.questions("databaseId=${db.id}&page=9").items)
                val anywhere = admin.questions("pageSize=100").items.map { it.id }
                assertTrue(anywhere.containsAll(inOrder + elsewhere.asset), "$anywhere")
                assertEquals(all.items, admin.questions("databaseId=${db.id}&state=OPEN").items, "OPEN is the default")
                assertEquals(all.items, admin.questions("databaseId=${db.id}&state=").items, "a blank value is absent")

                assertDone(admin.keep(customers, pair))
                assertEquals(inOrder - customers, admin.questions("databaseId=${db.id}").items.map { it.id })
                val keptList = admin.questions("databaseId=${db.id}&state=KEPT")
                assertEquals(listOf(customers), keptList.items.map { it.id })
                assertEquals(1L, keptList.total)

                // The field, on the asset by itself, in the lists of questions and in the list of assets.
                val keptQuestion = checkNotNull(admin.question(customers))
                assertEquals(OwnerQuestionState.KEPT, keptQuestion.state)
                assertEquals("Test", keptQuestion.keptByName)
                assertNotNull(keptQuestion.keptAt)
                assertEquals(listOf(keptQuestion), keptList.items.map { it.ownerQuestion })
                val openQuestion = OwnerQuestion(OwnerQuestionState.OPEN, null, null)
                assertEquals(List(3) { openQuestion }, admin.questions("databaseId=${db.id}").items.map { it.ownerQuestion })
                val tables = admin.assetsByPath(db.id).values.associate { it.id to it.ownerQuestion }
                val without = admin.assetAt(db.id, "${db.name}.public.order_totals").id
                val column = admin.assetAt(db.id, "${db.name}.public.orders.total").id
                val expected = mapOf(
                    root to openQuestion, schema to openQuestion, asset to openQuestion, customers to keptQuestion,
                    without to null, column to null,
                )
                assertEquals(expected, expected.keys.associateWith { tables.getValue(it) }, "GET /assets")
                assertNull(admin.question(without))

                ScheduledCopyDatabase.sql("UPDATE assets SET state = 'REMOVED' WHERE id = $asset")
                val removed = admin.questions("databaseId=${db.id}").items.single { it.id == asset }
                assertEquals(AssetState.REMOVED, removed.state, "what is gone from its database keeps its question")
            }
        }
    }

    @Test
    fun `the list refuses what it does not know`() = testApplication {
        val asked = asked()
        val bad = listOf(
            "page=0", "pageSize=101", "sort=name", "sort=path", "state=NOPE", "state=OPEN&state=KEPT", "databaseId=x",
            "databaseId=-1", "databaseId=1&databaseId=2",
        )
        for (query in bad) {
            assertEquals(HttpStatusCode.BadRequest, asked.admin.get("/api/v1/owner-questions?$query").status, query)
        }
    }

    @Test
    fun `anybody who is signed in may answer, nobody without a token and no key`() = testApplication {
        val asked = asked(extra = arrayOf("integration.enabled" to "true"))
        with(asked) {
            val paths = listOf("keep", "follow").map { "/api/v1/assets/$asset/owner-question/$it" }
            val key = fixture.app.attributes[IntegrationClientServiceKey]
                .create("agent-${fixture.tag}", adminId, KeyAccess.toEverything(IntegrationScope.TRUSTED))
            val nobody = jsonClient()
            for (path in paths) {
                // 401 before the body is looked at.
                val garbage = nobody.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody("{")
                }
                assertEquals(HttpStatusCode.Unauthorized, garbage.status, path)
                val byKey = nobody.post(path) {
                    bearerAuth(key.apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.Unauthorized, byKey.status, path)
                for (body in listOf("{", "{}", """{"ownerId": ${hand.id}}""", """{"ownerId": -1, "toadieOwnerId": 1}""")) {
                    val response = admin.post(path) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$path $body")
                }
            }
            assertEquals(HttpStatusCode.Unauthorized, nobody.get("/api/v1/owner-questions?page=0").status)
            assertEquals(HttpStatusCode.Unauthorized, nobody.get("/api/v1/owner-questions") { bearerAuth(key.apiKey) }.status)

            val email = uniqueEmail("owner-question-person")
            UserService(ScheduledCopyDatabase.database).create(
                User(name = "Person", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.USER, language = "en"),
            )
            val person = authedClient(email, "pw")
            assertDone(person.keep(asset, pair))
            assertEquals("Person", admin.question(asset)?.keptByName)
            assertEquals(listOf(asset), person.questions("state=KEPT&databaseId=${db.id}").items.map { it.id })
            assertDone(person.follow(asset, pair))
        }
    }

    @Test
    fun `no tool of a key says anything of a question, open or kept`() = testApplication {
        val asked = asked(extra = arrayOf("integration.enabled" to "true"))
        with(asked) {
            val path = "${db.name}.public.orders"
            val agent = agent(adminId, IntegrationScope.TRUSTED)
            suspend fun answers() = listOf(
                agent.answer("get_asset", mcpArgs("path" to path)),
                agent.answer("get_asset", mcpArgs("path" to "${db.name}.public")),
                agent.answer("search_assets", mcpArgs("within" to db.name)),
                agent.answer("run_query", mcpArgs("query" to "MATCH (t:Table) WHERE t.database = '${db.name}' RETURN t")),
            )
            assertEquals(OwnerQuestionState.OPEN, state())
            val open = answers()

            keep()

            assertEquals(OwnerQuestionState.KEPT, state())
            val kept = answers()
            assertEquals(open, kept, "a Keep changes nothing that a key reads")
            for (answer in open + kept) {
                assertContains(answer, toadie.key, message = "the answer is about the asset that has the question")
                for (hidden in listOf("question", "keptAt", "keptBy", "KEPT")) {
                    assertFalse(hidden in answer, "$hidden: $answer")
                }
            }
        }
    }

    @Test
    fun `an answer about a busy database is refused and changes nothing`() = testApplication {
        val asked = asked()
        with(asked) {
            val revision = admin.revision(asset)
            val events = admin.eventCount(asset)
            val holder = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    val answers = listOf("keep", "follow").map { async(Dispatchers.IO) { it to admin.answer(asset, it, pair) } }
                    awaitBlockedBy(holder.pid)
                    for ((answer, response) in answers.awaitAll()) {
                        assertEquals(HttpStatusCode.Conflict, response.status, "$answer: ${response.bodyAsText()}")
                        val problem = response.body<ProblemDetail>()
                        assertEquals("urn:hypatia:database-busy", problem.type, answer)
                        assertEquals(listOf(db.name), problem.databases, answer)
                    }
                }
            } finally {
                holder.release()
            }
            assertEquals(revision, admin.revision(asset))
            assertEquals(events, admin.eventCount(asset))
            assertNull(kept(asset))
        }
    }

    /**
     * [answer] while another transaction holds [lock]; once the answer waits for it, [meanwhile] runs in that transaction, which
     * then commits.
     */
    private suspend fun whileHeld(
        lock: String,
        meanwhile: (java.sql.Statement) -> Unit,
        answer: suspend () -> HttpResponse,
    ): HttpResponse {
        val holder = holdLocks(lock, url = ScheduledCopyDatabase.jdbcUrl)
        try {
            return coroutineScope {
                val answered = async(Dispatchers.IO) { answer() }
                awaitBlockedBy(holder.pid)
                withContext(Dispatchers.IO) {
                    holder.connection.createStatement().use(meanwhile)
                    holder.connection.commit()
                }
                answered.await()
            }
        } finally {
            holder.release()
        }
    }

    /**
     * As a publish of Toadie holds owners, `FOR NO KEY UPDATE` in id order: while the answer waits for the lower one it holds no
     * other, which the publish can then take. Shared in two steps, one of the two orders would hold the higher one here.
     */
    @Test
    fun `an answer shares both owners in one statement, so a publish never meets it holding one and wanting another`() =
        testApplication {
            with(fixture) { readingToadie() }
            for (toadieFirst in listOf(false, true)) {
                for (answer in listOf("keep", "follow")) {
                    val asked = askedAgain(toadieFirst)
                    with(asked) {
                        val (lower, higher) = listOf(hand.id, toadie.id).sorted()
                        assertEquals(toadieFirst, lower == toadie.id)

                        val response = whileHeld(
                            "SELECT id FROM owners WHERE id = $lower FOR NO KEY UPDATE",
                            { it.execute("SELECT id FROM owners WHERE id = $higher FOR NO KEY UPDATE NOWAIT") },
                        ) { admin.answer(asset, answer, pair) }

                        assertDone(response)
                    }
                }
            }
        }

    @Test
    fun `an answer is judged against what is there once it has its locks`() = testApplication {
        with(fixture) { readingToadie() }
        for (answer in listOf("keep", "follow")) {
            val untied = askedAgain()
            val response = whileHeld(
                "SELECT id FROM owners WHERE id = ${untied.toadie.id} FOR NO KEY UPDATE",
                { it.execute("UPDATE owners SET toadie_team_id = NULL WHERE id = ${untied.toadie.id}") },
            ) { untied.admin.answer(untied.asset, answer, untied.pair) }
            assertChanged(response, "$answer, untied meanwhile")
            assertNull(kept(untied.asset))
            assertEquals(untied.hand.id, untied.ownOwner(), answer)

            val edited = askedAgain()
            val other = edited.admin.createOwner()
            val late = whileHeld(
                "SELECT id FROM assets WHERE id = ${edited.asset} FOR NO KEY UPDATE",
                { it.execute("UPDATE assets SET owner_id = ${other.id} WHERE id = ${edited.asset}") },
            ) { edited.admin.answer(edited.asset, answer, edited.pair) }
            assertChanged(late, "$answer, edited meanwhile")
            assertNull(kept(edited.asset))
            assertEquals(other.id, edited.ownOwner(), answer)
        }
    }

    @Test
    fun `of two keeps at once one is kept and the other is told that the question changed`() = testApplication {
        val asked = asked()
        with(asked) {
            val events = admin.eventCount(asset)
            val holder = holdLocks("SELECT id FROM assets WHERE id = $asset FOR NO KEY UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    val answers = List(2) { async(Dispatchers.IO) { admin.keep(asset, pair) } }
                    awaitBlockedBy(holder.pid)
                    withContext(Dispatchers.IO) { holder.connection.commit() }
                    val statuses = answers.awaitAll().map { it.status }.sortedBy { it.value }
                    assertEquals(listOf(HttpStatusCode.NoContent, HttpStatusCode.Conflict), statuses)
                }
            } finally {
                holder.release()
            }
            assertEquals(events + 1, admin.eventCount(asset))
            assertEquals(OwnerQuestionState.KEPT, admin.question(asset)?.state)
            assertContains(admin.lastEvent(asset).params.keys, "toadieOwner")
        }
    }
}
