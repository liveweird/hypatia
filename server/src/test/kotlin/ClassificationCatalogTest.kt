package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.ClassificationCategory
import ch.nokillswit.catalog.ClassificationList
import ch.nokillswit.catalog.ClassificationRequest
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The classification registry: everybody reads it, an administrator curates it, and nothing in use is deleted. */
class ClassificationCatalogTest {
    private fun request(key: String = freshName("c"), name: String = "Name of $key") =
        ClassificationRequest(key, name, ClassificationCategory.REGULATION, "About it", "red", 7)

    private suspend fun HttpClient.refused(request: ClassificationRequest, message: String) {
        val response = postJson("/api/v1/classifications", request)
        assertEquals(HttpStatusCode.BadRequest, response.status, message)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    private suspend fun HttpClient.all(): List<ClassificationResponse> = get("/api/v1/classifications").body<ClassificationList>().items

    @Test
    fun `the registry is seeded and ordered by position, then name`() = testApplication {
        usePostgresTestcontainer()
        val user = catalogUser()

        val items = user.all()

        val seeded = listOf(
            "public", "internal", "confidential", "restricted", "gdpr-personal", "gdpr-special", "pci-dss-cardholder",
            "pci-dss-sensitive", "secret",
        )
        for (key in seeded) {
            assertTrue(items.any { it.key == key }, key)
        }
        assertEquals(items.sortedWith(compareBy({ it.position }, { it.name.lowercase() })).map { it.id }, items.map { it.id })
    }

    @Test
    fun `an administrator adds a classification and everybody reads it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val wanted = request().copy(key = "  ${freshName("trimmed")}  ", name = "  Spaced   name ", description = "  words  ")

        val response = admin.postJson("/api/v1/classifications", wanted)

        assertEquals(HttpStatusCode.Created, response.status)
        val created = response.body<ClassificationResponse>()
        assertEquals("/api/v1/classifications/${created.id}", response.headers[HttpHeaders.Location])
        assertEquals(wanted.key.trim(), created.key)
        assertTrue(created.name.startsWith("Spaced"))
        assertEquals("words", created.description)
        assertEquals(ClassificationCategory.REGULATION, created.category)
        assertEquals("red", created.color)
        assertEquals(7, created.position)
        assertEquals(0L, created.assetCount)
        assertEquals(created, user.get("/api/v1/classifications/${created.id}").body<ClassificationResponse>())
        assertTrue(created.id in user.all().map { it.id })
        assertEquals(HttpStatusCode.NotFound, user.get("/api/v1/classifications/999999999").status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/classifications").status)
    }

    @Test
    fun `only an administrator curates the registry`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val existing = admin.addClassification()

        assertEquals(HttpStatusCode.Forbidden, user.postJson("/api/v1/classifications", request()).status)
        assertEquals(HttpStatusCode.Forbidden, user.putJson("/api/v1/classifications/${existing.id}", request()).status)
        assertEquals(HttpStatusCode.Forbidden, user.delete("/api/v1/classifications/${existing.id}").status)
        assertEquals(existing, admin.get("/api/v1/classifications/${existing.id}").body<ClassificationResponse>())
        assertEquals(HttpStatusCode.Forbidden, user.putJson("/api/v1/classifications/999999999", request()).status, "403 wins over 404")
    }

    @Test
    fun `a request that is not a classification is a 400 that says why`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val key = "lower-case-1"
        admin.refused(request(key = "Upper"), "key must be lower-case")
        admin.refused(request(key = "has space"), "key must be lower-case")
        admin.refused(request(key = "-lead"), "key must be lower-case")
        admin.refused(request(key = "trail-"), "key must be lower-case")
        admin.refused(request(key = "double--hyphen"), "key must be lower-case")
        admin.refused(request(key = ""), "key must be lower-case")
        admin.refused(request(key = "k".repeat(64)), "at most 63 characters")
        admin.refused(request(key = key, name = " "), "name")
        admin.refused(request(key = key, name = "n".repeat(101)), "name must be between 1 and 100")
        admin.refused(request(key = key).copy(color = "chartreuse"), "Unknown color")
        admin.refused(request(key = key).copy(position = -1), "position must be between 0 and 10000")
        admin.refused(request(key = key).copy(position = 10_001), "position must be between 0 and 10000")
        admin.refused(request(key = key).copy(description = "d".repeat(2_001)), "description must be at most 2000")
        assertTrue(admin.all().none { it.key == key })
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/classifications", request(key = "k".repeat(63))).status)
    }

    @Test
    fun `a key and a name, ignoring case, belong to one classification`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = admin.addClassification()

        assertEquals(HttpStatusCode.Conflict, admin.postJson("/api/v1/classifications", request(key = first.key, name = "Another")).status)
        assertEquals(HttpStatusCode.Conflict, admin.postJson("/api/v1/classifications", request(name = first.name.uppercase())).status)
        val second = admin.addClassification()
        assertEquals(HttpStatusCode.Conflict, admin.putJson("/api/v1/classifications/${second.id}", request(key = first.key)).status)
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/classifications/${second.id}", request(key = second.key, name = second.name)).status,
        )
    }

    @Test
    fun `an update replaces every field, and an unknown classification is a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addClassification()
        val changed = ClassificationRequest(
            freshName("renamed"),
            freshName("Renamed"),
            ClassificationCategory.CONFIDENTIALITY,
            null,
            "grape",
            3,
        )

        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/classifications/${created.id}", changed).status)

        val after = admin.get("/api/v1/classifications/${created.id}").body<ClassificationResponse>()
        assertEquals(changed.key, after.key)
        assertEquals(changed.name, after.name)
        assertEquals(ClassificationCategory.CONFIDENTIALITY, after.category)
        assertEquals(null, after.description)
        assertEquals("grape", after.color)
        assertEquals(3, after.position)
        assertEquals(HttpStatusCode.NotFound, admin.putJson("/api/v1/classifications/999999999", changed).status)
        assertEquals(HttpStatusCode.BadRequest, admin.putJson("/api/v1/classifications/${created.id}", changed.copy(color = "x")).status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/classifications/999999999").status)
    }

    @Test
    fun `an unused classification is deleted and its key and name can be used again`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addClassification()

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${created.id}").status)

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/classifications/${created.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/classifications/${created.id}").status)
        assertTrue(created.id !in admin.all().map { it.id })
        assertEquals(
            HttpStatusCode.Created,
            admin.postJson("/api/v1/classifications", request(key = created.key, name = created.name)).status,
        )
    }

    @Test
    fun `a classification in use counts its assets and cannot be deleted until nothing carries it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val columns = admin.assetsByPath(db.id).values
            .filter { it.tableName == "orders" && it.kind == ch.nokillswit.catalog.AssetKind.COLUMN }
        columns.forEach { admin.annotateAsset(it, classificationIds = listOf(classification.id)) }

        assertEquals(
            columns.size.toLong(),
            admin.get("/api/v1/classifications/${classification.id}").body<ClassificationResponse>().assetCount,
        )
        val refused = admin.delete("/api/v1/classifications/${classification.id}")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("The classification is in use by ${columns.size} assets", refused.body<ProblemDetail>().detail)
        assertEquals(
            columns.size.toLong(),
            admin.get("/api/v1/assets?kind=COLUMN&databaseId=${db.id}&classification=${classification.key}").body<AssetPage>().total,
        )

        admin.delete("/api/v1/databases/${db.id}")

        assertEquals(0L, admin.get("/api/v1/classifications/${classification.id}").body<ClassificationResponse>().assetCount)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${classification.id}").status)
    }

    @Test
    fun `the registry holds at most one hundred classifications`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val prefix = "cap-filler-"
        try {
            val active = admin.all().size
            suspendTransaction(sharedDatabaseForTests()) {
                for (n in active until 100) {
                    SqlText("INSERT INTO classifications (key, name, category, color) VALUES (")
                        .bind("$prefix$n").sql(", ").bind("Filler $n").sql(", 'OTHER', 'gray')").execute()
                }
            }
            assertEquals(100, admin.all().size)

            val response = admin.postJson("/api/v1/classifications", request())

            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertEquals("The registry already has 100 classifications", response.body<ProblemDetail>().detail)
            val filler = admin.all().first { it.key.startsWith(prefix) }
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/classifications/${filler.id}").status)
            assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/classifications", request()).status)
        } finally {
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("DELETE FROM classifications WHERE key LIKE ").bind("$prefix%").execute()
            }
        }
    }
}
