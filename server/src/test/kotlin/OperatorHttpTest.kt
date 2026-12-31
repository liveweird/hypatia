package ch.nokillswit

import ch.nokillswit.infra.fetch.MAX_FETCH_BYTES
import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.infra.fetch.OperatorHttpException
import ch.nokillswit.infra.fetch.OperatorHttpFailure
import ch.nokillswit.infra.fetch.OperatorResponse
import ch.nokillswit.infra.fetch.TOADIE_QUEUE_CAPACITY
import ch.nokillswit.infra.fetch.SSO_TEST_QUEUE_CAPACITY
import ch.nokillswit.infra.fetch.SSO_TEST_WORKERS
import ch.nokillswit.infra.fetch.TOADIE_WORKERS
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/**
 * The operator-endpoint client (`infra/fetch/OperatorHttp.kt`) and the address rule of its factories
 * (`JudgedAddress.kt`): an in-process TLS server on 127.0.0.1 (deliberately a loopback address — the
 * rule lets private and loopback ones pass) whose self-signed certificate is trusted through the
 * `customizeClient` seam. Production wiring keeps the system trust store.
 */
class OperatorHttpTest {

    private class TlsFixture(configure: (HttpsServer) -> Unit) : AutoCloseable {
        private val certificate = HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").build()
        private val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        private val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        private val handlers = Executors.newCachedThreadPool()
        private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = handlers
            httpsConfigurator = HttpsConfigurator(serverCertificates.sslContext())
            configure(this)
            start()
        }

        val base = "https://127.0.0.1:${server.address.port}"

        fun client(
            timeout: Duration = Duration.ofSeconds(10),
            executor: Executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } },
        ) = OperatorHttp(
            allowHttp = false,
            timeout = timeout,
            executor = executor,
            customizeClient = { it.sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager) },
        )

        override fun close() {
            server.stop(0)
            handlers.shutdownNow()
        }
    }

    private fun HttpsServer.reply(path: String, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        createContext(path) { exchange ->
            headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun failureOf(block: suspend () -> Unit): OperatorHttpException =
        assertFailsWith<OperatorHttpException> { runBlocking { block() } }

    // ---- request/response handling ---------------------------------------------------------

    @Test
    fun `getJson returns the status and body and sends the JSON accept headers`() {
        val seen = AtomicReference<Map<String, String?>>()
        TlsFixture { server ->
            server.createContext("/.well-known/openid-configuration") { exchange ->
                seen.set(
                    mapOf(
                        "method" to exchange.requestMethod,
                        "accept" to exchange.requestHeaders.getFirst("Accept"),
                        "encoding" to exchange.requestHeaders.getFirst("Accept-Encoding"),
                        "authorization" to exchange.requestHeaders.getFirst("Authorization"),
                    ),
                )
                val body = """{"issuer":"x"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }.use { fixture ->
            val response = runBlocking { fixture.client().getJson("${fixture.base}/.well-known/openid-configuration") }
            assertEquals(200, response.status)
            assertEquals("""{"issuer":"x"}""", response.body)
            assertEquals("GET", seen.get()["method"])
            assertEquals("application/json", seen.get()["accept"])
            assertEquals("identity", seen.get()["encoding"])
            assertNull(seen.get()["authorization"])
        }
    }

    @Test
    fun `postForm sends an urlencoded body and a form-urlencoded Basic header`() {
        val seen = AtomicReference<Map<String, String?>>()
        TlsFixture { server ->
            server.createContext("/token") { exchange ->
                seen.set(
                    mapOf(
                        "method" to exchange.requestMethod,
                        "contentType" to exchange.requestHeaders.getFirst("Content-Type"),
                        "accept" to exchange.requestHeaders.getFirst("Accept"),
                        "authorization" to exchange.requestHeaders.getFirst("Authorization"),
                        "body" to exchange.requestBody.readBytes().toString(Charsets.UTF_8),
                    ),
                )
                val body = """{"id_token":"t"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }.use { fixture ->
            val response = runBlocking {
                fixture.client().postForm(
                    "${fixture.base}/token",
                    linkedMapOf("grant_type" to "authorization_code", "code" to "a b&c=d"),
                    basicAuth = "client:id" to "s:3c+r%t x",
                )
            }
            assertEquals(200, response.status)
            assertEquals("POST", seen.get()["method"])
            assertTrue(seen.get()["contentType"]!!.startsWith("application/x-www-form-urlencoded"))
            assertEquals("application/json", seen.get()["accept"])
            assertEquals("grant_type=authorization_code&code=a+b%26c%3Dd", seen.get()["body"])
            val header = seen.get()["authorization"]!!
            assertTrue(header.startsWith("Basic "))
            // RFC 6749 section 2.3.1: each part is form-urlencoded BEFORE the base64 (":" -> %3A, "+" -> %2B,
            // "%" -> %25, space -> "+"), so the colon inside the id and the secret cannot split the pair.
            val decoded = Base64.getDecoder().decode(header.removePrefix("Basic ")).toString(Charsets.UTF_8)
            assertEquals("client%3Aid:s%3A3c%2Br%25t+x", decoded)
        }
    }

    @Test
    fun `postForm without credentials sends no Authorization header`() {
        val authorization = AtomicReference<String?>("unset")
        TlsFixture { server ->
            server.createContext("/token") { exchange ->
                authorization.set(exchange.requestHeaders.getFirst("Authorization"))
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
        }.use { fixture ->
            val response = runBlocking { fixture.client().postForm("${fixture.base}/token", mapOf("a" to "b")) }
            assertEquals(204, response.status)
            assertEquals("", response.body)
            assertNull(authorization.get())
        }
    }

    @Test
    fun `a 400 with a JSON error is a response, not an exception`() {
        TlsFixture { it.reply("/token", 400, """{"error":"invalid_grant"}""") }.use { fixture ->
            val response = runBlocking { fixture.client().postForm("${fixture.base}/token", mapOf("code" to "x")) }
            assertEquals(400, response.status)
            assertEquals("""{"error":"invalid_grant"}""", response.body)
        }
    }

    @Test
    fun `a redirect is returned as its status and never followed`() {
        val finalHits = AtomicInteger()
        TlsFixture { server ->
            server.reply("/moved", 302, "", mapOf("Location" to "/final"))
            server.createContext("/final") { exchange ->
                finalHits.incrementAndGet()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
        }.use { fixture ->
            val response = runBlocking { fixture.client().getJson("${fixture.base}/moved") }
            assertEquals(302, response.status)
            assertEquals(0, finalHits.get())
        }
    }

    @Test
    fun `each call uses an isolated connection`() {
        val remotePorts = mutableSetOf<Int>()
        TlsFixture { server ->
            server.createContext("/connection") { exchange ->
                synchronized(remotePorts) { remotePorts += exchange.remoteAddress.port }
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.use { it.write("ok".toByteArray()) }
            }
        }.use { fixture ->
            val client = fixture.client()
            runBlocking {
                assertEquals("ok", client.getJson("${fixture.base}/connection").body)
                assertEquals("ok", client.getJson("${fixture.base}/connection").body)
            }
        }
        assertEquals(2, remotePorts.size)
    }

    @Test
    fun `the call bypasses the process proxy selector`() {
        val selections = AtomicInteger()
        val previous = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                selections.incrementAndGet()
                return listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1)))
            }

            override fun connectFailed(_uri: URI, _socketAddress: SocketAddress, _failure: IOException) = Unit
        })
        try {
            TlsFixture { it.reply("/direct", 200, "ok") }.use { fixture ->
                assertEquals("ok", runBlocking { fixture.client().getJson("${fixture.base}/direct").body })
            }
            assertEquals(0, selections.get())
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    // ---- the body cap ----------------------------------------------------------------------

    @Test
    fun `the body cap accepts the exact limit and refuses the next byte, declared or chunked`() {
        TlsFixture { server ->
            server.createContext("/exact") { exchange -> exchange.writeBody(MAX_FETCH_BYTES, chunked = false) }
            server.createContext("/declared") { exchange -> exchange.writeBody(MAX_FETCH_BYTES + 1, chunked = false) }
            server.createContext("/chunked") { exchange -> exchange.writeBody(MAX_FETCH_BYTES + 1, chunked = true) }
        }.use { fixture ->
            val client = fixture.client()
            assertEquals(MAX_FETCH_BYTES, runBlocking { client.getJson("${fixture.base}/exact").body.length })
            assertEquals(
                OperatorHttpFailure.TOO_LARGE,
                failureOf { client.getJson("${fixture.base}/declared") }.kind,
            )
            val chunked = failureOf { client.getJson("${fixture.base}/chunked") }
            assertEquals(OperatorHttpFailure.TOO_LARGE, chunked.kind)
            assertEquals("https", chunked.scheme)
            assertEquals("127.0.0.1", chunked.host)
        }
    }

    private fun HttpExchange.writeBody(size: Int, chunked: Boolean) {
        try {
            // 0 = chunked transfer encoding (unknown length) in the JDK server.
            sendResponseHeaders(200, if (chunked) 0 else size.toLong())
            responseBody.use { it.write(ByteArray(size) { 'x'.code.toByte() }) }
        } catch (_: IOException) {
            // The client aborts the over-limit exchange; a broken pipe here is the expected outcome.
        }
    }

    // ---- the deadline, cancellation, saturation --------------------------------------------

    @Test
    fun `a stalled server hits the deadline as a TIMEOUT`() {
        val release = CountDownLatch(1)
        TlsFixture { server ->
            server.createContext("/slow") { exchange ->
                release.await()
                exchange.close()
            }
        }.use { fixture ->
            try {
                val failure = failureOf { fixture.client(timeout = Duration.ofMillis(300)).getJson("${fixture.base}/slow") }
                assertEquals(OperatorHttpFailure.TIMEOUT, failure.kind)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `an unreachable endpoint is UNAVAILABLE`() {
        // Nothing listens on the reserved port 1.
        val failure = failureOf { OperatorHttp(allowHttp = true).getJson("http://127.0.0.1:1/x") }
        assertEquals(OperatorHttpFailure.UNAVAILABLE, failure.kind)
    }

    @Test
    fun `an untrusted certificate is UNAVAILABLE`() {
        TlsFixture { it.reply("/x", 200, "ok") }.use { fixture ->
            val failure = failureOf { OperatorHttp().getJson("${fixture.base}/x") }
            assertEquals(OperatorHttpFailure.UNAVAILABLE, failure.kind)
        }
    }

    @Test
    fun `caller cancellation propagates unchanged`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        TlsFixture { server ->
            server.createContext("/held") { exchange ->
                started.countDown()
                release.await()
                exchange.close()
            }
        }.use { fixture ->
            try {
                runBlocking {
                    val pending = async { fixture.client().getJson("${fixture.base}/held") }
                    withContext(Dispatchers.IO) { assertTrue(started.await(2, TimeUnit.SECONDS)) }
                    pending.cancelAndJoin()
                    assertFailsWith<CancellationException> { pending.await() }
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `a full worker pool and queue is a typed BUSY rejection and cancelling queued work frees it`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1))
        TlsFixture { server ->
            server.createContext("/held") { exchange ->
                started.countDown()
                release.await()
                exchange.close()
            }
        }.use { fixture ->
            try {
                runBlocking {
                    val client = fixture.client(executor = executor)
                    val running = async { client.getJson("${fixture.base}/held") }
                    withContext(Dispatchers.IO) { assertTrue(started.await(2, TimeUnit.SECONDS)) }
                    val queued = async { client.getJson("${fixture.base}/held") }
                    withContext(Dispatchers.IO) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (executor.queue.size != 1 && System.nanoTime() < deadline) Thread.onSpinWait()
                        assertEquals(1, executor.queue.size)
                    }
                    val rejected = assertFailsWith<OperatorHttpException> { client.getJson("${fixture.base}/held") }
                    assertEquals(OperatorHttpFailure.BUSY, rejected.kind)
                    queued.cancelAndJoin()
                    assertTrue(executor.queue.isEmpty())
                    running.cancelAndJoin()
                }
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    // ---- sent once -------------------------------------------------------------------------

    /**
     * [call] against a server that answers [status] with `Retry-After: 0`, which invites another try at once. The server is
     * asked once, and the answer keeps what it said.
     */
    private fun assertSentOnce(status: Int, call: suspend (OperatorHttp, String) -> OperatorResponse) {
        val hits = AtomicInteger()
        TlsFixture { server ->
            server.createContext("/busy") { exchange ->
                hits.incrementAndGet()
                exchange.requestBody.readBytes()
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
        }.use { fixture ->
            val response = runBlocking { call(fixture.client(), "${fixture.base}/busy") }
            assertEquals(status, response.status)
            assertEquals(0L, response.retryAfterSeconds)
            assertEquals(1, hits.get(), "requests answered $status")
        }
    }

    @Test
    fun `postForm sends once, also when the answer invites another try`() {
        for (status in listOf(503, 408)) {
            assertSentOnce(status) { client, url -> client.postForm(url, mapOf("code" to "x"), basicAuth = "id" to "secret") }
        }
    }

    @Test
    fun `getJson sends once, also when the answer invites another try`() {
        for (status in listOf(503, 408)) {
            assertSentOnce(status) { client, url -> client.getJson(url) }
        }
    }

    @Test
    fun `postJson sends once, also when the answer invites another try`() {
        for (status in listOf(503, 408)) {
            assertSentOnce(status) { client, url -> client.postJson(url, "{}", "key-123") }
        }
    }

    // ---- postJson and Toadie's client -------------------------------------------------------

    @Test
    fun `postJson sends the body as JSON with the bearer`() {
        val seen = AtomicReference<Map<String, String?>>()
        TlsFixture { server ->
            server.createContext("/integration/graphql") { exchange ->
                seen.set(
                    mapOf(
                        "method" to exchange.requestMethod,
                        "contentType" to exchange.requestHeaders.getFirst("Content-Type"),
                        "accept" to exchange.requestHeaders.getFirst("Accept"),
                        "encoding" to exchange.requestHeaders.getFirst("Accept-Encoding"),
                        "authorization" to exchange.requestHeaders.getFirst("Authorization"),
                        "body" to exchange.requestBody.readBytes().toString(Charsets.UTF_8),
                    ),
                )
                val body = """{"data":{}}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }.use { fixture ->
            val query = """{"query":"query Q","variables":{"after":"za\u017c\u00f3\u0142\u0107"}}"""
            val response = runBlocking { fixture.client().postJson("${fixture.base}/integration/graphql", query, "key-123") }
            assertEquals(200, response.status)
            assertEquals("""{"data":{}}""", response.body)
            assertEquals("POST", seen.get()["method"])
            assertEquals("application/json; charset=utf-8", seen.get()["contentType"])
            assertEquals("application/json", seen.get()["accept"])
            assertEquals("identity", seen.get()["encoding"])
            assertEquals("Bearer key-123", seen.get()["authorization"])
            assertEquals(query, seen.get()["body"])
        }
    }

    @Test
    fun `postJson never follows a redirect, so the bearer reaches no other host`() {
        val elsewhere = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger()
        elsewhere.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        elsewhere.start()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        for (status in listOf(301, 302, 303, 307, 308)) {
            origin.createContext("/moved-$status") { exchange ->
                exchange.responseHeaders.add("Location", "http://localhost:${elsewhere.address.port}/")
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
        }
        origin.start()
        try {
            for (status in listOf(301, 302, 303, 307, 308)) {
                val url = "http://127.0.0.1:${origin.address.port}/moved-$status"
                val response = runBlocking { OperatorHttp.forToadie(allowHttp = true).postJson(url, "{}", "key-123") }
                assertEquals(status, response.status)
            }
            assertEquals(0, hits.get())
        } finally {
            origin.stop(0)
            elsewhere.stop(0)
        }
    }

    @Test
    fun `postJson has the same cap and deadline`() {
        val release = CountDownLatch(1)
        TlsFixture { server ->
            server.createContext("/big") { exchange -> exchange.writeBody(MAX_FETCH_BYTES + 1, chunked = true) }
            server.createContext("/slow") { exchange ->
                release.await()
                exchange.close()
            }
        }.use { fixture ->
            try {
                val big = failureOf { fixture.client().postJson("${fixture.base}/big", "{}", "key-123") }
                assertEquals(OperatorHttpFailure.TOO_LARGE, big.kind)
                val impatient = fixture.client(timeout = Duration.ofMillis(300))
                val slow = failureOf { impatient.postJson("${fixture.base}/slow", "{}", "key-123") }
                assertEquals(OperatorHttpFailure.TIMEOUT, slow.kind)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `no failure of postJson and nothing logged holds the bearer, the body or the path`() {
        val secrets = listOf("bearer-secret-xyz", "body-secret-777", "path-segment-xyz")
        val body = """{"variables":{"after":"body-secret-777"}}"""
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            TlsFixture { it.reply("/path-segment-xyz", 401, "") }.use { fixture ->
                val url = "${fixture.base}/path-segment-xyz"
                val answered = runBlocking { fixture.client().postJson(url, body, "bearer-secret-xyz") }
                assertEquals(401, answered.status)
                val failures: List<Throwable> = listOf(
                    failureOf {
                        OperatorHttp.forToadie(allowHttp = true)
                            .postJson("http://127.0.0.1:1/path-segment-xyz", body, "bearer-secret-xyz")
                    },
                    // Untrusted certificate, then plain http where only https may be.
                    failureOf { OperatorHttp.forToadie(allowHttp = false).postJson(url, body, "bearer-secret-xyz") },
                    failureOf {
                        OperatorHttp.forToadie(allowHttp = false)
                            .postJson("http://127.0.0.1:1/path-segment-xyz", body, "bearer-secret-xyz")
                    },
                    // A value that could split a header is refused before anything is built with it.
                    assertFailsWith<IllegalArgumentException> {
                        runBlocking { fixture.client().postJson(url, body, "bearer-secret-xyz\r\nX-Other: 1") }
                    },
                )
                val messages = failures.flatMap { failure -> generateSequence(failure) { it.cause }.map { it.toString() } }.toMutableList()
                messages += answered.toString()
                messages += capture.text()
                for (secret in secrets) {
                    assertTrue(messages.none { it.contains(secret) }, "leaked: $secret")
                }
            }
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `a stalled Toadie fills a pool of its own and the sign-in calls still answer`() {
        val toadie = OperatorHttp.forToadie(allowHttp = true)
        assertAPoolOfItsOwn(TOADIE_WORKERS, TOADIE_QUEUE_CAPACITY, OperatorHttp(allowHttp = true)) {
            toadie.postJson("$it/held", "{}", "key-123")
        }
    }

    @Test
    fun `a stalled provider under test fills a pool of its own and people still sign in`() {
        val testing = OperatorHttp.forSsoTest(allowHttp = true)
        // The client that the sign-in is wired with.
        assertAPoolOfItsOwn(SSO_TEST_WORKERS, SSO_TEST_QUEUE_CAPACITY, OperatorHttp.forSso(allowHttp = true)) {
            testing.getJson("$it/held")
        }
    }

    /** Fills the pool that [held] calls through, to one call more than it takes, and asks [other] meanwhile. */
    private fun assertAPoolOfItsOwn(workers: Int, queueCapacity: Int, other: OperatorHttp, held: suspend (base: String) -> Unit) {
        val arrived = AtomicInteger()
        val release = CountDownLatch(1)
        val handlers = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = handlers
        server.createContext("/held") { exchange ->
            arrived.incrementAndGet()
            release.await()
            exchange.close()
        }
        server.createContext("/issuer") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            runBlocking {
                // Undispatched: a call is in the pool when async returns. The worker takes the first before the others are asked for,
                // since an idle worker picks a queued call up a moment later than it is queued.
                fun call() = async(start = CoroutineStart.UNDISPATCHED) { held(base) }
                val calls = MutableList(workers) { call() }
                withContext(Dispatchers.IO) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (arrived.get() < workers && System.nanoTime() < deadline) Thread.onSpinWait()
                    assertEquals(workers, arrived.get())
                }
                // The queued ones wait; the next is turned away.
                repeat(queueCapacity) { calls += call() }
                val rejected = assertFailsWith<OperatorHttpException> { held(base) }
                assertEquals(OperatorHttpFailure.BUSY, rejected.kind)
                assertEquals("ok", other.getJson("$base/issuer").body)
                assertEquals(workers, arrived.get(), "no more calls are out than the pool has workers")
                calls.reversed().forEach { it.cancelAndJoin() }
            }
        } finally {
            release.countDown()
            server.stop(0)
            handlers.shutdownNow()
        }
    }

    // ---- the scheme and URL rules ----------------------------------------------------------

    @Test
    fun `plain http is refused unless allowHttp is set, and credentials in the URL are always refused`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/plain") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            val plain = "http://127.0.0.1:${server.address.port}/plain"
            assertEquals(OperatorHttpFailure.INVALID_URL, failureOf { OperatorHttp().getJson(plain) }.kind)
            assertEquals(OperatorHttpFailure.INVALID_URL, failureOf { OperatorHttp(allowHttp = false).getJson(plain) }.kind)
            assertEquals("ok", runBlocking { OperatorHttp(allowHttp = true).getJson(plain).body })

            val userinfo = failureOf { OperatorHttp(allowHttp = true).getJson("http://user:hunter2@127.0.0.1/x") }
            assertEquals(OperatorHttpFailure.INVALID_URL, userinfo.kind)
            assertTrue(!userinfo.message.orEmpty().contains("hunter2"))
            for (bad in listOf("", "   ", "not a url", "ftp://127.0.0.1/x", "127.0.0.1/x", "https:///x", "https://user@127.0.0.1/x")) {
                assertEquals(
                    OperatorHttpFailure.INVALID_URL,
                    failureOf { OperatorHttp(allowHttp = true).getJson(bad) }.kind,
                    "expected refusal: '$bad'",
                )
                assertEquals(
                    OperatorHttpFailure.INVALID_URL,
                    failureOf { OperatorHttp(allowHttp = true).postForm(bad, emptyMap()) }.kind,
                    "expected refusal (post): '$bad'",
                )
            }
        } finally {
            server.stop(0)
        }
    }

    // ---- the address rule of single sign-on -------------------------------------------------

    @Test
    fun `a host is judged without a call as a call would judge it`() {
        val asked = mutableListOf<String>()
        val client = OperatorHttp.forSso(allowHttp = false) { name ->
            asked += name
            when (name) {
                "metadata.sso.test" -> arrayOf(InetAddress.getByName("169.254.169.254"))
                "unknown.sso.test" -> throw UnknownHostException(name)
                else -> arrayOf(InetAddress.getByName("127.0.0.1"))
            }
        }
        // Nothing listens on the reserved port 1: what passes was not called.
        runBlocking { client.judgeHost("https://internal.sso.test:1/token") }
        runBlocking { client.judgeHost("https://127.0.0.1:1/token") }
        val refused = listOf("https://169.254.169.254/token", "https://2852039166/token", "https://metadata.sso.test/token")
        for (url in refused) {
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, failureOf { client.judgeHost(url) }.kind, url)
        }
        assertEquals(OperatorHttpFailure.UNAVAILABLE, failureOf { client.judgeHost("https://unknown.sso.test/token") }.kind)
        assertEquals(OperatorHttpFailure.INVALID_URL, failureOf { client.judgeHost("http://internal.sso.test/token") }.kind)
        assertTrue("169.254.169.254" !in asked, "no resolver is asked about a refused address that is written out")
    }

    /** The client of single sign-on, resolving with [lookup]; [asked] takes the names it was asked for. */
    private fun ssoClient(asked: MutableList<String> = mutableListOf(), lookup: (String) -> String = { "127.0.0.1" }) =
        OperatorHttp.forSso(allowHttp = true) { name ->
            asked += name
            lookup(name).split(',').map { InetAddress.getByName(it) }.toTypedArray()
        }

    @Test
    fun `single sign-on calls no refused address that is written out, and asks no resolver about one`() {
        val asked = mutableListOf<String>()
        val client = ssoClient(asked)
        val hosts = listOf(
            "169.254.169.254", "169.254.170.2", "0.0.0.0", "224.0.0.1", "100.100.100.200", "168.63.129.16",
            "[fe80::1]", "[::]", "[ff02::1]", "[fd00:ec2::254]", "[::ffff:169.254.169.254]", "[0:0:0:0:0:ffff:a9fe:a9fe]",
            "[64:ff9b::a9fe:a9fe]",
        )
        for (host in hosts) {
            val got = failureOf { client.getJson("https://$host/x") }
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, got.kind, host)
            val posted = failureOf { client.postForm("https://$host/x", mapOf("code" to "x"), "id" to "secret") }
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, posted.kind, host)
        }
        assertTrue(asked.isEmpty(), "asked for $asked")
    }

    @Test
    fun `single sign-on takes no number for the address that it means`() {
        val asked = mutableListOf<String>()
        val client = ssoClient(asked)
        // The JDK takes a single number for a host. The client would call the all-digit one without asking the resolver; about the
        // hexadecimal one it would ask. The rule for written addresses refuses both before that. The other forms are no host of a
        // URL to the JDK.
        for (host in listOf("2852039166", "0xa9fea9fe")) {
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, failureOf { client.getJson("https://$host/x") }.kind, host)
        }
        for (host in listOf("0251.0376.0251.0376", "169.254.43518", "169.254.169.254.")) {
            assertEquals(OperatorHttpFailure.INVALID_URL, failureOf { client.getJson("https://$host/x") }.kind, host)
        }
        assertTrue(asked.isEmpty(), "asked for $asked")
    }

    @Test
    fun `single sign-on refuses a name by what it resolves to, and says so apart from a name that does not resolve`() {
        val answers = mapOf(
            "metadata.sso.test" to "169.254.169.254",
            "mapped.sso.test" to "::ffff:169.254.169.254",
            // One refused address among several is enough: the client may try them all.
            "both.sso.test" to "127.0.0.1,fd00:ec2::254",
        )
        for (name in answers.keys) {
            val failure = failureOf { ssoClient { answers.getValue(it) }.getJson("https://$name/x") }
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, failure.kind, name)
            assertEquals(name, failure.host)
            assertNull(failure.cause)
        }
        val unknown = ssoClient { throw UnknownHostException(it) }
        assertEquals(OperatorHttpFailure.UNAVAILABLE, failureOf { unknown.getJson("https://unknown.sso.test/x") }.kind)
    }

    @Test
    fun `single sign-on connects to the very address that was judged, and follows no redirect from it`() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/moved") { exchange ->
            hits.incrementAndGet()
            exchange.responseHeaders.add("Location", "http://169.254.169.254/latest/meta-data")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            // No resolver knows the name: it is reached only through what the client's own resolver answered.
            val url = "http://idp.sso.test:${server.address.port}/moved"
            val answers = ArrayDeque(listOf("127.0.0.1", "169.254.169.254"))
            val client = ssoClient { answers.removeFirst() }
            assertEquals(302, runBlocking { client.getJson(url) }.status)
            // The next call is judged anew.
            assertEquals(OperatorHttpFailure.HOST_NOT_ALLOWED, failureOf { client.getJson(url) }.kind)
            assertEquals(1, hits.get())
        } finally {
            server.stop(0)
        }
    }

    // ---- log and message hygiene -----------------------------------------------------------

    @Test
    fun `failures and logs never carry the path, query, form fields or credentials`() {
        val secrets = listOf("hunter2-secret", "path-segment-xyz", "token=abc123", "code-value-777")
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            TlsFixture { it.reply("/token/path-segment-xyz", 400, """{"error":"invalid_grant"}""") }.use { fixture ->
                val url = "${fixture.base}/token/path-segment-xyz?token=abc123"
                val response = runBlocking {
                    fixture.client().postForm(url, mapOf("code" to "code-value-777"), basicAuth = "id" to "hunter2-secret")
                }
                assertEquals(400, response.status)
                assertEquals("OperatorResponse(status=400)", response.toString())

                val messages = mutableListOf<String>()
                // An unreachable port and an untrusted certificate, each carrying the secrets.
                val fields = mapOf("code" to "code-value-777")
                val credentials = "id" to "hunter2-secret"
                val refusedUrl = "http://127.0.0.1:1/token/path-segment-xyz?token=abc123"
                val failures = listOf(
                    failureOf { OperatorHttp(allowHttp = true).postForm(refusedUrl, fields, credentials) },
                    failureOf { OperatorHttp().postForm(url, fields, credentials) },
                )
                for (failure in failures) {
                    messages += failure.message.orEmpty()
                    messages += failure.toString()
                    assertNull(failure.cause)
                    assertTrue(failure.scheme == "http" || failure.scheme == "https")
                }
                for (event in capture.events) {
                    messages += event.formattedMessage
                    generateSequence(event.throwableProxy) { it.cause }.forEach { messages += it.message.orEmpty() }
                }
                for (secret in secrets) {
                    assertTrue(messages.none { it.contains(secret) }, "leaked: $secret")
                }
            }
        } finally {
            capture.detach()
        }
    }
}
