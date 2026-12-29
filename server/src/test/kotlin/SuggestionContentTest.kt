package ch.nokillswit

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.validation.isInvisibleCodePoint
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestedOriginNote
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What an agent could use to mislead a reviewer, and what a person said no to: the characters an agent may not hide in a text, the
 * one definition of "looks the same" that the rejection memory uses, a correction that keeps what the first suggestion remembered,
 * the condition `REJECTED_BEFORE` (skipped in bulk, forced one at a time, shown with the rejection), and the keys the audit events
 * of a decision name. Suggestions are made through the service and decided through the routes.
 */
class SuggestionContentTest {
    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String) = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun id(path: String) = asset(path).id

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun conditionOf(id: UInt): SuggestionCondition? = list("&pageSize=100").items.single { it.id == id }.condition
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private suspend fun HttpClient.rejected(ids: List<UInt>, reason: String? = null): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.approved(ids: List<UInt>): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.approveOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()) =
        postJson("/api/v1/suggestions/$id/approve", asRead(id, request))

    /** Approves one suggestion over what stands in its way, with the revision of [asset] the person sees now. */
    private suspend fun HttpClient.approvedForced(id: UInt, asset: UInt, text: String? = null) {
        val response = approveOne(id, SuggestionApproveOneRequest(text = text, force = true, revision = revision(asset)))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private suspend fun HttpResponse.assertAnswer(status: HttpStatusCode, why: String? = null) {
        val text = bodyAsText()
        assertEquals(status, this.status, text)
        if (why != null) {
            assertEquals("urn:hypatia:suggestion-$why", kotlinx.serialization.json.Json.decodeFromString<ProblemDetail>(text).type)
        }
    }

    /** Waits until the clock is past [time], so that what is stored next is strictly later. Polls the clock; no fixed sleep. */
    private suspend fun passTime(time: Long) {
        while (System.currentTimeMillis() <= time) kotlinx.coroutines.delay(1)
    }

    private fun skipped(vararg skips: Pair<UInt, SuggestionSkipReason>) = skips.map { SuggestionSkip(it.first, it.second) }

    private suspend fun createdAt(id: UInt): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT created_at FROM suggestions WHERE id = ").bind(id).rows { it.long("created_at") }.single()
    }

    private suspend fun baseHash(id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT COALESCE(base_hash, 'none') AS base_hash FROM suggestions WHERE id = ").bind(id).rows { it.text("base_hash") }
            .single().takeUnless { it == "none" }
    }

    // ---- 1. What an agent may not hide in a text

    private val refusedClasses = mapOf(
        "left-to-right override" to 0x202E,
        "left-to-right embedding" to 0x202A,
        "pop directional formatting" to 0x202C,
        "right-to-left isolate" to 0x2067,
        "pop directional isolate" to 0x2069,
        "left-to-right mark" to 0x200E,
        "right-to-left mark" to 0x200F,
        "arabic letter mark" to 0x061C,
        "zero width space" to 0x200B,
        "word joiner" to 0x2060,
        "invisible plus" to 0x2064,
        "byte order mark" to 0xFEFF,
        "mongolian vowel separator" to 0x180E,
        "soft hyphen" to 0x00AD,
        "line separator" to 0x2028,
        "paragraph separator" to 0x2029,
        "tag space" to 0xE0020,
        "tag latin a" to 0xE0041,
        "cancel tag" to 0xE007F,
        "interlinear annotation anchor" to 0xFFF9,
        "interlinear annotation terminator" to 0xFFFB,
    )

    private fun code(codePoint: Int) = "U+%04X".format(codePoint)

    @Test
    fun `the characters an agent may not hide are the listed ranges to their edges, and U+200C and U+200D are not among them`() {
        val ranges = listOf(
            0x202A..0x202E, 0x2066..0x2069, 0x200E..0x200F, 0x061C..0x061C, 0x200B..0x200B, 0x2060..0x2064, 0xFEFF..0xFEFF,
            0x180E..0x180E, 0x00AD..0x00AD, 0x2028..0x2029, 0xE0000..0xE007F, 0xFFF9..0xFFFB,
        )
        val refused = ranges.flatMapTo(HashSet()) { it.toList() }
        for (range in ranges) {
            assertTrue(range.all(::isInvisibleCodePoint), "the whole of $range")
            for (neighbour in listOf(range.first - 1, range.last + 1)) {
                assertEquals(neighbour in refused, isInvisibleCodePoint(neighbour), code(neighbour))
            }
        }
        for (allowed in listOf(0x200C, 0x200D, 'a'.code, ' '.code, 0x05D0, 0x0645, 0x1F469, 0xFE0F, 0x00A0, 0x2065, 0xE0080)) {
            assertFalse(isInvisibleCodePoint(allowed), code(allowed))
        }
    }

    @Test
    fun `an agent's text with a hidden character is a 400 that names the field and the code point and not the text, in all three fields`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val column = shop.id("customers.email")
                    val source = shop.id("orders.total")
                    val target = shop.id("order_totals.total")
                    for ((name, codePoint) in refusedClasses) {
                        val tail = String(Character.toChars(codePoint))
                        val hidden = "plainwords${tail}more"
                        val calls = listOf(
                            "description" to SuggestedDescription(column, hidden),
                            "originNote" to SuggestedOriginNote(column, hidden),
                            "note" to SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, hidden)),
                            // At the very edge of the text, where trimming would have taken some of them away unseen.
                            "description" to SuggestedDescription(column, "edgecase$tail"),
                        )
                        for ((field, fact) in calls) {
                            val failure = assertFailsWith<BadRequestException>("$name in $field") { key.suggest(fact) }
                            val message = failure.message.orEmpty()
                            assertContains(message, field, message = "$name names the field")
                            assertContains(message, code(codePoint), message = "$name names the code point")
                            assertFalse("plainwords" in message || "edgecase" in message, "never the text: $message")
                        }
                    }
                    assertEquals(emptyList(), key.ids(), "a refused call stores nothing")
                }
            }
        }

    @Test
    fun `Persian text with U+200C and an emoji sequence with U+200D are accepted, and so is any text a person types`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val source = shop.id("orders.total")
                val target = shop.id("order_totals.total")
                val persian = "می\u200Cخواهم یک آدرس"
                val emoji = "Owner 👩\u200D💻"
                val outcome = key.suggest(
                    SuggestedDescription(column.id, persian),
                    SuggestedOriginNote(column.id, emoji),
                    SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, emoji)),
                )
                assertEquals(3, outcome.suggested)
                assertEquals(listOf(persian, emoji, emoji), shop.list().items.sortedBy { it.id }.map { it.text })

                // What a person types keeps today's rule: people paste from other programs.
                val pasted = "copied\u200B\u00ADfrom elsewhere\u202E"
                shop.admin.annotateAsset(shop.asset("customers.name"), description = pasted, originNote = "note\u2028two")
                assertEquals(pasted, shop.admin.assetDetail(shop.id("customers.name")).asset.description)
            }
        }
    }

    @Test
    fun `a reviewer's edit keeps today's rule, and a rejection's reason does not hide anything either`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "Agent words"))
                val id = key.ids().single()
                val person = reviewer().client

                // The reason is shown to the agent: every character of every class is refused, whatever the rest says.
                for ((name, codePoint) in refusedClasses) {
                    val response = person.postJson(
                        "/api/v1/suggestions/reject",
                        SuggestionRejectRequest(listOf(id), "no${String(Character.toChars(codePoint))}"),
                    )
                    val text = response.bodyAsText()
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$name: $text")
                    assertContains(text, "reason", message = name)
                    assertContains(text, code(codePoint), message = name)
                }
                assertEquals("PENDING", shop.list().items.single().status.name)
                person.rejected(listOf(id), "can\u200Dt keep this")

                // The edit of the approver is the person's own text: pasted characters are theirs to keep.
                key.suggest(SuggestedDescription(column.id, "Another wording"))
                val again = key.ids().last()
                person.approveOne(again, SuggestionApproveOneRequest(text = "Edited\u200Bby a person"))
                    .assertAnswer(HttpStatusCode.NoContent)
                assertEquals("Edited\u200Bby a person", shop.admin.assetDetail(column.id).asset.description)
            }
        }
    }

    @Test
    fun `a reason is judged after the service account is refused, so the refusal wins over the 400`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "Mine"))
                assertFailsWith<ForbiddenException> {
                    TestSuggestions.service.reject(key.ids(), "bad\u202E", key.serviceUserId)
                }
            }
        }
    }

    // ---- 2. What it looks like

    @Test
    fun `a rejected text is refused again when it only looks the same, and the reason comes back`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val column = shop.id("customers.email")
                    val person = reviewer().client
                    first.suggest(SuggestedDescription(column, "Café de l'adresse\u00A0 principale"))
                    person.rejected(first.ids(), "Not like that")

                    val lookAlikes = listOf(
                        "Cafe\u0301 de l'adresse principale", // the accent apart: NFC makes it the same letter
                        "Café   de\tl'adresse\n principale", // runs of white space of any kind are one space
                        "Café\u200C de l'adresse\u200D principale", // ZWNJ and ZWJ left out
                        "  Café de l'adresse principale  ",
                        "\u200C\u00A0Café de l'adresse principale\u00A0\u200D", // a space inside the joiner, which trim() stops at
                    )
                    for (text in lookAlikes) {
                        val outcome = second.suggest(SuggestedDescription(column, text))
                        assertEquals(0, outcome.suggested, text)
                        assertEquals(listOf("Not like that"), outcome.refused.map { it.reason }, text)
                    }
                    assertEquals(emptyList(), second.ids())

                    // What differs by a letter, or by case, is other words.
                    assertEquals(1, second.suggest(SuggestedDescription(column, "Café de l'adresse principal")).suggested)
                    assertEquals(1, first.suggest(SuggestedDescription(column, "CAFÉ de l'adresse principale")).suggested)
                }
            }
        }
    }

    @Test
    fun `Persian text with and without U+200C is the same text to the memory`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.id("customers.email")
                key.suggest(SuggestedDescription(column, "می\u200Cخواهم"))
                reviewer().client.rejected(key.ids(), "Persian")
                val outcome = key.suggest(SuggestedDescription(column, "میخواهم"))
                assertEquals(listOf(0, 1), listOf(outcome.suggested, outcome.refused.size))
            }
        }
    }

    @Test
    fun `an approval of a look-alike outweighs the rejection, an edited one does not, and the condition follows the same rule`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        withSuggestingKey { third ->
                            val column = shop.asset("customers.email")
                            val other = shop.asset("customers.name")
                            val person = reviewer().client
                            for (key in listOf(first, second)) {
                                key.suggest(
                                    SuggestedDescription(column.id, "Settled words"),
                                    SuggestedDescription(other.id, "Settled words"),
                                )
                            }
                            val (firstColumn, firstOther) = first.ids()
                            val (secondColumn, secondOther) = second.ids()
                            person.rejected(listOf(firstColumn, firstOther), "No")

                            // Unedited, the approval of the same words is the newest decision; edited, it is not an approval of them.
                            person.approvedForced(secondColumn, column.id)
                            person.approvedForced(secondOther, other.id, text = "Changed by the reviewer")

                            // A key asks for the column's words once more, spaced differently: no longer refused, nor held back.
                            val spaced = third.suggest(SuggestedDescription(column.id, "Settled   words"))
                            assertEquals(listOf(1, 0), listOf(spaced.suggested, spaced.refused.size))
                            val spacedId = third.ids().single()
                            assertEquals(SuggestionCondition.OK, shop.conditionOf(spacedId))

                            // For the other asset the approval was an edit: the rejection still stands, whoever asks.
                            val refused = third.suggest(SuggestedDescription(other.id, "Settled   words"))
                            assertEquals(listOf(0, 1), listOf(refused.suggested, refused.refused.size))
                        }
                    }
                }
            }
        }

    // ---- 3. A correction inherits

    @Test
    fun `a reworded rerun after a person's edit stays CHANGED_SINCE, and keeps the time of the first suggestion`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "Nightly wording"))
                val first = key.ids().single()
                val firstAt = createdAt(first)
                val firstBase = baseHash(first)
                assertNotNull(firstBase)
                settle()

                shop.admin.annotateAsset(column, description = "A person's words")
                val rerun = key.suggest(SuggestedDescription(column.id, "Nightly wording, reworded"))
                assertEquals(1, rerun.suggested)
                val corrected = key.ids().last()
                assertNotEquals(first, corrected)
                assertEquals(firstBase, baseHash(corrected))
                assertEquals(firstAt, createdAt(corrected))
                assertEquals(SuggestionCondition.CHANGED_SINCE, shop.conditionOf(corrected))
                assertEquals(firstAt, shop.list().items.single().createdAt)

                // A bulk approval does not overwrite the person's words with the reworded ones.
                val person = reviewer().client
                assertEquals(
                    SuggestionDecisionResponse(0, 0, skipped(corrected to SuggestionSkipReason.CHANGED_SINCE)),
                    person.approved(listOf(corrected)),
                )
                assertEquals("A person's words", shop.admin.assetDetail(column.id).asset.description)
            }
        }
    }

    @Test
    fun `taking a suggestion back and suggesting again starts afresh, with a new base and a new time`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "Nightly wording"))
                val first = key.ids().single()
                val firstAt = createdAt(first)
                val firstBase = baseHash(first)
                settle()
                shop.admin.annotateAsset(column, description = "Typed")
                // The catalog says it now: the key's waiting row is taken back.
                assertEquals(1, key.suggest(SuggestedDescription(column.id, "Typed")).withdrawn)
                assertEquals(emptyList(), key.ids())
                passTime(firstAt)
                shop.admin.annotateAsset(column, description = "Typed again")
                assertEquals(1, key.suggest(SuggestedDescription(column.id, "Nightly wording")).suggested)
                val again = key.ids().last()
                assertTrue(createdAt(again) > firstAt)
                assertNotEquals(firstBase, baseHash(again))
                assertEquals(SuggestionCondition.OK, shop.conditionOf(again))
            }
        }
    }

    @Test
    fun `a corrected link keeps its first time, and an identical repeat keeps the row as before`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.total")
                val target = shop.id("order_totals.total")
                fun link(note: String) = SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, note))
                key.suggest(link("First note"))
                val first = key.ids().single()
                val firstAt = createdAt(first)
                settle()
                assertEquals(1, key.suggest(link("First note")).alreadyWaiting)
                assertEquals(listOf(first), key.ids())
                assertEquals(1, key.suggest(link("Second note")).suggested)
                assertEquals(firstAt, createdAt(key.ids().last()))
                // Newest first by the time of the FIRST suggestion: the sort sees one row at that time.
                assertEquals(listOf(firstAt), shop.list("&sort=-createdAt").items.map { it.createdAt })
            }
        }
    }

    // ---- 4. REJECTED_BEFORE

    @Test
    fun `an identical row of another key is REJECTED_BEFORE with the rejection shown, bulk skips it and one at a time needs force`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        val column = shop.asset("customers.email")
                        first.suggest(SuggestedDescription(column.id, "Same words"))
                        second.suggest(SuggestedDescription(column.id, "Same words"))
                        val (rejected, twin) = listOf(first.ids().single(), second.ids().single())
                        val reviewer = reviewer()
                        val person = reviewer.client
                        assertEquals(SuggestionCondition.OK, shop.conditionOf(twin))
                        assertNull(shop.list().items.single { it.id == twin }.earlierRejection)

                        person.rejected(listOf(rejected), "These words are wrong")

                        val shown = shop.list("&status=PENDING").items.single()
                        assertEquals(twin, shown.id)
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, shown.condition)
                        val earlier = assertNotNull(shown.earlierRejection)
                        assertEquals(listOf("These words are wrong", reviewer.name), listOf(earlier.reason, earlier.rejectedByName))
                        assertTrue(earlier.rejectedAt > 0)
                        assertEquals(listOf(twin), shop.list("&condition=REJECTED_BEFORE").items.map { it.id })
                        assertEquals(emptyList(), shop.list("&condition=OK").items)
                        // The rejected row itself has none of it: it is decided.
                        val decided = shop.list("&status=REJECTED").items.single()
                        assertNull(decided.condition)
                        assertNull(decided.earlierRejection)

                        // In bulk it is skipped, with the reason of the one mapping.
                        assertEquals(
                            SuggestionDecisionResponse(0, 0, skipped(twin to SuggestionSkipReason.REJECTED_BEFORE)),
                            person.approved(listOf(twin)),
                        )
                        assertNull(shop.admin.assetDetail(column.id).asset.description)

                        // One at a time: 409 with its problem type; with force it needs the revision; with both it is approved.
                        person.approveOne(twin).assertAnswer(HttpStatusCode.Conflict, "rejected-before")
                        person.approveOne(twin, SuggestionApproveOneRequest(force = true)).assertAnswer(HttpStatusCode.BadRequest)
                        person.approveOne(twin, SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(column.id) + 1))
                            .assertAnswer(HttpStatusCode.Conflict, "revision-changed")
                        person.approvedForced(twin, column.id)
                        assertEquals("Same words", shop.admin.assetDetail(column.id).asset.description)
                        assertEquals("APPROVED", shop.list("&status=APPROVED").items.single().status.name)
                    }
                }
            }
        }

    @Test
    fun `the order is CHANGED_SINCE before REJECTED_BEFORE before RIVAL, and ALREADY_SO before them all`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    withSuggestingKey { third ->
                        val email = shop.asset("customers.email")
                        val name = shop.asset("customers.name")
                        val total = shop.asset("orders.total")
                        val person = reviewer().client
                        for (key in listOf(first, second)) {
                            key.suggest(
                                SuggestedDescription(email.id, "Both"),
                                SuggestedDescription(name.id, "Twin"),
                                SuggestedDescription(total.id, "Said"),
                            )
                        }
                        val (firstEmail, firstName, firstTotal) = first.ids()
                        val (secondEmail, secondName, secondTotal) = second.ids()
                        person.rejected(listOf(firstEmail, firstName, firstTotal), "No")
                        // A third key disagrees about the name and the total: a rival of the twin that was rejected before.
                        third.suggest(SuggestedDescription(name.id, "Different"), SuggestedDescription(total.id, "Else"))
                        val (thirdName, thirdTotal) = third.ids()

                        // RIVAL would have been the answer for the twins; the rejection comes first.
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, shop.conditionOf(secondName))
                        assertEquals(SuggestionCondition.RIVAL, shop.conditionOf(thirdName))

                        // A person changed the email since: CHANGED_SINCE wins over the rejection.
                        shop.admin.annotateAsset(email, description = "By hand")
                        assertEquals(SuggestionCondition.CHANGED_SINCE, shop.conditionOf(secondEmail))

                        // And what the catalog says already wins over everything.
                        shop.admin.annotateAsset(total, description = "Said")
                        assertEquals(SuggestionCondition.ALREADY_SO, shop.conditionOf(secondTotal))
                        assertEquals(SuggestionCondition.CHANGED_SINCE, shop.conditionOf(thirdTotal))
                    }
                }
            }
        }
    }

    @Test
    fun `a classification, an origin and a link that a person rejected are REJECTED_BEFORE for any key, a link whatever its note`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        val column = shop.id("customers.email")
                        val classification = shop.admin.addClassification()
                        val source = shop.id("orders.total")
                        val target = shop.id("order_totals.total")
                        fun link(note: String, transformation: LinkTransformation = LinkTransformation.COPY) =
                            SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, source, target, transformation, note))
                        first.suggest(
                            SuggestedClassification(column, classification.id, add = true),
                            SuggestedOrigin(column, DataOrigin.CALCULATED),
                            link("First note"),
                        )
                        second.suggest(
                            SuggestedClassification(column, classification.id, add = true),
                            SuggestedOrigin(column, DataOrigin.CALCULATED),
                            link("Another note"),
                        )
                        val person = reviewer().client
                        person.rejected(first.ids(), "No to all of it")

                        val conditions = shop.list("&clientId=${second.clientId}").items.associate { it.kind to it.condition }
                        assertEquals(3, conditions.size)
                        assertTrue(conditions.values.all { it == SuggestionCondition.REJECTED_BEFORE }, conditions.toString())
                        val answer = person.approved(second.ids())
                        assertEquals(0, answer.decided)
                        assertEquals(List(3) { SuggestionSkipReason.REJECTED_BEFORE }, answer.skipped.map { it.why })
                        // Another transformation is another content: not what was rejected (it is a rival of the pending ones).
                        withSuggestingKey { third ->
                            third.suggest(link("x", LinkTransformation.AGGREGATED))
                            assertEquals(SuggestionCondition.RIVAL, shop.conditionOf(third.ids().single()))
                        }
                        // One at a time, each kind goes over the rejection with force.
                        for (id in second.ids()) {
                            person.approveOne(id).assertAnswer(HttpStatusCode.Conflict, "rejected-before")
                            person.approvedForced(id, if (id == second.ids().last()) source else column)
                        }
                        assertEquals(3, shop.list("&clientId=${second.clientId}&status=APPROVED").items.size)
                    }
                }
            }
        }

    @Test
    fun `approving another row of the same content, edited or not, is what the condition and the memory both follow`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    withSuggestingKey { third ->
                        val column = shop.asset("customers.email")
                        val person = reviewer().client
                        for (key in listOf(first, second, third)) key.suggest(SuggestedOriginNote(column.id, "Nightly job"))
                        person.rejected(first.ids(), "Not that")
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, shop.conditionOf(second.ids().single()))
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, shop.conditionOf(third.ids().single()))

                        // The person says yes to the second: the third is then so already, and no longer held back by the rejection.
                        person.approvedForced(second.ids().single(), column.id)
                        assertEquals(SuggestionCondition.ALREADY_SO, shop.conditionOf(third.ids().single()))
                        assertNull(shop.list().items.single().earlierRejection)
                    }
                }
            }
        }
    }

    // ---- 5. The audit events name the keys

    @Test
    fun `an approval and a rejection name the distinct keys they decided, one name each, and never what was said`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val columns = listOf("customers.email", "customers.name", "orders.total").map { shop.id(it) }
                    val secret = "secret-${java.util.UUID.randomUUID()}"
                    first.suggest(
                        SuggestedDescription(columns[0], "First $secret"),
                        SuggestedDescription(columns[1], "Second $secret"),
                    )
                    second.suggest(SuggestedDescription(columns[2], "Third $secret"), SuggestedOriginNote(columns[0], "Note $secret"))
                    val person = reviewer().client
                    val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                    try {
                        withAuditCapture { capture ->
                            val keys = listOf(first.clientId, second.clientId).sorted().joinToString(",")
                            person.rejected(listOf(first.ids().first(), second.ids().first(), 2_000_000_000u), "Reason $secret")
                            val rejected = assertNotNull(capture.awaitEvent { it.message == "suggestion.rejected" })
                            assertTrue(rejected.hasKeyValue("clientIds", keys), rejected.keyValuePairs.toString())

                            person.approved(listOf(first.ids().last(), second.ids().last()))
                            val approved = assertNotNull(capture.awaitEvent { it.message == "suggestion.approved" })
                            assertTrue(approved.hasKeyValue("clientIds", keys), approved.keyValuePairs.toString())
                            assertTrue(approved.hasKeyValue("suggestions", 2))
                        }
                        val rendered = everything.events.joinToString("\n") { event ->
                            event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                        }
                        assertFalse(secret in rendered, "a text, a note or a reason reached a log")
                    } finally {
                        everything.detach()
                    }
                }
            }
        }
    }

    @Test
    fun `approving one suggestion and an approval that skips name only the keys decided`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val column = shop.asset("customers.email")
                    val name = shop.asset("customers.name")
                    first.suggest(SuggestedDescription(column.id, "One"), SuggestedDescription(name.id, "Two"))
                    second.suggest(SuggestedDescription(name.id, "Two but otherwise"))
                    val person = reviewer().client
                    withAuditCapture { capture ->
                        person.approvedForced(first.ids().first(), column.id)
                        val one = assertNotNull(capture.awaitEvent { it.message == "suggestion.approved" })
                        assertTrue(one.hasKeyValue("clientIds", first.clientId.toString()), one.keyValuePairs.toString())

                        // Both rows of the name are rivals: nothing is decided, so nothing is said.
                        val answer = person.approved(listOf(first.ids().last(), second.ids().single()))
                        assertEquals(0, answer.decided)
                        assertEquals(1, capture.events.count { it.message == "suggestion.approved" })
                    }
                }
            }
        }
    }
}
