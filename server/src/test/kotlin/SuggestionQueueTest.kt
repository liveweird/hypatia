package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestOutcome
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestedOriginNote
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionService
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What an agent may put in the queue: one pending row per fact, nothing stored for what is already known, the cap, and that the
 * catalog does not notice any of it. The service is called directly; its route and its tool come with later steps.
 */
class SuggestionQueueTest {
    private class Row(
        val id: UInt,
        val assetId: UInt,
        val assetPath: String,
        val kind: SuggestionKind,
        val action: SuggestionAction,
        val subject: String,
        val text: String?,
        val origin: DataOrigin?,
        val classificationId: UInt?,
        val baseHash: String?,
        val status: String,
        val suggestedBy: UInt,
    )

    private class Key(val clientId: UInt, val serviceUserId: UInt)

    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String) = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun column(path: String) = asset(path).id
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private suspend fun key(block: suspend (Key) -> Unit) {
        val owner = TestUsers.seed(uniqueEmail("queue-owner"), "pw", role = UserRole.ADMIN)
        val created = TestIntegrationClients.service.create("queue-${UUID.randomUUID().toString().take(8)}", owner, IntegrationScope.WRITE)
        try {
            block(Key(created.id, created.serviceUserId))
        } finally {
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    private suspend fun SuggestionService.suggest(key: Key, vararg facts: SuggestedFact): SuggestOutcome =
        suggest(key.clientId, key.serviceUserId, facts.toList(), Reach.EVERYTHING)

    private suspend fun rows(key: Key): List<Row> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT * FROM suggestions WHERE client_id = ").bind(key.clientId).sql(" ORDER BY id").rows {
            Row(
                id = it.id("id"),
                assetId = it.id("asset_id"),
                assetPath = it.text("asset_path"),
                kind = SuggestionKind.valueOf(it.text("kind")),
                action = SuggestionAction.valueOf(it.text("action")),
                subject = it.text("subject"),
                text = it.textOrNull("text_value"),
                origin = it.textOrNull("origin")?.let(DataOrigin::valueOf),
                classificationId = it.idOrNull("classification_id"),
                baseHash = it.textOrNull("base_hash"),
                status = it.text("status"),
                suggestedBy = it.id("suggested_by"),
            )
        }
    }

    private fun md5(text: String) = MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** A row as nothing in the application would write it, to see what the table itself refuses. */
    private suspend fun insertRaw(key: Key, assetId: UInt, subject: String, status: String, decidedAt: Long?, decidedBy: UInt?) =
        suspendTransaction(sharedDatabaseForTests()) {
            val sql = SqlText("INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, status, " +
                "created_at, decided_at, decided_by) VALUES (").bind(key.clientId).sql(", ").bind(key.serviceUserId).sql(", ")
                .bind(assetId).sql(", 'p', 'DESCRIPTION', 'SET', ").bind(subject).sql(", ").bind(status).sql(", 1, ")
            (decidedAt?.let { sql.bind(it) } ?: sql.sql("NULL")).sql(", ")
            (decidedBy?.let { sql.bind(it) } ?: sql.sql("NULL")).sql(")").execute()
        }

    private suspend fun assertRefusedBy(constraint: String, block: suspend () -> Unit) {
        val failure = assertFailsWith<Exception> { block() }
        val chain = generateSequence<Throwable>(failure) { it.cause }
        assertTrue(chain.any { constraint in it.message.orEmpty() }, "expected $constraint: $failure")
    }

    private fun SuggestOutcome.counts() = listOf(suggested, unchanged, withdrawn)

    @Test
    fun `every fact of a call is one pending row, with where the asset was and the hash of what it would replace`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val name = shop.column("customers.name")
                val classification = shop.admin.addClassification()
                shop.admin.annotateAsset(
                    shop.admin.assetAt(shop.database.id, "${shop.database.name}.public.customers.name"),
                    description = "Zażółć gęślą jaźń",
                )

                val outcome = TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email, "  The address people sign in with  "),
                    SuggestedOrigin(email, DataOrigin.API_IMPORT),
                    SuggestedOriginNote(email, "From the signup form"),
                    SuggestedClassification(email, classification.id, add = true),
                    SuggestedDescription(name, "The full name"),
                )

                assertEquals(SuggestOutcome(5, 0, 0, 5, 2_000), outcome)
                val stored = rows(key).associateBy { it.subject to it.assetId }
                assertEquals(5, stored.size)
                val description = stored.getValue("description" to email)
                assertEquals(SuggestionKind.DESCRIPTION, description.kind)
                assertEquals(SuggestionAction.SET, description.action)
                assertEquals("The address people sign in with", description.text)
                assertEquals("${shop.database.name}.public.customers.email", description.assetPath)
                assertEquals("PENDING", description.status)
                assertEquals(key.serviceUserId, description.suggestedBy)
                assertEquals(md5(""), description.baseHash)
                assertEquals(DataOrigin.API_IMPORT, stored.getValue("origin" to email).origin)
                assertEquals(md5(""), stored.getValue("origin" to email).baseHash)
                assertEquals("From the signup form", stored.getValue("originNote" to email).text)
                val classified = stored.getValue("classification:${classification.id}" to email)
                assertEquals(SuggestionKind.CLASSIFICATION, classified.kind)
                assertEquals(SuggestionAction.ADD, classified.action)
                assertEquals(classification.id, classified.classificationId)
                assertNull(classified.baseHash)
                // PostgreSQL's md5 of a text with accents and the Kotlin one of its UTF-8 bytes are the same hash.
                assertEquals(md5("Zażółć gęślą jaźń"), stored.getValue("description" to name).baseHash)
            }
        }
    }

    @Test
    fun `an identical repeat stores nothing and a correction replaces the row under a new id`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "First wording"))
                val first = rows(key).single()

                val repeat = TestSuggestions.service.suggest(key, SuggestedDescription(email, "First wording"))
                assertEquals(listOf(0, 0, 0), repeat.counts())
                assertEquals(1, repeat.alreadyWaiting)
                assertEquals(listOf(first.id), rows(key).map { it.id })

                val correction = TestSuggestions.service.suggest(key, SuggestedDescription(email, "Better wording"))
                assertEquals(SuggestOutcome(1, 0, 0, 1, 2_000), correction)
                val now = rows(key).single()
                assertNotEquals(first.id, now.id)
                assertEquals("Better wording", now.text)
                assertEquals("PENDING", now.status)
            }
        }
    }

    @Test
    fun `what the catalog already says stores nothing and takes the key's own pending row back`() = testApplication {
        shop { shop ->
            key { key ->
                val path = "${shop.database.name}.public.customers.email"
                val email = shop.column("customers.email")
                val known = shop.admin.addClassification()
                val other = shop.admin.addClassification()
                shop.admin.annotateAsset(
                    shop.admin.assetAt(shop.database.id, path),
                    description = "Known text",
                    origin = DataOrigin.MANUAL_INPUT,
                    classificationIds = listOf(known.id),
                )

                val nothingNew = TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email, "Known text"),
                    SuggestedOrigin(email, DataOrigin.MANUAL_INPUT),
                    SuggestedOriginNote(email, null),
                    SuggestedClassification(email, known.id, add = true),
                    SuggestedClassification(email, other.id, add = false),
                )
                assertEquals(listOf(0, 5, 0), nothingNew.counts())
                assertTrue(rows(key).isEmpty())

                TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email, "Newer text"),
                    SuggestedClassification(email, other.id, add = true),
                )
                assertEquals(2, rows(key).size)
                shop.admin.annotateAsset(
                    shop.admin.assetAt(shop.database.id, path),
                    description = "Newer text",
                    origin = DataOrigin.MANUAL_INPUT,
                    classificationIds = listOf(known.id, other.id),
                )

                val taken = TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email, "Newer text"),
                    SuggestedClassification(email, other.id, add = true),
                )
                assertEquals(SuggestOutcome(0, 0, 2, 0, 2_000), taken)
                assertTrue(rows(key).isEmpty())
            }
        }
    }

    @Test
    fun `a blank text proposes to clear the field, and a text is judged as when typed by hand`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val name = shop.column("customers.name")
                shop.admin.annotateAsset(shop.asset("customers.name"), description = "To go")

                val outcome = TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(name, "   "),
                    SuggestedDescription(email, ""),
                    SuggestedOrigin(name, null),
                )

                assertEquals(listOf(1, 2, 0), outcome.counts())
                val cleared = rows(key).single()
                assertEquals(SuggestionAction.CLEAR, cleared.action)
                assertNull(cleared.text)
                assertEquals(name, cleared.assetId)
                assertEquals(md5("To go"), cleared.baseHash)

                val secret = "personal-text-${UUID.randomUUID()}"
                val tooLong = assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(key, SuggestedDescription(email, secret + "x".repeat(10_000)))
                }
                assertFalse(secret in tooLong.message.orEmpty())
                val control = assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(key, SuggestedOriginNote(email, "$secret\u0000"))
                }
                assertFalse(secret in control.message.orEmpty())
                assertEquals(1, rows(key).size)
            }
        }
    }

    @Test
    fun `a text with half of a character is a 400 that names the field and not the text`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val half = "visible-text-\uD83D"

                val description = assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(key, SuggestedDescription(email, half))
                }
                val note = assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(key, SuggestedOriginNote(email, "\uDE00 $half"))
                }

                assertTrue("description" in description.message.orEmpty())
                assertTrue("originNote" in note.message.orEmpty())
                assertFalse("visible-text" in description.message.orEmpty() + note.message.orEmpty())
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "whole \uD83D\uDE00 emoji"))
                assertEquals("whole \uD83D\uDE00 emoji", rows(key).single().text)
                // PostgreSQL's md5 of what is stored is the one a repeat is compared with: nothing was lost on the way in.
                assertEquals(
                    1,
                    TestSuggestions.service.suggest(key, SuggestedDescription(email, "whole \uD83D\uDE00 emoji")).alreadyWaiting,
                )
            }
        }
    }

    @Test
    fun `two keys can have the same fact pending, each its own row`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val email = shop.column("customers.email")
                    TestSuggestions.service.suggest(first, SuggestedDescription(email, "Same words"))
                    TestSuggestions.service.suggest(second, SuggestedDescription(email, "Same words"))

                    assertEquals(first.serviceUserId, rows(first).single().suggestedBy)
                    assertEquals(second.serviceUserId, rows(second).single().suggestedBy)
                    val correction = TestSuggestions.service.suggest(first, SuggestedDescription(email, "Other words"))
                    assertEquals(1, correction.pending)
                    assertEquals("Same words", rows(second).single().text)
                }
            }
        }
    }

    @Test
    fun `two facts about one thing in one call are one fact and the later one wins`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val classification = shop.admin.addClassification()

                val outcome = TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email, "Draft"),
                    SuggestedClassification(email, classification.id, add = false),
                    SuggestedDescription(email, "Final"),
                    SuggestedClassification(email, classification.id, add = true),
                )

                assertEquals(listOf(2, 0, 0), outcome.counts())
                val stored = rows(key).associateBy { it.kind }
                assertEquals("Final", stored.getValue(SuggestionKind.DESCRIPTION).text)
                assertEquals(SuggestionAction.ADD, stored.getValue(SuggestionKind.CLASSIFICATION).action)
            }
        }
    }

    @Test
    fun `the cap refuses the whole call that would pass it, and a replacement or a withdrawal makes room`() = testApplication {
        shop { shop ->
            key { key ->
                val capped = TestSuggestions.withCap(3)
                val columns = listOf("customers.email", "customers.name", "orders.total", "orders.customer_id").map { shop.column(it) }

                val full = capped.suggest(
                    key,
                    SuggestedDescription(columns[0], "a"),
                    SuggestedDescription(columns[1], "b"),
                    SuggestedDescription(columns[2], "c"),
                )
                assertEquals(SuggestOutcome(3, 0, 0, 3, 3), full)

                val refused = assertFailsWith<ConflictException> {
                    capped.suggest(key, SuggestedDescription(columns[0], "changed"), SuggestedDescription(columns[3], "d"))
                }
                assertFalse("changed" in refused.message.orEmpty())
                assertEquals(listOf("a", "b", "c"), rows(key).map { it.text })

                val replaced = capped.suggest(key, SuggestedDescription(columns[0], "changed"))
                assertEquals(SuggestOutcome(1, 0, 0, 3, 3), replaced)

                shop.admin.annotateAsset(shop.asset("customers.name"), description = "b")
                val swapped = capped.suggest(key, SuggestedDescription(columns[1], "b"), SuggestedDescription(columns[3], "d"))
                assertEquals(SuggestOutcome(1, 0, 1, 3, 3), swapped)
                assertEquals(setOf(columns[0], columns[2], columns[3]), rows(key).map { it.assetId }.toSet())

                key { other -> assertEquals(1, capped.suggest(other, SuggestedDescription(columns[0], "elsewhere")).pending) }
            }
        }
    }

    @Test
    fun `calls of one key that run at once cannot pass the cap between them`() = testApplication {
        shop { shop ->
            key { key ->
                val capped = TestSuggestions.withCap(3)
                val columns = listOf("customers.email", "customers.name", "customers.id", "orders.total", "orders.customer_id", "orders.id")
                    .map { shop.column(it) }

                val outcomes = coroutineScope {
                    columns.map { column ->
                        async(Dispatchers.IO) { runCatching { capped.suggest(key, SuggestedDescription(column, "from $column")) } }
                    }.awaitAll()
                }

                assertEquals(3, outcomes.count { it.isSuccess })
                assertTrue(outcomes.filter { it.isFailure }.all { it.exceptionOrNull() is ConflictException })
                assertEquals(3, rows(key).size)
            }
        }
    }

    @Test
    fun `an asset that is unknown, removed or deleted is a 404 and nothing of the call is stored`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val remaining = shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE))
                shop.admin.importSchemas(shop.database.id, remaining, complete = true)
                val view = shop.admin.assetAt(shop.database.id, "${shop.database.name}.public.order_totals", AssetState.REMOVED).id

                assertFailsWith<NotFoundException> {
                    TestSuggestions.service.suggest(key, SuggestedDescription(email, "kept?"), SuggestedDescription(view, "gone"))
                }
                assertFailsWith<NotFoundException> {
                    TestSuggestions.service.suggest(
                        key,
                        SuggestedDescription(email, "kept?"),
                        SuggestedDescription(2_000_000_000u, "unknown"),
                    )
                }
                assertTrue(rows(key).isEmpty())

                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)
                assertFailsWith<NotFoundException> { TestSuggestions.service.suggest(key, SuggestedDescription(email, "too late")) }
                assertTrue(rows(key).isEmpty())
            }
        }
    }

    @Test
    fun `a classification that is unknown or deleted is a 400`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val gone = shop.admin.addClassification()
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${gone.id}").status)

                assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(
                        key,
                        SuggestedDescription(email, "x"),
                        SuggestedClassification(email, gone.id, add = true),
                    )
                }
                assertFailsWith<BadRequestException> {
                    TestSuggestions.service.suggest(key, SuggestedClassification(email, 2_000_000_000u, add = false))
                }
                assertTrue(rows(key).isEmpty())
            }
        }
    }

    @Test
    fun `the asset's detail, revision and history do not notice a suggestion`() = testApplication {
        shop { shop ->
            key { key ->
                val path = "${shop.database.name}.public.customers.email"
                val email = shop.admin.assetAt(shop.database.id, path)
                val classification = shop.admin.addClassification()
                shop.admin.annotateAsset(email, description = "Typed by a person")
                val before = shop.admin.assetDetail(email.id)
                val eventsBefore = shop.admin.assetEvents(email.id).map { it.id }

                TestSuggestions.service.suggest(
                    key,
                    SuggestedDescription(email.id, "Proposed by an agent"),
                    SuggestedOrigin(email.id, DataOrigin.CALCULATED),
                    SuggestedOriginNote(email.id, "A note"),
                    SuggestedClassification(email.id, classification.id, add = true),
                )

                val after = shop.admin.assetDetail(email.id)
                assertEquals(before, after)
                assertEquals("Typed by a person", after.asset.description)
                assertEquals(before.asset.revision, after.asset.revision)
                assertEquals(eventsBefore, shop.admin.assetEvents(email.id).map { it.id })
                assertEquals(4, rows(key).size)
            }
        }
    }

    @Test
    fun `the table refuses a second pending row for a fact, a decision without a time or a decider, and a self-decision`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val email = shop.column("customers.email")
                    val person = TestUsers.seed(uniqueEmail("queue-decider"), "pw", role = UserRole.USER)

                    insertRaw(key, email, "description", "PENDING", decidedAt = null, decidedBy = null)
                    assertRefusedBy("uq_suggestions_pending_fact") {
                        insertRaw(key, email, "description", "PENDING", decidedAt = null, decidedBy = null)
                    }
                    // A decided row is history: it does not hold the place of a pending one, and a second one is fine.
                    insertRaw(key, email, "description", "REJECTED", decidedAt = 2, decidedBy = person)
                    insertRaw(key, email, "description", "REJECTED", decidedAt = 3, decidedBy = person)

                    assertRefusedBy("ck_suggestions_decided") { insertRaw(key, email, "originNote", "APPROVED", null, null) }
                    assertRefusedBy("ck_suggestions_decided") { insertRaw(key, email, "originNote", "PENDING", 2, null) }
                    assertRefusedBy("ck_suggestions_decider") { insertRaw(key, email, "origin", "APPROVED", 2, key.serviceUserId) }
                    assertRefusedBy("ck_suggestions_decider_present") { insertRaw(key, email, "origin", "APPROVED", 2, null) }
                    assertRefusedBy("ck_suggestions_decider_present") { insertRaw(key, email, "origin", "REJECTED", 2, null) }
                    insertRaw(key, email, "origin", "OBSOLETE", 2, null)
                    insertRaw(key, email, "originNote", "OBSOLETE", 2, person)
                    assertRefusedBy("suggestions_status_check") { insertRaw(key, email, "origin", "WAITING", 2, null) }
                    assertEquals(listOf("PENDING", "REJECTED", "REJECTED", "OBSOLETE", "OBSOLETE"), rows(key).map { it.status })
                }
            }
        }

    @Test
    fun `an identical repeat of an origin or a classification is alreadyWaiting and keeps its row`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val classification = shop.admin.addClassification()
                val facts = arrayOf(
                    SuggestedOrigin(email, DataOrigin.COPIED),
                    SuggestedClassification(email, classification.id, add = true),
                )
                TestSuggestions.service.suggest(key, *facts)
                val before = rows(key)

                val repeat = TestSuggestions.service.suggest(key, *facts)

                assertEquals(SuggestOutcome(0, 0, 0, 2, 2_000, alreadyWaiting = 2), repeat)
                assertEquals(before.map { it.id }, rows(key).map { it.id })
            }
        }
    }

    @Test
    fun `the opposite of a pending classification suggestion takes it back`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val added = shop.admin.addClassification()
                val held = shop.admin.addClassification()
                shop.admin.annotateAsset(shop.asset("customers.email"), classificationIds = listOf(held.id))

                TestSuggestions.service.suggest(
                    key,
                    SuggestedClassification(email, added.id, add = true),
                    SuggestedClassification(email, held.id, add = false),
                )
                assertEquals(2, rows(key).size)

                // The asset does not carry `added`, so taking it off says what the catalog says; it carries `held`, so adding says it too.
                val taken = TestSuggestions.service.suggest(
                    key,
                    SuggestedClassification(email, added.id, add = false),
                    SuggestedClassification(email, held.id, add = true),
                )

                assertEquals(SuggestOutcome(0, 0, 2, 0, 2_000), taken)
                assertTrue(rows(key).isEmpty())
            }
        }
    }

    @Test
    fun `a repeat after the field changed is still alreadyWaiting and keeps its old row and old base`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Proposed"))
                val first = rows(key).single()

                shop.admin.annotateAsset(shop.asset("customers.email"), description = "Typed by a person")
                val rerun = TestSuggestions.service.suggest(key, SuggestedDescription(email, "Proposed"))

                assertEquals(listOf(0, 0, 0), rerun.counts())
                assertEquals(1, rerun.alreadyWaiting)
                val kept = rows(key).single()
                assertEquals(first.id, kept.id)
                assertEquals(md5(""), kept.baseHash)

                // A reworded rerun is a correction, which inherits the base: it must not hide that a person changed the field.
                val corrected = TestSuggestions.service.suggest(key, SuggestedDescription(email, "Proposed again"))
                assertEquals(1, corrected.suggested)
                assertEquals(md5(""), rows(key).single().baseHash)
            }
        }
    }

    @Test
    fun `a call that adds nothing to what is waiting is never refused, even over the cap`() = testApplication {
        shop { shop ->
            key { key ->
                val columns = listOf("customers.email", "customers.name", "orders.total").map { shop.column(it) }
                TestSuggestions.withCap(5).suggest(key, *columns.map { SuggestedDescription(it, "text") }.toTypedArray())
                val over = TestSuggestions.withCap(2)

                assertFailsWith<ConflictException> { over.suggest(key, SuggestedOrigin(columns[0], DataOrigin.COPIED)) }
                assertEquals(SuggestOutcome(1, 0, 0, 3, 2), over.suggest(key, SuggestedDescription(columns[0], "other text")))
                shop.admin.annotateAsset(shop.asset("customers.name"), description = "text")
                assertEquals(SuggestOutcome(0, 0, 1, 2, 2), over.suggest(key, SuggestedDescription(columns[1], "text")))
                assertEquals(
                    SuggestOutcome(0, 0, 0, 2, 2, alreadyWaiting = 1),
                    over.suggest(key, SuggestedDescription(columns[2], "text")),
                )
                assertFailsWith<ConflictException> { over.suggest(key, SuggestedOrigin(columns[0], DataOrigin.COPIED)) }
            }
        }
    }

    @Test
    fun `a suggestion locks only the rows of its own facts`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Old"), SuggestedOriginNote(email, "Old note"))
                val holder = holdLocks(
                    "SELECT id FROM suggestions WHERE client_id = ${key.clientId} AND subject = 'originNote' FOR UPDATE",
                )
                try {
                    coroutineScope {
                        // The key's note is held; a description of the same asset must not wait for it. A wait would only end when
                        // the lock is released, so the holder is let go before the failure leaves this scope.
                        val description = async(Dispatchers.IO) { TestSuggestions.service.suggest(key, SuggestedDescription(email, "New")) }
                        try {
                            withTimeout(15_000) { description.await() }
                        } catch (waited: TimeoutCancellationException) {
                            holder.release()
                            throw AssertionError("a description waited for the key's note", waited)
                        }
                        assertEquals("New", rows(key).single { it.subject == "description" }.text)

                        val sameFact = async(Dispatchers.IO) {
                            TestSuggestions.service.suggest(key, SuggestedOriginNote(email, "New note"))
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(1, sameFact.await().suggested)
                    }
                    assertEquals("New note", rows(key).single { it.subject == "originNote" }.text)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a suggestion waits for a database that is being deleted, and then finds its asset gone`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val holder = holdLocks("SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val attempt = async(Dispatchers.IO) {
                            runCatching { TestSuggestions.service.suggest(key, SuggestedDescription(email, "late")) }
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate("UPDATE assets SET state = 'DELETED' WHERE database_id = ${shop.database.id}")
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        assertTrue(attempt.await().exceptionOrNull() is NotFoundException)
                    }
                    assertTrue(rows(key).isEmpty())
                } finally {
                    holder.release()
                }
            }
        }
    }

    // --- taking a suggestion back: the locks, each held by the test and the withdrawal seen waiting behind it ------------

    @Test
    fun `a withdrawal waits for the key's lock, and leaves a row a person approved meanwhile`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Approved first"))
                val id = rows(key).single().id
                val holder = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.suggestions'), ${key.clientId})")
                try {
                    coroutineScope {
                        val withdrawal = async(Dispatchers.IO) {
                            TestSuggestions.service.withdraw(key.clientId, listOf(id), Reach.EVERYTHING)
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                            // A decision takes no advisory lock, so it does not wait.
                            val approval = withTimeout(15_000) {
                                shop.admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(id)))
                            }
                            assertEquals(HttpStatusCode.OK, approval.status, approval.bodyAsText())
                        } finally {
                            holder.release()
                        }
                        val done = withdrawal.await()
                        assertEquals(0, done.withdrawn)
                        assertEquals(listOf(id), done.notWaiting)
                    }
                    assertEquals("APPROVED", rows(key).single().status)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a withdrawal waits for the row, and leaves one that was rejected meanwhile, which stays refused`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Rejected first"))
                val id = rows(key).single().id
                val decider = TestUsers.seed(uniqueEmail("queue-decider"), "pw", role = UserRole.ADMIN)
                val holder = holdLocks("SELECT id FROM suggestions WHERE id = $id FOR UPDATE")
                try {
                    coroutineScope {
                        val withdrawal = async(Dispatchers.IO) {
                            TestSuggestions.service.withdraw(key.clientId, listOf(id), Reach.EVERYTHING)
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate(
                                        "UPDATE suggestions SET status = 'REJECTED', decided_at = 1, decided_by = $decider WHERE id = $id",
                                    )
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        val done = withdrawal.await()
                        assertEquals(0, done.withdrawn)
                        assertEquals(listOf(id), done.notWaiting)
                    }
                    assertEquals("REJECTED", rows(key).single().status)
                    val again = TestSuggestions.service.suggest(key, SuggestedDescription(email, "Rejected first"))
                    assertEquals(0, again.suggested)
                    assertEquals(1, again.refused.size)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a withdrawal waits for a database that is being imported or deleted`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Taken back later"))
                val id = rows(key).single().id
                val holder = holdLocks("SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val withdrawal = async(Dispatchers.IO) {
                            TestSuggestions.service.withdraw(key.clientId, listOf(id), Reach.EVERYTHING)
                        }
                        try {
                            awaitBlockedBy(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(1, withdrawal.await().withdrawn)
                    }
                    assertTrue(rows(key).isEmpty())
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a withdrawal that waited for the delete of the database is told not waiting, and the row is closed`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                TestSuggestions.service.suggest(key, SuggestedDescription(email, "Closed meanwhile"))
                val id = rows(key).single().id
                val done = whileDeleting(shop) { TestSuggestions.service.withdraw(key.clientId, listOf(id), Reach.EVERYTHING) }
                assertEquals(0, done.withdrawn)
                assertEquals(listOf(id), done.notWaiting)
                assertEquals("OBSOLETE", rows(key).single().status)
            }
        }
    }

    @Test
    fun `a withdrawal by a key with a reach takes no lock of a suggestion it does not see, nor of the database it names`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val hidden = shop.admin.shopDatabase()
                    val email = shop.column("customers.email")
                    val outside = shop.admin.assetAt(hidden.id, "${hidden.name}.public.customers.email").id
                    TestSuggestions.service.suggest(
                        key,
                        SuggestedDescription(email, "Taken back"),
                        SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, email, outside)),
                    )
                    val (seenRow, hiddenRow) = rows(key).partition { it.kind == SuggestionKind.DESCRIPTION }
                    val seenId = seenRow.single().id
                    val hiddenId = hiddenRow.single().id
                    val reach = Reach.of(seesAll = false, changesAll = true, listed = mapOf(shop.database.id to false))
                    val holder = holdLocks(
                        "SELECT id FROM databases WHERE id = ${hidden.id} FOR UPDATE",
                        "SELECT id FROM suggestions WHERE id = $hiddenId FOR UPDATE",
                    )
                    try {
                        val done = withTimeout(15_000) {
                            TestSuggestions.service.withdraw(key.clientId, listOf(hiddenId, seenId), reach)
                        }
                        assertEquals(listOf(seenId), done.deleted)
                        assertEquals(listOf(hiddenId), done.notWaiting)
                        assertEquals(1, done.pending)
                    } finally {
                        holder.release()
                    }
                    assertEquals(listOf(hiddenId to "PENDING"), rows(key).map { it.id to it.status })
                }
            }
        }

    /**
     * Runs [call] while the real delete of the shop's database is in the middle of its work, so that the call reads what was
     * there before and waits for the delete to commit. The delete holds the database's row and is stopped at the lock on the
     * links between databases, which it takes next.
     */
    private suspend fun <T> whileDeleting(shop: Shop, call: suspend () -> T): T {
        val holder = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.asset_links'))")
        try {
            return coroutineScope {
                val deleting = async(Dispatchers.IO) { shop.admin.delete("/api/v1/databases/${shop.database.id}") }
                var waiting: Deferred<T>? = null
                try {
                    awaitBlockedBy(holder.pid)
                    waiting = async(Dispatchers.IO) { call() }
                    awaitBlockedBehindWaiterOf(holder.pid)
                } finally {
                    holder.release()
                }
                assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                assertNotNull(waiting).await()
            }
        } finally {
            holder.release()
        }
    }

    // --- reopening a rejected suggestion: the same locks, the order of the waiters made certain ------------------------------

    /** Makes [facts] the key's suggestion and has a person reject it; answers its id. */
    private suspend fun Shop.rejectedSuggestion(key: Key, fact: SuggestedFact): UInt {
        TestSuggestions.service.suggest(key, fact)
        val id = rows(key).single().id
        val rejection = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id)))
        assertEquals(HttpStatusCode.OK, rejection.status, rejection.bodyAsText())
        return id
    }

    private fun keyLock(key: Key) = "SELECT pg_advisory_xact_lock(hashtext('hypatia.suggestions'), ${key.clientId})"

    @Test
    fun `two people reopen one suggestion, and one of them is told it is not rejected any more`() = testApplication {
        shop { shop ->
            key { key ->
                val id = shop.rejectedSuggestion(key, SuggestedDescription(shop.column("customers.email"), "Twice"))
                val other = catalogAdmin()
                // Both saw the same rejection.
                val seen = decidedAtOf(id)
                val holder = holdLocks(keyLock(key))
                try {
                    coroutineScope {
                        val first = async(Dispatchers.IO) { shop.admin.reopen(id, seen) }
                        var second: Deferred<HttpResponse>? = null
                        try {
                            awaitBlockedBy(holder.pid)
                            second = async(Dispatchers.IO) { other.reopen(id, seen) }
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(HttpStatusCode.NoContent, first.await().status)
                        val late = assertNotNull(second).await()
                        assertEquals(HttpStatusCode.Conflict, late.status, late.bodyAsText())
                        assertTrue("urn:hypatia:suggestion-not-rejected" in late.bodyAsText(), late.bodyAsText())
                    }
                    assertEquals(listOf("PENDING"), rows(key).map { it.status })
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a reopen that goes before the key's new value for the fact is replaced by it`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val id = shop.rejectedSuggestion(key, SuggestedDescription(email, "Old value"))
                val holder = holdLocks(keyLock(key))
                try {
                    coroutineScope {
                        val reopening = async(Dispatchers.IO) { shop.admin.reopen(id) }
                        var suggesting: Deferred<SuggestOutcome>? = null
                        try {
                            awaitBlockedBy(holder.pid)
                            suggesting = async(Dispatchers.IO) {
                                TestSuggestions.service.suggest(key, SuggestedDescription(email, "New value"))
                            }
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(HttpStatusCode.NoContent, reopening.await().status)
                        assertEquals(1, assertNotNull(suggesting).await().suggested)
                    }
                    assertEquals(listOf("PENDING" to "New value"), rows(key).map { it.status to it.text })
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a reopen that comes after the key's new value for the fact is refused, never a 500 of the unique index`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.column("customers.email")
                val id = shop.rejectedSuggestion(key, SuggestedDescription(email, "Old value"))
                val holder = holdLocks(keyLock(key))
                try {
                    coroutineScope {
                        val suggesting = async(Dispatchers.IO) {
                            TestSuggestions.service.suggest(key, SuggestedDescription(email, "New value"))
                        }
                        var reopening: Deferred<HttpResponse>? = null
                        try {
                            awaitBlockedBy(holder.pid)
                            reopening = async(Dispatchers.IO) { shop.admin.reopen(id) }
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(1, suggesting.await().suggested)
                        val late = assertNotNull(reopening).await()
                        assertEquals(HttpStatusCode.Conflict, late.status, late.bodyAsText())
                        assertTrue("urn:hypatia:suggestion-fact-waiting" in late.bodyAsText(), late.bodyAsText())
                    }
                    assertEquals(listOf("REJECTED" to "Old value", "PENDING" to "New value"), rows(key).map { it.status to it.text })
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a reopen waits for a database that is being imported or deleted`() = testApplication {
        shop { shop ->
            key { key ->
                val id = shop.rejectedSuggestion(key, SuggestedDescription(shop.column("customers.email"), "Reopened later"))
                val holder = holdLocks("SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val reopening = async(Dispatchers.IO) { shop.admin.reopen(id) }
                        try {
                            awaitBlockedBy(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(HttpStatusCode.NoContent, reopening.await().status)
                    }
                    assertEquals("PENDING", rows(key).single().status)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a reopen that waited for the delete of the database is told not found, and the row stays rejected`() = testApplication {
        shop { shop ->
            key { key ->
                val id = shop.rejectedSuggestion(key, SuggestedDescription(shop.column("customers.email"), "Gone meanwhile"))
                val late = whileDeleting(shop) { shop.admin.reopen(id) }
                assertEquals(HttpStatusCode.NotFound, late.status, late.bodyAsText())
                assertEquals("REJECTED", rows(key).single().status)
            }
        }
    }
}
