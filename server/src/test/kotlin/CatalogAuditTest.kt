package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.ClassificationCategory
import ch.nokillswit.catalog.ClassificationRequest
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the catalog's mutations tell the audit trail, and what they keep out of it. */
class CatalogAuditTest {
    @Test
    fun `every change to databases, classifications, metadata and links is audited with who made it`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        withAuditCapture { capture ->
            suspend fun event(name: String, key: String, value: Long) =
                assertNotNull(capture.awaitEvent { it.message == name && it.hasKeyValue(key, value) }, "$name $key=$value")

            val db = admin.addDatabase(
                connection = connectionTo("db.example.test", 5432, "orders", "reader", "audit-pw", passwordToUnverifiedServer = true),
            )
            event("database.created", "databaseId", db.id.toLong()).also {
                assertTrue(it.hasKeyValue("byUserId", adminId.toLong()))
                assertTrue(it.hasKeyValue("passwordToUnverifiedServer", true), "who allowed the password to go to an unverified server")
                assertTrue(it.hasKeyValue("tls", "DISABLED"), "with what protection it was made")
            }
            admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL))
            event("database.updated", "databaseId", db.id.toLong()).also { assertTrue(it.hasKeyValue("passwordToUnverifiedServer", false)) }
            admin.importSchemas(db.id, shopSchema())

            val classification = admin.addClassification()
            event("classification.created", "classificationId", classification.id.toLong()).also {
                assertTrue(it.hasKeyValue("key", classification.key))
            }
            admin.putJson(
                "/api/v1/classifications/${classification.id}",
                ClassificationRequest(classification.key, classification.name, ClassificationCategory.OTHER, null, "red"),
            )
            event("classification.updated", "classificationId", classification.id.toLong())

            val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
            val other = admin.assetAt(db.id, "${db.name}.public.customers.name")
            admin.putJson("/api/v1/assets/${column.id}/metadata", AssetMetadataRequest("Described", null, null, emptyList(), 0, null))
            event("asset.metadata_updated", "assetId", column.id.toLong()).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong())) }
            admin.postJson("/api/v1/assets/metadata", AssetBulkMetadataRequest(listOf(column.id, other.id), listOf(classification.id)))
            event("asset.metadata_bulk_updated", "byUserId", adminId.toLong()).also {
                assertTrue(it.hasKeyValue("assets", 2))
                assertTrue(it.hasKeyValue("changed", 2))
            }

            val link = admin.addLink(LinkKind.DUPLICATES, column.id, other.id)
            event("link.created", "linkId", link.id.toLong())
            admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(note = "now with a note"))
            event("link.updated", "linkId", link.id.toLong())
            admin.delete("/api/v1/links/${link.id}")
            event("link.deleted", "linkId", link.id.toLong())

            admin.assetsByPath(db.id)
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${db.id}").status)
            event("database.deleted", "databaseId", db.id.toLong())
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${classification.id}").status)
            event("classification.deleted", "classificationId", classification.id.toLong())
        }
    }

    @Test
    fun `a change that changed nothing, or was refused, leaves no event, and no password reaches the trail`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        withAuditCapture { capture ->
            val db = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "orders", "reader", "never-in-a-log"))
            admin.post("/api/v1/databases/${db.id}/connection-test")
            user.postJson("/api/v1/databases", DatabaseRequest(freshName("x"), DatabaseEngine.REDIS))
            user.delete("/api/v1/databases/${db.id}")
            assertNotNull(capture.awaitEvent { it.message == "database.connection_tested" && it.hasKeyValue("databaseId", db.id.toLong()) })

            assertTrue(capture.events.none { it.message == "database.deleted" && it.hasKeyValue("databaseId", db.id.toLong()) })
            val rendered = capture.events.joinToString("\n") { event ->
                event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
            }
            assertTrue("never-in-a-log" !in rendered)
        }
    }

    @Test
    fun `an update says how the protection of the password changed, and a password that was not kept says why and nothing of where`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            withAuditCapture { capture ->
                val connection = connectionTo("db.example.test", 5432, "orders", "reader", "audit-pw", TlsMode.REQUIRED)
                val db = admin.addDatabase(connection = connection)
                suspend fun put(changed: DatabaseConnectionRequest) =
                    admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL, changed))
                suspend fun updated(where: (ch.qos.logback.classic.spi.ILoggingEvent) -> Boolean) = assertNotNull(
                    capture.awaitEvent { it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) && where(it) },
                )

                // Nothing about the protection changes: nothing is said of it.
                assertEquals(HttpStatusCode.NoContent, put(connection.copy(password = null)).status)
                updated { true }.also {
                    assertTrue(it.keyValuePairs.orEmpty().none { pair -> pair.key.endsWith("From") || pair.key.endsWith("To") })
                }

                val allowed = connection.copy(password = "audit-pw", passwordToUnverifiedServer = true)
                assertEquals(HttpStatusCode.NoContent, put(allowed).status)
                updated { it.hasKeyValue("passwordToUnverifiedServerTo", true) }.also {
                    assertTrue(it.hasKeyValue("passwordToUnverifiedServerFrom", false))
                    assertTrue(it.hasKeyValue("passwordToUnverifiedServer", true))
                }

                // The stored password does not go with a connection that is protected less, or leads elsewhere.
                val weaker = connection.copy(password = null, tls = TlsMode.DISABLED, passwordToUnverifiedServer = true)
                assertEquals(HttpStatusCode.BadRequest, put(weaker).status)
                assertNotNull(capture.awaitEvent { it.message == "database.password_not_kept" && it.hasKeyValue("reasons", "tls_weaker") })
                val elsewhere = connection.copy(password = null, host = "elsewhere.example.test", passwordToUnverifiedServer = true)
                assertEquals(HttpStatusCode.BadRequest, put(elsewhere).status)
                assertNotNull(capture.awaitEvent { it.message == "database.password_not_kept" && it.hasKeyValue("reasons", "place") })

                assertEquals(HttpStatusCode.NoContent, put(connection.copy(password = "audit-pw", tls = TlsMode.VERIFIED)).status)
                updated { it.hasKeyValue("tlsTo", "VERIFIED") }.also {
                    assertTrue(it.hasKeyValue("tlsFrom", "REQUIRED"))
                    assertTrue(it.hasKeyValue("passwordToUnverifiedServerFrom", true))
                    assertTrue(it.hasKeyValue("passwordToUnverifiedServerTo", false))
                }

                val refusals = capture.events.filter { it.message == "database.password_not_kept" }
                assertEquals(2, refusals.size)
                val rendered = refusals.joinToString("\n") { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                }
                for (secret in listOf("db.example.test", "elsewhere", "reader", "audit-pw")) assertFalse(secret in rendered, secret)
            }
        }

    @Test
    fun `a connection test says the code of its problem and nothing else, and nothing is refused where no password was stored`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            withAuditCapture { capture ->
                // Nothing listens there.
                val db = admin.addDatabase(connection = connectionTo("127.0.0.1", 1, "orders", "reader", "audit-pw"))
                val test = admin.connectionTest(db.id)
                assertEquals(ConnectionProblem.UNREACHABLE, test.problem)
                val tested = assertNotNull(
                    capture.awaitEvent { it.message == "database.connection_tested" && it.hasKeyValue("databaseId", db.id.toLong()) },
                )
                assertTrue(tested.hasKeyValue("ok", false))
                assertTrue(tested.hasKeyValue("problem", "UNREACHABLE"))
                assertFalse("audit-pw" in tested.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" })

                // No connection, so no stored password: the 400 is the same, and there is nothing to report.
                val bare = admin.addDatabase()
                val without = connectionTo("db.example.test", 5432, "orders", "reader", null, TlsMode.REQUIRED)
                assertEquals(
                    HttpStatusCode.BadRequest,
                    admin.putJson("/api/v1/databases/${bare.id}", DatabaseRequest(bare.name, DatabaseEngine.POSTGRESQL, without)).status,
                )
                assertTrue(capture.events.none { it.message == "database.password_not_kept" })
            }
        }

    @Test
    fun `a connection test that was refused over a certificate says which, audits the code, and nothing of the account went`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val stranger = TestCertificates.server("127.0.0.1", issuer = TestCertificates.authority("stranger"))
            FakeTlsServer(TestCertificates.serving(stranger), speaksPostgres = true).use { server ->
                withAuditCapture { capture ->
                    val db = admin.addDatabase(
                        connection = connectionTo("127.0.0.1", server.port, "orders", "reader", "audit-pw", TlsMode.VERIFIED),
                    )
                    val test = admin.connectionTest(db.id)
                    assertFalse(test.ok)
                    assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, test.problem)
                    val tested = assertNotNull(
                        capture.awaitEvent { it.message == "database.connection_tested" && it.hasKeyValue("databaseId", db.id.toLong()) },
                    )
                    assertTrue(tested.hasKeyValue("problem", "CERTIFICATE_NOT_TRUSTED"))
                    val rendered = tested.formattedMessage + tested.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                    val named = listOf("127.0.0.1", "stranger", "audit-pw").filter { it in rendered }
                    assertEquals(emptyList(), named, "the audit event names the server or the account")
                    assertEquals(0, server.next().insideTls.size, "something was sent to a server whose certificate was refused")
                }
            }
        }
}
