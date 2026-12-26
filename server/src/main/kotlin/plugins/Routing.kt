package ch.nokillswit.plugins

import ch.nokillswit.authz.NotFoundException

import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.response.respondFile
import io.ktor.server.routing.*
import java.io.File

fun Application.configureRouting() {
    val staticDir = environment.config.propertyOrNull("web.staticDir")?.getString()?.takeIf { it.isNotBlank() }

    routing {
        // Reserve machine API paths even when disabled; never answer an API request with SPA HTML.
        route("/integration/{path...}") {
            handle { throw NotFoundException("Integration endpoint not found") }
        }
        if (staticDir != null) {
            // Serve the built React SPA: hashed assets plus a fallback to index.html
            // so React Router owns the remaining URL space. When unset (local dev / tests),
            // the SPA is served by Vite; the integration namespace is still reserved above.
            // The page of a Toadie entity carries its identifier in the address, and an identifier can hold a slash (`%2F`), which
            // the static content refuses with a 400 since Ktor 3.6.3. No file is looked up for these: the answer is always the
            // shell. Lowercase, as Toadie writes the address.
            get("/toadie/{address...}") { call.respondFile(File(staticDir, "index.html")) }
            singlePageApplication {
                filesPath = staticDir
                defaultPage = "index.html"
            }
        }
    }
}
