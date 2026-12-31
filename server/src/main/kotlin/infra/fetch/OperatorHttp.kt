package ch.nokillswit.infra.fetch

import ch.nokillswit.infra.concurrency.awaitBounded
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink

private const val OPERATOR_TIMEOUT_SECONDS = 10L
internal const val OPERATOR_WORKERS = 2
internal const val OPERATOR_QUEUE_CAPACITY = 8
internal const val TOADIE_WORKERS = 1
internal const val TOADIE_QUEUE_CAPACITY = 2
internal const val SSO_TEST_WORKERS = 1
internal const val SSO_TEST_QUEUE_CAPACITY = 2
private val DEFAULT_OPERATOR_TIMEOUT = Duration.ofSeconds(OPERATOR_TIMEOUT_SECONDS)

private val JSON_MEDIA_TYPE = "application/json".toMediaType()

private const val RETRY_AFTER = "Retry-After"

private fun daemonPool(name: String, workers: Int, queueCapacity: Int): Executor = ThreadPoolExecutor(
    workers,
    workers,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(queueCapacity),
    ThreadFactory { runnable -> Thread(runnable, name).apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

private val OPERATOR_HTTP_EXECUTOR = daemonPool("operator-http", OPERATOR_WORKERS, OPERATOR_QUEUE_CAPACITY)

/** Toadie's own, so that a Toadie that stalls never delays a sign-in. */
private val TOADIE_HTTP_EXECUTOR = daemonPool("toadie-http", TOADIE_WORKERS, TOADIE_QUEUE_CAPACITY)

/** The test sign-in's own, so that a provider under test that stalls never delays anybody's sign-in. */
private val SSO_TEST_HTTP_EXECUTOR = daemonPool("sso-test-http", SSO_TEST_WORKERS, SSO_TEST_QUEUE_CAPACITY)

/** Why an operator call produced no [OperatorResponse]. */
enum class OperatorHttpFailure {
    /** Not an https URL (http only with `allowHttp`), or it carries userinfo or no host. */
    INVALID_URL,

    /** The 10-second deadline (or a connect/read timeout inside it) expired. */
    TIMEOUT,

    /** Connect, TLS, I/O or truncated-body failure. */
    UNAVAILABLE,

    /** The body exceeded [MAX_FETCH_BYTES], by `Content-Length` or while streaming. */
    TOO_LARGE,

    /** The bounded worker pool and its queue were full. */
    BUSY,

    /** The address rule refused the host (`JudgedAddress.kt`): nothing was connected to. */
    HOST_NOT_ALLOWED,
}

/** Safe audit fields only ([scheme] and [host]; null when the URL did not parse); no URL path or query. */
class OperatorHttpException(val kind: OperatorHttpFailure, val scheme: String?, val host: String?) :
    RuntimeException("Operator HTTP request failed: ${kind.name}")

/**
 * A response of any status. [body] may hold tokens, so `toString` deliberately omits it; this is
 * not a data class for the same reason.
 */
class OperatorResponse(
    val status: Int,
    val body: String,
    /** The `Retry-After` header when it is a whole number of seconds, else null (the date form is not read). */
    val retryAfterSeconds: Long? = null,
) {
    override fun toString(): String = "OperatorResponse(status=$status)"
}

/**
 * An HTTP client for OPERATOR-CONFIGURED endpoints: the SSO issuer's discovery, JWKS and token
 * endpoints (`auth/sso/`) and Toadie (`toadie/`), whose addresses whoever runs Hypatia names.
 * Either may legitimately sit on a private network (the e2e stub IdP lives on a Docker network),
 * so it must NEVER be handed a URL taken from a request: only values of the SSO settings or
 * configuration, of the configured issuer's own discovery document, or of the connection to Toadie,
 * saved or being tested by an administrator. The address rule (`JudgedAddress.kt`) comes with the
 * factory: [forSso] and [forSsoTest], confined to `auth/sso/`, hold every call to it by themselves; [forToadie],
 * confined to `toadie/`, judges names at the connection, and `toadie/` judges an address that is
 * written out before every use. The constructor itself has no address rule and no caller outside
 * this file (`.claude/docs/security.md` "Operator-configured outbound HTTP").
 *
 * The hardening: no redirects, no proxy (the physical socket is
 * direct too), no cookie jar, no retries, a fresh zero-idle connection pool per call, the
 * [MAX_FETCH_BYTES] cap on the declared and the streamed body, one 10-second deadline over the
 * whole exchange, and bounded daemon pools, one for the sign-in calls (2 workers, 8 queued), one
 * for the test sign-in's and one for Toadie's (1 worker, 2 queued each), so that a stalled server
 * starves only its own callers.
 * Caller cancellation propagates unchanged.
 *
 * "No retries" takes more than OkHttp's switch for it, which does stop a repeat after `408` but not after `503` with
 * `Retry-After: 0`. A POST body forbids that one itself ([SentOnce]); a GET has no body, so the header that asks for it is
 * kept from OkHttp.
 *
 * Failures are one typed [OperatorHttpException]; any HTTP status is a normal [OperatorResponse]
 * (the token endpoint answers a failed exchange as a 400 carrying a JSON error the caller maps).
 * Nothing is logged and no audit event is emitted here — the caller audits. No failure
 * message, cause or `toString` carries a path, query, form field, credential or a request or response body.
 *
 * Internal constructor parameters are test seams; production uses the bounded defaults.
 */
class OperatorHttp internal constructor(
    private val allowHttp: Boolean,
    private val timeout: Duration,
    private val executor: Executor,
    /** What [judgeHost] resolves a name with: the same lookup as that of the client's own resolver. */
    private val lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val customizeClient: (OkHttpClient.Builder) -> Unit = {},
) {
    /** Without an address rule: production takes [forSso] or [forToadie]. */
    constructor(allowHttp: Boolean = false) :
        this(allowHttp, DEFAULT_OPERATOR_TIMEOUT, OPERATOR_HTTP_EXECUTOR, customizeClient = {})

    companion object {
        /**
         * The client of single sign-on, under the address rule at every call: its resolver judges what [lookup] answers for a
         * name, so that the addresses connected to are the addresses judged, and a host written as an address, which the client
         * never asks a resolver about, is judged before the call. A refusal is [OperatorHttpFailure.HOST_NOT_ALLOWED]. No
         * resolver can be handed in, so there is no wiring of it that does not judge. [allowHttp] is for development mode only.
         */
        fun forSso(allowHttp: Boolean, lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName): OperatorHttp =
            forSso(allowHttp, lookup, DEFAULT_OPERATOR_TIMEOUT, OPERATOR_HTTP_EXECUTOR) {}

        /** [forSso] with the test seams of the constructor. The rule is set last, so that [customizeClient] cannot undo it. */
        internal fun forSso(
            allowHttp: Boolean,
            lookup: (String) -> Array<InetAddress>,
            timeout: Duration,
            executor: Executor,
            customizeClient: (OkHttpClient.Builder) -> Unit,
        ): OperatorHttp = OperatorHttp(allowHttp, timeout, executor, lookup) { builder ->
            customizeClient(builder)
            builder.dns(judgedDns(lookup)).addInterceptor(::refuseUncallableHost)
        }

        /** [forSso], the same rule included, on the pool of the test sign-in. */
        fun forSsoTest(allowHttp: Boolean, lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName): OperatorHttp =
            forSso(allowHttp, lookup, DEFAULT_OPERATOR_TIMEOUT, SSO_TEST_HTTP_EXECUTOR) {}

        /**
         * The client of reading Toadie: the same rules, on Toadie's own pool. Its resolver judges what [lookup] answers for a
         * name, as [forSso]'s does; an address written out is judged by the reader (`toadie/`). [allowHttp] is for development
         * mode only.
         */
        fun forToadie(allowHttp: Boolean, lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName): OperatorHttp =
            OperatorHttp(allowHttp, DEFAULT_OPERATOR_TIMEOUT, TOADIE_HTTP_EXECUTOR, lookup) { it.dns(judgedDns(lookup)) }
    }

    suspend fun getJson(url: String): OperatorResponse {
        val target = parseTarget(url)
        return execute(target, baseRequest(target).get().build())
    }

    /**
     * POSTs [fields] as `application/x-www-form-urlencoded`. [basicAuth] (`client_secret_basic`) is
     * sent as `Basic base64(urlencode(user):urlencode(password))` — RFC 6749 section 2.3.1 requires
     * BOTH parts form-urlencoded before the base64, which matters for secrets containing `:`, `+`,
     * `%` or spaces.
     */
    suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        basicAuth: Pair<String, String>? = null,
    ): OperatorResponse {
        val target = parseTarget(url)
        val form = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val request = baseRequest(target).apply {
            if (basicAuth != null) header("Authorization", basicAuthorization(basicAuth.first, basicAuth.second))
        }.post(SentOnce(form)).build()
        return execute(target, request)
    }

    /**
     * POSTs [body] as `application/json` with `Authorization: Bearer [bearer]`. The bearer is a secret of the deployment: it goes to
     * the host of [url] and nowhere else, since no redirect is followed.
     */
    suspend fun postJson(url: String, body: String, bearer: String): OperatorResponse {
        // Said here and in fixed words, so that no refusal further down can quote the value.
        require(bearer.isNotEmpty() && bearer.all { it in '!'..'~' }) { "A bearer value is printable ASCII without spaces" }
        val target = parseTarget(url)
        val request = baseRequest(target)
            .header("Authorization", "Bearer $bearer")
            .post(SentOnce(body.toRequestBody(JSON_MEDIA_TYPE)))
            .build()
        return execute(target, request)
    }

    /**
     * The address rule on the host of [url] without a call to it, for a caller that has to say at once that an address it was told of
     * may not be called: a host written as an address, or what [lookup] answers for a name. A refusal is
     * [OperatorHttpFailure.HOST_NOT_ALLOWED], a name that does not resolve [OperatorHttpFailure.UNAVAILABLE]. A call judges for itself.
     */
    suspend fun judgeHost(url: String) {
        val target = parseTarget(url)
        underDeadline(target) {
            executor.awaitBounded {
                if (callableHostProblem(target) != null) throw RefusedHostException()
                judgedDns(lookup).lookup(target.host)
            }
        }
    }

    private fun parseTarget(raw: String): HttpUrl {
        val trimmed = raw.trim()
        // Two parsers on purpose (as `resolveFetchTarget`): java.net.URI is strict about the authority
        // (OkHttp reads `https:///x` as host "x"), OkHttp is the one whose canonical form is requested.
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            null
        }
        val url = trimmed.toHttpUrlOrNull()
        val authorityClean = uri != null && uri.userInfo == null && !uri.host.isNullOrBlank()
        val schemeAllowed = url != null && (url.isHttps || (allowHttp && url.scheme == "http"))
        val credentialFree = url != null && url.username.isEmpty() && url.password.isEmpty()
        if (url == null || !authorityClean || !schemeAllowed || !credentialFree) {
            throw OperatorHttpException(OperatorHttpFailure.INVALID_URL, url?.scheme, url?.host)
        }
        return url
    }

    private fun baseRequest(target: HttpUrl): Request.Builder = Request.Builder().url(target)
        .header("Accept", "application/json")
        // Keep the byte cap on the upstream representation; never transparently inflate it.
        .header("Accept-Encoding", "identity")

    private fun basicAuthorization(user: String, password: String): String {
        val credentials = "${formEncode(user)}:${formEncode(password)}"
        return "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))
    }

    private fun formEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    private suspend fun execute(target: HttpUrl, request: Request): OperatorResponse =
        underDeadline(target) { executeBounded(target, request) }

    /** Runs [block] under the one deadline; every way it can fail is one [OperatorHttpException] about [target]. */
    private suspend fun <T : Any> underDeadline(target: HttpUrl, block: suspend () -> T): T {
        fun failure(kind: OperatorHttpFailure) = OperatorHttpException(kind, target.scheme, target.host)
        try {
            return withTimeoutOrNull(timeout.toMillis()) { block() }
                ?: throw failure(OperatorHttpFailure.TIMEOUT)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: OperatorHttpException) {
            throw cause
        } catch (_: RejectedExecutionException) {
            throw failure(OperatorHttpFailure.BUSY)
        } catch (_: RefusedHostException) {
            throw failure(OperatorHttpFailure.HOST_NOT_ALLOWED)
        } catch (_: InterruptedIOException) {
            // SocketTimeoutException (connect/read) and OkHttp's call timeout are both this.
            throw failure(OperatorHttpFailure.TIMEOUT)
        } catch (_: IOException) {
            throw failure(OperatorHttpFailure.UNAVAILABLE)
        } catch (_: InterruptedException) {
            throw failure(OperatorHttpFailure.UNAVAILABLE)
        }
    }

    /** The cancellation/rejection bridge itself lives in [ch.nokillswit.infra.concurrency.awaitBounded]. */
    private suspend fun executeBounded(target: HttpUrl, request: Request): OperatorResponse {
        val operation = OperatorCall(target, request, timeout, customizeClient)
        return executor.awaitBounded(onCancel = operation::cancel) { operation.execute() }
    }
}

/** Refuses, before anything is connected, a host that the client would connect to without asking its resolver. */
private fun refuseUncallableHost(chain: Interceptor.Chain): Response {
    if (callableHostProblem(chain.request().url) != null) throw RefusedHostException()
    return chain.proceed(chain.request())
}

/**
 * A body that is sent once. Without it OkHttp repeats a request that was answered `503` with `Retry-After: 0`, which
 * `retryOnConnectionFailure(false)` does not stop: the code of a sign-in, for one, would be sent for exchange twice.
 */
private class SentOnce(private val body: RequestBody) : RequestBody() {
    override fun contentType() = body.contentType()

    override fun contentLength() = body.contentLength()

    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
}

private class OperatorCall(
    private val target: HttpUrl,
    private val request: Request,
    private val timeout: Duration,
    private val customizeClient: (OkHttpClient.Builder) -> Unit,
) {
    private val cancelled = AtomicBoolean(false)
    private val call = AtomicReference<Call?>()

    /** The `Retry-After` of the answer as it came, which the response itself no longer holds for a request without a body. */
    private var retryAfterHeader: String? = null

    fun cancel() {
        cancelled.set(true)
        call.get()?.cancel()
    }

    fun execute(): OperatorResponse {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("call cancelled")
        val pool = ConnectionPool(0, 1, TimeUnit.NANOSECONDS)
        try {
            val newCall = buildClient(pool).newCall(request)
            if (!call.compareAndSet(null, newCall) || cancelled.get()) {
                newCall.cancel()
                throw InterruptedIOException("call cancelled")
            }
            val response = newCall.execute()
            var completed = false
            try {
                val retryAfter = retryAfterHeader?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
                val result = OperatorResponse(response.code, readBody(response), retryAfter)
                completed = true
                return result
            } finally {
                // Closing an unread/partially-read body may try to drain it. Abort the socket first.
                if (!completed) newCall.cancel()
                response.close()
            }
        } finally {
            call.getAndSet(null)?.cancel()
            pool.evictAll()
        }
    }

    private fun buildClient(pool: ConnectionPool): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            // Socket() itself consults the JVM SOCKS selector; force a direct physical socket too.
            .socketFactory(DirectSocketFactory)
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .fastFallback(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .callTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .connectTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
            .addNetworkInterceptor(::holdRetryAfter)
        customizeClient(builder)
        return builder.build()
    }

    /**
     * Notes the answer's `Retry-After`, and takes it off the answer to a request without a body before OkHttp reads it: on a
     * `503` that says `0` OkHttp would ask again, and only a body can forbid that ([SentOnce]).
     */
    private fun holdRetryAfter(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        retryAfterHeader = response.header(RETRY_AFTER)
        return if (chain.request().body != null) response else response.newBuilder().removeHeader(RETRY_AFTER).build()
    }

    private fun readBody(response: Response): String =
        readCappedBody(
            response,
            tooLarge = ::tooLarge,
            unavailable = { OperatorHttpException(OperatorHttpFailure.UNAVAILABLE, target.scheme, target.host) },
        )

    private fun tooLarge() = OperatorHttpException(OperatorHttpFailure.TOO_LARGE, target.scheme, target.host)
}
