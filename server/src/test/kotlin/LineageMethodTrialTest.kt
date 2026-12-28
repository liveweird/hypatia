package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.LineageExemptPair
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionStatus
import ch.nokillswit.sync.SchemaDocumentRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The trial of the method `describe_lineage_method` gives an agent, on the sample application of `resources/lineage-trial/` (its
 * README): a scripted agent, no language model, follows the method's steps over the real MCP endpoint with a `write` key. What a
 * reader found in the code is given to it (`findings-v*.json`); everything else it decides from what the tools answer. A person
 * imports the schema, enters three links, approves and rejects over REST, and writes another application's line below one link.
 * Between the two versions, a reader who saw only a part of the repository is stopped before it sends anything (5h).
 */
class LineageMethodTrialTest {

    @Test
    fun `the method records the lineage of an application, finds what a later version changed and repeats without storing`() {
        val trial = Trial()
        try {
            firstRun(trial)
            firstApproval(trial)
            aPartOfTheRepository(trial)
            secondRun(trial)
        } finally {
            trial.key?.let { key -> session { TestIntegrationClients.service.revoke(key.clientId) } }
        }
    }

    /** Run 1, and run 1 again while everything still waits. */
    private fun firstRun(trial: Trial) = session { admin ->
        trial.prepare(admin)
        val expected = trial.v1
        val byPerson = expected.byPerson.map { it.ends() }.toSet()
        // Only the second of them is entered with a transformation the agent would not choose.
        val otherwise = listOf(expected.byPerson.last().ends())
        val rejected = checkNotNull(expected.rejected)

        val report = trial.run(this, "findings-v1.json")

        val new = expected.flows() - byPerson + Ends(rejected.result, rejected.source)
        assertSent(report, new = new, corrected = byPerson, removed = emptySet())
        assertEquals(otherwise, report.otherTransformation)
        assertEquals(listOf(checkNotNull(expected.mentionOnly).ends()), report.mentionOnly)
        assertLeftOut(report, "findings-v1.json")

        val waiting = trial.suggestions(admin)
        assertEquals(new.size + byPerson.size, waiting.size)
        val again = trial.run(this, "findings-v1.json")
        assertSent(again, new = emptySet(), corrected = emptySet(), removed = emptySet())
        assertEquals(new + byPerson, again.waiting.toSet())
        assertEquals(otherwise, again.otherTransformation)
        assertEquals(waiting, trial.suggestions(admin), "a run repeated at once stores nothing")
    }

    /** The person decides about run 1; then run 1 once more, a decision about a result to check, and another key's suggestion. */
    private fun firstApproval(trial: Trial) = session { admin ->
        val rejected = checkNotNull(trial.v1.rejected)
        val no = Ends(rejected.result, rejected.source)
        val (refused, accepted) = trial.suggestions(admin, SuggestionStatus.PENDING).partition { trial.endsOf(it) == no }
        admin.decide("reject", SuggestionRejectRequest(refused.map { it.id }, rejected.reason))
        admin.decide("approve", SuggestionApproveRequest(accepted.map { it.id }))
        settle()

        trial.assertCatalog(admin, trial.v1)

        val before = trial.suggestions(admin)
        val again = trial.run(this, "findings-v1.json")
        assertSent(again, new = emptySet(), corrected = emptySet(), removed = emptySet())
        assertEquals(mapOf<Ends, String?>(no to rejected.reason), again.rejectedBefore)
        assertEquals(trial.v1.flows(), again.needNothing.toSet())
        assertEquals(listOf(trial.v1.byPerson.last().ends()), again.otherTransformation)
        assertEquals(before, trial.suggestions(admin), "a run repeated after the approval stores nothing")

        trial.addTheLineOfAnotherApplication(admin)
        trial.decideAboutAResultToCheck(admin)
        trial.suggestByAnotherKey(this, checkNotNull(trial.v2.skipped.singleOrNull()).result)
    }

    /**
     * 5h. Run 1 is approved, and the next reader has all the files but finds only two flows in them, one new and one wrong, as
     * a part of the repository would give. 5c alone would let every other link go: the stop sends nothing at all, the two flows
     * included, and names what had no finding.
     */
    private fun aPartOfTheRepository(trial: Trial) = session { admin ->
        val before = trial.suggestions(admin)
        val code = resource<Code>("findings-v1.json")
        val wrong = code.findings.single { it.result == "sales.order_lines.product_name" }
            .copy(transformation = "TRANSFORMED", meaning = "The product's name, shortened.")
        val new = trial.v2.new.single().let {
            Finding(it.result, it.origin, "COPY", "The currency of the order.", "invoicing.py", "save_invoice")
        }
        val part = code.copy(findings = listOf(wrong, new), unsure = emptyList(), notInCatalog = emptyList())

        val report = trial.run(this, part)

        assertSent(report, new = emptySet(), corrected = emptySet(), removed = emptySet())
        assertEquals(trial.v1.flows() - Ends(wrong.result, wrong.origin), report.stopped.toSet())
        assertEquals(before, trial.suggestions(admin))
    }

    /** Run 2 on the next version of the application, its approval, and run 2 again. */
    private fun secondRun(trial: Trial) = session { admin ->
        val expected = trial.v2
        val idsBefore = trial.links(admin).mapValues { it.value.id }

        val report = trial.run(this, "findings-v2.json")

        val corrected = (expected.corrected + expected.lineTakenOut).toSet()
        assertSent(report, expected.new.toSet(), corrected, expected.removed.toSet())
        assertEquals(emptyList(), report.otherTransformation)
        assertEquals(emptyList(), report.stopped, "three links without a finding are not many")
        assertEquals(expected.skipped, report.skipped)
        assertEquals(expected.notSentAgain, report.rejectedBefore.keys.toList())
        assertLeftOut(report, "findings-v2.json")

        val seen = trial.suggestions(admin, SuggestionStatus.PENDING)
        assertTrue(seen.all { it.kind == SuggestionKind.LINK && it.linkKind == LinkKind.DERIVED_FROM }, "$seen")
        val byAction = seen.groupBy({ it.action }) { trial.endsOf(it) }.mapValues { it.value.toSet() }
        assertEquals(
            mapOf(
                SuggestionAction.ADD to expected.new.toSet(),
                SuggestionAction.CHANGE to corrected,
                SuggestionAction.REMOVE to expected.removed.toSet(),
            ),
            byAction,
        )
        admin.decide("approve", SuggestionApproveRequest(seen.map { it.id }))
        settle()

        trial.assertCatalog(admin, expected)
        val idsAfter = trial.links(admin).mapValues { it.value.id }
        for (ends in corrected) assertEquals(idsBefore.getValue(ends), idsAfter.getValue(ends), "the id of $ends")
        trial.assertDecisionStands(admin)

        val before = trial.suggestions(admin)
        val again = trial.run(this, "findings-v2.json")
        assertSent(again, new = emptySet(), corrected = emptySet(), removed = emptySet())
        assertEquals(expected.skipped, again.skipped)
        assertEquals(expected.notSentAgain, again.rejectedBefore.keys.toList())
        assertEquals(before, trial.suggestions(admin), "run 2 repeated stores nothing")

        trial.assertNotes(admin)
    }

    private fun assertSent(report: Report, new: Set<Ends>, corrected: Set<Ends>, removed: Set<Ends>) {
        assertEquals(new, report.added.toSet(), "new")
        assertEquals(corrected, report.corrected.toSet(), "corrections")
        assertEquals(removed, report.removed.toSet(), "removals")
        assertEquals(new.size + corrected.size + removed.size, report.stored, "stored by the server")
    }

    /** What is not in the catalog, what the reader was unsure of and what it did not read are told to the user. */
    private fun assertLeftOut(report: Report, findings: String) {
        val code = resource<Code>(findings)
        assertEquals(code.notInCatalog.map { Ends(it.result, it.origin) }, report.notInCatalog)
        assertEquals(code.unsure.map { Ends(it.result, it.origin) }, report.unsure)
        assertEquals(code.notRead.map { it.what }, report.notRead)
    }

    /**
     * One run of the application under test: a key has 120 calls a minute, counted by the running application, and a run of this
     * small sample takes about 40, so the trial is told in three sessions.
     */
    private fun session(block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        block(catalogAdmin())
    }

    // --- The person's side -------------------------------------------------------------------------------------------------------

    private class AgentKey(val apiKey: String, val clientId: UInt, val name: String, val serviceUserId: UInt)

    private class Trial {
        val v1 = resource<Expected>("expected-v1.json")
        val v2 = resource<Expected>("expected-v2.json")
        var key: AgentKey? = null
        private var databaseId = 0u
        private var databaseName = ""
        private var decision: LineageExemptionResponse? = null

        /** The sample database, the links a person entered before anybody read the code, and a key that reaches this database. */
        suspend fun prepare(admin: HttpClient) {
            val database = admin.addDatabase(freshName("shop"))
            databaseId = database.id
            databaseName = database.name
            admin.importDoc(database.id, resource<SchemaDocumentRequest>("schema.json"))
            val assets = assets(admin)
            for (entered in v1.byPerson + checkNotNull(v1.mentionOnly)) {
                val request = LinkRequest(
                    LinkKind.DERIVED_FROM,
                    assets.getValue(entered.result).id,
                    assets.getValue(entered.source).id,
                    LinkTransformation.valueOf(entered.transformation),
                    entered.note,
                )
                admin.postJson("/api/v1/links", request).expect(HttpStatusCode.Created)
            }
            settle()
            val owner = TestUsers.seed(uniqueEmail("lineage-trial"), "pw")
            val name = "lineage-${UUID.randomUUID().toString().take(8)}"
            val access = KeyAccess(IntegrationScope.WRITE, seesAll = false, listOf(database.id), changesAll = true, emptyList())
            val created = TestIntegrationClients.service.create(name, owner, access)
            key = AgentKey(created.apiKey, created.id, name, created.serviceUserId)
        }

        fun agent(app: ApplicationTestBuilder): McpAgent {
            val key = checkNotNull(key)
            return McpAgent(app.jsonClient(), key.apiKey, key.clientId, key.name, key.serviceUserId)
        }

        suspend fun run(app: ApplicationTestBuilder, findings: String) = run(app, resource<Code>(findings))

        suspend fun run(app: ApplicationTestBuilder, code: Code) = ScriptedAgent(agent(app)).run(code)

        private suspend fun assets(admin: HttpClient): Map<String, AssetResponse> =
            admin.assetsByPath(databaseId).mapKeys { relative(it.key) }

        private fun relative(path: String) = path.removePrefix("$databaseName.")

        fun endsOf(suggestion: SuggestionResponse) =
            Ends(relative(suggestion.asset.path), relative(checkNotNull(suggestion.target).path))

        /** The agent's suggestions of one [status], or of all of them, as a person sees them. */
        suspend fun suggestions(admin: HttpClient, status: SuggestionStatus? = null): List<SuggestionResponse> =
            (status?.let(::listOf) ?: SuggestionStatus.entries).flatMap { one ->
                val clientId = checkNotNull(key).clientId
                val response = admin.get(
                    "/api/v1/suggestions?databaseId=$databaseId&clientId=$clientId&status=$one&sort=id&pageSize=100",
                )
                response.expect(HttpStatusCode.OK)
                response.body<SuggestionPage>().also { assertTrue(it.total <= it.items.size) }.items
            }

        /** Every lineage link of the database, by its two columns. */
        suspend fun links(admin: HttpClient): Map<Ends, LinkResponse> {
            val tables = assets(admin).values.filter { it.kind == AssetKind.TABLE }
            val links = tables.flatMap { table ->
                val response = admin.get("/api/v1/assets/${table.id}/links")
                response.expect(HttpStatusCode.OK)
                response.body<LinkList>().also { assertFalse(it.truncated) }.items
            }.filter { it.kind == LinkKind.DERIVED_FROM }.distinctBy { it.id }
            return links.associateBy { Ends(relative(it.source.path), relative(it.target.path)) }
                .also { assertEquals(links.size, it.size) }
        }

        suspend fun assertCatalog(admin: HttpClient, expected: Expected) {
            val actual = links(admin).map { (ends, link) ->
                ExpectedLink(ends.result, ends.origin, checkNotNull(link.transformation).name, checkNotNull(link.note))
            }
            val order = compareBy<ExpectedLink>({ it.result }, { it.source })
            assertEquals(expected.links.sortedWith(order), actual.sortedWith(order))
        }

        /** The line another application's run would have added, here written by a person's edit of the note. */
        suspend fun addTheLineOfAnotherApplication(admin: HttpClient) {
            val other = checkNotNull(v2.byOtherApplication)
            val link = links(admin).getValue(Ends(other.result, other.source))
            val edit = LinkUpdateRequest(link.transformation, "${link.note}\n\n${other.line}")
            admin.putJson("/api/v1/links/${link.id}", edit).expect(HttpStatusCode.NoContent)
            settle()
        }

        /** A person says that the recipient of a shipment does not need what the order's ship name is classified as. */
        suspend fun decideAboutAResultToCheck(admin: HttpClient) {
            val assets = assets(admin)
            val from = assets.getValue("sales.orders.ship_name")
            val to = assets.getValue("sales.shipments.recipient")
            assertTrue(Ends("sales.shipments.recipient", "sales.orders.ship_name") in v2.corrected)
            val classification = admin.addClassification()
            admin.annotateAsset(from, classificationIds = listOf(classification.id))
            val response = admin.postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(from.id, to.id, classification.id))
            response.expect(HttpStatusCode.Created)
            decision = response.body<LineageExemptionResponse>()
        }

        suspend fun assertDecisionStands(admin: HttpClient) {
            val made = checkNotNull(decision)
            val response = admin.get("/api/v1/lineage?databaseId=$databaseId")
            response.expect(HttpStatusCode.OK)
            val checked = response.body<LineageResponse>().classifications
                .single { it.classification.id == made.classification.id }
            assertEquals(listOf(LineageExemptPair(made.id, made.from.id, made.to.id)), checked.exempt)
            assertEquals(emptyList(), checked.toCheck)
        }

        suspend fun suggestByAnotherKey(app: ApplicationTestBuilder, column: String) =
            app.withMcpAgent(IntegrationScope.WRITE) { other ->
                val item = mapOf("path" to "$databaseName.$column", "description" to "The domain of the address")
                val answer = other.call("annotate_assets", mcpArgs("items" to listOf(item)))
                assertEquals(1, answer.int("suggested"), answer.message)
            }

        /**
         * Every note the agent made or added to has the fixed form, one paragraph for each application that found the link; where
         * its line was taken out again, a person's words are left as they were. No note has a line number.
         */
        suspend fun assertNotes(admin: HttpClient) {
            val notes = suggestions(admin).mapNotNull { it.text } + links(admin).values.mapNotNull { it.note }
            val places = "[\\w./-]+\\.(py|kt), \\w+(; [\\w./-]+\\.(py|kt), \\w+)*"
            val line = "\\n\\n(Found|Also found) in the code of [a-z-]+: $places"
            val form = Regex("[^\\n]+\\.($line)+")
            val entered = (v1.byPerson + checkNotNull(v1.mentionOnly)).map { it.note }
            for (note in notes) {
                assertTrue(form.matches(note) || note in entered, note)
                assertFalse(Regex(":\\d").containsMatchIn(note), note)
            }
        }
    }

    // --- The agent ---------------------------------------------------------------------------------------------------------------

    /** What the agent tells its user after a run ("WHAT TO TELL YOUR USER"), each link by its result and origin. */
    private class Report {
        val added = mutableListOf<Ends>()
        val corrected = mutableListOf<Ends>()
        val removed = mutableListOf<Ends>()
        var stored = 0
        val needNothing = mutableListOf<Ends>()
        val waiting = mutableListOf<Ends>()
        val rejectedBefore = mutableMapOf<Ends, String?>()
        val otherTransformation = mutableListOf<Ends>()
        val inactive = mutableListOf<Ends>()
        val skipped = mutableListOf<Ends>()
        val notInCatalog = mutableListOf<Ends>()
        val unsure = mutableListOf<Ends>()
        val notRead = mutableListOf<String>()
        val stopped = mutableListOf<Ends>()

        /** Not for the user: what step 1's search answered and the method does not count, for the test to see. */
        val mentionOnly = mutableListOf<Ends>()
    }

    /**
     * A link as a tool shows it. [places] are those the application's line of its note names (null: it has none); [also] says that
     * the line begins "Also", so the link is somebody else's.
     */
    private class Link(
        val id: Int,
        val kind: String,
        val ends: Ends,
        val provenance: String,
        val transformation: String?,
        val note: String?,
        val places: Set<String>?,
        val also: Boolean,
        val inactive: Boolean,
    )

    /** One of the key's own suggestions about a link. */
    private class Own(
        val path: String,
        val fact: String,
        val transformation: String?,
        val places: Set<String>?,
        val reason: String?,
    )

    /** What `get_asset` says of a result column: its lineage, by origin, from anybody, and whether others have something waiting. */
    private class Column(val links: Map<String, Link>, val ofOthers: Int)

    /**
     * The method, step by step. Paths are kept without the database's name, as the findings have them. One instance is one run:
     * nothing is remembered from an earlier one.
     */
    private class ScriptedAgent(private val mcp: McpAgent) {
        private val report = Report()
        private var database = ""
        private var application = ""
        private var files = emptyList<String>()
        private var pending = emptyList<Own>()
        private var rejected = emptyList<Own>()
        private val adds = mutableListOf<Pair<Ends, Map<String, Any?>>>()
        private val corrections = mutableListOf<Pair<Ends, Map<String, Any?>>>()
        private val removals = mutableListOf<Link>()

        /** The application's line in a note, on a link of its own making and on one somebody else entered. */
        private val foundPrefix get() = "Found in the code of $application: "
        private val alsoPrefix get() = "Also found in the code of $application: "

        suspend fun run(code: Code): Report {
            // BEFORE YOU START: the application's name, the database, and what the tables the code uses hold here.
            application = code.application
            files = code.files
            database = ask("list_databases").items.single().text("path")
            // The reader writes down every flow it sees; which columns the catalog lacks, the catalog says.
            val read = code.findings + code.notInCatalog
            // "Check each path with get_asset": a table's answer lists its columns, one call for all of them.
            val tables = read.flatMap { listOf(it.result, it.origin) }.map { it.substringBeforeLast('.') }.distinct()
            val columns = tables.flatMap { table ->
                ask("get_asset", "path" to path(table)).data.getValue("contains").jsonArray.map { relative(it.jsonObject.text("path")) }
            }.toSet()

            // 1. Links with a line that BEGINS with the words are this application's; "Also found" ones are somebody else's with this
            // application's line. noteContains ignores case, so it answers those too, and also notes that only mention the words.
            val (lined, mentioning) = pages(
                "list_links",
                "within" to database,
                "kind" to "DERIVED_FROM",
                "noteContains" to "Found in the code of $application:",
            ).map(::link).partition { it.places != null }
            val mine = lined.associateBy { it.ends }
            report.mentionOnly += mentioning.map { it.ends }
            // 2. What the key has waiting, and what a person said no to.
            pending = own("PENDING")
            rejected = own("REJECTED")
            // 3. The findings: one for each pair, with all its places. What was not read, and what was left out as unsure.
            val (known, unknown) = read.partition { it.result in columns && it.origin in columns }
            report.notInCatalog += unknown.map { Ends(it.result, it.origin) }.distinct()
            report.unsure += code.unsure.map { Ends(it.result, it.origin) }
            report.notRead += code.notRead.map { it.what }
            val findings = known.groupBy { Ends(it.result, it.origin) }
            // 5h, judged here because it needs no answer about a column: much is gone, so nothing at all is sent.
            val gone = mine.filterKeys { it !in findings }.values
            if (gone.size > MANY && gone.size * 4 > mine.size) {
                report.stopped += gone.map { it.ends }
                return report
            }
            // 4. get_asset once on each result column of a finding, and of a link of step 1 that may have to go.
            val asked = (findings.keys.map { it.result } + gone.map { it.ends.result }).distinct().associateWith { column(it) }
            // 5. Compare by the pair (result, origin).
            for ((ends, places) in findings) compare(ends, places, asked.getValue(ends.result))
            for (link in gone) withoutFinding(link, asked.getValue(link.ends.result))
            // 6. Send, at most 100 in a call.
            send()
            return report
        }

        private fun compare(ends: Ends, found: List<Finding>, column: Column) {
            if (column.ofOthers > 0) {
                report.skipped += ends
                return
            }
            val ordered = found.sortedWith(compareBy({ it.file }, { it.function }))
            val places = ordered.map { "${it.file}, ${it.function}" }
            val named = places.joinToString("; ")
            val meaning = ordered.first().meaning
            val transformation = ordered.first().transformation
            val link = column.links[ends.origin]
            when {
                // a. NEW. f. A rejected one is sent again only if the value is now made with another transformation.
                link == null -> unlessHeld(ends, transformation, places, adding(pending, ends), adding(rejected, ends)) {
                    adds += ends to mapOf(
                        "kind" to "DERIVED_FROM",
                        "source" to path(ends.result),
                        "target" to path(ends.origin),
                        "transformation" to transformation,
                        "note" to "$meaning\n\n$foundPrefix$named",
                    )
                }
                // g. An end of it is gone: it cannot be corrected.
                link.inactive -> report.inactive += ends
                // d. Entered by a person, another application or the database: its words and transformation stay.
                link.places == null -> if (link.provenance == "DATABASE") {
                    report.needNothing += ends
                } else {
                    if (link.transformation != transformation) report.otherTransformation += ends
                    val note = listOfNotNull(link.note, "$alsoPrefix$named").joinToString("\n\n")
                    correct(link, link.transformation, places, note)
                }
                // d, on a later run: of somebody else's link only the application's line is ever corrected.
                link.also -> {
                    if (link.transformation != transformation) report.otherTransformation += ends
                    if (link.places == places.toSet()) {
                        report.needNothing += ends
                    } else {
                        correct(link, link.transformation, places, withLine(link, "$alsoPrefix$named"))
                    }
                }
                // b. This application's, and right: nothing to do, whatever its words or the order of its places.
                link.transformation == transformation && link.places == places.toSet() -> report.needNothing += ends
                // b. Wrong. The words above the line stay unless the value is now made differently.
                else -> {
                    val anew = meaning.takeIf { link.transformation != transformation }
                    correct(link, transformation, places, withLine(link, "$foundPrefix$named", anew))
                }
            }
        }

        private fun ours(line: String) = line.startsWith(foundPrefix) || line.startsWith(alsoPrefix)

        /** The link's note with the application's line replaced, and with [words] instead of what stands above it where given. */
        private fun withLine(link: Link, line: String, words: String? = null): String {
            val paragraphs = checkNotNull(link.note).split("\n\n")
            val at = paragraphs.indexOfFirst(::ours)
            val above = words?.let(::listOf) ?: paragraphs.take(at)
            return (above + line + paragraphs.drop(at + 1)).joinToString("\n\n")
        }

        private fun correct(link: Link, transformation: String?, places: List<String>, note: String) {
            val fact = "change:${link.id}"
            unlessHeld(link.ends, transformation, places, pending.filter { it.fact == fact }, rejected.filter { it.fact == fact }) {
                // A transformation left out stays.
                val changed = transformation.takeIf { it != link.transformation }?.let { "transformation" to it }
                corrections += link.ends to (mapOf("linkId" to link.id, "note" to note) + listOfNotNull(changed))
            }
        }

        /** 5e and 5f: what already waits needs nothing, and what a person rejected is not sent again. */
        private fun unlessHeld(
            ends: Ends,
            transformation: String?,
            places: List<String>,
            waiting: List<Own>,
            refused: List<Own>,
            send: () -> Unit,
        ) {
            val no = refused.firstOrNull { it.transformation == transformation }
            when {
                waiting.any { it.transformation == transformation && it.places == places.toSet() } -> report.waiting += ends
                no != null -> report.rejectedBefore[ends] = no.reason
                else -> send()
            }
        }

        /** The key's suggestions to add this very link, as `list_suggestions` words them. */
        private fun adding(suggestions: List<Own>, ends: Ends): List<Own> =
            suggestions.filter { it.path == path(ends.result) && it.fact == "link:DERIVED_FROM:${path(ends.origin)}" }

        /**
         * 5c. The code no longer makes it. That counts only if every place its line names was read, and a place that cannot be
         * found was not. (A renamed or deleted file would need the repository's history, which the findings do not carry.)
         */
        private fun withoutFinding(link: Link, column: Column) {
            when {
                column.ofOthers > 0 -> report.skipped += link.ends
                link.inactive -> report.inactive += link.ends
                link.ends in report.unsure -> Unit
                checkNotNull(link.places).any { it.substringBefore(", ") !in files } -> report.unsure += link.ends
                // Somebody else's ("Also"), or found by another application too: the link stays, this application's line goes.
                link.also || othersFoundIt(link) -> takeLineOut(link)
                else -> remove(link)
            }
        }

        private fun othersFoundIt(link: Link) = checkNotNull(link.note).lines().any {
            (it.startsWith("Found in the code of ") || it.startsWith("Also found in the code of ")) && !ours(it)
        }

        private fun takeLineOut(link: Link) {
            val note = checkNotNull(link.note).split("\n\n").filterNot(::ours).joinToString("\n\n")
            // A waiting or rejected correction that keeps the line is another matter: this one has none.
            val fact = "change:${link.id}"
            val same = { own: Own -> own.fact == fact && own.places == null }
            val no = rejected.firstOrNull(same)
            when {
                pending.any(same) -> report.waiting += link.ends
                no != null -> report.rejectedBefore[link.ends] = no.reason
                else -> corrections += link.ends to mapOf("linkId" to link.id, "note" to note)
            }
        }

        private fun remove(link: Link) {
            val fact = "unlink:${link.id}"
            val no = rejected.firstOrNull { it.fact == fact }
            when {
                pending.any { it.fact == fact } -> report.waiting += link.ends
                no != null -> report.rejectedBefore[link.ends] = no.reason
                else -> removals += link
            }
        }

        private suspend fun send() {
            for (chunk in adds.chunked(MAX_IN_A_CALL)) {
                suggested(ask("add_links", "links" to chunk.map { it.second }))
                report.added += chunk.map { it.first }
            }
            for (chunk in corrections.chunked(MAX_IN_A_CALL)) {
                suggested(ask("update_links", "links" to chunk.map { it.second }))
                report.corrected += chunk.map { it.first }
            }
            for (link in removals) {
                suggested(ask("remove_link", "linkId" to link.id))
                report.removed += link.ends
            }
        }

        /** READING THE ANSWERS: a write key's entries wait for a person, and what was refused is told. */
        private fun suggested(answer: McpOutcome) {
            assertEquals("suggested", answer.text("mode"), "${answer.data}")
            assertEquals(0, answer.data.getValue("refused").jsonArray.size, "${answer.data}")
            report.stored += answer.int("suggested")
        }

        private suspend fun column(result: String): Column {
            val answer = ask("get_asset", "path" to path(result)).data
            val links = answer["links"]?.jsonArray.orEmpty().map { link(it.jsonObject) }
                .filter { it.kind == "DERIVED_FROM" && it.ends.result == result }
            return Column(links.associateBy { it.ends.origin }, answer["suggestionsOfOthers"]?.jsonPrimitive?.content?.toInt() ?: 0)
        }

        private fun link(item: JsonObject): Link {
            val note = item.optional("note")
            return Link(
                item.text("linkId").toInt(),
                item.text("kind"),
                Ends(relative(item.text("source")), relative(item.text("target"))),
                item.text("provenance"),
                item.optional("transformation"),
                note,
                places(note),
                note?.lines().orEmpty().any { it.startsWith(alsoPrefix) },
                item.optional("inactive") == "true",
            )
        }

        private suspend fun own(status: String): List<Own> =
            pages("list_suggestions", "within" to database, "status" to status).map {
                Own(
                    it.text("path"),
                    it.text("fact"),
                    it.optional("transformation"),
                    places(it.optional("text")),
                    it.optional("reason"),
                )
            }

        private fun places(note: String?): Set<String>? =
            note?.lineSequence()?.lastOrNull(::ours)?.removePrefix(alsoPrefix)?.removePrefix(foundPrefix)?.split("; ")?.toSet()

        private suspend fun pages(tool: String, vararg arguments: Pair<String, Any?>): List<JsonObject> {
            val items = mutableListOf<JsonObject>()
            var page = 1
            do {
                val answer = ask(tool, *arguments, "page" to page++, "pageSize" to MAX_IN_A_CALL)
                items += answer.items
            } while (answer.items.isNotEmpty() && items.size < answer.int("total"))
            return items
        }

        /** A call that must succeed: the method expects no error here, a BUSY or RATE_LIMITED one included. */
        private suspend fun ask(tool: String, vararg arguments: Pair<String, Any?>): McpOutcome =
            mcp.call(tool, mcpArgs(*arguments)).also { assertFalse(it.isError, "$tool: ${it.code} ${it.message}") }

        private fun path(relative: String) = "$database.$relative"

        private fun relative(path: String) = path.removePrefix("$database.")

        private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

        private fun JsonObject.optional(name: String) = get(name)?.jsonPrimitive?.content
    }

    // --- The sample's files ------------------------------------------------------------------------------------------------------

    /** Two columns of one lineage link; `source` in the files is the origin, the link's `target`. */
    @Serializable
    private data class Ends(val result: String, @SerialName("source") val origin: String)

    @Serializable
    private data class Finding(
        val result: String,
        @SerialName("source") val origin: String,
        val transformation: String,
        val meaning: String,
        val file: String,
        val function: String,
    )

    @Serializable
    private data class Unsure(val result: String, @SerialName("source") val origin: String)

    @Serializable
    private data class NotRead(val what: String)

    @Serializable
    private data class Code(
        val application: String,
        val files: List<String>,
        val findings: List<Finding>,
        val unsure: List<Unsure>,
        val notRead: List<NotRead>,
        val notInCatalog: List<Finding>,
    )

    @Serializable
    private data class ExpectedLink(val result: String, val source: String, val transformation: String, val note: String) {
        fun ends() = Ends(result, source)
    }

    @Serializable
    private data class Rejection(val result: String, val source: String, val reason: String)

    @Serializable
    private data class OtherLine(val result: String, val source: String, val line: String)

    @Serializable
    private data class Expected(
        val application: String,
        val links: List<ExpectedLink>,
        val byPerson: List<ExpectedLink> = emptyList(),
        val mentionOnly: ExpectedLink? = null,
        val rejected: Rejection? = null,
        val new: List<Ends> = emptyList(),
        val corrected: List<Ends> = emptyList(),
        val removed: List<Ends> = emptyList(),
        val lineTakenOut: List<Ends> = emptyList(),
        val byOtherApplication: OtherLine? = null,
        val skipped: List<Ends> = emptyList(),
        val notSentAgain: List<Ends> = emptyList(),
    ) {
        /** The flows of the links that are the application's or carry its line: all but the one that only mentions it. */
        fun flows() = links.map { it.ends() }.toSet() - listOfNotNull(mentionOnly?.ends()).toSet()
    }

    private companion object {
        const val MAX_IN_A_CALL = 100

        /** 5h: more links than this without a finding, and more than a quarter of all, stop the run. */
        const val MANY = 5

        val lenient = Json { ignoreUnknownKeys = true }

        inline fun <reified T> resource(name: String): T {
            val stream = checkNotNull(LineageMethodTrialTest::class.java.getResourceAsStream("/lineage-trial/$name")) { name }
            return lenient.decodeFromString(stream.use { it.readBytes().decodeToString() })
        }

        suspend fun HttpResponse.expect(status: HttpStatusCode) = assertEquals(status, this.status, bodyAsText())

        suspend inline fun <reified T : Any> HttpClient.decide(decision: String, request: T) {
            val response = postJson("/api/v1/suggestions/$decision", request)
            response.expect(HttpStatusCode.OK)
            assertEquals(emptyList(), response.body<SuggestionDecisionResponse>().skipped)
        }
    }
}
