package ch.nokillswit

import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.Reach
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestedOriginNote
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionStatus
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The list of suggestions: its order and paging, its 400 paths, every filter, and every condition a pending suggestion can be in.
 * Suggestions are made through the service (the route of an agent comes later) and decided by hand in the table (a decision comes
 * later); every test reads through its own database, because the table is shared by the whole suite.
 */
class SuggestionListTest {
    private class Key(val clientId: UInt, val serviceUserId: UInt, val name: String)

    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String) = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun id(path: String) = asset(path).id

        /** The suggestions of this database, newest `&`-parameters last. */
        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private suspend fun key(block: suspend (Key) -> Unit) {
        val owner = TestUsers.seed(uniqueEmail("list-owner"), "pw", role = UserRole.ADMIN)
        val name = "list-${UUID.randomUUID().toString().take(8)}"
        val created = TestIntegrationClients.service.create(name, owner, IntegrationScope.WRITE)
        try {
            block(Key(created.id, created.serviceUserId, name))
        } finally {
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    private suspend fun Key.suggest(vararg facts: SuggestedFact) =
        TestSuggestions.service.suggest(clientId, serviceUserId, facts.toList(), Reach.EVERYTHING)

    /** Decides a pending suggestion as only a later step will: by hand, in the table. */
    private suspend fun decide(id: UInt, status: SuggestionStatus, decidedBy: UInt, reason: String? = null, at: Long = 1_000) =
        suspendTransaction(sharedDatabaseForTests()) {
            val sql = SqlText("UPDATE suggestions SET status = ").bind(status.name).sql(", decided_at = ").bind(at)
                .sql(", decided_by = ").bind(decidedBy).sql(", reason = ")
            (reason?.let { sql.bind(it) } ?: sql.sql("NULL")).sql(" WHERE id = ").bind(id).execute()
        }

    /** The import that no longer finds the view: its columns are REMOVED. */
    private suspend fun HttpClient.dropTheView(databaseId: UInt) =
        importSchemas(databaseId, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

    /** A row as no step of the application writes it yet, or never will: [fields] are column names and their values, text or number. */
    private suspend fun insertRow(
        key: Key,
        asset: AssetResponse,
        kind: String,
        action: String,
        subject: String,
        vararg fields: Pair<String, Any>,
    ) = suspendTransaction(sharedDatabaseForTests()) {
        val sql = SqlText(
            "INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, status, created_at" +
                fields.joinToString("") { ", ${it.first}" } + ") VALUES (",
        ).bind(key.clientId).sql(", ").bind(key.serviceUserId).sql(", ").bind(asset.id).sql(", ").bind(asset.path).sql(", ")
            .bind(kind).sql(", ").bind(action).sql(", ").bind(subject).sql(", 'PENDING', 1")
        fields.forEach { (_, value) -> sql.sql(", "); if (value is UInt) sql.bind(value) else sql.bind(value.toString()) }
        sql.sql(")").execute()
    }

    private fun SuggestionPage.kinds() = items.map { it.kind }

    @Test
    fun `a reviewer sees each suggestion with its asset, its table, what it says now and who made it, in the order of the catalog`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val email = shop.asset("customers.email")
                    val name = shop.asset("customers.name")
                    val table = shop.asset("customers")
                    val classification = shop.admin.addClassification()
                    shop.admin.annotateAsset(name, description = "Zażółć gęślą")
                    shop.admin.annotateAsset(table, description = "Old table text")
                    key.suggest(
                        SuggestedDescription(name.id, "The full name"),
                        SuggestedDescription(email.id, "The address people sign in with"),
                        SuggestedOrigin(email.id, DataOrigin.API_IMPORT),
                        SuggestedClassification(email.id, classification.id, add = true),
                        SuggestedOriginNote(table.id, "From the signup form"),
                        SuggestedDescription(table.id, null),
                    )

                    val page = shop.list()
                    assertEquals(6L, page.total)
                    assertEquals(1, page.page)
                    assertEquals(20, page.pageSize)
                    // The table first, then its columns by position; several suggestions of one asset by what they are about.
                    assertEquals(listOf(table.id, table.id, email.id, email.id, email.id, name.id), page.items.map { it.asset.id })
                    page.items.groupBy { it.asset.id }.values.forEach { group ->
                        val order = listOf("CLASSIFICATION", "DESCRIPTION", "ORIGIN", "ORIGIN_NOTE")
                        assertEquals(group.map { it.kind.name }.sortedBy(order::indexOf), group.map { it.kind.name })
                    }

                    val description = page.items.single { it.asset.id == email.id && it.kind == SuggestionKind.DESCRIPTION }
                    assertEquals(SuggestionStatus.PENDING, description.status)
                    assertEquals(SuggestionAction.SET, description.action)
                    assertEquals(email.path, description.asset.path)
                    assertEquals(email.path, description.suggestedPath)
                    assertNull(description.suggestedTargetPath)
                    assertEquals("The address people sign in with", description.text)
                    assertEquals(table.id, description.table?.id)
                    assertEquals("${shop.database.name}.public.customers", description.table?.path)
                    assertNull(description.current.text)
                    assertEquals(SuggestionCondition.OK, description.condition)
                    assertEquals(shop.admin.assetDetail(email.id).asset.revision, description.assetRevision)
                    assertEquals(key.clientId, description.client.id)
                    assertEquals(key.name, description.client.name)
                    assertEquals(false, description.client.revoked)
                    assertTrue(description.createdAt > 0)
                    assertNull(description.decidedAt)
                    assertNull(description.decidedByName)
                    assertNull(description.reason)
                    assertEquals(false, description.edited)
                    assertNull(description.linkKind)
                    assertNull(description.target)
                    assertNull(description.transformation)
                    assertNull(description.linkId)
                    assertNull(description.classification)

                    val origin = page.items.single { it.kind == SuggestionKind.ORIGIN }
                    assertEquals(DataOrigin.API_IMPORT, origin.origin)
                    assertNull(origin.current.origin)
                    val added = page.items.single { it.kind == SuggestionKind.CLASSIFICATION }
                    assertEquals(SuggestionAction.ADD, added.action)
                    assertEquals(classification.id, added.classification?.id)
                    assertEquals(classification.key, added.classification?.key)
                    assertNull(added.text)
                    assertNull(added.current.text)
                    // What it would replace is read as it is now.
                    assertEquals("Zażółć gęślą", page.items.single { it.asset.id == name.id }.current.text)
                    // A table is no column: it has no table of its own to group under, and a clearing suggestion has no text.
                    val ofTable = page.items.filter { it.asset.id == table.id }
                    assertTrue(ofTable.all { it.table == null })
                    val clearing = ofTable.single { it.kind == SuggestionKind.DESCRIPTION }
                    assertEquals(SuggestionAction.CLEAR, clearing.action)
                    assertNull(clearing.text)
                    assertEquals("Old table text", clearing.current.text)
                    assertEquals("From the signup form", ofTable.single { it.kind == SuggestionKind.ORIGIN_NOTE }.text)
                }
            }
        }

    @Test
    fun `a rename moves the asset's path and leaves the path it had when it was suggested`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.asset("customers.email")
                key.suggest(SuggestedDescription(email.id, "The address"))
                val renamed = freshName("renamed")
                assertEquals(
                    HttpStatusCode.NoContent,
                    shop.admin.putJson("/api/v1/databases/${shop.database.id}", DatabaseRequest(renamed, DatabaseEngine.POSTGRESQL)).status,
                )
                val item = shop.list().items.single()
                assertEquals("$renamed.public.customers.email", item.asset.path)
                assertEquals(email.path, item.suggestedPath)
                assertEquals("$renamed.public.customers", item.table?.path)
            }
        }
    }

    @Test
    fun `a suggestion whose asset left the catalog with its database is in no answer, whatever its status`() = testApplication {
        shop { shop ->
            key { key ->
                val reviewer = TestUsers.seed(uniqueEmail("reviewer"), "pw")
                val assets = listOf("customers.email", "customers.name", "orders.id").map { shop.id(it) }
                key.suggest(*assets.map { SuggestedDescription(it, "About it") }.toTypedArray())
                val byAsset = shop.list().items.associate { it.asset.id to it.id }
                decide(byAsset.getValue(assets[1]), SuggestionStatus.REJECTED, reviewer)
                suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("UPDATE suggestions SET status = 'OBSOLETE', decided_at = 1 WHERE id = ")
                        .bind(byAsset.getValue(assets[2])).execute()
                }
                assertEquals(1L, shop.list().total)
                assertEquals(1L, shop.list("&status=REJECTED").total)
                assertEquals(1L, shop.list("&status=OBSOLETE").total)

                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)

                SuggestionStatus.entries.forEach { status ->
                    val page = shop.list("&status=$status")
                    assertEquals(emptyList(), page.items, "$status")
                    assertEquals(0L, page.total, "$status: the count agrees with the page")
                }
                assertEquals(0L, shop.list("&condition=ASSET_REMOVED").total)
            }
        }
    }

    @Test
    fun `a link whose other end is gone keeps the path it remembers, and is closed with that database`() = testApplication {
        shop { shop ->
            key { key ->
                val elsewhere = shop.admin.shopDatabase()
                val source = shop.asset("orders.customer_id")
                val target = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.id")
                key.suggest(SuggestedLink(LinkRequest(LinkKind.REFERENCES, source.id, target.id)))
                assertEquals(target.id, shop.list().items.single().target?.id)
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${elsewhere.id}").status)

                // Closed without a decision (the database it names is deleted): not waiting any more, so no condition either.
                assertEquals(0L, shop.list().total)
                val item = shop.list("&status=OBSOLETE").items.single()
                assertEquals(SuggestionStatus.OBSOLETE, item.status)
                assertEquals(source.id, item.asset.id)
                assertNull(item.target)
                assertEquals(target.path, item.suggestedTargetPath)
                assertNull(item.condition)
                // Found by its source, which is still there.
                assertEquals(listOf(item.id), shop.list("&status=OBSOLETE&assetId=${source.id}").items.map { it.id })
            }
        }
    }

    @Test
    fun `a link suggestion names both ends and is found by either`() = testApplication {
        shop { shop ->
            key { key ->
                val source = shop.asset("orders.customer_id")
                val target = shop.asset("order_totals.customer_id")
                val aggregated = LinkRequest(LinkKind.DERIVED_FROM, source.id, target.id, LinkTransformation.AGGREGATED, "a note")
                key.suggest(SuggestedLink(aggregated))

                val item = shop.list().items.single()
                assertEquals(SuggestionKind.LINK, item.kind)
                assertEquals(source.id, item.asset.id)
                assertEquals(target.id, item.target?.id)
                assertEquals(source.path, item.suggestedPath)
                assertEquals(target.path, item.suggestedTargetPath)
                assertEquals("DERIVED_FROM", item.linkKind?.name)
                assertEquals("AGGREGATED", item.transformation?.name)
                assertEquals("a note", item.text)
                assertEquals(SuggestionCondition.OK, item.condition)
                assertEquals(listOf(item.id), shop.list("&assetId=${source.id}").items.map { it.id })
                assertEquals(listOf(item.id), shop.list("&assetId=${target.id}").items.map { it.id })
                assertEquals(emptyList(), shop.list("&assetId=${shop.id("orders.total")}").items)

                // An end that has left its database makes the suggestion unapprovable, whichever end it is.
                shop.admin.dropTheView(shop.database.id)
                assertEquals(AssetState.REMOVED, shop.admin.assetDetail(target.id).asset.state)
                assertEquals(SuggestionCondition.ASSET_REMOVED, shop.list().items.single().condition)
            }
        }
    }

    @Test
    fun `the default is the pending ones by path, a page is a slice of it, and a page past the end is empty`() = testApplication {
        shop { shop ->
            key { key ->
                val paths = listOf("customers.id", "customers.email", "customers.name", "orders.id", "orders.total")
                val ids = paths.map { shop.id(it) }
                key.suggest(*ids.map { SuggestedDescription(it, "About it") }.toTypedArray())

                val all = shop.list()
                assertEquals(5L, all.total)
                assertEquals(ids, all.items.map { it.asset.id })

                val second = shop.list("&page=2&pageSize=2")
                assertEquals(5L, second.total)
                assertEquals(2, second.page)
                assertEquals(2, second.pageSize)
                assertEquals(ids.slice(2..3), second.items.map { it.asset.id })
                assertEquals(ids.slice(4..4), shop.list("&page=3&pageSize=2").items.map { it.asset.id })
                val past = shop.list("&page=4&pageSize=2")
                assertEquals(emptyList(), past.items)
                assertEquals(5L, past.total)

                assertEquals(ids.reversed(), shop.list("&sort=-path").items.map { it.asset.id })
                val byId = all.items.map { it.id }.sorted()
                assertEquals(byId, shop.list("&sort=id").items.map { it.id })
                assertEquals(byId.reversed(), shop.list("&sort=-id").items.map { it.id })
                // One call stores its suggestions at one instant: the tie is broken by id, ascending, whichever way the time goes.
                assertEquals(byId, shop.list("&sort=createdAt").items.map { it.id })
                assertEquals(byId, shop.list("&sort=-createdAt").items.map { it.id })
                // Within an asset the fact comes next, so rival suggestions of two keys stand together, either way; the id breaks a tie.
                key.suggest(SuggestedOrigin(ids[0], DataOrigin.MANUAL_INPUT))
                key { other ->
                    other.suggest(SuggestedDescription(ids[0], "Something else"), SuggestedOrigin(ids[0], DataOrigin.API_IMPORT))
                    for (sort in listOf("path", "-path")) {
                        val rows = shop.list("&sort=$sort").items.filter { it.asset.id == ids[0] }
                        assertEquals(
                            listOf(SuggestionKind.DESCRIPTION, SuggestionKind.DESCRIPTION, SuggestionKind.ORIGIN, SuggestionKind.ORIGIN),
                            rows.map { it.kind },
                        )
                        rows.groupBy { it.kind }.values.forEach { same -> assertEquals(same.map { it.id }.sorted(), same.map { it.id }) }
                    }
                }
            }
        }
    }

    @Test
    fun `decided and closed suggestions are listed by their status, with who decided and why, and no condition`() = testApplication {
        shop { shop ->
            key { key ->
                val reviewer = TestUsers.seed(uniqueEmail("reviewer"), "pw", name = "Reviewer Rae")
                val assets = listOf("customers.id", "customers.email", "customers.name", "orders.id", "orders.total").map { shop.id(it) }
                key.suggest(*assets.map { SuggestedDescription(it, "About it") }.toTypedArray())
                val byAsset = shop.list().items.associate { it.asset.id to it.id }
                val ids = assets.map { byAsset.getValue(it) }
                val (pending, rejectedEarly, rejectedLate) = ids
                val (approved, obsolete) = ids.drop(3)
                decide(rejectedEarly, SuggestionStatus.REJECTED, reviewer, "Too vague", at = 100)
                decide(rejectedLate, SuggestionStatus.REJECTED, reviewer, at = 200)
                decide(approved, SuggestionStatus.APPROVED, reviewer)
                suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("UPDATE suggestions SET status = 'OBSOLETE', decided_at = 1 WHERE id = ").bind(obsolete).execute()
                }

                assertEquals(listOf(pending), shop.list().items.map { it.id })
                assertEquals(listOf(pending), shop.list("&status=PENDING").items.map { it.id })
                val rejected = shop.list("&status=REJECTED")
                assertEquals(2L, rejected.total)
                assertEquals(listOf(rejectedEarly, rejectedLate), rejected.items.map { it.id })
                val early = rejected.items.first()
                assertEquals("Too vague", early.reason)
                assertEquals("Reviewer Rae", early.decidedByName)
                assertEquals(100L, early.decidedAt)
                assertNull(early.condition, "only a pending suggestion is judged")
                assertNull(rejected.items.last().reason)
                assertEquals(listOf(rejectedLate, rejectedEarly), shop.list("&status=REJECTED&sort=-decidedAt").items.map { it.id })
                assertEquals(listOf(approved), shop.list("&status=APPROVED").items.map { it.id })
                val closed = shop.list("&status=OBSOLETE").items.single()
                assertEquals(obsolete, closed.id)
                assertNull(closed.decidedByName)
                assertEquals(SuggestionStatus.OBSOLETE, closed.status)
            }
        }
    }

    @Test
    fun `a malformed request is a 400 and a blank filter is no filter`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.id"), "About it"))
                suspend fun get(query: String) = shop.admin.get("/api/v1/suggestions?databaseId=${shop.database.id}$query")
                suspend fun getAlone(query: String) = shop.admin.get("/api/v1/suggestions?$query")
                listOf(
                    "&page=0", "&page=x", "&pageSize=0", "&pageSize=101", "&pageSize=x", "&sort=bogus", "&sort=-path,,id",
                    "&sort=path&sort=id",
                    "&kind=DESCRIPTION&kind=ORIGIN", "&status=PENDING&status=APPROVED", "&status=bogus", "&kind=bogus", "&kind=description",
                    "&condition=bogus", "&condition=OK&status=REJECTED", "&condition=RIVAL&status=APPROVED",
                    "&condition=OK&status=OBSOLETE",
                    "&databaseId=7" /* the key twice */, "&schemaId=x", "&tableId=-1", "&assetId=1.5", "&clientId=x",
                    "&classification=${"k".repeat(64)}",
                    "&classification=a&classification=b", "&q=${"q".repeat(201)}", "&q=a&q=b",
                ).forEach { query ->
                    val response = get(query)
                    assertEquals(HttpStatusCode.BadRequest, response.status, query)
                    assertTrue(response.body<ProblemDetail>().detail.orEmpty().isNotBlank(), query)
                }
                listOf("databaseId=x", "databaseId=-1", "databaseId=4294967296").forEach { query ->
                    assertEquals(HttpStatusCode.BadRequest, getAlone(query).status, query)
                }
                val everything = shop.list()
                val blanks = "&kind=&status=&condition=&schemaId=&tableId=&assetId=&classification=&clientId=&q=%20%20"
                assertEquals(everything, shop.list(blanks))
                assertEquals(1L, everything.total)
                // A condition goes with the default status, which is PENDING.
                assertEquals(1L, shop.list("&condition=OK").total)
            }
        }
    }

    @Test
    fun `every filter narrows the list, and they combine`() = testApplication {
        shop { shop ->
            key { key ->
                key { other ->
                    val email = shop.asset("customers.email")
                    val total = shop.asset("orders.total")
                    val customers = shop.asset("customers")
                    val orders = shop.asset("orders")
                    val classification = shop.admin.addClassification()
                    key.suggest(
                        SuggestedDescription(email.id, "Sign-in address"),
                        SuggestedClassification(email.id, classification.id, add = true),
                        SuggestedOriginNote(customers.id, "From the signup form"),
                    )
                    other.suggest(SuggestedOrigin(total.id, DataOrigin.CALCULATED), SuggestedDescription(orders.id, "Café orders"))
                    val byKey = shop.list("&clientId=${key.clientId}").items
                    assertEquals(3, byKey.size)
                    assertTrue(byKey.all { it.client.id == key.clientId })
                    assertEquals(2, shop.list("&clientId=${other.clientId}").items.size)
                    assertEquals(5L, shop.list().total)

                    assertEquals(listOf(SuggestionKind.DESCRIPTION, SuggestionKind.DESCRIPTION), shop.list("&kind=DESCRIPTION").kinds())
                    assertEquals(listOf(SuggestionKind.CLASSIFICATION), shop.list("&kind=CLASSIFICATION").kinds())
                    assertEquals(emptyList(), shop.list("&kind=LINK").items)
                    assertEquals(listOf(SuggestionKind.CLASSIFICATION), shop.list("&classification=${classification.key}").kinds())
                    assertEquals(emptyList(), shop.list("&classification=no-such-key").items)

                    // A table's id finds the table and its columns; a schema's id everything beneath it.
                    assertEquals(
                        setOf(email.id, customers.id),
                        shop.list("&tableId=${customers.id}").items.map { it.asset.id }.toSet(),
                    )
                    assertEquals(setOf(total.id, orders.id), shop.list("&tableId=${orders.id}").items.map { it.asset.id }.toSet())
                    assertEquals(5, shop.list("&schemaId=${email.schemaId}").items.size)
                    assertEquals(listOf(total.id), shop.list("&assetId=${total.id}").items.map { it.asset.id })

                    assertEquals(5L, shop.list("&q=").total)
                    // The text is searched ignoring accents, the name ignoring case, and an origin note is text too.
                    assertEquals(listOf(orders.id), shop.list("&q=cafe").items.map { it.asset.id })
                    assertEquals(setOf(email.id), shop.list("&q=EMAIL").items.map { it.asset.id }.toSet())
                    assertEquals(setOf(customers.id), shop.list("&q=signup").items.map { it.asset.id }.toSet())

                    assertEquals(
                        listOf(SuggestionKind.DESCRIPTION),
                        shop.list("&clientId=${key.clientId}&kind=DESCRIPTION&tableId=${customers.id}").kinds(),
                    )
                    assertEquals(0L, shop.list("&clientId=${other.clientId}&kind=CLASSIFICATION").total)
                    val elsewhere = shop.admin.get("/api/v1/suggestions?databaseId=${shop.database.id + 1_000_000u}")
                    assertEquals(0L, elsewhere.body<SuggestionPage>().total)
                }
            }
        }
    }

    @Test
    fun `the characters of a search that LIKE would read as wildcards are only themselves`() = testApplication {
        shop { shop ->
            key { key ->
                val underscored = shop.id("orders.customer_id")
                val plain = shop.id("orders.total")
                val percent = shop.id("customers.email")
                key.suggest(
                    SuggestedDescription(underscored, "Who bought"),
                    SuggestedDescription(plain, "Money, 100 percent exact"),
                    SuggestedDescription(percent, "100% of the people"),
                )
                assertEquals(listOf(underscored), shop.list("&q=_").items.map { it.asset.id })
                assertEquals(listOf(percent), shop.list("&q=%25").items.map { it.asset.id })
                assertEquals(listOf(percent), shop.list("&q=100%25").items.map { it.asset.id })
                assertEquals(emptyList(), shop.list("&q=%25%25m").items)
                assertEquals(setOf(plain, percent), shop.list("&q=100").items.map { it.asset.id }.toSet())
                assertEquals(emptyList(), shop.list("&q=%5C").items)
            }
        }
    }

    @Test
    fun `a revoked key's suggestions stay and say so`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.id"), "About it"))
                assertEquals(false, shop.list().items.single().client.revoked)
                TestIntegrationClients.service.revoke(key.clientId)
                val item = shop.list().items.single()
                assertEquals(true, item.client.revoked)
                assertEquals(key.name, item.client.name)
            }
        }
    }

    @Test
    fun `every condition, as the catalog stands now, and the first that holds wins`() = testApplication {
        shop { shop ->
            key { key ->
                key { rival ->
                    val ready = shop.asset("customers.id")
                    val changed = shop.asset("customers.name")
                    val contested = shop.asset("customers.email")
                    val known = shop.asset("orders.id")
                    val knownClassification = shop.asset("orders.total")
                    val gone = shop.asset("orders.customer_id")
                    val dropped = shop.asset("order_totals.total")
                    val classification = shop.admin.addClassification()
                    val doomed = shop.admin.addClassification()
                    val reviewer = TestUsers.seed(uniqueEmail("reviewer"), "pw")

                    key.suggest(
                        SuggestedDescription(ready.id, "Ready to go"),
                        SuggestedDescription(changed.id, "Mine"),
                        SuggestedOrigin(changed.id, DataOrigin.API_IMPORT),
                        SuggestedDescription(contested.id, "Wording one"),
                        SuggestedDescription(known.id, "Already the text"),
                        SuggestedClassification(knownClassification.id, classification.id, add = true),
                        SuggestedClassification(gone.id, doomed.id, add = true),
                        SuggestedDescription(dropped.id, "Of a view that goes"),
                    )
                    rival.suggest(SuggestedDescription(contested.id, "Wording two"))

                    // Somebody edits by hand: a text another way, a text to what the suggestion says, a classification the same.
                    shop.admin.annotateAsset(changed, description = "Edited by hand")
                    shop.admin.annotateAsset(dropped, description = "Edited by hand too")
                    shop.admin.annotateAsset(known, description = "Already the text")
                    shop.admin.annotateAsset(knownClassification, classificationIds = listOf(classification.id))
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${doomed.id}").status)
                    shop.admin.dropTheView(shop.database.id)
                    assertEquals(AssetState.REMOVED, shop.admin.assetDetail(dropped.id).asset.state)

                    val page = shop.list("&pageSize=100")
                    fun conditionOf(assetId: UInt, kind: SuggestionKind) =
                        page.items.single { it.asset.id == assetId && it.kind == kind }.condition
                    assertEquals(SuggestionCondition.OK, conditionOf(ready.id, SuggestionKind.DESCRIPTION))
                    assertEquals(SuggestionCondition.CHANGED_SINCE, conditionOf(changed.id, SuggestionKind.DESCRIPTION))
                    // An origin nobody touched is not changed, however much the description of the same asset is.
                    assertEquals(SuggestionCondition.OK, conditionOf(changed.id, SuggestionKind.ORIGIN))
                    assertEquals(SuggestionCondition.ALREADY_SO, conditionOf(known.id, SuggestionKind.DESCRIPTION))
                    assertEquals(SuggestionCondition.ALREADY_SO, conditionOf(knownClassification.id, SuggestionKind.CLASSIFICATION))
                    assertEquals(SuggestionCondition.CLASSIFICATION_GONE, conditionOf(gone.id, SuggestionKind.CLASSIFICATION))
                    // Its text was edited too, and a removed asset outranks that.
                    assertEquals(SuggestionCondition.ASSET_REMOVED, conditionOf(dropped.id, SuggestionKind.DESCRIPTION))
                    val contest = page.items.filter { it.asset.id == contested.id }
                    assertEquals(2, contest.size)
                    assertEquals(setOf(key.clientId, rival.clientId), contest.map { it.client.id }.toSet())
                    assertEquals(setOf(SuggestionCondition.RIVAL), contest.map { it.condition }.toSet())
                    val edited = page.items.single { it.asset.id == changed.id && it.kind == SuggestionKind.DESCRIPTION }
                    assertEquals("Edited by hand", edited.current.text)

                    // The filter and the answer are one definition.
                    SuggestionCondition.entries.forEach { condition ->
                        val expected = page.items.filter { it.condition == condition }.map { it.id }.sorted()
                        val filtered = shop.list("&pageSize=100&condition=$condition")
                        assertEquals(expected, filtered.items.map { it.id }.sorted(), "$condition")
                        assertEquals(expected.size.toLong(), filtered.total, "$condition")
                    }
                    assertEquals(2L, shop.list("&condition=RIVAL").total)
                    assertEquals(1L, shop.list("&condition=CHANGED_SINCE").total)

                    // A rival that is decided is no rival any more.
                    decide(contest.first { it.client.id == rival.clientId }.id, SuggestionStatus.REJECTED, reviewer)
                    assertEquals(SuggestionCondition.OK, shop.list("&condition=OK&assetId=${contested.id}").items.single().condition)
                }
            }
        }
    }

    @Test
    fun `a text or origin suggestion without a base fails closed as changed, and one of a classification is judged against the present`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val asset = shop.asset("orders.id")
                    val classification = shop.admin.addClassification()
                    // No step stores a text or origin suggestion without the hash of what it would replace; if one did, it is not ready.
                    insertRow(key, asset, "DESCRIPTION", "SET", "description", "text_value" to "No base")
                    insertRow(key, asset, "ORIGIN", "SET", "origin", "origin" to "CALCULATED")
                    insertRow(key, asset, "ORIGIN_NOTE", "SET", "originNote", "text_value" to "No base either")
                    insertRow(
                        key, asset, "CLASSIFICATION", "ADD", "classification:${classification.id}",
                        "classification_id" to classification.id,
                    )
                    val byKind = shop.list().items.associate { it.kind to it.condition }
                    assertEquals(SuggestionCondition.CHANGED_SINCE, byKind.getValue(SuggestionKind.DESCRIPTION))
                    assertEquals(SuggestionCondition.CHANGED_SINCE, byKind.getValue(SuggestionKind.ORIGIN))
                    assertEquals(SuggestionCondition.CHANGED_SINCE, byKind.getValue(SuggestionKind.ORIGIN_NOTE))
                    assertEquals(SuggestionCondition.OK, byKind.getValue(SuggestionKind.CLASSIFICATION))
                    assertEquals(3L, shop.list("&condition=CHANGED_SINCE").total)
                }
            }
        }

    @Test
    fun `origin and note change under a suggestion, and a clearing, an origin and a removal can already be so`() = testApplication {
        shop { shop ->
            key { key ->
                key { rival ->
                    val moved = shop.asset("customers.id")
                    val settled = shop.asset("customers.email")
                    val contested = shop.asset("customers.name")
                    val mark = shop.admin.addClassification()
                    shop.admin.annotateAsset(
                        settled, description = "Old text", origin = DataOrigin.API_IMPORT, classificationIds = listOf(mark.id),
                    )
                    key.suggest(
                        SuggestedOrigin(moved.id, DataOrigin.API_IMPORT),
                        SuggestedOriginNote(moved.id, "Suggested note"),
                        SuggestedDescription(settled.id, null),
                        SuggestedOrigin(settled.id, DataOrigin.CALCULATED),
                        SuggestedClassification(settled.id, mark.id, add = false),
                        SuggestedDescription(contested.id, "Wording one"),
                    )
                    rival.suggest(SuggestedDescription(contested.id, "Wording two"))
                    assertEquals(setOf(SuggestionCondition.OK, SuggestionCondition.RIVAL), shop.list().items.map { it.condition }.toSet())

                    // Both fields of one asset are changed by hand, differently from what the suggestions would replace.
                    shop.admin.annotateAsset(moved, origin = DataOrigin.MANUAL_INPUT, originNote = "Somebody else's note")
                    // The other asset is changed by hand into what its suggestions say: cleared, that origin, that mark gone.
                    shop.admin.annotateAsset(settled, origin = DataOrigin.CALCULATED)
                    // A rival's key is revoked: its row stays pending and stays a rival, by design.
                    TestIntegrationClients.service.revoke(rival.clientId)

                    val page = shop.list("&pageSize=100")
                    fun conditionOf(asset: AssetResponse, kind: SuggestionKind) =
                        page.items.single { it.asset.id == asset.id && it.kind == kind }.condition
                    assertEquals(SuggestionCondition.CHANGED_SINCE, conditionOf(moved, SuggestionKind.ORIGIN))
                    assertEquals(SuggestionCondition.CHANGED_SINCE, conditionOf(moved, SuggestionKind.ORIGIN_NOTE))
                    assertEquals(SuggestionCondition.ALREADY_SO, conditionOf(settled, SuggestionKind.DESCRIPTION), "a clearing")
                    assertEquals(SuggestionCondition.ALREADY_SO, conditionOf(settled, SuggestionKind.ORIGIN))
                    assertEquals(SuggestionCondition.ALREADY_SO, conditionOf(settled, SuggestionKind.CLASSIFICATION), "a removal")
                    val contest = page.items.filter { it.asset.id == contested.id }
                    assertEquals(setOf(SuggestionCondition.RIVAL), contest.map { it.condition }.toSet())
                    assertEquals(setOf(false, true), contest.map { it.client.revoked }.toSet())
                    assertEquals(2L, shop.list("&condition=RIVAL").total)
                }
            }
        }
    }

    @Test
    fun `an asset's suggestions stay together in both directions, also when names differ only in case`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.addDatabase(freshName("case"))
        admin.importSchemas(
            database.id,
            SchemaSnapshot(
                "public", null,
                listOf("Orders", "orders").map { TableSnapshot(name = it, columns = listOf(columnOf("id", "integer"))) },
            ),
        )
        val shop = Shop(admin, database)
        key { key ->
            val upper = shop.asset("Orders")
            val lower = shop.asset("orders")
            // Interleaved on purpose: the suggestions of the two tables get alternating ids.
            key.suggest(
                SuggestedDescription(upper.id, "One"), SuggestedDescription(lower.id, "Two"),
                SuggestedOriginNote(upper.id, "Three"), SuggestedOriginNote(lower.id, "Four"),
            )
            listOf("path", "-path").forEach { sort ->
                val order = shop.list("&sort=$sort").items.map { it.asset.id }
                assertEquals(4, order.size)
                assertEquals(2, order.zipWithNext().count { (a, b) -> a != b } + 1, "$sort: $order")
            }
        }
    }

    @Test
    fun `any signed-in person may read, an anonymous caller and an integration key may not`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.id"), "About it"))
                val user = catalogUser()
                val response = user.get("/api/v1/suggestions?databaseId=${shop.database.id}")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(1L, response.body<SuggestionPage>().total)

                assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/suggestions").status)
                val owner = TestUsers.seed(uniqueEmail("list-bearer"), "pw")
                val (id, apiKey) = TestIntegrationClients.service.create("list-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().get("/api/v1/suggestions") { header(HttpHeaders.Authorization, "Bearer $apiKey") }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(id)
                }
            }
        }
    }
}
