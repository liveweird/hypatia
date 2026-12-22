package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TableType
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.BitSet

/**
 * Redis over a connection of its own (`RedisSession.kt`, RESP2). A logical database is a schema (`db0`), a family of keys a table of the
 * kind KEY_PATTERN, and the fields of a hash or the keys at the top of a JSON document are its columns.
 *
 * **What is sent**, and nothing else (an ACL user needs exactly these: `+scan +type +pttl +hrandfield +json.objkeys +info +select`,
 * and `AUTH`, which every user may send):
 * - `AUTH` (a connection that has no password sends `PING` instead, for the default user, and `AUTH user ""` for another one: nothing
 *   secret, `RedisSession.kt`), `INFO server` and `INFO keyspace` (the version, the mode, and the logical databases that have keys),
 * - `SELECT n`, then `SCAN` with `COUNT` and nothing else, never `KEYS`, and for each key it returns `TYPE` and `PTTL`,
 * - for 25 keys of each pattern that has at least 20 keys and is a hash, `HRANDFIELD key 200` without `WITHVALUES` (Redis 6.2 and later),
 *   and for 25 that are a JSON document `JSON.OBJKEYS key .`. These two return the names of fields and of nothing else.
 *
 * **What is never read by Hypatia:** the value of a key. No command here asks for one (`HRANDFIELD` would give values with `WITHVALUES`,
 * which is never sent), and a list, a set, a sorted set and a stream are not opened.
 *
 * **What is kept:** only patterns (`RedisKeyPatterns.kt`: a word of a key name is kept only where at least 20 scanned keys share it, and
 * the place is a namespace), the type and whether the keys expire (stable: the types that 1 key in 10 has, and yes, no or mixed), a
 * count, and the names of the fields that at least 20 of the sampled keys share (generalised the same way). The names the server sent
 * are in memory for the length of the import and nowhere else.
 *
 * **How much:** at most `scanMaxKeys` keys and `scanMaxSeconds` seconds of scanning, over all the databases of the connection, and
 * up to [RedisScan.MAX_FIELD_SECONDS] seconds for the fields; a connection reads at most 64 MiB (4 MiB for a test). A scan that stopped
 * early says so ([ConnectorRead.sampled]) and takes nothing for gone. Fields that were cut short say nothing: columns are never removed.
 */
class RedisConnector : SchemaConnector {
    override val engine = DatabaseEngine.REDIS

    override fun test(target: ConnectionTarget): ServerFacts = connected(target, MAX_TEST_BYTES, TEST_SECONDS) { session ->
        val version = session.version()
        ServerFacts("Redis $version", session.databases(target, ReadCounter()).map { it.name })
    }

    override fun read(target: ConnectionTarget): List<SchemaSnapshot> = import(target).schemas

    override fun import(target: ConnectionTarget): ConnectorRead =
        connected(target, MAX_IMPORT_BYTES, RedisScan.hardSeconds(target.scanMaxSeconds)) { session ->
            session.version()
            val counter = ReadCounter()
            RedisReading(session, target, counter).read(session.databases(target, counter))
        }

    private fun <T> connected(target: ConnectionTarget, maxBytes: Long, hardSeconds: Long, block: (RedisSession) -> T): T = try {
        RedisSession.open(target, maxBytes, hardSeconds).use(block)
    } catch (e: IOException) {
        throw e.toConnectorException()
    }

    private companion object {
        const val MAX_IMPORT_BYTES = 64L * 1024 * 1024
        const val MAX_TEST_BYTES = 4L * 1024 * 1024
        const val TEST_SECONDS = 50L
    }
}

private fun IOException.toConnectorException(): ConnectorException = when {
    related().any { it is TooMuchReceivedException } -> ConnectorException(ConnectionProblem.TOO_LARGE, cause = this)
    related().any { it is RespViolation } -> ConnectorException(ConnectionProblem.FAILED, "The server did not answer like Redis", this)
    else -> ConnectorException(connectionProblem(), cause = this)
}

private val INFO_LIMITS = RespLimits(maxBulk = 256 * 1024, maxItems = 1)
private val SCAN_LIMITS = RespLimits(maxBulk = 4 * 1024, maxItems = 5_000)

/** At most what was asked for, 200 names; a document with more keys is read past (`skipLong`) and has no columns. */
private val FIELD_LIMITS = RespLimits(maxBulk = 512, maxItems = 1_000, skipLong = true)
private const val VERSION_LENGTH = 40
private const val MAX_KEY_NAME = 512
private const val SCAN_COUNT = "500"
private const val NANOS = 1_000_000_000L
private const val FIELD_SAMPLE = 25
private const val SAMPLED_FIELDS = "200"
private const val MAX_FIELD_KEYS = 20_000
private const val MAX_FIELD_BYTES = 16L * 1024 * 1024
private const val MAX_TYPES = 60

/**
 * What the names of the keys of one scan may weigh as they come: 20 MiB, so that with what is sent about them (about 25 bytes a key) and
 * the 16 MiB of field names an import stays under the 64 MiB it may receive, and what is held is under 20 M characters (heap of 256 MiB).
 * A scan that reaches it is a sample, never `TOO_LARGE`.
 */
internal const val MAX_KEY_BYTES = 20L * 1024 * 1024
private const val FIELD_GROUP = 25
private const val MINOR_SHARE = 10
private const val MOST_SHARE = 90

private val DATABASE_LINE = Regex("""^db(\d{1,5}):keys=(\d{1,15})""", RegexOption.MULTILINE)
private val DATABASE_NAME = Regex("""db(0|[1-9][0-9]{0,4})""")
private val TYPE_NAME = Regex("[a-z0-9_.+-]{1,32}")
private val VALUE_OF = Regex("[A-Za-z0-9._-]{1,$VERSION_LENGTH}")

/** A logical database, with the keys `INFO` says it has: none for one that is not in its answer. */
private class RedisDatabase(val index: Int, val keys: Long) {
    val name = "db$index"
}

private fun RedisSession.info(section: String): String = when (val reply = call(INFO_LIMITS, "INFO", section)) {
    is RespBulk -> reply.bytes.toString(Charsets.UTF_8)
    is RespFailure -> throw reply.refusal()
    else -> notRedis()
}

private fun String.infoValue(name: String): String? =
    lineSequence().firstOrNull { it.startsWith("$name:") }?.substringAfter(':')?.trim()?.takeIf { VALUE_OF.matches(it) }

/** The version of the server, once it is known to be a Redis that has no other servers beside it to be read as well. */
private fun RedisSession.version(): String {
    val server = info("server")
    val mode = server.infoValue("redis_mode") ?: "standalone"
    if (mode != "standalone") {
        throw ConnectorException(
            ConnectionProblem.FAILED,
            "A Redis Cluster or Sentinel is not supported yet: connect to a standalone server",
        )
    }
    return server.infoValue("redis_version") ?: notRedis()
}

/**
 * The logical databases that have keys, or those the connection names, each with the keys `INFO` gives it: a database that is named and
 * empty is there with none, and so is `db0` of a Redis with no keys at all, so that what was in it is seen to be gone.
 */
private fun RedisSession.databases(target: ConnectionTarget, counter: ReadCounter): List<RedisDatabase> {
    val present = DATABASE_LINE.findAll(info("keyspace")).map { RedisDatabase(it.groupValues[1].toInt(), it.groupValues[2].toLong()) }
        .associateBy { it.index }
    val chosen = if (target.schemas.isEmpty()) {
        present.values.ifEmpty { listOf(RedisDatabase(0, 0)) }
    } else {
        target.schemas.mapNotNull { name -> DATABASE_NAME.matchEntire(name)?.groupValues?.get(1)?.toInt() }
            .distinct().map { present[it] ?: RedisDatabase(it, 0) }
    }
    return chosen.sortedBy { it.index }.onEach { counter.count("schemas", SchemaLimits.MAX_SCHEMAS) }
}

/** What the scan of one logical database found, key by key; the names are text, or [KEY_NOT_TEXT] where they are not. */
private class Scanned {
    val keys = ArrayList<String>()
    val types = ArrayList<Byte>()
    val expiring = BitSet()

    /** The key is here as it is, and so it can be asked for more. */
    val whole = BitSet()
    var complete = true

    /** The bytes of the names that came: what a scan of long names is stopped by, to leave room under the cap of the connection. */
    var bytes = 0L

    /** A key was `{x}` for want of room in the tree of patterns: what was seen is no more than a sample. */
    var overflowed = false
}

/** What is known of a key pattern. */
private class PatternFacts {
    var keys = 0L
    val types = HashMap<Int, Long>()
    var expiring = 0L
    val hashes = ArrayList<String>()
    val documents = ArrayList<String>()
    var columns: List<ColumnSnapshot> = emptyList()
}

/** One import: scans each database in turn within what [target] allows, then reads the field names of a few keys of each pattern. */
private class RedisReading(private val session: RedisSession, private val target: ConnectionTarget, private val counter: ReadCounter) {
    private val scanDeadline = System.nanoTime() + target.scanMaxSeconds * NANOS
    private val fieldsDeadline = scanDeadline + RedisScan.fieldSeconds(target.scanMaxSeconds) * NANOS
    private var fieldBytes = 0L
    private var keysLeft = target.scanMaxKeys
    private var sampled = false
    private val typeNames = ArrayList<String>()

    fun read(databases: List<RedisDatabase>): ConnectorRead {
        val schemas = databases.map { SchemaSnapshot(counter.name(it.name), tables = tablesOf(it)) }
        return ConnectorRead(schemas, sampled, if (sampled) Unseen.KEEP_ALL else Unseen.KEEP_COLUMNS)
    }

    private fun tablesOf(database: RedisDatabase): List<TableSnapshot> {
        // Not in `INFO keyspace`: nothing to scan, and `SELECT` refuses an index that is out of range.
        if (database.keys == 0L) return emptyList()
        if (keysLeft <= 0 || System.nanoTime() - scanDeadline > 0) {
            sampled = true
            return emptyList()
        }
        session.call(SMALL, "SELECT", database.index.toString()).expectOk()
        val scanned = scan()
        keysLeft -= scanned.keys.size
        if (!scanned.complete) sampled = true
        val patterns = patternsOf(scanned, database, database.name)
        readFields(patterns)
        val seen = scanned.keys.size.toLong()
        return patterns.entries.sortedBy { it.key }.map { (name, facts) ->
            counter.count("tables", SchemaLimits.MAX_TABLES)
            TableSnapshot(
                counter.name(name), TableType.KEY_PATTERN, rowEstimate = estimate(facts.keys, seen, scanned.complete, database),
                columns = facts.columns,
            ).also { it.dataType = counter.type(describe(facts)) }
        }
    }

    /** Exact where the scan was whole; where it stopped, what it saw taken to be the same share of the keys the database has. */
    private fun estimate(keys: Long, seen: Long, complete: Boolean, database: RedisDatabase): Long =
        if (complete || seen == 0L || database.keys <= seen) keys else Math.round(keys.toDouble() * database.keys / seen)

    /**
     * `hash (ttl: yes)`. What is said is steady against a few keys: a type is named when 1 key in 10 has it (the most common always),
     * and keys expire (`yes`) or do not (`no`) when 9 in 10 do or do not, else `mixed`. A pattern that flipped with every key would be
     * a change of the table at every import.
     */
    private fun describe(facts: PatternFacts): String {
        val top = facts.types.maxOf { it.value }
        val types = facts.types.filter { it.value * 100 >= facts.keys * MINOR_SHARE || it.value == top }
            .map { typeNames[it.key] }.sorted().joinToString("+")
        val expiry = when {
            facts.expiring * 100 >= facts.keys * MOST_SHARE -> "yes"
            facts.expiring * 100 <= facts.keys * MINOR_SHARE -> "no"
            else -> "mixed"
        }
        return "$types (ttl: $expiry)"
    }

    private fun typeId(name: String): Int {
        val known = typeNames.indexOf(name)
        if (known >= 0) return known
        if (typeNames.size >= MAX_TYPES) return typeIdOf(OTHER_TYPE)
        typeNames += name
        return typeNames.size - 1
    }

    private fun typeIdOf(name: String): Int = typeNames.indexOf(name).takeIf { it >= 0 } ?: run {
        typeNames += name
        typeNames.size - 1
    }

    private fun scan(): Scanned {
        val scanned = Scanned()
        val seen = HashSet<String>()
        var cursor = "0"
        while (true) {
            val (next, names) = session.scanBatch(cursor)
            val fresh = names.filter { it.identity == null || seen.add(it.identity) }
            val room = keysLeft - scanned.keys.size
            val taken = fresh.take(room)
            if (taken.size < fresh.size) scanned.complete = false
            record(scanned, taken)
            cursor = next
            if (cursor == "0") return scanned
            if (scanned.keys.size >= keysLeft || scanned.bytes > MAX_KEY_BYTES || System.nanoTime() - scanDeadline > 0) {
                return scanned.also { it.complete = false }
            }
        }
    }

    /** `TYPE` and `PTTL` of each key, which never return what the key holds. A key that is gone by now has neither and is left out. */
    private fun record(scanned: Scanned, keys: List<ScannedKey>) {
        val asked = keys.filter { it.bytes != null }
        val replies = session.pipeline(asked.flatMap { listOf(redisCommand("TYPE", it.bytes), redisCommand("PTTL", it.bytes)) }, SMALL)
        var next = 0
        for (key in keys) {
            val (type, ttl) = if (key.bytes == null) null to null else replies[next++] to replies[next++]
            val typeName = when (type) {
                null -> OTHER_TYPE
                is RespText -> typeNameOf(type.text) ?: continue
                is RespFailure -> throw type.refusal()
                else -> notRedis()
            }
            if (ttl is RespFailure) throw ttl.refusal()
            val index = scanned.keys.size
            scanned.keys += key.text
            scanned.bytes += key.size
            scanned.types += typeId(typeName).toByte()
            if (ttl is RespNumber && ttl.value >= 0) scanned.expiring.set(index)
            if (key.whole && key.text.length <= MAX_KEY_NAME) scanned.whole.set(index)
        }
    }

    /** `none` is a key that went between `SCAN` and `TYPE`: null. */
    private fun typeNameOf(type: String): String? = when {
        type == "none" -> null
        type == "ReJSON-RL" -> "json"
        TYPE_NAME.matches(type.lowercase()) -> type.lowercase()
        else -> OTHER_TYPE
    }

    private fun patternsOf(scanned: Scanned, database: RedisDatabase, schema: String): Map<String, PatternFacts> {
        // What the catalog has is told to a scan that stopped early only, to keep a word that few of the keys it saw have: with
        // every key seen it would be a way to ask whether a name is in the database.
        val seen = scanned.keys.size
        val known = if (scanned.complete) emptySet() else target.knownKeyPatterns[schema].orEmpty()
        val scale = if (seen == 0) 1.0 else maxOf(1.0, database.keys.toDouble() / seen)
        val derived = derivePatterns(scanned.keys, known = known, knownScale = scale)
        if (derived.overflowed) sampled = true
        val names = derived.patterns
        val hash = typeNames.indexOf("hash")
        val json = typeNames.indexOf("json")
        val patterns = LinkedHashMap<String, PatternFacts>()
        for ((index, pattern) in names.withIndex()) {
            val facts = patterns.getOrPut(pattern) { PatternFacts() }
            val type = scanned.types[index].toInt()
            facts.keys++
            facts.types.merge(type, 1L, Long::plus)
            if (scanned.expiring[index]) facts.expiring++
            if (!scanned.whole[index]) continue
            if (type == hash && facts.hashes.size < FIELD_SAMPLE) facts.hashes += scanned.keys[index]
            if (type == json && facts.documents.size < FIELD_SAMPLE) facts.documents += scanned.keys[index]
        }
        return patterns
    }

    /**
     * The names of the fields of 25 keys of each pattern that has 20 or more keys: what `HRANDFIELD` without values and `JSON.OBJKEYS`
     * give. A pattern of fewer keys has no columns, whatever its keys are like: its fields may be one person's. When time, commands
     * or bytes run out the fields that are read stay and the rest have none, which is no reason to take anything for gone (the columns
     * are never removed) and so no reason to call the import a sample.
     */
    private fun readFields(patterns: Map<String, PatternFacts>) {
        val asks = patterns.values.filter { it.keys >= MIN_SHARED_KEYS }.sortedByDescending { it.keys }.flatMap { facts ->
            facts.hashes.map { Ask(facts, it, hash = true) } + facts.documents.map { Ask(facts, it, hash = false) }
        }
        val named = HashMap<PatternFacts, Pair<MutableList<List<String>>, MutableList<List<String>>>>()
        for (group in asks.take(MAX_FIELD_KEYS).chunked(FIELD_GROUP)) {
            if (System.nanoTime() - fieldsDeadline > 0 || fieldBytes > MAX_FIELD_BYTES) break
            val replies = session.pipeline(group.map { it.command() }, FIELD_LIMITS)
            for ((ask, reply) in group.zip(replies)) {
                val names = fieldNames(reply) ?: continue
                val lists = named.getOrPut(ask.facts) { ArrayList<List<String>>() to ArrayList() }
                (if (ask.hash) lists.first else lists.second) += names
            }
        }
        for ((facts, lists) in named) {
            val (hashes, documents) = lists
            val fromHashes = sharedFieldNames(hashes).map { column(it, "string") }
            val fromDocuments = sharedFieldNames(documents)
                .filter { name -> fromHashes.none { it.name == name } }
                .map { column(it, "json") }
            facts.columns = (fromHashes + fromDocuments).take(MAX_FIELDS_PER_PATTERN)
        }
    }

    private fun column(name: String, type: String): ColumnSnapshot {
        counter.count("columns", SchemaLimits.MAX_COLUMNS)
        return ColumnSnapshot(counter.name(name), counter.type(type))
    }

    /** Null where the key is not what was asked for any more, a hash that is none now or a document whose top is not an object. */
    private fun fieldNames(reply: Resp): List<String>? = when (reply) {
        is RespList -> reply.items.map { item ->
            when (item) {
                is RespBulk -> (item.bytes.asText() ?: KEY_NOT_TEXT).also { fieldBytes += item.bytes.size }
                else -> KEY_NOT_TEXT
            }
        }
        is RespFailure -> if (reply.code == "NOPERM") throw reply.refusal() else null
        else -> null
    }

    private class Ask(val facts: PatternFacts, val key: String, val hash: Boolean) {
        fun command(): List<ByteArray> = if (hash) {
            redisCommand("HRANDFIELD", key.toByteArray(), SAMPLED_FIELDS.toByteArray())
        } else {
            redisCommand("JSON.OBJKEYS", key.toByteArray(), ".".toByteArray())
        }
    }
}

/** A key as the server sent it: [bytes] for what is asked about it, [text] for what its pattern is made of; no bytes if too long. */
private class ScannedKey(val bytes: ByteArray?, val text: String, val whole: Boolean, val size: Int, val identity: String?)

private fun redisCommand(name: String, vararg args: ByteArray?): List<ByteArray> =
    listOf(name.toByteArray()) + args.map { checkNotNull(it) }

private fun RedisSession.scanBatch(cursor: String): Pair<String, List<ScannedKey>> {
    val reply = call(SCAN_LIMITS, "SCAN", cursor, "COUNT", SCAN_COUNT)
    if (reply is RespFailure) throw reply.refusal()
    val parts = (reply as? RespList)?.items?.takeIf { it.size == 2 } ?: notRedis()
    val next = (parts[0] as? RespBulk)?.bytes?.toString(Charsets.US_ASCII)?.takeIf { it.length <= MAX_CURSOR && it.all(Char::isDigit) }
        ?: notRedis()
    val keys = (parts[1] as? RespList)?.items ?: notRedis()
    return next to keys.map { key ->
        when (key) {
            is RespBulk -> scannedKey(key.bytes)
            // Longer than a reply takes: not asked about, not told apart from another, and weighed as the least it can be.
            is RespOversized -> ScannedKey(null, KEY_NOT_TEXT, whole = false, size = OVERSIZED_KEY, identity = null)
            else -> notRedis()
        }
    }
}

/**
 * One more characters than a name may have are kept, so that a longer name still shows as one (its pattern then ends in `{x}`). What
 * tells the duplicates that `SCAN` may send is the text itself, for a name that is held whole, and else the length and a hash of the bytes
 * (names of over 512 bytes that agree in their start are not one name), so that the set of what was seen holds no more than the keys do.
 */
private fun scannedKey(bytes: ByteArray): ScannedKey {
    val text = bytes.asText()?.take(MAX_KEY_NAME + 1)
    val identity = if (bytes.size <= MAX_KEY_NAME && text != null) text else "\u0001${bytes.size}:${bytes.contentHashCode()}"
    return ScannedKey(bytes, text ?: KEY_NOT_TEXT, whole = text != null, size = bytes.size, identity = identity)
}

private const val OVERSIZED_KEY = 4 * 1024
private const val MAX_CURSOR = 20
private const val OTHER_TYPE = "other"

/** The bytes as text, or null when they are not UTF-8. */
private fun ByteArray.asText(): String? = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(this)).toString()
} catch (_: CharacterCodingException) {
    null
}
