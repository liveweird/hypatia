package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageExemptPair
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LineagePair
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val EXEMPTIONS = "/api/v1/lineage/exemptions"

private val EXEMPTION_EVENTS = setOf(AssetEventType.EXEMPTION_ADDED, AssetEventType.EXEMPTION_REMOVED)

/**
 * A person's decision that a result does not need a classification of its source (`.claude/docs/catalog-model.md` "Results to check"):
 * who may make it, what it is keyed on, what happens to it when the catalog changes, what it leaves in the history and the audit
 * trail, and the locks. Every lineage answer read here is also judged by the oracle of `LineageCheckTest`.
 */
class LineageExemptionTest {

    /** A database of its own and its assets by `schema.table.column`; `` is the database itself. */
    private class Fixture(val database: DatabaseResponse, private val assets: Map<String, AssetResponse>) {
        fun asset(path: String): AssetResponse = checkNotNull(assets[path]) { "no asset $path" }

        fun id(path: String): UInt = asset(path).id
    }

    private fun table(name: String, vararg columns: String): TableSnapshot =
        tbl(name, *columns.map { col(it, "bigint") }.toTypedArray())

    private suspend fun HttpClient.fixture(vararg schemas: SchemaSnapshot): Fixture {
        val database = addDatabase(uniqueDatabaseName("lx"))
        importSchemas(database.id, *schemas)
        val root = get("/api/v1/assets?kind=DATABASE&databaseId=${database.id}").body<AssetPage>().items.single()
        return Fixture(database, assetsBelow(database.id) + ("" to root))
    }

    /** `s.source.id` marked with [classification] and `s.result.id` derived from it: the plainest flow to check. */
    private class Flow(val f: Fixture, val classification: ClassificationResponse, val linkId: UInt) {
        val from = f.asset("s.source.id")
        val to = f.asset("s.result.id")

        fun request(note: String? = null) = LineageExemptionRequest(from.id, to.id, classification.id, note)
    }

    private suspend fun HttpClient.flow(how: LinkTransformation? = COPY): Flow {
        val f = fixture(schema("s", table("source", "id"), table("result", "id", "other")))
        val link = link(LinkKind.DERIVED_FROM, f.id("s.result.id"), f.id("s.source.id"), how)
        val classification = addClassification()
        mark(f.asset("s.source.id"), classification)
        return Flow(f, classification, link)
    }

    private suspend fun HttpClient.mark(asset: AssetResponse, vararg classifications: ClassificationResponse) =
        annotateAsset(asset, classificationIds = classifications.map { it.id })

    private suspend fun ApplicationTestBuilder.person(prefix: String = "exemption-person"): HttpClient =
        seededClient(prefix, UserRole.USER)

    private suspend fun HttpClient.exempt(request: LineageExemptionRequest): LineageExemptionResponse {
        val response = postJson(EXEMPTIONS, request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.refused(request: LineageExemptionRequest, status: HttpStatusCode, detail: String) {
        val response = postJson(EXEMPTIONS, request)
        assertEquals(status, response.status, response.bodyAsText())
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), detail)
    }

    private suspend fun HttpClient.read(id: UInt): HttpResponse = get("$EXEMPTIONS/$id")

    private suspend fun HttpClient.takeBack(id: UInt): HttpResponse = delete("$EXEMPTIONS/$id")

    private suspend fun HttpClient.lineageOf(vararg databases: DatabaseResponse): List<LineageResponse> = databases.map {
        val response = get("/api/v1/lineage?databaseId=${it.id}")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        response.body<LineageResponse>().also { answer -> answer.assertChecksAsTheBrowserJudged() }
    }

    /** What the lineage of [fixture]'s database says for [classification]: to check, and decided about. Neither when not listed. */
    private suspend fun HttpClient.said(
        fixture: Fixture,
        classification: ClassificationResponse,
    ): Pair<List<LineagePair>, List<LineageExemptPair>> {
        val entry = lineageOf(fixture.database).single().classifications.singleOrNull { it.classification.id == classification.id }
        return entry?.toCheck.orEmpty() to entry?.exempt.orEmpty()
    }

    private fun toCheck(vararg ends: Pair<UInt, UInt>) =
        ends.map { LineagePair(it.first, it.second) }.sortedWith(compareBy({ it.fromId }, { it.toId }))
            .let { it to emptyList<LineageExemptPair>() }

    private fun exemptOnly(id: UInt, from: UInt, to: UInt) = emptyList<LineagePair>() to listOf(LineageExemptPair(id, from, to))

    private val nothing = emptyList<LineagePair>() to emptyList<LineageExemptPair>()

    private suspend fun rows(where: String): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM lineage_exemptions WHERE $where").long()
    }

    private suspend fun rowsOf(classification: ClassificationResponse) = rows("classification_id = ${classification.id}")

    private suspend fun HttpClient.exemptionEvents(asset: UInt) = assetEvents(asset).filter { it.type in EXEMPTION_EVENTS }

    @Test
    fun `a person who is no administrator decides, the pair leaves the results to check, and anybody takes it back`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val flow = admin.flow()
            val person = person()
            val (from, to) = flow.from to flow.to
            val revision = admin.assetDetail(to.id).asset.revision
            assertEquals(toCheck(from.id to to.id), person.said(flow.f, flow.classification))

            val response = person.postJson(EXEMPTIONS, flow.request("  The values are hashed.  "))

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val created = response.body<LineageExemptionResponse>()
            assertEquals("$EXEMPTIONS/${created.id}", response.headers[HttpHeaders.Location])
            assertEquals(from.id, created.from.id)
            assertEquals(from.path, created.from.path)
            assertEquals(to.id, created.to.id)
            assertEquals(to.path, created.to.path)
            assertEquals(flow.classification.id, created.classification.id)
            assertEquals(flow.classification.key, created.classification.key)
            assertEquals("The values are hashed.", created.note)
            assertEquals("Test", created.createdByName)
            assertTrue(created.createdAt > 0)
            assertEquals(created, person.read(created.id).body<LineageExemptionResponse>())
            assertEquals(exemptOnly(created.id, from.id, to.id), person.said(flow.f, flow.classification))
            assertEquals(revision, admin.assetDetail(to.id).asset.revision, "a decision is not the asset's metadata")

            val added = admin.exemptionEvents(to.id).single()
            assertEquals(AssetEventType.EXEMPTION_ADDED, added.type)
            val params = mapOf("classification" to flow.classification.key, "other" to from.path, "otherId" to from.id.toString())
            assertEquals(params, added.params)
            assertEquals(emptyList(), admin.exemptionEvents(from.id), "the decision is the result's")

            val other = person("exemption-other")
            assertEquals(HttpStatusCode.NoContent, other.takeBack(created.id).status)

            assertEquals(toCheck(from.id to to.id), person.said(flow.f, flow.classification))
            assertEquals(HttpStatusCode.NotFound, person.read(created.id).status)
            assertEquals(HttpStatusCode.NotFound, person.takeBack(created.id).status)
            assertEquals(0L, rowsOf(flow.classification))
            val history = admin.exemptionEvents(to.id)
            assertEquals(listOf(AssetEventType.EXEMPTION_REMOVED, AssetEventType.EXEMPTION_ADDED), history.map { it.type })
            assertEquals(params, history.first().params)
        }

    @Test
    fun `a note is optional, a blank one is none, and it holds two thousand characters`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()

        admin.refused(flow.request("x".repeat(MAX_NOTE_LENGTH + 1)), HttpStatusCode.BadRequest, "note must be at most")
        assertEquals(0L, rowsOf(flow.classification))

        for ((sent, kept) in listOf(null to null, "   \n " to null, "y".repeat(MAX_NOTE_LENGTH) to "y".repeat(MAX_NOTE_LENGTH))) {
            val created = admin.exempt(flow.request(sent))
            assertEquals(kept, created.note)
            assertEquals(HttpStatusCode.NoContent, admin.takeBack(created.id).status)
        }
    }

    @Test
    fun `what is not two columns to check is refused, and a refusal leaves no row and no history`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        val (from, to) = flow.from.id to flow.to.id
        val cls = flow.classification.id
        val table = flow.f.id("s.result")
        val unknown = 2_000_000_000u

        person.refused(LineageExemptionRequest(unknown, to, cls), HttpStatusCode.NotFound, "Asset $unknown not found")
        person.refused(LineageExemptionRequest(from, unknown, cls), HttpStatusCode.NotFound, "Asset $unknown not found")
        person.refused(LineageExemptionRequest(to, to, cls), HttpStatusCode.BadRequest, "two different columns")
        person.refused(LineageExemptionRequest(from, table, cls), HttpStatusCode.BadRequest, "two different columns")
        person.refused(LineageExemptionRequest(table, to, cls), HttpStatusCode.BadRequest, "two different columns")
        person.refused(LineageExemptionRequest(from, to, unknown), HttpStatusCode.BadRequest, "Unknown classification")
        val deleted = admin.addClassification()
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${deleted.id}").status)
        person.refused(LineageExemptionRequest(from, to, deleted.id), HttpStatusCode.BadRequest, "Unknown classification")
        // Not to check: a classification the source does not carry, the flow the other way round, and columns no link joins.
        val elsewhere = admin.addClassification()
        person.refused(LineageExemptionRequest(from, to, elsewhere.id), HttpStatusCode.Conflict, "nothing to check")
        person.refused(LineageExemptionRequest(to, from, cls), HttpStatusCode.Conflict, "nothing to check")
        person.refused(LineageExemptionRequest(from, flow.f.id("s.result.other"), cls), HttpStatusCode.Conflict, "nothing to check")

        val broken = person.post(EXEMPTIONS) {
            contentType(ContentType.Application.Json)
            setBody("""{"fromId": "abc"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, broken.status, broken.bodyAsText())
        val anonymous = jsonClient().post(EXEMPTIONS) {
            contentType(ContentType.Application.Json)
            setBody("""{"fromId": "abc"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, anonymous.status, "who is asking comes before what was sent")

        assertEquals(0L, rows("to_id IN ($from, $to, $table)"))
        assertEquals(emptyList(), admin.exemptionEvents(to))

        val created = person.exempt(flow.request())
        person.refused(flow.request("again"), HttpStatusCode.Conflict, "already said")
        assertEquals(1L, rowsOf(flow.classification))
        assertEquals(1, admin.exemptionEvents(to).size)
        assertNull(person.read(created.id).body<LineageExemptionResponse>().note)
    }

    @Test
    fun `a classification with a damaged category is unknown to a decision, and nothing is written`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        try {
            damage("classifications", "category = 'NOT_OURS'", flow.classification.id)

            person.refused(flow.request("why"), HttpStatusCode.BadRequest, "Unknown classification")

            assertEquals(0L, rowsOf(flow.classification))
            assertEquals(emptyList(), admin.exemptionEvents(flow.to.id))
        } finally {
            damage("classifications", "category = 'OTHER'", flow.classification.id)
            DamagedRows.forget()
        }
        person.exempt(flow.request())
    }

    @Test
    fun `an aggregation alone and a result that is marked have nothing to decide`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val summed = admin.flow(AGGREGATED)
        admin.refused(summed.request(), HttpStatusCode.Conflict, "nothing to check")

        val marked = admin.flow()
        admin.mark(marked.f.asset("s.result"), marked.classification)
        admin.refused(marked.request(), HttpStatusCode.Conflict, "nothing to check")
        assertEquals(0L, rowsOf(marked.classification))
    }

    @Test
    fun `a decision covers its source, its result and its classification, whatever the link between them becomes`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val f = admin.fixture(schema("s", table("a", "id"), table("b", "id"), table("r", "id")))
        val (a, b, r) = listOf("a", "b", "r").map { f.id("s.$it.id") }
        val link = admin.link(LinkKind.DERIVED_FROM, r, a, COPY)
        val first = admin.addClassification(position = 1)
        val second = admin.addClassification(position = 2)
        admin.mark(f.asset("s.a.id"), first)
        val decided = admin.exempt(LineageExemptionRequest(a, r, first.id))

        // Another source of the same result is another line to check, and so is the same source marked with something else.
        admin.link(LinkKind.DERIVED_FROM, r, b)
        admin.mark(f.asset("s.b.id"), first)
        admin.mark(f.asset("s.a.id"), first, second)
        assertEquals(toCheck(b to r).first to listOf(LineageExemptPair(decided.id, a, r)), admin.said(f, first))
        assertEquals(toCheck(a to r), admin.said(f, second))

        // A changed transformation and a link that is taken away and added again keep the decision.
        val change = admin.putJson("/api/v1/links/$link", ch.nokillswit.catalog.LinkUpdateRequest(TRANSFORMED, null))
        assertEquals(HttpStatusCode.NoContent, change.status, change.bodyAsText())
        assertEquals(listOf(LineageExemptPair(decided.id, a, r)), admin.said(f, first).second)

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/$link").status)
        assertEquals(toCheck(b to r), admin.said(f, first), "no flow, so nothing is said of it")
        assertEquals(1L, rowsOf(first))
        assertEquals(HttpStatusCode.OK, admin.read(decided.id).status)

        val again = admin.link(LinkKind.DERIVED_FROM, r, a, AGGREGATED)
        assertEquals(toCheck(b to r), admin.said(f, first), "an aggregation alone says nothing")
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/$again").status)
        admin.link(LinkKind.DERIVED_FROM, r, a)
        assertEquals(toCheck(b to r).first to listOf(LineageExemptPair(decided.id, a, r)), admin.said(f, first))
    }

    @Test
    fun `a result marked later keeps the row, which says nothing until the mark goes, at whichever level it is`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val decided = admin.exempt(flow.request())

        for (level in listOf("s.result.id", "s.result", "s", "")) {
            val asset = flow.f.asset(level)
            val before = admin.assetDetail(asset.id).asset.classifications.map { it.id }
            admin.annotateAsset(asset, classificationIds = before + flow.classification.id)
            // At the levels above, the source has it too, which changes nothing: the result has it.
            assertEquals(nothing, admin.said(flow.f, flow.classification), "marked on '$level'")
            assertEquals(1L, rowsOf(flow.classification), "nothing is deleted behind anybody's back")
            assertEquals(HttpStatusCode.OK, admin.read(decided.id).status)

            admin.annotateAsset(asset, classificationIds = before)
            assertEquals(exemptOnly(decided.id, flow.from.id, flow.to.id), admin.said(flow.f, flow.classification), "'$level'")
        }
        assertEquals(listOf(AssetEventType.EXEMPTION_ADDED), admin.exemptionEvents(flow.to.id).map { it.type })
    }

    @Test
    fun `a column that is gone from its database silences the decision, and it speaks again when the column is back`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val flow = admin.flow()
            val decided = admin.exempt(flow.request())
            val whole = schema("s", table("source", "id"), table("result", "id", "other"))

            for (gone in listOf(
                schema("s", table("source", "id"), table("result", "other")),
                schema("s", table("source", "other"), table("result", "id", "other")),
            )) {
                admin.importSchemas(flow.f.database.id, gone)
                assertEquals(1, admin.assetsByPath(flow.f.database.id, AssetState.REMOVED).values.count { it.name == "id" })
                assertEquals(nothing, admin.said(flow.f, flow.classification))
                assertEquals(1L, rowsOf(flow.classification))
                assertEquals(HttpStatusCode.OK, admin.read(decided.id).status)
                admin.refused(flow.request(), HttpStatusCode.Conflict, "nothing to check")

                admin.importSchemas(flow.f.database.id, whole)
                assertEquals(exemptOnly(decided.id, flow.from.id, flow.to.id), admin.said(flow.f, flow.classification))
            }
        }

    @Test
    fun `the decision follows a column that an import renames or moves`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.execute(
                "CREATE SCHEMA app",
                "CREATE TABLE app.source (id integer)",
                // A column that keeps its name, by which the import knows the table again.
                "CREATE TABLE app.result (day date, total integer)",
            )
            val connection = connectionTo(
                source.host, source.port, source.databaseName, PostgresTestSupport.user, PostgresTestSupport.password,
            ).copy(schemas = listOf("app"))
            val db = admin.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = connection)
            admin.importOverConnection(db.id)
            val from = admin.assetAt(db.id, "${db.name}.app.source.id")
            val to = admin.assetAt(db.id, "${db.name}.app.result.total")
            admin.link(LinkKind.DERIVED_FROM, to.id, from.id)
            val classification = admin.addClassification()
            admin.mark(from, classification)
            val decided = admin.exempt(LineageExemptionRequest(from.id, to.id, classification.id))

            source.execute(
                "ALTER TABLE app.result RENAME TO summary",
                "ALTER TABLE app.summary RENAME COLUMN total TO amount",
                "ALTER TABLE app.source RENAME COLUMN id TO code",
            )
            val run = admin.importOverConnection(db.id)
            assertEquals(SyncStatus.SUCCEEDED, run.run.status)

            val read = admin.read(decided.id).body<LineageExemptionResponse>()
            assertEquals("${db.name}.app.summary.amount", read.to.path)
            assertEquals("${db.name}.app.source.code", read.from.path)
            val entry = admin.lineageOf(db).single().classifications.single { it.classification.id == classification.id }
            assertEquals(listOf(LineageExemptPair(decided.id, from.id, to.id)), entry.exempt)
            assertEquals(emptyList(), entry.toCheck)
        }
    }

    @Test
    fun `the decisions of a database that leaves the catalog go with it, whether the result is there or the source`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val sources = admin.fixture(schema("s", table("source", "id")))
            val results = admin.fixture(schema("s", table("result", "id")))
            val stays = admin.fixture(schema("s", table("result", "id")))
            val from = sources.asset("s.source.id")
            val classification = admin.addClassification()
            admin.mark(from, classification)
            val (leaving, kept) = listOf(results, stays).map { f ->
                admin.link(LinkKind.DERIVED_FROM, f.id("s.result.id"), from.id)
                admin.exempt(LineageExemptionRequest(from.id, f.id("s.result.id"), classification.id, "why"))
            }

            // The result's database: its decisions are deleted, the others are left.
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${results.database.id}").status)
            assertEquals(1L, rowsOf(classification))
            assertEquals(HttpStatusCode.NotFound, admin.read(leaving.id).status)
            assertEquals(HttpStatusCode.NotFound, admin.takeBack(leaving.id).status)
            assertEquals(HttpStatusCode.OK, admin.read(kept.id).status)

            // The source's database: the decision goes too, and the result, which stays, says so in its history.
            val to = stays.id("s.result.id")
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${sources.database.id}").status)
            assertEquals(0L, rowsOf(classification))
            assertEquals(HttpStatusCode.NotFound, admin.read(kept.id).status)
            assertEquals(HttpStatusCode.NotFound, admin.takeBack(kept.id).status)
            assertEquals(emptyList(), admin.lineageOf(stays.database).single().classifications)
            admin.refused(
                LineageExemptionRequest(from.id, to, classification.id),
                HttpStatusCode.NotFound,
                "Asset ${from.id} not found",
            )
            val (removed, added) = admin.exemptionEvents(to).also { assertEquals(2, it.size) }
            assertEquals(AssetEventType.EXEMPTION_REMOVED to AssetEventType.EXEMPTION_ADDED, removed.type to added.type)
            assertEquals(added.params, removed.params, "the classification and the source, and never the note")
            assertEquals(from.path, removed.params["other"])
        }

    @Test
    fun `a database takes the decisions about its own flows and both ways along, and leaves those of others`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val columns = arrayOf("a", "b", "c", "d")
        val leaves = admin.fixture(schema("s", table("t", *columns)))
        val stays = admin.fixture(schema("s", table("t", *columns)))
        val classification = admin.addClassification()
        suspend fun decide(from: AssetResponse, to: AssetResponse): LineageExemptionResponse {
            admin.link(LinkKind.DERIVED_FROM, to.id, from.id)
            return admin.exempt(LineageExemptionRequest(from.id, to.id, classification.id))
        }
        admin.mark(leaves.asset("s.t.a"), classification)
        admin.mark(stays.asset("s.t.a"), classification)
        decide(leaves.asset("s.t.a"), leaves.asset("s.t.b"))
        decide(stays.asset("s.t.a"), leaves.asset("s.t.c"))
        decide(leaves.asset("s.t.a"), stays.asset("s.t.b"))
        decide(leaves.asset("s.t.a"), stays.asset("s.t.c"))
        val other = decide(stays.asset("s.t.a"), stays.asset("s.t.d"))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${leaves.database.id}").status)

        assertEquals(1L, rowsOf(classification))
        assertEquals(HttpStatusCode.OK, admin.read(other.id).status)
        val lines = listOf("b", "c", "d").map { column -> admin.exemptionEvents(stays.id("s.t.$column")).map { it.type } }
        val gone = listOf(AssetEventType.EXEMPTION_REMOVED, AssetEventType.EXEMPTION_ADDED)
        assertEquals(listOf(gone, gone, listOf(AssetEventType.EXEMPTION_ADDED)), lines)
        // The results that left have no line: nobody can read their history.
        val silent = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("SELECT count(*) FROM asset_events WHERE event_type = 'EXEMPTION_REMOVED' AND asset_id = ")
                .bindAnyId(listOf(leaves.id("s.t.b"), leaves.id("s.t.c"))).long()
        }
        assertEquals(0L, silent)
    }

    @Test
    fun `deleting a classification deletes the decisions about it, and writes no history line`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val kept = admin.addClassification()
        admin.mark(flow.from, flow.classification, kept)
        val gone = admin.exempt(flow.request())
        val stays = admin.exempt(LineageExemptionRequest(flow.from.id, flow.to.id, kept.id))

        // In use: nothing is deleted.
        assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/classifications/${flow.classification.id}").status)
        assertEquals(1L, rowsOf(flow.classification))

        admin.mark(flow.from, kept)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${flow.classification.id}").status)

        assertEquals(0L, rowsOf(flow.classification))
        assertEquals(HttpStatusCode.NotFound, admin.read(gone.id).status)
        assertEquals(HttpStatusCode.OK, admin.read(stays.id).status)
        assertEquals(
            listOf(AssetEventType.EXEMPTION_ADDED, AssetEventType.EXEMPTION_ADDED),
            admin.exemptionEvents(flow.to.id).map { it.type },
        )
    }

    @Test
    fun `the note is in no log, audit event, history entry or agent's answer, and the audit says the ids alone`() = testApplication {
        configureApp()
        startApplication()
        val (admin, adminId) = catalogAdminAndId()
        val flow = admin.flow()
        val secret = "zebra-note-" + uniqueDatabaseName("n")
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            withAuditCapture { capture ->
                val created = admin.exempt(flow.request(secret))
                val added = assertNotNull(
                    capture.awaitEvent {
                        it.message == "lineage_exemption.created" && it.hasKeyValue("exemptionId", created.id.toLong())
                    },
                )
                assertTrue(added.hasKeyValue("byUserId", adminId.toLong()))
                // A refusal changes nothing, so it leaves no line, and repeats nothing of what was sent.
                val again = admin.postJson(EXEMPTIONS, flow.request(secret))
                assertEquals(HttpStatusCode.Conflict, again.status)
                assertFalse(secret in again.bodyAsText())

                withMcpAgent(IntegrationScope.READ) { agent ->
                    for (asset in listOf(flow.from, flow.to)) {
                        val answer = agent.call("get_asset", mcpArgs("path" to asset.path))
                        assertFalse(answer.isError, answer.toString())
                        assertFalse(secret in answer.toString())
                    }
                    // No key reaches the routes, with any scope: the MCP endpoint is all a key has.
                    val asKey = jsonClient().get("$EXEMPTIONS/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${agent.key}")
                    }
                    assertEquals(HttpStatusCode.Unauthorized, asKey.status)
                }

                assertEquals(HttpStatusCode.NoContent, admin.takeBack(created.id).status)
                val removed = assertNotNull(
                    capture.awaitEvent {
                        it.message == "lineage_exemption.deleted" && it.hasKeyValue("exemptionId", created.id.toLong())
                    },
                )
                assertTrue(removed.hasKeyValue("byUserId", adminId.toLong()))
                for (event in listOf(added, removed)) {
                    assertEquals(setOf("byUserId", "exemptionId"), event.keyValuePairs.map { it.key }.toSet())
                }
                assertEquals(2, capture.events.count { it.message.startsWith("lineage_exemption.") })
                assertFalse(secret in capture.events.joinToString { "${it.message} ${it.keyValuePairs}" })
            }
            assertFalse(secret in log.text())
            // A line with no key-value pairs has null for them, which a template takes and `toString()` on it does not.
            assertFalse(secret in log.events.joinToString { "${it.keyValuePairs}" })
        } finally {
            log.detach()
        }
        for (asset in listOf(flow.from.id, flow.to.id)) {
            assertFalse(secret in admin.assetEvents(asset).toString())
        }
    }

    @Test
    fun `a mark that is being put on the result is waited for and then seen`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        val other = admin.addClassification()
        // The mark holds the result's row and waits at this other classification; the decision waits for the row.
        val held = holdLocks("SELECT id FROM classifications WHERE id = ${other.id} FOR UPDATE")
        try {
            coroutineScope {
                val marking = async(Dispatchers.IO) { admin.mark(flow.to, flow.classification, other) }
                try {
                    awaitBlockedBy(held.pid)
                    val deciding = async(Dispatchers.IO) { person.postJson(EXEMPTIONS, flow.request()) }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    val refused = deciding.await()
                    assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                } finally {
                    held.release()
                }
                marking.await()
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
        assertEquals(emptyList(), admin.exemptionEvents(flow.to.id))
    }

    @Test
    fun `clearing only a silent decision waits for a mark that is leaving the result, and is then refused`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        val decided = person.exempt(flow.request())
        admin.mark(flow.to, flow.classification)
        val other = admin.addClassification()
        // The change that takes the mark off holds the result's row and waits at this other classification.
        val held = holdLocks("SELECT id FROM classifications WHERE id = ${other.id} FOR UPDATE")
        try {
            coroutineScope {
                val unmarking = async(Dispatchers.IO) { admin.mark(flow.to, other) }
                try {
                    awaitBlockedBy(held.pid)
                    val clearing = async(Dispatchers.IO) { person.delete("$EXEMPTIONS/${decided.id}?onlySilent=true") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    val refused = clearing.await()
                    assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                } finally {
                    held.release()
                }
                unmarking.await()
            }
        } finally {
            held.release()
        }
        assertEquals(1L, rowsOf(flow.classification))
        assertEquals(listOf(AssetEventType.EXEMPTION_ADDED), admin.exemptionEvents(flow.to.id).map { it.type })
    }

    @Test
    fun `two people who decide at once make one decision, and the second is told so`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val (first, firstId) = catalogAdminAndId()
        val second = person()
        // The first is held at the foreign key of its row; it has the result's row by then.
        val held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val one = async(Dispatchers.IO) { first.postJson(EXEMPTIONS, flow.request()) }
                try {
                    awaitBlockedBy(held.pid)
                    val two = async(Dispatchers.IO) { second.postJson(EXEMPTIONS, flow.request()) }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.Created, one.await().status)
                    val refused = two.await()
                    assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
                    assertContains(refused.body<ProblemDetail>().detail.orEmpty(), "already said")
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(1L, rowsOf(flow.classification))
        assertEquals(1, admin.exemptionEvents(flow.to.id).size)
    }

    @Test
    fun `the deletion of the result's database waits for a decision and takes it along`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val (first, firstId) = catalogAdminAndId()
        val held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val deciding = async(Dispatchers.IO) { first.postJson(EXEMPTIONS, flow.request()) }
                try {
                    awaitBlockedBy(held.pid)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${flow.f.database.id}") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.Created, deciding.await().status)
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification), "no decision is left on an asset that left the catalog")
    }

    @Test
    fun `a decision and its removal each share the result's database before they write`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        // The database's row alone, which nothing else that a decision writes or locks leads to.
        val database = "SELECT id FROM databases WHERE id = ${flow.f.database.id} FOR UPDATE"
        var held = holdLocks(database)
        val decided = try {
            coroutineScope {
                val deciding = async(Dispatchers.IO) { person.exempt(flow.request()) }
                try {
                    awaitBlockedBy(held.pid)
                    assertEquals(0L, rowsOf(flow.classification))
                } finally {
                    held.release()
                }
                deciding.await()
            }
        } finally {
            held.release()
        }
        held = holdLocks(database)
        try {
            coroutineScope {
                val removing = async(Dispatchers.IO) { person.takeBack(decided.id) }
                try {
                    awaitBlockedBy(held.pid)
                    assertEquals(1L, rowsOf(flow.classification))
                } finally {
                    held.release()
                }
                assertEquals(HttpStatusCode.NoContent, removing.await().status)
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
    }

    /**
     * The deletion holds its database's row from its first statement; here it is stopped further on, at a row the holder has, so that
     * the other writer is seen to queue behind it.
     */
    @Test
    fun `a decision and its removal wait for a database that is being deleted, and then find nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val person = person()
        // The deletion stops where it marks the assets.
        val asset = holdLocks("SELECT id FROM assets WHERE id = ${flow.to.id} FOR UPDATE")
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${flow.f.database.id}") }
                try {
                    awaitBlockedBy(asset.pid)
                    val deciding = async(Dispatchers.IO) { person.postJson(EXEMPTIONS, flow.request()) }
                    awaitBlockedBehindWaiterOf(asset.pid)
                    asset.release()
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                    assertEquals(HttpStatusCode.NotFound, deciding.await().status)
                } finally {
                    asset.release()
                }
            }
        } finally {
            asset.release()
        }
        assertEquals(0L, rowsOf(flow.classification))

        val again = admin.flow()
        val decided = person.exempt(again.request())
        // The deletion stops where it takes the decisions along.
        val decision = holdLocks("SELECT id FROM lineage_exemptions WHERE id = ${decided.id} FOR UPDATE")
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${again.f.database.id}") }
                try {
                    awaitBlockedBy(decision.pid)
                    val removing = async(Dispatchers.IO) { person.takeBack(decided.id) }
                    awaitBlockedBehindWaiterOf(decision.pid)
                    assertEquals(1L, rowsOf(again.classification), "nothing is deleted while the decision is held")
                    decision.release()
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                    assertEquals(HttpStatusCode.NotFound, removing.await().status)
                } finally {
                    decision.release()
                }
            }
        } finally {
            decision.release()
        }
        assertEquals(0L, rowsOf(again.classification))
    }

    @Test
    fun `the deletion of the result's database waits for a removal that holds it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val (first, firstId) = catalogAdminAndId()
        val decided = first.exempt(flow.request())
        // The removal is held at the foreign key of its history line; it shares the database by then.
        val held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val removing = async(Dispatchers.IO) { first.takeBack(decided.id) }
                try {
                    awaitBlockedBy(held.pid)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${flow.f.database.id}") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.NoContent, removing.await().status)
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
    }

    /** A column of one database derived from a marked column of another: the flow a decision is made about, whose ends can part. */
    private class Across(
        val source: Fixture,
        val result: Fixture,
        val classification: ClassificationResponse,
    ) {
        val from = source.id("s.source.id")
        val to = result.id("s.result.id")

        fun request() = LineageExemptionRequest(from, to, classification.id)
    }

    private suspend fun HttpClient.across(): Across {
        val source = fixture(schema("s", table("source", "id")))
        val result = fixture(schema("s", table("result", "id")))
        link(LinkKind.DERIVED_FROM, result.id("s.result.id"), source.id("s.source.id"), COPY)
        val classification = addClassification()
        mark(source.asset("s.source.id"), classification)
        return Across(source, result, classification)
    }

    @Test
    fun `a damaged database takes the decisions about what comes from it along, and the line still names the source`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.across()
        admin.exempt(flow.request())
        DamagedRows.forget()
        try {
            damage("databases", "engine = 'NOT_OURS'", flow.source.database.id)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${flow.source.database.id}").status)
        } finally {
            damage("databases", "engine = 'POSTGRESQL'", flow.source.database.id)
            DamagedRows.forget()
        }
        assertEquals(0L, rowsOf(flow.classification))
        val removed = admin.exemptionEvents(flow.to).first()
        assertEquals(AssetEventType.EXEMPTION_REMOVED, removed.type)
        assertEquals(flow.source.asset("s.source.id").path, removed.params["other"])
    }

    @Test
    fun `a decision waits for the deletion of the source's database, and then finds nothing to decide about`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.across()
        val person = person()
        // The deletion stops where it marks the assets, after it took the decisions along.
        val held = holdLocks("SELECT id FROM assets WHERE id = ${flow.from} FOR SHARE")
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${flow.source.database.id}") }
                try {
                    awaitBlockedBy(held.pid)
                    val deciding = async(Dispatchers.IO) { person.postJson(EXEMPTIONS, flow.request()) }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                    assertEquals(HttpStatusCode.NotFound, deciding.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
        assertEquals(emptyList(), admin.exemptionEvents(flow.to))
    }

    @Test
    fun `the deletion of the source's database waits for a decision that is being made, and takes it along`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.across()
        val (first, firstId) = catalogAdminAndId()
        // The decision has judged the flow and is held at the foreign key of its row, after those of its two columns.
        val held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val deciding = async(Dispatchers.IO) { first.postJson(EXEMPTIONS, flow.request()) }
                try {
                    awaitBlockedBy(held.pid)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/databases/${flow.source.database.id}") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.Created, deciding.await().status)
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
        assertEquals(
            listOf(AssetEventType.EXEMPTION_REMOVED, AssetEventType.EXEMPTION_ADDED),
            admin.exemptionEvents(flow.to).map { it.type },
        )
    }

    /** They hold no lock in common but the decision's own row, and one of them removes it: there is one line, and no circle. */
    @Test
    fun `a removal that meets the deletion of the source's database leaves one line, whichever comes first`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        for (removalFirst in listOf(true, false)) {
            val flow = admin.across()
            val decided = person.exempt(flow.request())
            val held = holdLocks("SELECT id FROM lineage_exemptions WHERE id = ${decided.id} FOR UPDATE")
            try {
                coroutineScope {
                    val removal: suspend () -> HttpResponse = { person.takeBack(decided.id) }
                    val deletion: suspend () -> HttpResponse = { admin.delete("/api/v1/databases/${flow.source.database.id}") }
                    val (one, two) = if (removalFirst) removal to deletion else deletion to removal
                    val first = async(Dispatchers.IO) { one() }
                    try {
                        awaitBlockedBy(held.pid)
                        val second = async(Dispatchers.IO) { two() }
                        awaitBlockedBehindWaiterOf(held.pid)
                        held.release()
                        assertEquals(HttpStatusCode.NoContent, first.await().status)
                        assertEquals(if (removalFirst) HttpStatusCode.NoContent else HttpStatusCode.NotFound, second.await().status)
                    } finally {
                        held.release()
                    }
                }
            } finally {
                held.release()
            }
            assertEquals(0L, rowsOf(flow.classification))
            assertEquals(1, admin.exemptionEvents(flow.to).count { it.type == AssetEventType.EXEMPTION_REMOVED })
        }
    }

    @Test
    fun `a removal and the deletion of its classification wait for each other, whichever comes first`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (first, firstId) = catalogAdminAndId()

        // The removal first: held at the foreign key of its history line, with the row deleted.
        val flow = admin.flow()
        val decided = first.exempt(flow.request())
        admin.mark(flow.from)
        var held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val removing = async(Dispatchers.IO) { first.takeBack(decided.id) }
                try {
                    awaitBlockedBy(held.pid)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/classifications/${flow.classification.id}") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.NoContent, removing.await().status)
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(
            listOf(AssetEventType.EXEMPTION_REMOVED, AssetEventType.EXEMPTION_ADDED),
            admin.exemptionEvents(flow.to.id).map { it.type },
        )

        // The classification first: it has removed the decision and is held before it says that the classification is deleted.
        val again = admin.flow()
        val taken = first.exempt(again.request())
        admin.mark(again.from)
        held = holdLocks("LOCK TABLE classifications IN SHARE MODE")
        try {
            coroutineScope {
                val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/classifications/${again.classification.id}") }
                try {
                    awaitBlockedBy(held.pid)
                    val removing = async(Dispatchers.IO) { first.takeBack(taken.id) }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                    assertEquals(HttpStatusCode.NotFound, removing.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(again.classification))
        assertEquals(listOf(AssetEventType.EXEMPTION_ADDED), admin.exemptionEvents(again.to.id).map { it.type })
    }

    @Test
    fun `the deletion of a classification waits for a decision that holds it, and leaves no row behind`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val flow = admin.flow()
        val (first, firstId) = catalogAdminAndId()
        val held = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val deciding = async(Dispatchers.IO) { first.postJson(EXEMPTIONS, flow.request()) }
                try {
                    awaitBlockedBy(held.pid)
                    // The decision has judged the flow. The mark goes now, so the classification is unused and may be deleted.
                    admin.mark(flow.from)
                    val deleting = async(Dispatchers.IO) { admin.delete("/api/v1/classifications/${flow.classification.id}") }
                    awaitBlockedBehindWaiterOf(held.pid)
                    held.release()
                    assertEquals(HttpStatusCode.Created, deciding.await().status)
                    assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                } finally {
                    held.release()
                }
            }
        } finally {
            held.release()
        }
        assertEquals(0L, rowsOf(flow.classification))
    }
}
