package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.query.PropertyType
import ch.nokillswit.query.QueryCheckRequest
import ch.nokillswit.query.QueryVocabularyResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the language says about itself: the vocabulary and the examples the editor offers. All of it has to hold up when used. */
class QueryExamplesTest {

    @Test
    fun `the vocabulary lists the four labels, the four relationships and the classification keys`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("vocabulary", UserRole.USER)
        val vocabulary: QueryVocabularyResponse = client.get("/api/v1/query/vocabulary").body()

        assertEquals(listOf("Database", "Schema", "Table", "Column"), vocabulary.labels.map { it.name })
        assertEquals(AssetKind.entries, vocabulary.labels.map { it.kind })
        assertEquals(listOf("HAS", "REFERENCES", "DERIVED_FROM", "DUPLICATES"), vocabulary.relationships.map { it.name })
        assertEquals(emptyList(), vocabulary.relationships.first().properties)
        assertEquals(
            listOf("provenance", "transformation", "name", "note"),
            vocabulary.relationships.last().properties.map { it.name },
        )

        val column = vocabulary.labels.last().properties.associateBy { it.name }
        assertEquals(PropertyType.NUMBER, column.getValue("byteLength").type)
        assertEquals(PropertyType.BOOLEAN, column.getValue("primaryKey").type)
        assertEquals(PropertyType.STRING, column.getValue("name").type)
        assertEquals(PropertyType.LIST, column.getValue("classifications").type)
        assertTrue(column.getValue("byteLength").values == null)
        val keys = column.getValue("classifications").values.orEmpty()
        assertTrue("gdpr-personal" in keys && "confidential" in keys, "the keys of the catalog are offered: $keys")
        assertEquals(keys, column.getValue("ownClassifications").values)
        assertTrue("MANUAL_INPUT" in column.getValue("origin").values.orEmpty())
    }

    @Test
    fun `owner is a text of every label with the live owner keys, ownOwner and toadieOwner only of what can have one`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("vocabulary-owner", UserRole.ADMIN)
        val owner = admin.createOwner()
        val vocabulary: QueryVocabularyResponse = admin.get("/api/v1/query/vocabulary").body()

        for (label in vocabulary.labels) {
            val properties = label.properties.associateBy { it.name }
            val inEffect = properties.getValue("owner")
            assertEquals(PropertyType.STRING, inEffect.type, label.name)
            assertTrue(owner.key in inEffect.values.orEmpty(), "the keys of the owners are offered for ${label.name}")
            if (label.kind == AssetKind.COLUMN) {
                assertEquals(null, properties["ownOwner"], "a column has none of its own")
                assertEquals(null, properties["toadieOwner"], "a column has no reference of its own")
            } else {
                assertEquals(inEffect.values, properties.getValue("ownOwner").values)
                assertEquals(inEffect.values, properties.getValue("toadieOwner").values)
            }
        }
        assertTrue(vocabulary.examples.any { it.key == "unowned" && "owner IS NULL" in it.query })
    }

    @Test
    fun `the language needs a session`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/query/vocabulary").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.runQuery("MATCH (a:Table) RETURN a").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.postJson("/api/v1/query/check", QueryCheckRequest("MATCH (a) RETURN a")).status)
    }

    @Test
    fun `every property the vocabulary lists can be asked about, and every closed value it lists is accepted`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("vocabulary-use", UserRole.USER)
        val vocabulary: QueryVocabularyResponse = client.get("/api/v1/query/vocabulary").body()

        for (label in vocabulary.labels) {
            for (property in label.properties) {
                val subject = "x.${property.name}"
                val asked = "MATCH (x:${label.name}) WHERE $subject IS NULL OR $subject IS NOT NULL RETURN x LIMIT 1"
                assertTrue(client.checkQuery(asked).valid, asked)
                client.queryPage(asked)
                if (property.type == PropertyType.STRING) {
                    for (value in property.values.orEmpty()) {
                        val closed = "MATCH (x:${label.name}) WHERE $subject = '$value' RETURN x LIMIT 1"
                        assertTrue(client.checkQuery(closed).valid, closed)
                        client.queryPage(closed)
                    }
                }
            }
        }
        for (relationship in vocabulary.relationships.drop(1)) {
            for (property in relationship.properties) {
                val subject = "r.${property.name}"
                val asked = "MATCH (a:Column)-[r:${relationship.name}]->(b:Column) WHERE $subject IS NULL " +
                    "OR $subject IS NOT NULL RETURN a LIMIT 1"
                assertTrue(client.checkQuery(asked).valid, asked)
                client.queryPage(asked)
                for (value in property.values.orEmpty()) {
                    val closed = "MATCH (a:Column)-[r:${relationship.name}]->(b:Column) WHERE $subject = '$value' RETURN a LIMIT 1"
                    assertTrue(client.checkQuery(closed).valid, closed)
                    client.queryPage(closed)
                }
            }
        }
    }

    @Test
    fun `every example is valid and runs, and the dense catalog answers each`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("examples", UserRole.USER)
        DenseCatalog.ensure(seededClient("examples-admin", UserRole.ADMIN))
        val vocabulary: QueryVocabularyResponse = client.get("/api/v1/query/vocabulary").body()

        assertEquals(10, vocabulary.examples.size)
        assertEquals(vocabulary.examples.size, vocabulary.examples.map { it.key }.toSet().size, "every example has a key of its own")
        for (example in vocabulary.examples) {
            val check = client.checkQuery(example.query)
            assertEquals(emptyList(), check.diagnostics, example.key)
            assertTrue(check.valid, example.key)
            val page = client.queryPage(example.query, pageSize = 1)
            assertTrue(page.total > 0, "the dense catalog has an answer to ${example.key}")
        }
    }

    @Test
    fun `the first example is the simplest, and the product questions are among them`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("examples-order", UserRole.USER)
        val vocabulary: QueryVocabularyResponse = client.get("/api/v1/query/vocabulary").body()
        val keys = vocabulary.examples.map { it.key }
        assertEquals("tablesWithColumn", keys.first())
        assertTrue(listOf("shortIdentifiers", "referencingTables").all { it in keys })
    }
}
