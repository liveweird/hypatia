package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import org.postgresql.util.GT
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Properties
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLException

/**
 * PostgreSQL over JDBC. Reads `pg_catalog` only (any role may, without a grant on the tables themselves), in one read-only
 * REPEATABLE READ transaction so the parts agree with each other. Partitions are folded into their partitioned table, and objects an
 * extension owns are left out.
 */
class PostgresConnector internal constructor(
    /** Where the columns of a view come from, by its rule: a seam for the tests of what is not handed to it. */
    private val originsOf: (String) -> Map<Int, Origins<CatalogColumn>>,
) : SchemaConnector {
    constructor() : this(::postgresColumnOrigins)

    private val logger = LoggerFactory.getLogger(javaClass)
    override val engine = DatabaseEngine.POSTGRESQL

    init {
        // Through java.util.logging, which nothing here reads, the driver writes the host of a certificate it refused to stderr.
        DRIVER_LOG.level = Level.OFF
    }

    override fun test(target: ConnectionTarget): ServerFacts = connected(target) { connection ->
        val schemas = connection.schemas(target, ReadCounter())
        ServerFacts(connection.version(), schemas.map { it.name })
    }

    /**
     * PostgreSQL writes out the definition of an index or a check from how things are now, not from the snapshot, and answers with an
     * internal error when the table was dropped since. Another attempt no longer sees that table.
     */
    override fun read(target: ConnectionTarget): List<SchemaSnapshot> {
        repeat(ATTEMPTS - 1) { attempt ->
            try {
                return readOnce(target)
            } catch (e: ConnectorException) {
                if ((e.cause as? SQLException)?.sqlState != INTERNAL_ERROR) throw e
                logger.info("Reading PostgreSQL again after attempt {} of {} met an internal error", attempt + 1, ATTEMPTS)
            }
        }
        return readOnce(target)
    }

    private fun readOnce(target: ConnectionTarget): List<SchemaSnapshot> = connected(target) { connection ->
        val counter = ReadCounter()
        PostgresCatalogReader(connection, connection.schemas(target, counter), counter, originsOf).read()
    }

    // A runtime exception of the driver's (not of ours, `refusedAsServer` tells them apart) is a server that is not PostgreSQL.
    @Suppress("TooGenericExceptionCaught")
    private fun <T> connected(target: ConnectionTarget, block: (Connection) -> T): T {
        requireConnectableHost(target.host)
        return try {
            open(target).use { connection ->
                connection.autoCommit = false
                connection.isReadOnly = true
                connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                // Signed in: from here on an honest statement may take its time.
                connection.setNetworkTimeout(Runnable::run, SOCKET_SECONDS * MILLIS)
                connection.createStatement().use {
                    it.execute("SET LOCAL statement_timeout = '${STATEMENT_SECONDS}s'")
                    // An honest server then has no notice to send, whatever the catalog functions it runs have to say.
                    it.execute("SET LOCAL client_min_messages = warning")
                }
                block(connection).also { connection.rollback() }
            }
        } catch (e: SQLException) {
            throw e.toConnectorException(target)
        } catch (e: UnexpectedMessageException) {
            // Not from the driver: a value that PostgreSQL does not write for what Hypatia asked, found where the connector reads it.
            throw ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, e)
        } catch (e: UnexpectedDescriptionException) {
            throw ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, e.reason.detail, e)
        } catch (e: RuntimeException) {
            throw refusedAsServer(e) ?: e
        } catch (e: AssertionError) {
            throw refusedAsServer(e) ?: e
        }
    }

    private fun open(target: ConnectionTarget): Connection {
        val database = URLEncoder.encode(target.databaseName, Charsets.UTF_8)
        val url = "jdbc:postgresql://${urlHost(driverHost(target.host))}:${target.port}/$database"
        return DriverManager.getConnection(url, properties(target))
    }

    /** What the driver is given, apart from the address: internal so that a test can see what reaches it. */
    internal fun properties(target: ConnectionTarget): Properties {
        val properties = Properties().apply {
            setProperty("user", target.username)
            setProperty("password", target.password)
            setProperty("ApplicationName", "hypatia")
            setProperty("connectTimeout", CONNECT_SECONDS.toString())
            // Not the driver's loginTimeout: it signs in on a platform thread of its own, which a server that answers a byte at a
            // time would keep for ever. On this thread the time limit of the import or the test closes the socket.
            setProperty("socketTimeout", LOGIN_SECONDS.toString())
            setProperty("gssEncMode", "disable")
            // No maxResultBuffer: what one fetch may bring into memory is bounded by ServerMessageGuard, which the driver's own limit would
            // fight with (it counts over the connection, and where it trips it goes on from the middle of a row).
            // Only the ways to sign in that use the password, and no other the driver knows (GSS and SSPI would use what this machine
            // happens to hold). A server may ask for the password in clear text (LDAP does): only one whose certificate was checked gets
            // it that way, or one an administrator allowed it for; the others only get a proof (SCRAM, MD5).
            setProperty("requireAuth", if (target.mayHandOverPassword) "$PROVING_AUTH,password" else PROVING_AUTH)
            when (target.tls) {
                TlsMode.DISABLED -> {
                    setProperty("sslmode", "disable")
                    // The messages come in on the socket itself, and a server may send any number of notices among them.
                    setProperty("socketFactory", PostgresPlainSocketFactory::class.java.name)
                }
                TlsMode.REQUIRED -> {
                    setProperty("sslmode", "require")
                    // What `require` does (encrypt, check nothing), but looking at the chain, which a connection test shows.
                    setProperty("sslfactory", PostgresUncheckedFactory::class.java.name)
                }
                TlsMode.VERIFIED -> {
                    // The driver checks the name after the handshake too, and ServerTrust already asked for it during it.
                    setProperty("sslmode", "verify-full")
                    // ServerTrust judges the certificate, not a file in the server account's home directory. The one text of its
                    // argument is all the factory is given: a class that took the properties would be given the password.
                    setProperty("sslfactory", PostgresTrustFactory::class.java.name)
                    setProperty("sslfactoryarg", ServerTrust.handOver(target.trustedCertificates))
                }
            }
        }
        return properties
    }

    private fun Connection.version(): String = createStatement().use { statement ->
        statement.executeQuery("SHOW server_version").use { rows ->
            if (!rows.next()) throw UnexpectedMessageException()
            (rows.getString(1) ?: throw UnexpectedMessageException()).capped(SchemaLimits.MAX_NAME)
        }
    }

    private fun Connection.schemas(target: ConnectionTarget, counter: ReadCounter): List<SchemaSnapshot> = buildList {
        val wanted = target.schemas.toSet()
        eachRow(SCHEMAS_SQL, FETCH_ROWS) { row ->
            val name = row.readText("name")
            if (wanted.isNotEmpty() && name !in wanted) return@eachRow
            counter.count("schemas", SchemaLimits.MAX_SCHEMAS)
            this += SchemaSnapshot(counter.name(name), counter.comment(row.getString("comment")))
                .also { it.externalId = row.readLong("oid").toString() }
        }
    }

    internal companion object {
        /** Held: java.util.logging keeps a logger only weakly, and the level of one that is collected is lost. */
        val DRIVER_LOG: Logger = Logger.getLogger("org.postgresql")
        const val ATTEMPTS = 3
        const val INTERNAL_ERROR = "XX000"
        const val CONNECT_SECONDS = 10
        const val LOGIN_SECONDS = 15
        const val STATEMENT_SECONDS = 60
        const val SOCKET_SECONDS = 75
        const val MILLIS = 1_000
        const val SCHEMAS_SQL = """
            SELECT n.oid, n.nspname AS name, left(obj_description(n.oid, 'pg_namespace'), $SENT_COMMENT) AS comment
              FROM pg_catalog.pg_namespace n
             WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
             ORDER BY n.nspname"""
    }
}

/** One character more than is kept shows that there was more. */
private const val SENT_COMMENT = SchemaLimits.MAX_COMMENT + 1
private const val SENT_EXPRESSION = SchemaLimits.MAX_EXPRESSION + 1

/** A view's query of more characters is left alone. */
internal const val MAX_RULE = 1_000_000

/**
 * How many rows one fetch brings: with the text-heavy columns (a comment of 10,000 characters and an expression of 2,000, of four bytes
 * each) a fetch is 12,000,000 bytes at most, three quarters of what `ServerMessageGuard` lets one be. The driver holds the fetch it
 * has and the one it is reading, so both together are what a connection holds (`PostgresLimitsTest`, `PostgresHeapTest`).
 */
internal const val FETCH_ROWS = 250

/**
 * How many characters of view rules one batch brings: three of the longest. A character is at most four bytes, and the guard allows
 * [MAX_FETCH_BYTES] to a fetch: 12,000,000 of 16,777,216 (`PostgresLimitsTest` pins the margin). Rules of that length come three at a
 * time, as they did, and short ones in as many as fit.
 */
internal const val RULE_CHARACTERS_AT_ONCE = 3 * MAX_RULE

/** How many rules one batch has at the most, however short: a row costs the driver more than its text, and the guard counts them. */
internal const val RULE_ROWS_AT_ONCE = 500

/** A view whose rule is [length] characters long, as the server counted them before the rule was asked for. */
internal class PlannedRule(val oid: Long, val length: Int)

/**
 * The oids of [rules] in batches of at most [RULE_ROWS_AT_ONCE] rules and [RULE_CHARACTERS_AT_ONCE] characters, packed in the order of
 * the oids: the rules are applied in that order, as the one select applied them, so which views keep their lineage when an import runs
 * into its limit does not depend on how long their rules are. Short rules fill a batch to its rows and the longest come three to a batch,
 * as many as the characters allow. A rule is never split and none is left out, and since none is longer than [MAX_RULE] every batch has
 * room for the one it starts with.
 */
internal fun ruleBatches(rules: List<PlannedRule>): List<List<Long>> {
    val batches = ArrayList<List<Long>>()
    var batch = ArrayList<Long>()
    var characters = 0L
    for (rule in rules.sortedBy { it.oid }) {
        if (batch.size >= RULE_ROWS_AT_ONCE || characters + rule.length > RULE_CHARACTERS_AT_ONCE) {
            if (batch.isNotEmpty()) batches += batch
            batch = ArrayList()
            characters = 0
        }
        batch += rule.oid
        characters += rule.length
    }
    if (batch.isNotEmpty()) batches += batch
    return batches
}

/** No portal: the batch is the whole answer, in the one round trip that asks for it. */
private const val ALL_AT_ONCE = 0

/** The driver's state when it turns a server away: no TLS where asked for, a way to sign in `requireAuth` forbids, a failed proof. */
private const val CONNECTION_REJECTED = "08004"
private const val NO_TLS = "The server offers no TLS"
private const val SERVER_PROOF_FAILED =
    "The server could not prove that it knows the password, which is what a server in the place of the right one would do"
private const val SIGN_IN_REFUSED = "The server did not go on with signing in: what it answered is not what Hypatia can use"
private const val NOT_POSTGRESQL = "The server sent a message that a PostgreSQL server does not send"
private const val UNSUPPORTED_SIGN_IN = "The server asks for a way of signing in with a password that Hypatia does not use"

/** What `requireAuth` lets through without handing the password over: SCRAM and MD5 prove it, and `none` is a server that asks for none. */
private const val PROVING_AUTH = "scram-sha-256,md5,none"

/**
 * Whether the driver itself turned a server away, with this of its own sentences. The driver translates them, so they are the
 * driver's translation of its key and never English. Only the whole message counts, and only where no server's error is behind it
 * (that one carries the server's words): a server can put its words in a SCRAM message, in an error, anywhere, but not in a sentence
 * that is compared whole.
 */
private fun SQLException.isDriverSentence(key: String) =
    this is PSQLException && serverErrorMessage == null && cause == null && sqlState == CONNECTION_REJECTED && message == GT.tr(key)

private fun SQLException.refusedByRequireAuth() = isDriverSentence("Authentication method is not allowed by requireAuth")

private fun SQLException.refusedForNoTls() = isDriverSentence("The server does not support SSL.")

/** The driver checked what the server sent as the proof of the password and it was not right: the strongest sign of an impostor. */
private fun SQLException.failedServerProof() =
    this is PSQLException && sqlState == CONNECTION_REJECTED && serverErrorMessage == null &&
        cause?.javaClass?.simpleName == "ScramInvalidServerSignatureException"

private fun SQLException.rejectionDetail(): String? = when {
    sqlState != CONNECTION_REJECTED -> null
    refusedForNoTls() -> NO_TLS
    failedServerProof() -> SERVER_PROOF_FAILED
    else -> SIGN_IN_REFUSED
}

/**
 * The driver's own check of the host name, which comes after the handshake and has no cause: its whole sentence, as it translates it.
 * It names its verifier by the literal `PgjdbcHostnameVerifier` (what it writes when none was chosen), which is not the name of the class,
 * `PGjdbcHostnameVerifier`: comparing with the class never matches.
 */
internal fun SQLException.refusedItsHostName(host: String) =
    this is PSQLException && serverErrorMessage == null && cause == null && sqlState == PSQLState.CONNECTION_FAILURE.state &&
        message == GT.tr("The hostname {0} could not be verified by hostnameverifier {1}.", host, DRIVER_VERIFIER)

private const val DRIVER_VERIFIER = "PgjdbcHostnameVerifier"

/**
 * [host] as the driver has to be told it. It compares an IPv6 address as text with the long form that Java writes the certificate's in,
 * so `::1` would never be the host of any certificate. A literal is not looked up, and the address stays the same one.
 */
internal fun driverHost(host: String): String = if (':' in host) InetAddress.getByName(host).hostAddress else host

/**
 * What the driver fails with, as a runtime exception, when a server sends what it does not expect there: a message of the allowed set at
 * the wrong time (a second description, a key after signing in, a notice before the first statement) leaves its state with a field
 * that is not set, and it stumbles over it. That is a server that is not PostgreSQL and is told so; a failure that began in this code
 * (our own mistake) or a network one is not, and stays what it is. Where the failure began is read from the first frame of its trace
 * that is not the JDK's or Kotlin's own.
 */
private fun refusedAsServer(e: Throwable): ConnectorException? =
    if (e.thrownByDriver()) ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, e) else null

private val RUNTIME_PACKAGES = listOf("java.", "javax.", "jdk.", "sun.", "kotlin.")

private fun Throwable.thrownByDriver(): Boolean =
    stackTrace.firstOrNull { frame -> RUNTIME_PACKAGES.none(frame.className::startsWith) }?.className?.startsWith("org.postgresql.") == true

/** The driver's own states for what a server contradicts: a protocol violation, a select with no result, a transaction not begun. */
private val CONTRADICTED_BY_SERVER =
    listOf(PSQLState.PROTOCOL_VIOLATION, PSQLState.NO_DATA, PSQLState.ACTIVE_SQL_TRANSACTION).map { it.state }

/**
 * Whether [this] is the driver's own failure over something it was sent, as a plain `IOException` (it says "Unexpected packet type" in
 * its own words; a network that failed is one of the subclasses), a runtime exception or an assertion that began in its frames.
 */
private fun Throwable.brokeInsideDriver() =
    thrownByDriver() && (this is RuntimeException || this is AssertionError || javaClass == IOException::class.java)

/**
 * The driver turned the server away because of what it sent, in its own words (no error of the server's behind it): it is a protocol
 * violation (a second request for SASL, a message at a moment where none is allowed), it found no result where every select of ours
 * has one, the server says it is in a transaction where none was begun (the driver will not change the session then), or it stumbled
 * over a field that the message should have set, or did not know a message in that place. All of these are a server that is not
 * PostgreSQL, and not an unreachable one.
 */
private fun SQLException.violatedByServer(): ConnectorException? {
    // A turning away that the driver means (`rejectionDetail` says which) is that, whatever raised it: its SCRAM library's exceptions, say.
    if (this !is PSQLException || serverErrorMessage != null || sqlState == CONNECTION_REJECTED) return null
    return if (sqlState in CONTRADICTED_BY_SERVER || cause?.brokeInsideDriver() == true) {
        ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, this)
    } else {
        null
    }
}

private fun SQLException.toConnectorException(target: ConnectionTarget): ConnectorException =
    stoppedByGuard() ?: violatedByServer() ?: when {
    !refusedByRequireAuth() -> ConnectorException(problem(target), rejectionDetail(), this)
    // The password was asked for as it is.
    !target.mayHandOverPassword -> ConnectorException(ConnectionProblem.PASSWORD_WITHHELD, cause = this)
    else -> ConnectorException(ConnectionProblem.AUTHENTICATION_FAILED, UNSUPPORTED_SIGN_IN, this)
}

/**
 * What [ServerMessageGuard] made the driver stop with, if it did. Its exception is the cause that is kept, and not the error that came
 * first, which may quote the server. A server that describes its columns as PostgreSQL does not for Hypatia's reads (binary form, a
 * type that none of them returns) is refused the same way, with the reason as the detail, and so is a look-alike that differs.
 */
private fun SQLException.stoppedByGuard(): ConnectorException? {
    guarded<TooMuchReceivedException>()?.let { return ConnectorException(ConnectionProblem.TOO_LARGE, it.message, it) }
    // Its reason is a text of ours, fixed: nothing of the description the server sent is in it.
    guarded<UnexpectedDescriptionException>()?.let { return ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, it.reason.detail, it) }
    guarded<ReadInterruptedException>()?.let { return ConnectorException(ConnectionProblem.INTERRUPTED, cause = it) }
    return guarded<UnexpectedMessageException>()?.let { ConnectorException(ConnectionProblem.UNEXPECTED_SERVER, NOT_POSTGRESQL, it) }
}

/**
 * The guard of what the server sends ([ServerMessageGuard]) is why the driver stopped. Its exception is a cause, and where a statement
 * had failed first, it is chained to that error as the next one (the driver keeps what went wrong later behind what went wrong first).
 */
private inline fun <reified T : Throwable> SQLException.guarded(): T? {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val queue = ArrayDeque<Throwable>().apply { add(this@guarded) }
    while (queue.isNotEmpty()) {
        val next = queue.removeFirst()
        if (!seen.add(next)) continue
        if (next is T) return next
        next.cause?.let(queue::add)
        (next as? SQLException)?.nextException?.let(queue::add)
    }
    return null
}

private fun SQLException.problem(target: ConnectionTarget): ConnectionProblem {
    val causes = generateSequence<Throwable>(this) { it.cause }.toList()
    val state = sqlState.orEmpty()
    val certificate = certificateProblem()
    return when {
        certificate != null -> certificate
        refusedItsHostName(driverHost(target.host)) -> ConnectionProblem.CERTIFICATE_OTHER_HOST
        causes.any { it is SSLException } -> ConnectionProblem.TLS_FAILED
        causes.any { it is SocketTimeoutException } || state == "57014" -> ConnectionProblem.TIMED_OUT
        state.startsWith("28") -> ConnectionProblem.AUTHENTICATION_FAILED
        state == CONNECTION_REJECTED -> ConnectionProblem.TLS_FAILED
        state == "3D000" -> ConnectionProblem.DATABASE_NOT_FOUND
        state == "42501" -> ConnectionProblem.PERMISSION_DENIED
        state.startsWith("08") -> ConnectionProblem.UNREACHABLE
        else -> ConnectionProblem.FAILED
    }
}

/**
 * The statements about the tables of [schemas] and of no other: what happens elsewhere in the database at the same time is none of an
 * import's business, and could fail it.
 */
private class PostgresQueries(schemas: List<SchemaSnapshot>) {
    private val oids = schemas.joinToString { checkNotNull(it.externalId) }.ifEmpty { "0" }

    /** Relations people made: tables, views and foreign tables, without partitions and without an extension's own. */
    private val ownRelations = """
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace AND n.oid IN ($oids)
       WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') AND NOT c.relispartition
         AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d
                          WHERE d.classid = 'pg_catalog.pg_class'::regclass AND d.objid = c.oid AND d.deptype = 'e')"""

    val tables = """
      SELECT c.oid, c.relnamespace AS schema_oid, c.relname AS name, c.relkind::text AS relkind,
             left(obj_description(c.oid, 'pg_class'), $SENT_COMMENT) AS comment,
             CASE WHEN c.relkind IN ('r', 'p', 'm') AND c.reltuples >= 0 THEN c.reltuples::bigint END AS row_estimate
      $ownRelations
       ORDER BY n.nspname, c.relname"""

    // A domain is described by the type under it: `base` is the domain's base type, and its modifier when the column has none.
    val columns = """
      SELECT a.attrelid AS table_oid, a.attnum AS position, a.attname AS name, a.atttypid AS type_oid,
             format_type(a.atttypid, a.atttypmod) AS data_type, format_type(a.atttypid, NULL) AS type_name,
             base.typname AS base_name, base.typlen AS fixed_length,
             CASE WHEN a.atttypmod = -1 THEN t.typtypmod ELSE a.atttypmod END AS modifier,
             a.attnotnull AS not_null, a.attgenerated::text AS generated, a.attidentity::text AS identity,
             left(pg_get_expr(def.adbin, def.adrelid), $SENT_EXPRESSION) AS default_expression,
             left(col_description(a.attrelid, a.attnum), $SENT_COMMENT) AS comment,
             (SELECT pg_encoding_max_length(d.encoding) FROM pg_catalog.pg_database d WHERE d.datname = current_database())
               AS bytes_per_char
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        JOIN pg_catalog.pg_type base ON base.oid = CASE WHEN t.typtype = 'd' THEN t.typbasetype ELSE t.oid END
        LEFT JOIN pg_catalog.pg_attrdef def ON def.adrelid = a.attrelid AND def.adnum = a.attnum
       WHERE a.attnum > 0 AND NOT a.attisdropped AND a.attrelid IN (SELECT c.oid $ownRelations)
       ORDER BY a.attrelid, a.attnum"""

    // conparentid = 0 leaves out the copies PostgreSQL makes of a partitioned table's constraints. NOT NULL constraints
    // (contype n, PostgreSQL 18) are already on the column.
    val constraints = """
      SELECT con.conrelid AS table_oid, con.conname AS name, con.contype::text AS type, con.confrelid AS target_oid,
             CASE WHEN con.contype = 'c' THEN left(pg_get_constraintdef(con.oid), $SENT_EXPRESSION) END AS definition,
             ARRAY(SELECT a.attname::text FROM unnest(con.conkey) WITH ORDINALITY k(num, n)
                     JOIN pg_catalog.pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.num ORDER BY k.n) AS columns,
             ARRAY(SELECT a.attname::text FROM unnest(con.confkey) WITH ORDINALITY k(num, n)
                     JOIN pg_catalog.pg_attribute a ON a.attrelid = con.confrelid AND a.attnum = k.num ORDER BY k.n)
               AS target_columns
        FROM pg_catalog.pg_constraint con
       WHERE con.contype IN ('p', 'u', 'c', 'f') AND con.conparentid = 0 AND con.conrelid IN (SELECT c.oid $ownRelations)
       ORDER BY con.conrelid, con.conname"""

    val indexes = """
      SELECT i.indrelid AS table_oid, ic.relname AS name, i.indisunique AS is_unique,
             -- From the access method on: the text before it repeats names that change when the table is renamed.
             left(regexp_replace(pg_get_indexdef(i.indexrelid), '^CREATE.*? USING ', ''), $SENT_EXPRESSION) AS definition,
             ARRAY(SELECT a.attname::text FROM unnest(i.indkey::int2[]) WITH ORDINALITY k(num, n)
                     JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.num
                    WHERE k.n <= i.indnkeyatts ORDER BY k.n) AS columns
        FROM pg_catalog.pg_index i
        JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
       WHERE NOT i.indisprimary AND i.indrelid IN (SELECT c.oid $ownRelations)
         AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint con WHERE con.conindid = i.indexrelid AND con.contype IN ('p', 'u'))
       ORDER BY i.indrelid, ic.relname"""

    /** How long each rule is, which is all that decides how the rules are asked for ([ruleBatches]). */
    val viewRuleLengths = """
      SELECT r.ev_class AS view_oid, length(r.ev_action::text) AS rule_length
        FROM pg_catalog.pg_rewrite r
       WHERE r.rulename = '_RETURN' AND r.ev_class IN (SELECT c.oid $ownRelations) AND length(r.ev_action::text) <= $MAX_RULE
       ORDER BY 1"""

    /** The rules of [views], whose oids are numbers the catalog gave and this read: nothing of a server's text is in the statement. */
    fun viewRulesOf(views: List<Long>) = """
      SELECT r.ev_class AS view_oid, r.ev_action::text AS rule
        FROM pg_catalog.pg_rewrite r
       WHERE r.rulename = '_RETURN' AND r.ev_class IN (${views.joinToString()}) AND length(r.ev_action::text) <= $MAX_RULE
       ORDER BY 1"""
}

/** Reads the tables of [schemas] and everything that hangs off them, keyed by the catalog's own oids. */
private class PostgresCatalogReader(
    private val connection: Connection,
    private val schemas: List<SchemaSnapshot>,
    private val counter: ReadCounter,
    private val originsOf: (String) -> Map<Int, Origins<CatalogColumn>>,
) {
    private class TableParts(val schema: String, val name: String) {
        val columns = ArrayList<ColumnSnapshot>()
        val keys = ArrayList<KeySnapshot>()
        val references = ArrayList<ReferenceSnapshot>()
        val derivedFrom = ArrayList<TableName>()
        val columnsReferringOutside = HashSet<String>()
    }

    private val queries = PostgresQueries(schemas)
    private val parts = LinkedHashMap<Long, TableParts>()
    private val schemaOfOid = schemas.associateBy { it.externalId }

    fun read(): List<SchemaSnapshot> {
        val tables = ArrayList<TableRow>()
        connection.eachRow(queries.tables, FETCH_ROWS) { row ->
            val schema = schemaOfOid[row.readLong("schema_oid").toString()] ?: return@eachRow
            counter.count("tables", SchemaLimits.MAX_TABLES)
            val oid = row.readLong("oid")
            parts[oid] = TableParts(schema.name, counter.name(row.readText("name")))
            tables += TableRow(
                oid = oid,
                schema = schema.name,
                type = TABLE_TYPES[row.readText("relkind")] ?: TableType.OTHER,
                comment = counter.comment(row.getString("comment")),
                rowEstimate = row.readLongOrNull("row_estimate"),
            )
        }
        readEnumerations(readColumns())
        readConstraints()
        readIndexes()
        readViewSources()
        readColumnSources()
        val bySchema = tables.groupBy { it.schema }
        return schemas.map { schema ->
            schema.copy(tables = bySchema[schema.name].orEmpty().map { it.toSnapshot() }).also { it.externalId = schema.externalId }
        }
    }

    private class TableRow(val oid: Long, val schema: String, val type: TableType, val comment: String?, val rowEstimate: Long?)

    private fun TableRow.toSnapshot(): TableSnapshot {
        val own = parts.getValue(oid)
        return TableSnapshot(own.name, type, comment, rowEstimate, own.columns, own.keys, own.references, own.derivedFrom)
            .also {
                it.externalId = oid.toString()
                it.columnsReferringOutside = own.columnsReferringOutside
            }
    }

    /** The columns that are read, by the oid of their type. */
    private fun readColumns(): Map<Long, List<ColumnSnapshot>> {
        val byType = HashMap<Long, ArrayList<ColumnSnapshot>>()
        connection.eachRow(queries.columns, FETCH_ROWS) { row ->
            val table = parts[row.readLong("table_oid")] ?: return@eachRow
            counter.count("columns", SchemaLimits.MAX_COLUMNS)
            val generated = !row.getString("generated").isNullOrBlank()
            val identity = !row.getString("identity").isNullOrBlank()
            table.columns += ColumnSnapshot(
                name = counter.name(row.readText("name")),
                dataType = counter.type(row.readText("data_type")),
                comment = counter.comment(row.getString("comment")),
                nullable = !row.readBoolean("not_null"),
                defaultExpression = if (identity) "identity" else counter.expression(row.getString("default_expression")),
                generated = generated,
            ).also {
                it.externalId = row.readInt("position").toString()
                it.facts = postgresTypeFacts(
                    typeName = counter.name(row.readText("type_name").capped(MAX_SHOWN_TYPE)),
                    baseName = row.readText("base_name"),
                    fixedLength = row.readInt("fixed_length"),
                    modifier = row.readInt("modifier"),
                    bytesPerChar = row.readLong("bytes_per_char"),
                )
                byType.getOrPut(row.readLong("type_oid")) { ArrayList() } += it
            }
        }
        return byType
    }

    /** The rows come one type after the other, so the values of one are all that is held. Types no column has are passed over. */
    private fun readEnumerations(columns: Map<Long, List<ColumnSnapshot>>) {
        var type = 0L
        val values = ArrayList<String>()
        fun finish() {
            if (values.isEmpty()) return
            val allowed = counter.allowedValues(jsonTexts(values))
            columns.getValue(type).forEach { it.facts = it.facts?.copy(allowedValues = allowed) }
            values.clear()
        }
        connection.eachRow(ENUMERATIONS_SQL, FETCH_ROWS) { row ->
            val next = row.readLong("type_oid")
            if (next != type) finish()
            type = next
            // One more than is kept, which is how the list knows that it was cut.
            if (next in columns && values.size <= SchemaLimits.MAX_ALLOWED_VALUES) values += row.readText("value")
        }
        finish()
    }

    private fun readConstraints() {
        connection.eachRow(queries.constraints, FETCH_ROWS) { row ->
            val table = parts[row.readLong("table_oid")] ?: return@eachRow
            val name = counter.name(row.readText("name"))
            val columns = row.names("columns")
            if (row.readText("type") == "f") {
                val target = parts[row.readLong("target_oid")]
                if (target == null) {
                    table.columnsReferringOutside += columns
                    return@eachRow
                }
                columns.forEach { _ -> counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS) }
                table.references += ReferenceSnapshot(name, columns, target.schema, target.name, row.names("target_columns"))
            } else {
                counter.count("keys and indexes", SchemaLimits.MAX_KEYS)
                val kind = KEY_KINDS[row.readText("type")] ?: throw UnexpectedMessageException()
                table.keys += KeySnapshot(kind, name, columns, counter.expression(row.getString("definition")))
            }
        }
    }

    private fun readIndexes() {
        connection.eachRow(queries.indexes, FETCH_ROWS) { row ->
            val table = parts[row.readLong("table_oid")] ?: return@eachRow
            counter.count("keys and indexes", SchemaLimits.MAX_KEYS)
            val kind = if (row.readBoolean("is_unique")) KeyKind.UNIQUE else KeyKind.INDEX
            val definition = counter.expression(row.getString("definition"))
            table.keys += KeySnapshot(kind, counter.name(row.readText("name")), row.names("columns"), definition)
        }
    }

    private fun readViewSources() {
        connection.eachRow(VIEW_SOURCES_SQL, FETCH_ROWS) { row ->
            val view = parts[row.readLong("view_oid")] ?: return@eachRow
            val source = parts[row.readLong("source_oid")] ?: return@eachRow
            counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS)
            view.derivedFrom += TableName(source.schema, source.name)
        }
    }

    private fun readColumnSources() {
        val names = HashMap<Long, Map<Int, String>>()
        fun named(column: CatalogColumn): ColumnName? {
            val source = parts[column.table] ?: return null
            val byPosition = names.getOrPut(column.table) { source.columns.associate { checkNotNull(it.externalId).toInt() to it.name } }
            return byPosition[column.position]?.let { ColumnName(TableName(source.schema, source.name), it) }
        }
        for (batch in ruleBatches(plannedRules())) {
            connection.eachRow(queries.viewRulesOf(batch), ALL_AT_ONCE) { row ->
                val view = parts[row.readLong("view_oid")] ?: return@eachRow
                val rule = row.readText("rule")
                // The select leaves out what is longer (in characters, as it counts them), and a server may not keep to it: the text is
                // parsed into some forty times its size.
                if (rule.codePointCount(0, rule.length) > MAX_RULE) return@eachRow
                val sources = counter.columnSources(originsOf(rule), ::named)
                view.columns.replaceAll { column -> sources[checkNotNull(column.externalId).toInt()]?.let(column::withSources) ?: column }
            }
        }
    }

    /** The views of the schemas and how long their rules are, each once: no rule is asked for before it is known how much it is. */
    private fun plannedRules(): List<PlannedRule> {
        val seen = HashSet<Long>()
        val planned = ArrayList<PlannedRule>()
        connection.eachRow(queries.viewRuleLengths, RULE_ROWS_AT_ONCE) { row ->
            val oid = row.readLong("view_oid")
            val length = row.readInt("rule_length")
            if (length < 0) throw UnexpectedMessageException()
            // The select leaves out what is longer, and a server may not keep to it: such a rule is not asked for.
            if (oid !in parts || length > MAX_RULE || !seen.add(oid)) return@eachRow
            planned += PlannedRule(oid, length)
        }
        return planned
    }

    /** The columns of a key, counted as they are split off: never through the driver's own array, which builds what the text says. */
    private fun ResultSet.names(column: String): List<String> = readTextArray(column, counter::keyColumn)

    internal companion object {
        val TABLE_TYPES = mapOf(
            "r" to TableType.TABLE, "p" to TableType.PARTITIONED_TABLE, "v" to TableType.VIEW,
            "m" to TableType.MATERIALIZED_VIEW, "f" to TableType.FOREIGN_TABLE,
        )
        val KEY_KINDS = mapOf("p" to KeyKind.PRIMARY_KEY, "u" to KeyKind.UNIQUE, "c" to KeyKind.CHECK)

        /** The values of every type that comes down to an enumeration: itself, an array or a domain of it, or any mix of these. */
        const val ENUMERATIONS_SQL = """
          WITH RECURSIVE under (type_oid, oid) AS (
            SELECT t.oid, t.oid FROM pg_catalog.pg_type t WHERE t.typtype IN ('e', 'd') OR t.typcategory = 'A'
            UNION ALL
            SELECT u.type_oid, CASE WHEN t.typtype = 'd' THEN t.typbasetype ELSE t.typelem END
              FROM under u JOIN pg_catalog.pg_type t ON t.oid = u.oid
             WHERE t.typtype = 'd' OR (t.typcategory = 'A' AND t.typelem <> 0))
          SELECT u.type_oid, e.enumlabel::text AS value FROM under u JOIN pg_catalog.pg_enum e ON e.enumtypid = u.oid
           ORDER BY u.type_oid, e.enumsortorder"""

        const val VIEW_SOURCES_SQL = """
          SELECT DISTINCT r.ev_class AS view_oid, d.refobjid AS source_oid
            FROM pg_catalog.pg_rewrite r
            JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_rewrite'::regclass AND d.objid = r.oid
                                       AND d.refclassid = 'pg_catalog.pg_class'::regclass AND d.refobjid <> r.ev_class
            JOIN pg_catalog.pg_class v ON v.oid = r.ev_class AND v.relkind IN ('v', 'm')
           ORDER BY 1, 2"""

    }
}

/**
 * Every select the connector sends, for the test that none has more columns than a row of the guard may have ([MAX_ROW_COLUMNS]):
 * the widest, the columns, has 15. Internal and for that test only: nothing in the server reads it.
 */
internal fun postgresSelects(): List<String> {
    val queries = PostgresQueries(emptyList())
    return listOf(
        PostgresConnector.SCHEMAS_SQL, queries.tables, queries.columns, queries.constraints, queries.indexes, queries.viewRuleLengths,
        queries.viewRulesOf(listOf(1L)), PostgresCatalogReader.ENUMERATIONS_SQL, PostgresCatalogReader.VIEW_SOURCES_SQL,
    )
}

private const val HEADER = 4
private const val PRECISION_SHIFT = 16
private const val PRECISION_MASK = 0xFFFF
private const val SCALE_MASK = 0x7FF
private const val SCALE_SIGN = 0x400
private const val BITS = 8

/** Reads the sizes out of PostgreSQL's type modifier, whose encoding depends on the base type. */
internal fun postgresTypeFacts(typeName: String, baseName: String, fixedLength: Int, modifier: Int, bytesPerChar: Long): TypeFacts {
    val facts = TypeFacts(typeName.capped(MAX_SHOWN_TYPE))
    if (fixedLength > 0) return facts.copy(byteLength = fixedLength.toLong())
    if (modifier < 0) return facts
    return when (baseName) {
        "varchar", "bpchar" -> (modifier - HEADER).let { facts.copy(byteLength = it * bytesPerChar, charLength = it) }
        "numeric" -> {
            val packed = modifier - HEADER
            val precision = (packed shr PRECISION_SHIFT) and PRECISION_MASK
            val scale = ((packed and SCALE_MASK) xor SCALE_SIGN) - SCALE_SIGN
            facts.copy(byteLength = numericBytes(precision), precision = precision, scale = scale)
        }
        "bit", "varbit" -> facts.copy(byteLength = ((modifier + BITS - 1) / BITS).toLong())
        else -> facts
    }
}

private const val MAX_SHOWN_TYPE = 200
