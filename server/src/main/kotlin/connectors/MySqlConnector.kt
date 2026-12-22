package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import java.net.SocketTimeoutException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.export.MaxAllowedPacketException
import org.mariadb.jdbc.util.IPUtility

/**
 * MySQL and MariaDB over JDBC, both with MariaDB's driver. Reads `information_schema` only, in a read-only session. What these engines
 * call a database is a schema here. They show an account only what it has some privilege on, and `REFERENCES`, which reads no row, is
 * one; the text of a view, and so what it reads from, takes `SELECT` and `SHOW VIEW`.
 *
 * [engine] is what the administrator called the server; the few differences go by what it says it is.
 */
class MySqlConnector(override val engine: DatabaseEngine) : SchemaConnector {
    override fun test(target: ConnectionTarget): ServerFacts = connected(target, MAX_TEST_BYTES) { connection, version ->
        ServerFacts(version, connection.schemas(target, ReadCounter()).map { it.name })
    }

    override fun read(target: ConnectionTarget): List<SchemaSnapshot> = connected(target, MAX_IMPORT_BYTES) { connection, version ->
        val counter = ReadCounter()
        MySqlCatalogReader(connection, isMariaDb(version), connection.schemas(target, counter), counter).read()
    }

    private fun <T> connected(target: ConnectionTarget, maxBytes: Long, block: (Connection, String) -> T): T {
        requireConnectableHost(target.host)
        requireNameableOverTls(target)
        return try {
            MySqlClient.connect(configuration(target, maxBytes)).use { connection ->
                // Not a part of the URL, where its characters could mean something.
                connection.catalog = target.databaseName
                connection.setNetworkTimeout(Runnable::run, SOCKET_SECONDS * MILLIS)
                val version = connection.version()
                connection.createStatement().use { statement ->
                    statement.execute("SET SESSION TRANSACTION READ ONLY")
                    // Definitions are written the way the session's mode asks for: this one quotes names with backticks.
                    statement.execute("SET SESSION sql_mode = ''")
                    statement.execute(
                        if (isMariaDb(version)) "SET SESSION max_statement_time = $STATEMENT_SECONDS"
                        else "SET SESSION max_execution_time = ${STATEMENT_SECONDS * MILLIS}",
                    )
                }
                block(connection, version)
            }
        } catch (e: SQLException) {
            throw e.toConnectorException(target)
        }
    }

    /** The driver drops an option it does not know without a word, so `MySqlDriverOptionsTest` pins what it makes of each. */
    internal fun configuration(target: ConnectionTarget, maxBytes: Long): Configuration {
        val properties = Properties().apply {
            setProperty("user", target.username)
            setProperty("password", target.password)
            setProperty(
                "sslMode",
                when (target.tls) {
                    TlsMode.DISABLED -> "disable"
                    TlsMode.REQUIRED -> "trust"
                    TlsMode.VERIFIED -> "verify-full"
                },
            )
            when (target.tls) {
                TlsMode.VERIFIED -> {
                    setProperty("tlsSocketType", StrictTlsPlugin.TYPE)
                    setProperty(StrictTlsPlugin.TRUSTED, ServerTrust.handOver(target.trustedCertificates))
                }
                // Checks nothing, as `trust` does, but looks at the chain, which a connection test shows.
                TlsMode.REQUIRED -> setProperty("tlsSocketType", UncheckedTlsPlugin.TYPE)
                TlsMode.DISABLED -> Unit
            }
            // A certificate nobody vouches for is refused at once. StrictTlsPlugin does so by itself; this is the driver's own word for it.
            setProperty("deferCertificateValidation", "false")
            setProperty("restrictedAuth", restrictedAuth(target))
            // The driver answers the greeting in the plugin the server names, and refuses one it was not allowed. MySQL 8.4 greets every
            // account with caching_sha2_password, so one that would only prove its password (native) would be refused too. This answers
            // with a proof of its own and lets the server switch to what the account really has, and that is judged then.
            if (provesOnly(target)) setProperty("credentialType", NativeFirstCredentialPlugin.TYPE)
            // On this thread the time limit of the import or the test closes the socket, whatever the server does.
            setProperty("connectTimeout", (CONNECT_SECONDS * MILLIS).toString())
            setProperty("socketTimeout", (LOGIN_SECONDS * MILLIS).toString())
            setProperty("socketFactory", MeteredSocketFactory::class.java.name)
            setProperty(MeteredSocketFactory.RECEIVE_LIMIT, maxBytes.toString())
            setProperty("maxAllowedPacket", MAX_PACKET_BYTES.toString())
            setProperty("maxAllowedColumns", MAX_RESULT_COLUMNS.toString())
            // A statement that should have had rows and got none has failed.
            setProperty("permitNoResults", "false")
            // Hypatia signs in with a password, never with a certificate this JVM happens to have.
            setProperty("fallbackToSystemKeyStore", "false")
            // A server may ask a client for a file of its machine, send it on to another host, or hand out the key to encrypt the
            // password with: none of that here.
            setProperty("allowLocalInfile", "false")
            setProperty("permitRedirect", "false")
            setProperty("allowPublicKeyRetrieval", "false")
        }
        return Configuration.parse("jdbc:mariadb://${urlHost(target.host)}:${target.port}/", properties)
    }

    private fun Connection.version(): String = createStatement().use { statement ->
        statement.executeQuery("SELECT version()").use { rows ->
            rows.next()
            rows.getString(1).capped(SchemaLimits.MAX_NAME)
        }
    }

    private fun Connection.schemas(target: ConnectionTarget, counter: ReadCounter): List<SchemaSnapshot> = buildList {
        val wanted = target.schemas.toSet()
        eachRow("SELECT SCHEMA_NAME AS name FROM information_schema.SCHEMATA WHERE SCHEMA_NAME $NOT_THE_ENGINES ORDER BY 1") { row ->
            val name = row.getString("name")
            if (wanted.isNotEmpty() && name !in wanted) return@eachRow
            counter.count("schemas", SchemaLimits.MAX_SCHEMAS)
            this += SchemaSnapshot(counter.name(name))
        }
    }

    private companion object {
        const val CONNECT_SECONDS = 10
        const val LOGIN_SECONDS = 15
        const val STATEMENT_SECONDS = 60
        const val SOCKET_SECONDS = 75
        const val MILLIS = 1_000

        /** Everything the server sends on one connection. */
        const val MAX_IMPORT_BYTES = 64L * 1024 * 1024
        const val MAX_TEST_BYTES = 4L * 1024 * 1024

        /** One row at most. */
        const val MAX_PACKET_BYTES = 1024 * 1024
        const val MAX_RESULT_COLUMNS = 20
    }
}

/**
 * The ways to sign in that only prove that the password is known (a scramble, a signature): any server may be talked to like this, and
 * one that poses as the real one learns nothing but something to guess a weak password from.
 */
private const val PROVING_AUTH = "mysql_native_password,client_ed25519,parsec"

/**
 * The ways that hand the password over as it is, inside TLS: `caching_sha2_password`, MySQL 8's default, when it has not got the proof
 * cached, `mysql_clear_password` and `dialog`. Only a server whose certificate was checked is given it, or one an administrator
 * allowed it for.
 */
private const val HANDING_OVER_AUTH = "mysql_native_password,caching_sha2_password,client_ed25519,parsec,mysql_clear_password,dialog"

private const val WITHOUT_TLS_AUTH = "mysql_native_password,caching_sha2_password,client_ed25519,parsec"

/** The plugins [PROVING_AUTH] leaves out and the driver would hand the password over with. */
private val HANDING_OVER_PLUGINS = listOf("caching_sha2_password", "mysql_clear_password", "dialog")

/** Encrypted without a checked certificate, and nobody allowed the password to go as it is: the case that only gets proofs. */
private fun provesOnly(target: ConnectionTarget) = target.tls == TlsMode.REQUIRED && !target.mayHandOverPassword

private fun restrictedAuth(target: ConnectionTarget) = when {
    // The driver itself will not hand the password over where there is no TLS (it takes the server's key to encrypt it, which it is told
    // not to fetch), and so the one way that asks for it only gets the proof here.
    target.tls == TlsMode.DISABLED -> WITHOUT_TLS_AUTH
    target.mayHandOverPassword -> HANDING_OVER_AUTH
    else -> PROVING_AUTH
}

private const val UNNAMEABLE_HOST_HINT =
    "The driver cannot name this host in the handshake (an underscore, an empty or too long part, a hyphen at the edge of a part), " +
        "so the host cannot be used with TLS. Use its address, or a name that is made of letters, digits and hyphens inside its parts"

/**
 * MariaDB's driver names the server in the TLS handshake (`SNIHostName`, for anything that is not an IP address, as it asks it: a
 * trailing dot is dropped first) and throws an `IllegalArgumentException` where the name is not a valid one, an underscore above all.
 * That comes after the connection was made and is not an `SQLException`, so the driver leaves its socket open for the garbage collector
 * and the import ends as a failure that says nothing of TLS. The same questions, put before any socket exists, end it as what it is.
 */
private fun requireNameableOverTls(target: ConnectionTarget) {
    if (target.tls == TlsMode.DISABLED) return
    val peer = IPUtility.stripTrailingDot(target.host)
    if (peer.isEmpty() || IPUtility.isInetAddress(peer)) return
    try {
        SNIHostName(peer)
    } catch (e: IllegalArgumentException) {
        throw ConnectorException(ConnectionProblem.TLS_FAILED, UNNAMEABLE_HOST_HINT, e)
    }
}

private fun isMariaDb(version: String) = version.contains("mariadb", ignoreCase = true)

private const val NOT_THE_ENGINES = "NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')"

/** The last one is of a host the server takes nobody from. */
private val NO_PRIVILEGE = setOf(1044, 1142, 1143, 1227, 1130)
private const val UNKNOWN_DATABASE = 1049
private val TOOK_TOO_LONG = setOf(1969, 3024)
private const val AUTHENTICATION_REFUSED = 1251
private val UNKNOWN_IN_CATALOG = setOf(1054, 1109, 1146)

/** The driver's state when it would need the server's key to encrypt the password, which without TLS anybody could have sent. */
private const val NO_PUBLIC_KEY = "S1009"
private const val NO_TLS = "ssl not enabled"
private const val DRIVER_REFUSAL_STATE = "08004"

private const val NEEDS_TLS_HINT =
    "The server offers no TLS, or takes the password only over a connection with TLS or with a checked certificate"
private const val UNSUPPORTED_SIGN_IN = "The server asks for a way of signing in that Hypatia does not support, or the user name is wrong"

/**
 * The plugin among [HANDING_OVER_PLUGINS] that the driver itself refused, or null. This is judged by the whole text the driver writes
 * (no server writes it: what a server's error says is prefixed with the connection) for each of the three names: a server chooses the
 * name of the plugin it asks for, and a word of its own in it must not pass for one of ours.
 */
private fun SQLException.refusedHandingOver(target: ConnectionTarget): String? {
    if (javaClass != SQLException::class.java || sqlState != DRIVER_REFUSAL_STATE || errorCode != AUTHENTICATION_REFUSED) return null
    return HANDING_OVER_PLUGINS.firstOrNull { message == driverRefusal(it, restrictedAuth(target)) }
}

/** What the driver says when a server asks for a plugin that is not on `restrictedAuth`. */
private fun driverRefusal(plugin: String, allowed: String) =
    "Client restrict authentication plugin to a limited set of authentication plugin and doesn't permit requested plugin ('$plugin'). " +
        "Current list is `restrictedAuth=$allowed`"

private fun SQLException.needsTls() = sqlState == NO_PUBLIC_KEY || message.orEmpty().contains(NO_TLS)

/**
 * What a failure to sign in comes to. Whether a server asked for the password itself is told from the driver's own refusal and from
 * nothing a server wrote.
 */
private fun SQLException.toConnectorException(target: ConnectionTarget): ConnectorException {
    if (errorCode == AUTHENTICATION_REFUSED) {
        return when {
            refusedHandingOver(target) == null -> ConnectorException(ConnectionProblem.AUTHENTICATION_FAILED, UNSUPPORTED_SIGN_IN, this)
            target.tls == TlsMode.REQUIRED -> ConnectorException(ConnectionProblem.PASSWORD_WITHHELD, cause = this)
            else -> ConnectorException(ConnectionProblem.TLS_FAILED, NEEDS_TLS_HINT, this)
        }
    }
    return ConnectorException(problem(), hint(), this)
}

private fun SQLException.hint(): String? = when {
    needsTls() -> NEEDS_TLS_HINT
    errorCode in UNKNOWN_IN_CATALOG -> "It takes MySQL 8.0.16 or MariaDB 10.3, or a later version"
    else -> null
}

private fun SQLException.problem(): ConnectionProblem {
    val causes = generateSequence<Throwable>(this) { it.cause }.toList()
    val certificate = certificateProblem()
    return when {
        causes.any { it is TooMuchReceivedException || it is MaxAllowedPacketException } -> ConnectionProblem.TOO_LARGE
        certificate != null -> certificate
        causes.any { it is SSLException } || needsTls() -> ConnectionProblem.TLS_FAILED
        causes.any { it is SocketTimeoutException } || errorCode in TOOK_TOO_LONG -> ConnectionProblem.TIMED_OUT
        sqlState.orEmpty().startsWith("28") -> ConnectionProblem.AUTHENTICATION_FAILED
        errorCode == UNKNOWN_DATABASE -> ConnectionProblem.DATABASE_NOT_FOUND
        errorCode in NO_PRIVILEGE -> ConnectionProblem.PERMISSION_DENIED
        sqlState.orEmpty().startsWith("08") -> ConnectionProblem.UNREACHABLE
        else -> ConnectionProblem.FAILED
    }
}

/** Reads the tables of [schemas] and everything that hangs off them. The engines number nothing, so names are all there is. */
private class MySqlCatalogReader(
    private val connection: Connection,
    private val mariaDb: Boolean,
    private val schemas: List<SchemaSnapshot>,
    private val counter: ReadCounter,
) {
    private class Table(val type: TableType, val comment: String?, val rowEstimate: Long?) {
        val columns = ArrayList<ColumnSnapshot>()
        val keys = ArrayList<KeySnapshot>()
        val references = ArrayList<ReferenceSnapshot>()
        var derivedFrom: List<TableName> = emptyList()
        val columnsReferringOutside = HashSet<String>()
    }

    private class Index(val unique: Boolean, val method: String) {
        val columns = ArrayList<String>()
        val parts = ArrayList<String>()
    }

    private class ForeignKey(val target: TableName) {
        /** Null for one that was not read. */
        val columns = ArrayList<String?>()
        val targetColumns = ArrayList<String?>()
    }

    private val tables = LinkedHashMap<TableName, Table>()

    fun read(): List<SchemaSnapshot> {
        readTables()
        readColumns()
        readIndexes()
        readForeignKeys()
        readChecks()
        readViewSources()
        val bySchema = tables.entries.groupBy({ it.key.schema }) { (name, table) -> table.toSnapshot(name.table) }
        return schemas.map { it.copy(tables = bySchema[it.name].orEmpty()) }
    }

    private fun Table.toSnapshot(name: String) =
        TableSnapshot(name, type, comment, rowEstimate, columns, keys, references, derivedFrom)
            .also { it.columnsReferringOutside = columnsReferringOutside }

    private fun ResultSet.table(): Table? = tables[TableName(getString("table_schema"), getString("table_name"))]

    private fun readTables() {
        val wanted = schemas.mapTo(HashSet()) { it.name }
        connection.eachRow(TABLES_SQL) { row ->
            if (row.getString("table_schema") !in wanted) return@eachRow
            counter.count("tables", SchemaLimits.MAX_TABLES)
            val name = TableName(counter.name(row.getString("table_schema")), counter.name(row.getString("table_name")))
            val view = row.getString("table_type") == "VIEW"
            tables[name] = Table(
                type = when {
                    view -> TableType.VIEW
                    row.getString("engine").orEmpty().uppercase() in ENGINES_FOR_ELSEWHERE -> TableType.FOREIGN_TABLE
                    "partitioned" in row.getString("create_options").orEmpty() -> TableType.PARTITIONED_TABLE
                    else -> TableType.TABLE
                },
                // Of a view it is the word VIEW.
                comment = counter.comment(row.getString("comment").takeUnless { view || it.isNullOrBlank() }),
                rowEstimate = row.getLong("row_estimate").takeUnless { row.wasNull() },
            )
        }
    }

    private fun readColumns() = connection.eachRow(COLUMNS_SQL) { row ->
        val table = row.table() ?: return@eachRow
        counter.count("columns", SchemaLimits.MAX_COLUMNS)
        val extra = row.getString("extra").orEmpty().uppercase()
        val generated = COMPUTED_KINDS.any { it in extra }
        val type = row.getString("data_type")
        table.columns += ColumnSnapshot(
            name = counter.name(row.getString("name")),
            dataType = counter.type(type),
            comment = counter.comment(row.getString("comment")?.takeIf { it.isNotBlank() }),
            nullable = row.getString("is_nullable") == "YES",
            defaultExpression = when {
                "AUTO_INCREMENT" in extra -> "auto_increment"
                generated -> counter.expression(row.getString("generation_expression")?.let(::asWritten))
                else -> counter.expression(row.default(isExpression = "DEFAULT_GENERATED" in extra))
            },
            generated = generated,
        ).also {
            val facts = mySqlTypeFacts(type, row.getLong("octets").takeUnless { row.wasNull() })
            it.facts = facts.copy(typeName = counter.name(facts.typeName), allowedValues = counter.allowedValues(facts.allowedValues))
        }
    }

    /** MariaDB writes a default as it stands in a definition, MySQL only its value. */
    private fun ResultSet.default(isExpression: Boolean): String? {
        val default = getString("default_expression") ?: return null
        return when {
            mariaDb -> default.takeUnless { it == "NULL" }
            isExpression -> asWritten(default)
            // Of a binary column it is written as 0x6162.
            getString("base_type").lowercase() in UNQUOTED_TYPES -> default
            else -> "'" + default.replace("'", "''") + "'"
        }
    }

    /** MySQL escapes the quotes and backslashes of the expressions it keeps once more than the statement that made them did. */
    private fun asWritten(expression: String): String = if (mariaDb) expression else expression.replace(ESCAPED, "$1")

    private fun readIndexes() {
        val indexes = LinkedHashMap<Pair<Table, String>, Index>()
        connection.eachRow(indexesSql(mariaDb)) { row ->
            val table = row.table() ?: return@eachRow
            val index = indexes.getOrPut(table to row.getString("name")) {
                counter.count("keys and indexes", SchemaLimits.MAX_KEYS)
                Index(unique = row.getInt("non_unique") == 0, method = counter.name(row.getString("method")))
            }
            val column = row.getString("column_name")
            if (column != null) index.columns += counter.keyColumns(listOf(column))
            val length = row.getString("prefix")?.let { "($it)" }.orEmpty()
            val direction = if (row.getString("direction") == "D") " DESC" else ""
            val part = column ?: "(${asWritten(row.getString("expression").orEmpty())})"
            index.parts += checkNotNull(counter.expression("$part$length$direction"))
        }
        for ((key, index) in indexes) {
            val (table, name) = key
            val definition = counter.expression("${index.method} (${index.parts.joinToString(", ")})")
            table.keys += when {
                name == "PRIMARY" -> KeySnapshot(KeyKind.PRIMARY_KEY, name, index.columns)
                index.unique -> KeySnapshot(KeyKind.UNIQUE, counter.name(name), index.columns, definition)
                else -> KeySnapshot(KeyKind.INDEX, counter.name(name), index.columns, definition)
            }
        }
    }

    /** A column by the name a key gives it. An account may see a key and not all its columns, and a column can be newer than our list. */
    private fun Table.column(name: String): String? =
        (columns.find { it.name == name } ?: columns.find { it.name.equals(name, ignoreCase = true) })?.name

    private fun named(column: ColumnName): ColumnName? = tables[column.table]?.column(column.column)?.let { ColumnName(column.table, it) }

    private fun readForeignKeys() {
        val keys = LinkedHashMap<Pair<Table, String>, ForeignKey>()
        connection.eachRow(FOREIGN_KEYS_SQL) { row ->
            val table = row.table() ?: return@eachRow
            val target = TableName(row.getString("target_schema"), row.getString("target_table"))
            counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS)
            val key = keys.getOrPut(table to counter.name(row.getString("name"))) { ForeignKey(target) }
            key.columns += table.column(row.getString("column_name"))
            key.targetColumns += tables[target]?.column(row.getString("target_column"))
        }
        for ((key, reference) in keys) {
            val (table, name) = key
            val target = reference.target
            val columns = counter.keyColumns(reference.columns.filterNotNull())
            val targetColumns = counter.keyColumns(reference.targetColumns.filterNotNull())
            if (columns.size == reference.columns.size && targetColumns.size == columns.size) {
                table.references += ReferenceSnapshot(name, columns, target.schema, target.table, targetColumns)
            } else {
                table.columnsReferringOutside += columns
            }
        }
    }

    private fun readChecks() = connection.eachRow(checksSql(mariaDb)) { row ->
        val table = row.table() ?: return@eachRow
        counter.count("keys and indexes", SchemaLimits.MAX_KEYS)
        val clause = asWritten(row.getString("clause").orEmpty())
        val own = table.columns.mapTo(HashSet()) { it.name }
        val columns = counter.keyColumns(quotedNames(clause).filter { it in own }.distinct())
        val definition = counter.expression("CHECK ($clause)")
        table.keys += KeySnapshot(KeyKind.CHECK, counter.name(row.getString("name")), columns, definition)
    }

    private fun readViewSources() = connection.eachRow(VIEWS_SQL) { row ->
        val view = row.table() ?: return@eachRow
        val definition = row.getString("definition").orEmpty()
        val origins = mySqlColumnOrigins(definition)
        // An account may not see all columns of a view, and then their places say nothing.
        if (origins.size == view.columns.size) {
            counter.columnSources(origins.indices.associateWith(origins::get), ::named)
                .forEach { (index, sources) -> view.columns[index] = view.columns[index].withSources(sources) }
        }
        view.derivedFrom = tablesReadBy(definition).filter { it in tables }.distinct().onEach {
            counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS)
        }
    }

    private companion object {
        val ENGINES_FOR_ELSEWHERE = setOf("FEDERATED", "CONNECT", "SPIDER")
        val COMPUTED_KINDS = listOf("VIRTUAL GENERATED", "STORED GENERATED", "PERSISTENT GENERATED")
        val UNQUOTED_TYPES =
            setOf("tinyint", "smallint", "mediumint", "int", "bigint", "decimal", "float", "double", "bit", "year", "binary", "varbinary")
        val ESCAPED = Regex("""\\(['"\\])""")

        /** One character more than is kept shows that there was more. */
        const val SENT_EXPRESSION = SchemaLimits.MAX_EXPRESSION + 1

        /** A longer query of a view is left alone: cut, it would be another one. */
        const val MAX_VIEW_TEXT = 200_000

        const val TABLES_SQL = """
          SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, TABLE_TYPE AS table_type, ENGINE AS engine,
                 CREATE_OPTIONS AS create_options, TABLE_COMMENT AS comment, TABLE_ROWS AS row_estimate
            FROM information_schema.TABLES
           WHERE TABLE_SCHEMA $NOT_THE_ENGINES AND TABLE_TYPE IN ('BASE TABLE', 'SYSTEM VERSIONED', 'VIEW')
           ORDER BY TABLE_SCHEMA, TABLE_NAME"""

        const val COLUMNS_SQL = """
          SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, COLUMN_NAME AS name, COLUMN_TYPE AS data_type,
                 DATA_TYPE AS base_type, CHARACTER_OCTET_LENGTH AS octets, IS_NULLABLE AS is_nullable, EXTRA AS extra,
                 left(COLUMN_DEFAULT, $SENT_EXPRESSION) AS default_expression,
                 left(GENERATION_EXPRESSION, $SENT_EXPRESSION) AS generation_expression, COLUMN_COMMENT AS comment
            FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA $NOT_THE_ENGINES
           ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION"""

        fun indexesSql(mariaDb: Boolean) = """
          SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, INDEX_NAME AS name, NON_UNIQUE AS non_unique,
                 COLUMN_NAME AS column_name, SUB_PART AS prefix, COLLATION AS direction, INDEX_TYPE AS method,
                 ${if (mariaDb) "NULL" else "left(EXPRESSION, $SENT_EXPRESSION)"} AS expression
            FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA $NOT_THE_ENGINES
           ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX"""

        const val FOREIGN_KEYS_SQL = """
          SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name, CONSTRAINT_NAME AS name, COLUMN_NAME AS column_name,
                 REFERENCED_TABLE_SCHEMA AS target_schema, REFERENCED_TABLE_NAME AS target_table, REFERENCED_COLUMN_NAME AS target_column
            FROM information_schema.KEY_COLUMN_USAGE
           WHERE TABLE_SCHEMA $NOT_THE_ENGINES AND REFERENCED_TABLE_NAME IS NOT NULL
           ORDER BY TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION"""

        /** MySQL's names of constraints are unique in a schema, MariaDB's only in a table, which it therefore names. */
        fun checksSql(mariaDb: Boolean) = if (mariaDb) {
            """
          SELECT CONSTRAINT_SCHEMA AS table_schema, TABLE_NAME AS table_name, CONSTRAINT_NAME AS name,
                 left(CHECK_CLAUSE, $SENT_EXPRESSION) AS clause
            FROM information_schema.CHECK_CONSTRAINTS
           WHERE CONSTRAINT_SCHEMA $NOT_THE_ENGINES
           ORDER BY CONSTRAINT_SCHEMA, TABLE_NAME, CONSTRAINT_NAME"""
        } else {
            """
          SELECT t.TABLE_SCHEMA AS table_schema, t.TABLE_NAME AS table_name, t.CONSTRAINT_NAME AS name,
                 left(c.CHECK_CLAUSE, $SENT_EXPRESSION) AS clause
            FROM information_schema.TABLE_CONSTRAINTS t
            JOIN information_schema.CHECK_CONSTRAINTS c
              ON c.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME = t.CONSTRAINT_NAME
           WHERE t.CONSTRAINT_TYPE = 'CHECK' AND t.TABLE_SCHEMA $NOT_THE_ENGINES
           ORDER BY t.TABLE_SCHEMA, t.TABLE_NAME, t.CONSTRAINT_NAME"""
        }

        const val VIEWS_SQL = """
          SELECT TABLE_SCHEMA AS table_schema, TABLE_NAME AS table_name,
                 CASE WHEN char_length(VIEW_DEFINITION) <= $MAX_VIEW_TEXT THEN VIEW_DEFINITION END AS definition
            FROM information_schema.VIEWS
           WHERE TABLE_SCHEMA $NOT_THE_ENGINES
           ORDER BY TABLE_SCHEMA, TABLE_NAME"""
    }
}
