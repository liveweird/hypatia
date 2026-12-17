package ch.nokillswit

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The address Toadie opens, `/toadie/<blueprint>/<identifier>`, is a path of the SPA: a hard load of it (a link followed from another
 * site, a reload) must be answered with the page's shell whatever the identifier holds. The router of the SPA then reads it.
 */
class SpaFallbackTest {
    @Test
    fun `an address of Toadie is answered with the shell of the app on a hard load, whatever its identifier holds`() = testApplication {
        val assets = Files.createTempDirectory("hypatia-spa")
        Files.write(assets.resolve("index.html"), "<html>the shell</html>".toByteArray())
        configureApp("web.staticDir" to assets.toAbsolutePath().toString())
        startApplication()

        val identifiers = listOf(
            "orders-db",
            "v1.", // a trailing dot: the dev server would read the rest as a file extension
            "v1%2E", // the way the SPA writes it
            "team%2Fpayments", // a slash inside one identifier
            "a%2Bb%20c",
            "it%27s",
            "za%C5%BC%C3%B3%C5%82%C4%87",
            "index.html",
            "logo.svg",
            "..%2F..%2Fetc%2Fpasswd",
            "edit",
        )
        for (identifier in identifiers) {
            val response = client.get("/toadie/resource/$identifier")
            assertEquals(HttpStatusCode.OK, response.status, identifier)
            assertTrue(response.bodyAsText().contains("the shell"), "the shell for $identifier")
        }
    }
}
