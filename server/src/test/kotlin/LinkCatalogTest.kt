package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetList
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DuplicateCandidate
import ch.nokillswit.catalog.DuplicateCandidateServiceKey
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.NOTES_AT_A_TIME
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.noticeDamagedDatabases
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** Links people enter between tables and columns, the links a database declares, and the duplicate candidates they settle. */
class LinkCatalogTest {
    private suspend fun HttpClient.refusedLink(request: LinkRequest, status: HttpStatusCode, message: String) {
        val response = postJson("/api/v1/links", request)
        assertEquals(status, response.status, message)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    private suspend fun HttpClient.linksOf(assetId: UInt): LinkList {
        val response = get("/api/v1/assets/$assetId/links")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun `a link between two columns is created, read back, and is history for both ends`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")

        val response = admin.postJson(
            "/api/v1/links",
            LinkRequest(LinkKind.DERIVED_FROM, source.id, target.id, LinkTransformation.AGGREGATED, "  summed per customer  "),
        )

        assertEquals(HttpStatusCode.Created, response.status)
        val link = response.body<LinkResponse>()
        assertEquals("/api/v1/links/${link.id}", response.headers[HttpHeaders.Location])
        assertEquals(LinkKind.DERIVED_FROM, link.kind)
        assertEquals(LinkProvenance.USER, link.provenance)
        assertEquals(LinkTransformation.AGGREGATED, link.transformation)
        assertEquals("summed per customer", link.note)
        assertEquals("Test", link.createdByName)
        assertNull(link.constraintName)
        assertEquals(source.path, link.source.path)
        assertEquals(AssetKind.COLUMN, link.target.kind)
        assertEquals(link, admin.get("/api/v1/links/${link.id}").body<LinkResponse>())
        assertEquals(listOf(link), admin.linksOf(source.id).items)
        assertEquals(listOf(link), admin.linksOf(target.id).items)
        assertEquals(false, admin.linksOf(target.id).truncated)

        for ((asset, direction) in listOf(source to "OUT", target to "IN")) {
            val event = admin.assetEvents(asset.id).single()
            assertEquals(AssetEventType.LINK_ADDED, event.type)
            assertEquals(direction, event.params["direction"])
            assertEquals("AGGREGATED", event.params["transformation"])
        }
    }

    @Test
    fun `a table's links include those of its columns`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val one = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val two = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val link = admin.addLink(LinkKind.DUPLICATES, one.id, two.id)

        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val kinds = admin.linksOf(customers.id).items.map { it.kind }
        assertEquals(setOf(LinkKind.DUPLICATES, LinkKind.REFERENCES), kinds.toSet(), "the column's link and the table's own")
        assertTrue(link.id in admin.linksOf(customers.id).items.map { it.id })
        assertEquals(emptyList(), admin.linksOf(admin.assetAt(db.id, "${db.name}.public").id).items, "only tables and columns carry links")
    }

    @Test
    fun `a duplicates link is one link whichever end is named first`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val a = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val b = admin.assetAt(db.id, "${db.name}.public.customers.name")
        val (low, high) = listOf(a, b).sortedBy { it.id }

        val link = admin.addLink(LinkKind.DUPLICATES, high.id, low.id)

        assertEquals(low.id, link.source.id, "stored from the lower id to the higher")
        assertEquals(high.id, link.target.id)
        admin.refusedLink(LinkRequest(LinkKind.DUPLICATES, low.id, high.id), HttpStatusCode.Conflict, "This link already exists")
        admin.refusedLink(LinkRequest(LinkKind.DUPLICATES, high.id, low.id), HttpStatusCode.Conflict, "This link already exists")
        assertEquals(1, admin.linksOf(low.id).items.count { it.kind == LinkKind.DUPLICATES })
    }

    @Test
    fun `a link that exists already is a 409, but the other direction of a directed one is a new link`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val a = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val b = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.addLink(LinkKind.REFERENCES, a.id, b.id)

        admin.refusedLink(LinkRequest(LinkKind.REFERENCES, a.id, b.id, note = "again"), HttpStatusCode.Conflict, "This link already exists")
        val reverse = admin.addLink(LinkKind.REFERENCES, b.id, a.id)
        val sameEnds = admin.addLink(LinkKind.DERIVED_FROM, a.id, b.id)

        assertEquals(b.id, reverse.source.id)
        assertEquals(LinkKind.DERIVED_FROM, sameEnds.kind)
        assertEquals(3, admin.linksOf(a.id).items.size)
    }

    @Test
    fun `a link that cannot join its ends is a 400 that says why`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val column = assets.getValue("${db.name}.public.customers.email")
        val other = assets.getValue("${db.name}.public.orders.total")
        val table = assets.getValue("${db.name}.public.customers")
        val schema = assets.getValue("${db.name}.public")

        admin.refusedLink(LinkRequest(LinkKind.REFERENCES, column.id, column.id), HttpStatusCode.BadRequest, "two different ends")
        admin.refusedLink(LinkRequest(LinkKind.REFERENCES, column.id, table.id), HttpStatusCode.BadRequest, "two tables or two columns")
        admin.refusedLink(
            LinkRequest(LinkKind.REFERENCES, schema.id, assets.getValue(db.name).id),
            HttpStatusCode.BadRequest,
            "two tables or two columns",
        )
        admin.refusedLink(LinkRequest(LinkKind.REFERENCES, column.id, 999_999_999u), HttpStatusCode.BadRequest, "Unknown asset: 999999999")
        admin.refusedLink(LinkRequest(LinkKind.REFERENCES, 999_999_999u, column.id), HttpStatusCode.BadRequest, "Unknown asset: 999999999")
        admin.refusedLink(
            LinkRequest(LinkKind.REFERENCES, column.id, other.id, LinkTransformation.COPY),
            HttpStatusCode.BadRequest,
            "transformation is only for DERIVED_FROM links",
        )
        admin.refusedLink(
            LinkRequest(LinkKind.REFERENCES, column.id, other.id, note = "n".repeat(2_001)),
            HttpStatusCode.BadRequest,
            "note must be at most 2000",
        )
        assertEquals(emptyList(), admin.linksOf(column.id).items)
        assertEquals(
            HttpStatusCode.Unauthorized,
            jsonClient().postJson("/api/v1/links", LinkRequest(LinkKind.REFERENCES, column.id, other.id)).status,
        )
    }

    @Test
    fun `a column that left its database cannot be linked, and its links stay readable`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val live = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val link = admin.addLink(LinkKind.DERIVED_FROM, view.id, live.id)
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        admin.refusedLink(LinkRequest(LinkKind.DUPLICATES, view.id, live.id), HttpStatusCode.BadRequest, "no longer in its database")
        val stillThere = admin.get("/api/v1/links/${link.id}").body<LinkResponse>()
        assertEquals(AssetState.REMOVED, stillThere.source.state)
        assertEquals(AssetState.ACTIVE, stillThere.target.state)
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(note = "kept")).status)
    }

    @Test
    fun `an update changes the note and the transformation, and one that changes nothing leaves no history`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val link = admin.addLink(LinkKind.DERIVED_FROM, source.id, target.id)

        val changed = admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(LinkTransformation.COPY, " same values "))
        assertEquals(HttpStatusCode.NoContent, changed.status)
        val after = admin.get("/api/v1/links/${link.id}").body<LinkResponse>()
        assertEquals(LinkTransformation.COPY, after.transformation)
        assertEquals("same values", after.note)
        assertEquals(link.createdAt, after.createdAt)
        assertEquals(AssetEventType.LINK_CHANGED, admin.assetEvents(source.id).first().type)

        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(LinkTransformation.COPY, "same values")).status,
        )
        assertEquals(2, admin.assetEvents(source.id).size, "added and changed, nothing for the repeat")

        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest()).status)
        val cleared = admin.get("/api/v1/links/${link.id}").body<LinkResponse>()
        assertNull(cleared.transformation)
        assertNull(cleared.note)

        val plain = admin.addLink(LinkKind.REFERENCES, source.id, target.id)
        val refused = admin.putJson("/api/v1/links/${plain.id}", LinkUpdateRequest(LinkTransformation.COPY))
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertContains(refused.body<ProblemDetail>().detail.orEmpty(), "only for DERIVED_FROM")
        assertEquals(
            HttpStatusCode.BadRequest,
            admin.putJson("/api/v1/links/${plain.id}", LinkUpdateRequest(note = "n".repeat(2_001))).status,
        )
        assertEquals(HttpStatusCode.NotFound, admin.putJson("/api/v1/links/999999999", LinkUpdateRequest()).status)
    }

    /** What the newest history line of [asset] says of the fields that changed: `changed` and every `<field>.from`/`.to`. */
    private suspend fun HttpClient.changeOf(asset: UInt): Map<String, String> {
        val event = assetEvents(asset).maxBy { it.id }
        assertEquals(AssetEventType.LINK_CHANGED, event.type)
        return event.params.filterKeys { it == "changed" || it.endsWith(".from") || it.endsWith(".to") }
    }

    @Test
    fun `a changed link's history says what it said before, only of what changed, on both ends and in full`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        val target = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val link = admin.addLink(LinkKind.DERIVED_FROM, source.id, target.id)
        val long = "a".repeat(MAX_NOTE_LENGTH - 8) + "\n\"end\"\\"
        assertEquals(MAX_NOTE_LENGTH - 1, long.length)
        val longest = "b".repeat(MAX_NOTE_LENGTH)
        suspend fun edit(transformation: LinkTransformation?, note: String?): Map<String, String> {
            val response = admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(transformation, note))
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
            val said = admin.changeOf(source.id)
            assertEquals(said, admin.changeOf(target.id), "the same on both ends")
            return said
        }

        // Where there was none there is no `from`.
        assertEquals(
            mapOf("changed" to "transformation,note", "transformation.to" to "COPY", "note.to" to long),
            edit(LinkTransformation.COPY, long),
        )
        // The note alone, both sides whole, past the bound that other values are named only beyond.
        assertEquals(
            mapOf("changed" to "note", "note.from" to long, "note.to" to longest),
            edit(LinkTransformation.COPY, longest),
        )
        assertEquals(
            mapOf("changed" to "transformation", "transformation.from" to "COPY", "transformation.to" to "AGGREGATED"),
            edit(LinkTransformation.AGGREGATED, longest),
        )
        assertEquals("AGGREGATED", admin.assetEvents(source.id).maxBy { it.id }.params["transformation"], "as before")
        // Where it was cleared there is no `to`.
        assertEquals(
            mapOf("changed" to "transformation,note", "transformation.from" to "AGGREGATED", "note.from" to longest),
            edit(null, null),
        )
        val added = admin.assetEvents(source.id).minBy { it.id }
        assertEquals(AssetEventType.LINK_ADDED to null, added.type to added.params["changed"])
    }

    @Test
    fun `a deleted link is gone and recorded, and anybody signed in may enter and remove links`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val db = admin.shopDatabase()
        val source = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val target = admin.assetAt(db.id, "${db.name}.public.customers.name")

        // The whole note stays readable at both ends, however long it is: it goes with the link and could be read nowhere else.
        val note = "Found by hand.\n" + "n".repeat(MAX_NOTE_LENGTH - 15)
        val link = user.addLink(LinkKind.DUPLICATES, source.id, target.id)
        assertEquals(HttpStatusCode.NoContent, user.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(note = note)).status)
        assertEquals(HttpStatusCode.NoContent, user.delete("/api/v1/links/${link.id}").status)

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/links/${link.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/links/${link.id}").status)
        assertEquals(AssetEventType.LINK_REMOVED, admin.assetEvents(source.id).first().type)
        assertEquals(AssetEventType.LINK_REMOVED, admin.assetEvents(target.id).first().type)
        for (end in listOf(source, target)) assertEquals(note, admin.assetEvents(end.id).first().params["note"])

        // Where there was none, nothing is said of one.
        val bare = admin.addLink(LinkKind.DUPLICATES, source.id, target.id)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/${bare.id}").status)
        assertFalse("note" in admin.assetEvents(source.id).first().params)
        admin.addLink(LinkKind.DUPLICATES, source.id, target.id)
    }

    @Test
    fun `a link the database declares cannot be created again by hand`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val declared = admin.linksOf(admin.assetAt(db.id, "${db.name}.public.orders").id).items.single { it.kind == LinkKind.REFERENCES }

        admin.refusedLink(
            LinkRequest(LinkKind.REFERENCES, declared.source.id, declared.target.id),
            HttpStatusCode.Conflict,
            "The database already declares this link",
        )
        assertEquals(HttpStatusCode.Conflict, admin.putJson("/api/v1/links/${declared.id}", LinkUpdateRequest()).status)
        assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/links/${declared.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/links/999999999").status)
    }

    @Test
    fun `links reach across databases`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val one = admin.shopDatabase()
        val two = admin.shopDatabase()
        val a = admin.assetAt(one.id, "${one.name}.public.customers")
        val b = admin.assetAt(two.id, "${two.name}.public.customers")

        val link = admin.addLink(LinkKind.DUPLICATES, a.id, b.id)

        assertEquals(setOf(one.id, two.id), setOf(link.source.databaseId, link.target.databaseId))
        assertEquals(1, admin.linksOf(b.id).items.count { it.kind == LinkKind.DUPLICATES })
    }

    @Test
    fun `every link lost with a deleted database leaves its own note, also when they are read in several rounds`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val kept = admin.shopDatabase()
        val gone = admin.addDatabase()
        val count = NOTES_AT_A_TIME + 1
        val wide = TableSnapshot("wide", columns = (1..count).map { columnOf("c$it", "integer") })
        admin.importSchemas(gone.id, SchemaSnapshot("public", tables = listOf(wide)))
        val here = admin.assetAt(kept.id, "${kept.name}.public.customers.email")
        suspendTransaction(sharedDatabaseForTests()) {
            SqlText(
                "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, note, " +
                    "created_by, created_at) SELECT 'DERIVED_FROM', v.id, h.id, v.table_id, h.table_id, 'USER', 'note of ' || h.id, ",
            ).bind(adminId).sql(", 0 FROM assets v, assets h WHERE v.id = ").bind(here.id)
                .sql(" AND h.kind = 'COLUMN' AND h.database_id = ").bind(gone.id).execute()
        }

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${gone.id}").status)

        val told = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("SELECT count(*) AS n FROM asset_events WHERE event_type = 'LINK_REMOVED' AND asset_id = ").bind(here.id)
                .sql(" AND CAST(params AS jsonb) ->> 'note' = 'note of ' || (CAST(params AS jsonb) ->> 'otherId')")
                .rows { it.long("n") }.single()
        }
        assertEquals(count.toLong(), told)
    }

    @Test
    fun `a database that is deleted leaves a line in the history of what its links led to`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val kept = admin.shopDatabase()
        val gone = admin.shopDatabase()
        val here = admin.assetAt(kept.id, "${kept.name}.public.customers.email")
        val there = admin.assetAt(gone.id, "${gone.name}.public.customers.email")
        val noted = admin.addLink(LinkKind.DERIVED_FROM, there.id, here.id)
        val edited = admin.putJson("/api/v1/links/${noted.id}", LinkUpdateRequest(note = "Loaded at night"))
        assertEquals(HttpStatusCode.NoContent, edited.status)
        val copy = admin.assetAt(kept.id, "${kept.name}.public.customers")
        admin.addLink(LinkKind.DERIVED_FROM, copy.id, admin.assetAt(gone.id, "${gone.name}.public.customers").id)

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${gone.id}").status)

        val source = admin.assetEvents(here.id).first()
        assertEquals(AssetEventType.LINK_REMOVED, source.type)
        val expected = mapOf(
            "kind" to "DERIVED_FROM", "direction" to "IN", "other" to there.path, "otherId" to "${there.id}", "note" to "Loaded at night",
        )
        assertEquals(expected, source.params)
        val bare = admin.assetEvents(copy.id).first().params
        assertEquals("OUT" to null, bare["direction"] to bare["note"])
        assertEquals(emptyList(), admin.linksOf(here.id).items)
        val inside = admin.assetAt(kept.id, "${kept.name}.public.orders")
        assertEquals(emptyList(), admin.assetEvents(inside.id), "nothing is written where nothing was lost")
    }

    // --- duplicate candidates -----------------------------------------------------------------------------------------

    /** Names carry [tag] because the per-column candidates look across every database of the catalog. */
    private fun candidatesSchema(tag: String) = SchemaSnapshot(
        "public",
        tables = listOf(
            TableSnapshot(
                "a",
                columns = listOf(columnOf("user_$tag", "integer"), columnOf("email_$tag", "text"), columnOf("id", "integer", false)),
                keys = listOf(pkOf("a", "id")),
            ),
            TableSnapshot(
                "b",
                columns = listOf(columnOf("User$tag", "integer"), columnOf("EMAIL_$tag", "text"), columnOf("id", "integer", false)),
                keys = listOf(pkOf("b", "id")),
            ),
            TableSnapshot(
                "c",
                columns = listOf(columnOf("email$tag", "text"), columnOf("note", "text"), columnOf("id", "integer", false)),
                keys = listOf(pkOf("c", "id")),
            ),
            TableSnapshot(
                "d",
                columns = listOf(columnOf("email_$tag", "character varying(10)"), columnOf("a_id", "integer")),
                references = listOf(fkOf("d_a_fk", "a_id", "a")),
            ),
        ),
    )

    private fun newTag() = java.util.UUID.randomUUID().toString().take(8).filter { it.isLetterOrDigit() }.lowercase()

    private suspend fun HttpClient.candidates(databaseId: UInt, query: String = ""): PageResponse<DuplicateCandidate> {
        val response = get("/api/v1/duplicate-candidates?databaseId=$databaseId$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun `columns of different tables with the same folded name and type are candidates, keys are not`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val tag = newTag()
        admin.importSchemas(db.id, candidatesSchema(tag))

        val page = admin.candidates(db.id)

        assertEquals(2L, page.total)
        val (email, user) = page.items
        assertEquals("text", email.dataType)
        assertEquals(3, email.count, "the same name in a column of another type is not the same data")
        assertEquals(setOf("a", "b", "c"), email.columns.map { it.path.split(".")[2] }.toSet())
        assertEquals("integer", user.dataType)
        assertEquals(2, user.count)
        assertEquals(setOf("${db.name}.public.a.user_$tag", "${db.name}.public.b.User$tag"), user.columns.map { it.path }.toSet())
        assertTrue(page.items.none { it.name == "id" || it.name == "a_id" }, "primary and foreign keys are left out")

        assertEquals(listOf("integer"), admin.candidates(db.id, "&q=user").items.map { it.dataType })
        assertEquals(0L, admin.candidates(db.id, "&q=nothing-like-it").total)
        val second = admin.candidates(db.id, "&pageSize=1&page=2")
        assertEquals(2L, second.total)
        assertEquals(listOf("integer"), second.items.map { it.dataType })
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/duplicate-candidates?databaseId=x").status)
    }

    @Test
    fun `a confirmed duplicate stops being a candidate, in the list and for the column`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val tag = newTag()
        admin.importSchemas(db.id, candidatesSchema(tag))
        val assets = admin.assetsByPath(db.id)
        val aEmail = assets.getValue("${db.name}.public.a.email_$tag")
        val bEmail = assets.getValue("${db.name}.public.b.EMAIL_$tag")
        val cEmail = assets.getValue("${db.name}.public.c.email$tag")

        val before = admin.get("/api/v1/assets/${aEmail.id}/duplicate-candidates").body<AssetList>()
        assertEquals(setOf(bEmail.id, cEmail.id), before.items.map { it.id }.toSet())

        admin.addLink(LinkKind.DUPLICATES, bEmail.id, aEmail.id)

        val after = admin.get("/api/v1/assets/${aEmail.id}/duplicate-candidates").body<AssetList>()
        assertEquals(listOf(cEmail.id), after.items.map { it.id })
        val text = admin.candidates(db.id).items.single { it.dataType == "text" }
        assertEquals(listOf(cEmail.id, aEmail.id, bEmail.id), text.columns.map { it.id }, "the open one first, then what it may copy")
        assertEquals(listOf(aEmail.id, bEmail.id), text.linkedIds)
        assertEquals(
            listOf(cEmail.id),
            admin.get("/api/v1/assets/${bEmail.id}/duplicate-candidates").body<AssetList>().items.map { it.id },
        )

        admin.addLink(LinkKind.DUPLICATES, cEmail.id, aEmail.id)
        assertEquals(listOf("integer"), admin.candidates(db.id).items.map { it.dataType }, "every column of the group is linked")

        val schema = candidatesSchema(tag)
        val withoutA = schema.tables.map { t -> if (t.name == "a") t.copy(columns = t.columns.filter { "email" !in it.name }) else t }
        admin.importSchemas(db.id, schema.copy(tables = withoutA))
        val rest = admin.candidates(db.id).items.single { it.dataType == "text" }
        assertEquals(setOf(bEmail.id, cEmail.id), rest.columns.map { it.id }.toSet(), "linked only to a column that is gone")
        assertEquals(emptyList(), rest.linkedIds)
    }

    @Test
    fun `a group lists the columns that were counted, and no other database's or spelling's`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tag = newTag()
        fun tables(vararg columns: String) =
            SchemaSnapshot(
                "public",
                tables = columns.mapIndexed { n, name -> TableSnapshot("t$n", columns = listOf(columnOf(name, "text"))) },
            )
        val (here, there) = admin.addDatabase() to admin.addDatabase()
        admin.importSchemas(here.id, tables("zip_code$tag", "zip_code$tag", "zipcode$tag"))
        admin.importSchemas(there.id, tables("zip_code$tag", "zip_code$tag"))

        val inDatabase = admin.candidates(here.id).items.single()
        assertEquals(3, inDatabase.count)
        val tables = inDatabase.columns.map { it.path.substringBeforeLast('.') }
        assertEquals(listOf("t0", "t1", "t2").map { "${here.name}.public.$it" }, tables)

        val searched = admin.candidates(here.id, "&q=zip_code$tag").items.single()
        assertEquals(2, searched.count)
        assertEquals(listOf("zip_code$tag", "zip_code$tag"), searched.columns.map { it.name })
    }

    @Test
    fun `a page of groups costs the statements of a page of one, and a group lists twenty columns at most`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val tag = newTag()
        // One group wider than a group lists, and three of two columns.
        val tables = (1..23).map { n ->
            val pairs = if (n <= 2) listOf("pair1", "pair2", "pair3").map { columnOf("${it}_$tag", "text") } else emptyList()
            val columns = listOf(columnOf("wide_$tag", "text"), columnOf("id", "integer", false)) + pairs
            TableSnapshot("t$n", columns = columns, keys = listOf(pkOf("t$n", "id")))
        }
        admin.importSchemas(db.id, SchemaSnapshot("public", tables = tables))
        val wide = admin.assetAt(db.id, "${db.name}.public.t1.wide_$tag")
        admin.addLink(LinkKind.DUPLICATES, wide.id, admin.assetAt(db.id, "${db.name}.public.t2.wide_$tag").id)

        val page = admin.candidates(db.id)

        assertEquals(listOf(23, 2, 2, 2), page.items.map { it.count })
        assertEquals(listOf("wide_$tag"), page.items.take(1).map { it.name })
        val listed = page.items.first().columns.map { it.path.split(".")[2] }
        // The open columns come first, by path, and there are more than twenty of them: the linked pair is not listed.
        val open = (3..23).map { "t$it" }.sorted()
        assertEquals(open.take(20), listed)
        assertEquals(emptyList(), page.items.first().linkedIds)
        assertEquals(2, page.items[1].columns.size)

        val service = application.attributes[DuplicateCandidateServiceKey]
        val database = application.attributes[DatabaseKey]
        suspend fun statements(pageSize: Int) = suspendTransaction(database) {
            // A read of assets looks for damaged databases every ten seconds, one statement more: it is done before the count starts.
            noticeDamagedDatabases()
            val transaction = TransactionManager.current()
            val before = transaction.statementCount
            val groups = service.list(null, db.id, PageRequest(1, pageSize, emptyList()), Reach.EVERYTHING).items.size
            groups to transaction.statementCount - before
        }
        val (one, forOne) = statements(1)
        val (four, forFour) = statements(4)
        assertEquals(1, one)
        assertEquals(4, four)
        assertTrue(forOne > 0, "the statements of the page are counted")
        assertEquals(forOne, forFour, "the number of statements does not grow with the number of groups")
    }

    @Test
    fun `a column's candidates are empty for a table or a removed column, and a missing asset is a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val tag = newTag()
        admin.importSchemas(db.id, candidatesSchema(tag))
        val table = admin.assetAt(db.id, "${db.name}.public.a")
        val column = admin.assetAt(db.id, "${db.name}.public.a.email_$tag")

        assertEquals(emptyList(), admin.get("/api/v1/assets/${table.id}/duplicate-candidates").body<AssetList>().items)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/999999999/duplicate-candidates").status)

        val schema = candidatesSchema(tag)
        val withoutEmail = schema.tables.first().copy(columns = schema.tables.first().columns.filter { it.name != "email_$tag" })
        admin.importSchemas(db.id, schema.copy(tables = listOf(withoutEmail) + schema.tables.drop(1)), complete = true)
        assertEquals(AssetState.REMOVED, admin.assetDetail(column.id).asset.state)
        assertEquals(emptyList(), admin.get("/api/v1/assets/${column.id}/duplicate-candidates").body<AssetList>().items)
    }
}
