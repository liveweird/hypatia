package ch.nokillswit.toadie

import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.requireConnectableHost
import ch.nokillswit.infra.StringPool
import ch.nokillswit.infra.concurrency.awaitBounded
import ch.nokillswit.infra.fetch.OperatorHttp
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl

/** What one reading may take. The defaults are production's; a test lowers them. */
internal data class ToadieReadLimits(
    val entities: Int = 10_000,
    val relationEnds: Int = 100_000,
    val blueprints: Int = 1_000,
    /** Requests of one reading, repeated ones and those before a restart included. */
    val requests: Int = 400,
    val timeMillis: Long = 5 * 60_000L,
    /** The pause before each further request: under 100 a minute, where Toadie allows a key 120. */
    val spacingMillis: Long = 600,
    /** Relations that the blueprints declare, all together. Toadie has at most 200 blueprints of 100 relations each. */
    val relationDefinitions: Int = 20_000,
    /** Teams of all the entities together. */
    val teams: Int = 100_000,
)

private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L

/** Waited when a `429` does not say how long. */
private const val DEFAULT_RETRY_SECONDS = 5L

/** Toadie's windows are a minute: a longer wait is not honoured by waiting but by giving up. */
private const val MAX_RETRY_SECONDS = 60L
private const val MAX_RETRIES_OF_A_REQUEST = 5

private const val HOST_CHECK_MILLIS = 10_000L

/** A look-up of a name cannot be interrupted, so it has a thread of its own that a stuck one can only starve itself on. */
private val HOST_CHECK_EXECUTOR = ThreadPoolExecutor(
    1,
    1,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(1),
    { runnable -> Thread(runnable, "toadie-dns").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

/**
 * Resolves a host for the client and judges what it resolved, so that the addresses connected to are the addresses judged: a name
 * that answers differently the second time gains nothing. A literal address is never looked up here; the reading judges it.
 */
internal fun judgedDns(lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName): Dns = Dns { hostname ->
    var resolved = emptyArray<InetAddress>()
    try {
        requireConnectableHost(hostname) { host -> lookup(host).also { resolved = it } }
    } catch (_: ConnectorException) {
        throw UnknownHostException("The host of Toadie is refused")
    }
    resolved.toList()
}

/** The source over Toadie's GraphQL API, as production wires it. */
fun toadieSource(connection: ToadieConnection, developmentMode: Boolean): ToadieSource =
    ToadieGraphqlSource(connection, OperatorHttp.forToadie(developmentMode, judgedDns()))

/**
 * Reads Toadie's integration GraphQL API (`.claude/docs/security.md` "Reading Toadie"): a page of blueprints, then the entities of
 * each of them but `_user`, a page at a time, then the next page of blueprints, so that the definitions of one page are held and no
 * more. Every page carries Toadie's revision; when it changes the reading starts again, once.
 */
internal class ToadieGraphqlSource(
    connection: ToadieConnection,
    http: OperatorHttp,
    private val limits: ToadieReadLimits = ToadieReadLimits(),
    private val lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : ToadieSource {
    private val exchange = ToadieExchange(connection, http)
    private val host = connection.baseUrl.toHttpUrl().host

    override suspend fun revision(): Long {
        judgeHost()
        return when (val answer = exchange.send(ToadieQuery.REVISION, JsonObject(emptyMap()))) {
            is ToadieAnswer.Data -> answer.field["revision"].asRevision()
            is ToadieAnswer.Smaller -> toadieFailure(answer.otherwise)
            is ToadieAnswer.Wait -> toadieFailure(ToadieProblem.RATE_LIMITED)
        }
    }

    // The clock that is injected judges the time between requests; the timeout also ends a sink or a request that hangs.
    override suspend fun read(sink: ToadieSink): ToadieReading = withTimeoutOrNull(limits.timeMillis) {
        judgeHost()
        val session = Session(nowMillis() + limits.timeMillis)
        try {
            Attempt(session, sink).read()
        } catch (_: RevisionChanged) {
            sink.forget()
            session.restarted = true
            try {
                Attempt(session, sink).read()
            } catch (_: RevisionChanged) {
                toadieFailure(ToadieProblem.SOURCE_CHANGED)
            }
        }
    } ?: toadieFailure(ToadieProblem.TIMEOUT)

    private suspend fun judgeHost() {
        try {
            withTimeoutOrNull(HOST_CHECK_MILLIS) {
                HOST_CHECK_EXECUTOR.awaitBounded { requireConnectableHost(host, lookup) }
            } ?: toadieFailure(ToadieProblem.TIMEOUT)
        } catch (_: ConnectorException) {
            toadieFailure(ToadieProblem.UPSTREAM_UNAVAILABLE)
        } catch (_: RejectedExecutionException) {
            toadieFailure(ToadieProblem.UPSTREAM_UNAVAILABLE)
        }
    }

    /** What a reading and its restart share: the requests spent and the time left. */
    private inner class Session(private val deadline: Long) {
        private var requests = 0
        var restarted = false

        suspend fun send(query: ToadieQuery, variables: JsonObject): ToadieAnswer {
            var retries = 0
            while (true) {
                if (requests > 0) pause(limits.spacingMillis)
                if (nowMillis() >= deadline) toadieFailure(ToadieProblem.TIMEOUT)
                // After a restart it is the change that used the requests up.
                if (requests >= limits.requests) {
                    toadieFailure(if (restarted) ToadieProblem.SOURCE_CHANGED else ToadieProblem.LIMIT_EXCEEDED)
                }
                requests++
                val answer = exchange.send(query, variables)
                if (answer !is ToadieAnswer.Wait) return answer
                waitFor(answer.retryAfterSeconds ?: DEFAULT_RETRY_SECONDS, ++retries)
            }
        }

        private suspend fun waitFor(seconds: Long, retries: Int) {
            val millis = seconds.coerceAtMost(MAX_RETRY_SECONDS) * MILLIS_PER_SECOND
            val hopeless = seconds > MAX_RETRY_SECONDS || retries > MAX_RETRIES_OF_A_REQUEST || nowMillis() + millis >= deadline
            if (hopeless) toadieFailure(ToadieProblem.RATE_LIMITED)
            pause(millis)
        }
    }

    /** One pass over everything, from the first blueprint to the last entity, at one revision. */
    private inner class Attempt(private val session: Session, private val sink: ToadieSink) {
        private var revision: Long? = null
        private val blueprintNames = HashSet<String>()
        private var definitions = 0
        private val ids = HashSet<UInt>()
        private var announced = 0L
        private var entities = 0
        private var relationEnds = 0
        private var teams = 0
        private val leftOut = LeftOut()

        suspend fun read(): ToadieReading {
            val every = JsonObject(emptyMap())
            val pages = Paging(ToadieQuery.BLUEPRINTS, every, PageSizes(BLUEPRINT_PAGE_SIZES), limits.blueprints.toLong())
            while (true) {
                for (blueprint in blueprints(pages.next() ?: break)) {
                    if (!isUserBlueprint(blueprint.identifier)) entitiesOf(blueprint)
                }
            }
            return ToadieReading(checkNotNull(revision), entities, relationEnds, leftOut.values)
        }

        /** One page of blueprints, all judged before an entity of any of them is asked for. */
        private fun blueprints(items: List<JsonElement>): List<ToadieBlueprint> {
            // A pool for each page: one for the whole reading would keep the names of definitions that were dropped.
            val texts = StringPool()
            return items.map { node ->
                val blueprint = toadieBlueprint(node, texts)
                // Toadie has blueprint names unique without case, and filters entities by them without case.
                if (!blueprintNames.add(blueprint.identifier.lowercase())) toadieFailure(ToadieProblem.INVALID_RESPONSE)
                definitions += blueprint.targets.size
                if (definitions > limits.relationDefinitions) toadieFailure(ToadieProblem.LIMIT_EXCEEDED)
                blueprint
            }
        }

        private suspend fun entitiesOf(blueprint: ToadieBlueprint) {
            // Toadie reads a blank filter as none, which would list the users too; a blueprint's name is never blank here.
            val filter = buildJsonObject { put("blueprint", blueprint.identifier) }
            var lastId = 0u
            // Names that differ by case only can both be in a sound Toadie, whose database may fold less; the very same name cannot.
            val names = HashSet<String>()

            fun taken(items: List<JsonElement>): List<ToadieEntity> {
                val page = ArrayList<ToadieEntity>(items.size)
                for (node in items) {
                    val item = toadieEntity(node, blueprint, leftOut)
                    val again = item.id <= lastId || !ids.add(item.id) || !names.add(item.identifier)
                    if (again) toadieFailure(ToadieProblem.INVALID_RESPONSE)
                    lastId = item.id
                    item.entity?.let { page += it }
                }
                relationEnds += page.sumOf { it.relations.size }
                teams += page.sumOf { it.teams.size }
                if (relationEnds > limits.relationEnds || teams > limits.teams) toadieFailure(ToadieProblem.LIMIT_EXCEEDED)
                entities += page.size
                return page
            }

            val pages = Paging(ToadieQuery.ENTITIES, filter, PageSizes(), limits.entities.toLong()) { total ->
                announced += total
                if (announced > limits.entities) toadieFailure(ToadieProblem.LIMIT_EXCEEDED)
            }
            while (true) {
                // The answer's tree is dropped before the sink, which may be long at work, is given the page.
                val page = taken(pages.next() ?: break)
                if (page.isNotEmpty()) sink.accept(page)
            }
        }

        /**
         * The rows of [query] page by page, smaller pages where Toadie or we cannot take a whole one. [announce] is told the total
         * once, before a row of it is taken.
         */
        private inner class Paging(
            private val query: ToadieQuery,
            private val filter: JsonObject,
            private val sizes: PageSizes,
            private val maxTotal: Long,
            private val announce: (Long) -> Unit = {},
        ) {
            private var offset = 0L
            private var total: Long? = null

            /** The rows of the next page, or null when every row has been given. */
            suspend fun next(): List<JsonElement>? {
                if (total?.let { offset >= it } == true) return null
                while (true) {
                    val size = sizes.current
                    val variables = buildJsonObject {
                        filter.forEach { (name, value) -> put(name, value) }
                        put("page", offset / size + 1)
                        put("pageSize", size)
                    }
                    when (val answer = session.send(query, variables)) {
                        is ToadieAnswer.Data -> return rows(readPage(answer.field, offset, size, total))
                        is ToadieAnswer.Smaller -> if (!sizes.refused()) toadieFailure(answer.otherwise)
                        // Session.send waits and asks again, so this never arrives.
                        is ToadieAnswer.Wait -> toadieFailure(ToadieProblem.RATE_LIMITED)
                    }
                }
            }

            private fun rows(page: Page): List<JsonElement> {
                if (total == null) total = first(page.total, maxTotal, announce)
                offset += page.items.size
                sizes.accepted(offset)
                return page.items
            }
        }

        /** Judges the total of a first page before a row of it is taken. */
        private fun first(total: Long, maxTotal: Long, announce: (Long) -> Unit): Long {
            if (total > maxTotal) toadieFailure(ToadieProblem.LIMIT_EXCEEDED)
            announce(total)
            return total
        }

        /** The page that was asked for: at this reading's revision, of [known] rows in all once that is known. */
        private fun readPage(page: JsonObject, offset: Long, size: Int, known: Long?): Page {
            observe(page["revision"].asRevision())
            val total = page["total"].asNumber()
            val items = page["items"].asArray()
            val consistent = total >= 0 && (known == null || total == known) &&
                page["page"].asNumber() == offset / size + 1 && page["pageSize"].asNumber() == size.toLong()
            if (!consistent || items.size.toLong() != minOf(size.toLong(), total - offset)) {
                toadieFailure(ToadieProblem.INVALID_RESPONSE)
            }
            return Page(items, total)
        }

        private fun observe(next: Long) {
            val known = revision
            if (known != null && known != next) throw RevisionChanged()
            revision = next
        }
    }

    private class Page(val items: List<JsonElement>, val total: Long)

    private class RevisionChanged : RuntimeException()
}

/** Each size divides the one before it, so that the rows already read are always whole pages of the next size tried. */
private val PAGE_SIZES = intArrayOf(100, 50, 25, 5, 1)

/** A blueprint of 100 relations can be some 40 KB, so more of them would be over the 1 MiB an answer may have. */
private val BLUEPRINT_PAGE_SIZES = intArrayOf(25, 5, 1)

/**
 * How many rows the next request asks for. Toadie refuses a page whose documents are over its budget, so a refused page is asked for
 * again, smaller. After a stretch that went well a larger size is tried; each time that fails the stretch needed doubles.
 */
internal class PageSizes(private val sizes: IntArray = PAGE_SIZES) {
    private var step = 0
    private var good = 0
    private var patience = 1
    private var trying = false

    val current: Int get() = sizes[step]

    /** False when the page cannot be made smaller. */
    fun refused(): Boolean {
        if (step == sizes.lastIndex) return false
        if (trying) patience *= 2
        trying = false
        good = 0
        step++
        return true
    }

    fun accepted(offset: Long) {
        trying = false
        good++
        if (step > 0 && good >= patience && offset % sizes[step - 1] == 0L) {
            step--
            good = 0
            trying = true
        }
    }
}
