package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.infra.StringPool
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.cert.X509Certificate
import java.sql.Connection
import java.sql.ResultSet

/** Where a catalogued database lives and how to sign in to it. Built from the encrypted row for one connection, never logged. */
class ConnectionTarget(
    val host: String,
    val port: Int,
    val databaseName: String,
    val username: String,
    /** Empty for a Redis that has none (`DatabaseConnectionRequest.noPassword`), and for no other engine: nothing secret is sent then. */
    val password: String,
    val tls: TlsMode,
    /** The schemas to import; empty = every schema that is not the engine's own. */
    val schemas: List<String>,
    /** An administrator's word that [password] may go to a server whose certificate was not checked (`password_to_unverified`). */
    val passwordToUnverifiedServer: Boolean = false,
    /** Who vouches for the server where [tls] is `VERIFIED`: only these, and the JVM's trust when there are none. */
    val trustedCertificates: List<X509Certificate> = emptyList(),
    val redis: RedisSettings = RedisSettings(),
) {
    val scanMaxKeys: Int get() = redis.scanMaxKeys
    val scanMaxSeconds: Int get() = redis.scanMaxSeconds
    val knownKeyPatterns: Map<String, Set<String>> get() = redis.knownKeyPatterns

    /**
     * Whether the password may be handed over as it is, which some servers ask for and ClickHouse always gets: only a server whose
     * certificate was checked is given it, unless an administrator said otherwise for this connection. Proving that one knows the
     * password (a scramble, a signature) is never held back.
     */
    val mayHandOverPassword: Boolean get() = tls == TlsMode.VERIFIED || passwordToUnverifiedServer

    /** Whether there is a password to hand over: a Redis without one is signed in without secret, and nothing here has to be guarded. */
    val hasPassword: Boolean get() = password.isNotEmpty()

    override fun toString(): String = "ConnectionTarget(***)"
}

/**
 * What only a Redis import is told: the most keys it scans and the most seconds it scans for, whichever comes first, and the key
 * patterns the catalog has, by the name of the schema (a word that is literal in one stays literal where a partial scan saw few keys).
 */
class RedisSettings(
    val scanMaxKeys: Int = RedisScan.DEFAULT_KEYS,
    val scanMaxSeconds: Int = RedisScan.DEFAULT_SECONDS,
    val knownKeyPatterns: Map<String, Set<String>> = emptyMap(),
)

/** Why an import failed. The wire vocabulary: the driver's own text can quote the server and is never passed on. */
enum class ConnectionProblem {
    UNREACHABLE, TLS_FAILED, CERTIFICATE_NOT_TRUSTED, CERTIFICATE_OTHER_HOST, CERTIFICATE_EXPIRED, PASSWORD_WITHHELD,
    PASSWORD_UNREADABLE, PASSWORD_REQUIRED, PASSWORD_NOT_SET, AUTHENTICATION_FAILED, DATABASE_NOT_FOUND, PERMISSION_DENIED, TIMED_OUT,
    TOO_LARGE, INVALID_DOCUMENT,
    UNEXPECTED_SERVER, INTERRUPTED, FAILED
}

/** A database could not be read. [detail] is text of ours, safe to show. */
class ConnectorException(val problem: ConnectionProblem, val detail: String? = null, cause: Throwable? = null) :
    RuntimeException("Schema could not be read: $problem", cause)

/** What a connection test learns. */
data class ServerFacts(val version: String, val schemas: List<String>)

/** The limits of what one import of a Redis scans (`RedisConnector.kt`), and what an administrator may set them to. */
object RedisScan {
    const val DEFAULT_KEYS = 100_000
    const val DEFAULT_SECONDS = 60
    const val MAX_KEYS = 250_000
    const val MAX_SECONDS = 300

    /** What the field names of a few keys of each pattern may take: as long as the scan, and never more than this. */
    const val MAX_FIELD_SECONDS = 120

    /** Time for the sign-in, the handshake and the answers that are already on their way once the work has used its time. */
    const val SLACK_SECONDS = 30

    fun fieldSeconds(scanMaxSeconds: Int): Int = minOf(scanMaxSeconds, MAX_FIELD_SECONDS)

    /** What one import may take in all, whatever the server does; the longest of them is under the import's own timeout. */
    fun hardSeconds(scanMaxSeconds: Int): Long = scanMaxSeconds.toLong() + fieldSeconds(scanMaxSeconds) + SLACK_SECONDS
}

/** What an import does with what it did not see this time. */
enum class Unseen {
    /** It saw everything, so what it did not see is gone. */
    REMOVE,

    /** The columns are only the ones in a sample: one that was not seen this time is not gone. */
    KEEP_COLUMNS,

    /** It stopped before it had seen everything, so no table, and no column, that it did not see is gone. */
    KEEP_ALL,
}

/** What a connector read: the schemas, and whether it [sampled] (stopped early) and so what [unseen] may be taken to say. */
class ConnectorRead(val schemas: List<SchemaSnapshot>, val sampled: Boolean = false, val unseen: Unseen = Unseen.REMOVE)

/**
 * Reads the STRUCTURE of a live database from its system catalog. An implementation never issues a statement that touches a
 * user's table, opens the session read-only and bounds connecting, every statement and the size of what it returns. Both calls block
 * and run on the connector pool (`sync/SyncService.kt`).
 */
interface SchemaConnector {
    val engine: DatabaseEngine

    fun test(target: ConnectionTarget): ServerFacts

    fun read(target: ConnectionTarget): List<SchemaSnapshot>

    /** What an import is made from. A connector that can stop early, and so say less than it might, overrides it. */
    fun import(target: ConnectionTarget): ConnectorRead = ConnectorRead(read(target))
}

/** The most one database may hold; beyond it an import is refused as a whole, never silently cut. */
object SchemaLimits {
    const val MAX_SCHEMAS = 5_000
    const val MAX_TABLES = 20_000
    const val MAX_COLUMNS = 100_000

    /** Foreign key columns plus view dependencies. */
    const val MAX_LINKS = 100_000

    /** Over all columns, the columns they come from. A document with more is refused, a connection leaves the rest out. */
    const val MAX_COLUMN_SOURCES = 100_000
    const val MAX_KEYS = 100_000

    /** Over all keys, indexes and foreign keys, the columns these point at included. */
    const val MAX_KEY_COLUMNS = 500_000
    const val MAX_NAME = 500
    const val MAX_COMMENT = 10_000
    const val MAX_EXPRESSION = 2_000

    /** Values one enumeration shows, characters of each and of all; a longer list is cut and says so. */
    const val MAX_ALLOWED_VALUES = 500
    const val MAX_ALLOWED_VALUE = 200
    const val MAX_ALLOWED_TEXT = 10_000

    /** Characters of names, comments and expressions in one database, equal names and expressions counted once. */
    const val MAX_TEXT = 8_000_000
}

/**
 * Counts what a connector reads and refuses the database the moment a limit is passed. The server on the other side may be anything,
 * so every text and every row that is kept goes through here before it is.
 */
internal class ReadCounter {
    private val counts = HashMap<String, Int>()
    private val texts = StringPool()
    private var characters = 0L
    private var columnSources = 0L

    fun count(what: String, limit: Int) {
        val next = (counts[what] ?: 0) + 1
        if (next > limit) throw ConnectorException(ConnectionProblem.TOO_LARGE, "More than $limit $what")
        counts[what] = next
    }

    /** A name or an identity, kept once however often it is read. */
    fun name(text: String): String {
        if (text.length > SchemaLimits.MAX_NAME) {
            throw ConnectorException(ConnectionProblem.TOO_LARGE, "A name of more than ${SchemaLimits.MAX_NAME} characters")
        }
        return once(text)
    }

    /** The columns of a key, or those it points at. */
    fun keyColumns(names: List<String>): List<String> = names.map(::keyColumn)

    /** One column of a key, for a connector that splits a list as it reads it and cannot wait for the whole of it. */
    fun keyColumn(column: String): String {
        count("key columns", SchemaLimits.MAX_KEY_COLUMNS)
        return name(column)
    }

    /**
     * Where the columns of one view come from, as [origins] say and [named] spells it; a column that was not read is null there and left
     * out. Past [SchemaLimits.MAX_COLUMN_SOURCES] further views get none: nobody loses an import over them.
     */
    fun <K, T> columnSources(origins: Map<K, Origins<T>>, named: (T) -> ColumnName?): Map<K, List<ColumnSource>> {
        // Counted before they are written out: until then many columns can share one long list.
        val size = origins.values.sumOf { it.size.toLong() }
        if (columnSources + size > SchemaLimits.MAX_COLUMN_SOURCES) return emptyMap()
        columnSources += size
        return origins.mapValues { (_, from) ->
            from.mapNotNull { (column, how) -> named(column)?.let { (table, name) -> ColumnSource(table.schema, table.table, name, how) } }
        }
    }

    /** A data type: like a name, but cut when it is long, which an enumeration or a nested type can be. */
    fun type(text: String): String = name(text.capped(SchemaLimits.MAX_NAME))

    fun comment(text: String?): String? = text?.capped(SchemaLimits.MAX_COMMENT)?.also(::hold)

    fun expression(text: String?): String? = text?.capped(SchemaLimits.MAX_EXPRESSION)?.let(::once)

    /** The values of an enumeration as [jsonTexts], kept once for all its columns. */
    fun allowedValues(json: String?): String? = json?.let(::once)

    private fun once(text: String): String = texts.shared(text).also { if (it === text) hold(text) }

    private fun hold(text: String) {
        characters += text.length
        if (characters > SchemaLimits.MAX_TEXT) {
            val detail = "More than ${SchemaLimits.MAX_TEXT} characters of names, comments and expressions"
            throw ConnectorException(ConnectionProblem.TOO_LARGE, detail)
        }
    }
}

private const val FETCH_SIZE = 500

/** Keeps no row: how many there are is up to the server, so what stays has to be counted by [onRow]. */
internal fun Connection.eachRow(sql: String, fetchSize: Int = FETCH_SIZE, onRow: (ResultSet) -> Unit) = createStatement().use { statement ->
    statement.fetchSize = fetchSize
    statement.executeQuery(sql).use { rows -> while (rows.next()) onRow(rows) }
}

/** Long text is cut, marked with an ellipsis: a comment or an expression is shown to people, never executed. */
internal fun String.capped(limit: Int): String {
    if (length <= limit) return this
    val kept = take(limit - 1)
    // Half of a character that takes two would be stored as a question mark, and differ from what the next import brings.
    return (if (kept.last().isHighSurrogate()) kept.dropLast(1) else kept) + "…"
}

/**
 * An administrator names the host, and a private address is the normal case, so the only refusals are addresses no database
 * has: link-local, unspecified and multicast ones, and those where cloud metadata services answer. One such address among several
 * is enough, because a driver may try them all.
 */
internal fun requireConnectableHost(host: String, lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName) {
    val addresses = try {
        lookup(host)
    } catch (e: UnknownHostException) {
        throw ConnectorException(ConnectionProblem.UNREACHABLE, "The host name does not resolve", e)
    }
    if (addresses.any { it.withoutNat64().holdsNoDatabase() }) {
        val detail = "The host is a link-local, unspecified, multicast or cloud metadata address"
        throw ConnectorException(ConnectionProblem.UNREACHABLE, detail)
    }
}

private fun InetAddress.holdsNoDatabase() =
    isLinkLocalAddress || isAnyLocalAddress || isMulticastAddress || this in METADATA_SERVICES

/** Metadata services outside the link-local ranges: AWS and Google over IPv6, Alibaba, Azure. Literals, so nothing is looked up. */
private val METADATA_SERVICES = listOf("fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254", "100.100.100.200", "168.63.129.16")
    .mapTo(HashSet()) { InetAddress.getByName(it) }

private val NAT64_PREFIX = InetAddress.getByName("64:ff9b::").address.copyOf(IPV6_LENGTH - IPV4_LENGTH)
private const val IPV4_LENGTH = 4
private const val IPV6_LENGTH = 16

/** The IPv4 address a NAT64 gateway would connect to for `64:ff9b::a.b.c.d`; any other address is itself. */
private fun InetAddress.withoutNat64(): InetAddress {
    val bytes = address
    val translated = bytes.size == IPV6_LENGTH && bytes.copyOf(NAT64_PREFIX.size).contentEquals(NAT64_PREFIX)
    return if (translated) InetAddress.getByAddress(bytes.copyOfRange(NAT64_PREFIX.size, IPV6_LENGTH)) else this
}

private val HOST_NAME = Regex("[A-Za-z0-9_]([A-Za-z0-9_.-]*[A-Za-z0-9_.])?")
private val IPV6_LITERAL = Regex("[0-9A-Fa-f:.]+")

/** A host name or an IP literal and nothing else: the host is spliced into a JDBC URL, where `/`, `?` or `,` would mean more. */
fun isHostSyntax(host: String): Boolean = HOST_NAME.matches(host) || (':' in host && IPV6_LITERAL.matches(host) && isIpv6(host))

private fun isIpv6(host: String): Boolean = runCatching { InetAddress.getByName(host) is Inet6Address }.getOrDefault(false)

/** [host] as it appears in a URL's authority. */
internal fun urlHost(host: String): String = if (':' in host) "[$host]" else host
