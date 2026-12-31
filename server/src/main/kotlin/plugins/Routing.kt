package ch.nokillswit.plugins

import ch.nokillswit.auth.INTEGRATION_RATE_LIMIT
import ch.nokillswit.authz.NotFoundException

import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.response.respondFile
import io.ktor.server.routing.*
import java.io.File

/** The `404` of a path under `/integration/` that answers nothing: an unknown one, and the MCP endpoint while it is switched off. */
internal const val NO_INTEGRATION_ENDPOINT = "Integration endpoint not found"

fun Application.configureRouting() {
    val staticDir = environment.config.propertyOrNull("web.staticDir")?.getString()?.takeIf { it.isNotBlank() }

    routing {
        // Reserve machine API paths; never answer an API request with SPA HTML. In the bucket of the MCP endpoint, whose headers are
        // on every answer: without them here, they would tell the endpoint that is switched off from a path that is not there.
        rateLimit(RateLimitName(INTEGRATION_RATE_LIMIT)) {
            route("/integration/{path...}") {
                handle { throw NotFoundException(NO_INTEGRATION_ENDPOINT) }
            }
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
