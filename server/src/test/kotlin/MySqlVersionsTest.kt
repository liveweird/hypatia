package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.AfterClass
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

/**
 * [MySqlConnector] against every MySQL and MariaDB version that is still supported upstream (`MySqlTestImages.VERSIONS`), with a schema of
 * what differs between them: generated and invisible columns, JSON, check constraints, functional, descending and hidden indexes, system
 * versioning, sequences, views, foreign keys and comments in scripts of several widths. It is not in `:server:test`: one container at a
 * time, eight times, is `:server:versionTest` (`.claude/docs/testing.md` "MySQL and MariaDB versions").
 */
@RunWith(Parameterized::class)
class MySqlVersionsTest(private val version: MySqlTestImages.Version) {
    private val mariaDb = version.mariaDb
    private val connector = MySqlConnector(if (mariaDb) DatabaseEngine.MARIADB else DatabaseEngine.MYSQL)
    private val source = serverOf(version)

    private fun List<SchemaSnapshot>.table(schema: String, table: String): TableSnapshot =
        single { it.name == schema }.tables.single { it.name == table }

    private fun TableSnapshot.column(name: String): ColumnSnapshot = columns.single { it.name == name }

    private fun TableSnapshot.key(name: String): KeySnapshot = keys.single { it.name == name }

    private fun failureOf(block: () -> Unit): ConnectorException = assertFailsWith<ConnectorException> { block() }

    private fun target(
        username: String,
        password: String = MySqlSource.READER_PASSWORD,
        tls: TlsMode = TlsMode.REQUIRED,
        database: String = "catalog",
        host: String? = null,
        permitted: Boolean = true,
    ) = source.target(username, password, tls, database = database, host = host ?: source.host, permitted = permitted)

    /** An account that reads everything the connector reads, a view's text included, as an administrator would make for Hypatia. */
    private fun reader() = source.createReader("SELECT, SHOW VIEW")

    @Test
    fun `the server is told apart, and what is read is what was made`() {
        val reader = reader()
        val facts = connector.test(target(reader))
        assertTrue(facts.version.startsWith(version.label.substringAfter(' ')), facts.version)
        assertEquals(mariaDb, "MariaDB" in facts.version, facts.version)
        assertEquals(listOf("catalog", "other"), facts.schemas)

        val schemas = connector.read(target(reader))
        assertEquals(setOf("catalog", "other"), schemas.map { it.name }.toSet())
        assertEquals(
            setOf("audit", "cheap", "items", "wide"),
            schemas.single { it.name == "catalog" }.tables.map { it.name }.toSet(),
            "a sequence is not a table",
        )
        assertEquals(TableType.VIEW, schemas.table("catalog", "cheap").type)
        assertEquals(TableType.TABLE, schemas.table("catalog", "audit").type)
        assertEquals(TableType.PARTITIONED_TABLE, schemas.table("catalog", "wide").type)
    }

    @Test
    fun `comments of three bytes a character are read whole`() {
        val schemas = connector.read(target(reader()))
        val items = schemas.table("catalog", "items")
        assertEquals(COMMENT, items.comment)
        assertEquals(COMMENT, items.column("id").comment)
        assertEquals("名前 / имя", items.column("name").comment)
        assertEquals("Zespoły", schemas.table("other", "teams").comment)
    }

    @Test
    fun `columns are read with what each version makes of them`() {
        val items = connector.read(target(reader())).table("catalog", "items")
        assertEquals("bigint unsigned", items.column("id").facts?.typeName)
        assertEquals("auto_increment", items.column("id").defaultExpression)
        assertFalse(items.column("id").nullable)

        val virtual = items.column("total")
        assertTrue(virtual.generated)
        assertContains(virtual.defaultExpression.orEmpty(), "`price`")
        val stored = items.column("name_upper")
        assertTrue(stored.generated)
        // MariaDB writes `upper` as `ucase`.
        val written = stored.defaultExpression.orEmpty().lowercase()
        assertTrue(Regex("(upper|ucase)\\(`name`\\)").containsMatchIn(written), written)
        assertFalse(items.column("price").generated)

        // A column the server hides from `SELECT *` is still a column of the table.
        val secret = items.column("secret")
        assertTrue(secret.nullable)
        assertEquals("int", secret.facts?.typeName)

        assertContains(items.column("slug").defaultExpression.orEmpty(), "left(")
        assertEquals("0.00", items.column("price").defaultExpression)
        assertEquals("current_timestamp(6)", items.column("created").defaultExpression?.lowercase())
        assertEquals("""["new","old"]""", items.column("state").facts?.allowedValues)
        assertEquals(Triple(8, 2, 4L), items.column("price").facts?.run { Triple(precision, scale, byteLength) })

        // MariaDB makes a JSON column a long text with a check of its own: a person sees the check, not a type that is not there.
        val document = items.column("doc")
        if (mariaDb) {
            assertEquals("longtext", document.facts?.typeName)
            assertContains(items.key("doc").definition.orEmpty().lowercase(), "json_valid")
        } else {
            assertEquals("json", document.facts?.typeName)
        }
    }

    @Test
    fun `the types that only some versions have are read for what they are`() {
        val items = connector.read(target(reader())).table("catalog", "items")
        if (mariaDb) {
            assertEquals(Pair("uuid", 16L), items.column("ident").facts?.run { typeName to byteLength })
            assertEquals(Pair("inet6", 16L), items.column("address").facts?.run { typeName to byteLength })
        }
        if (version.vector) {
            assertEquals("vector(3)", items.column("embedding").dataType)
            assertEquals(12L, items.column("embedding").facts?.byteLength, "three dimensions of four bytes")
        }
    }

    @Test
    fun `keys, indexes that are hidden, descending or on an expression, and checks are read`() {
        val items = connector.read(target(reader())).table("catalog", "items")
        assertEquals(KeySnapshot(KeyKind.PRIMARY_KEY, "PRIMARY", listOf("id")), items.key("PRIMARY"))
        assertEquals(KeySnapshot(KeyKind.UNIQUE, "uq_name", listOf("name"), "BTREE (name)"), items.key("uq_name"))
        assertEquals(KeySnapshot(KeyKind.INDEX, "ix_name_desc", listOf("name"), "BTREE (name DESC)"), items.key("ix_name_desc"))
        // Not used by the optimizer, and still an index of the table.
        assertEquals(KeySnapshot(KeyKind.INDEX, "ix_hidden", listOf("price"), "BTREE (price)"), items.key("ix_hidden"))
        if (!mariaDb) {
            val functional = items.key("ix_lower")
            assertEquals(KeyKind.INDEX, functional.kind)
            assertEquals(emptyList(), functional.columns)
            assertContains(functional.definition.orEmpty(), "lower(")
        }

        val check = items.key("ck_price")
        assertEquals(KeyKind.CHECK, check.kind)
        assertEquals(listOf("price"), check.columns)
        assertContains(check.definition.orEmpty(), "`price` >= 0")
    }

    @Test
    fun `foreign keys, across schemas and over several columns, are read, and a view is followed to what it reads`() {
        val schemas = connector.read(target(reader()))
        val team = schemas.table("catalog", "items").references.single()
        assertEquals("fk_team", team.name)
        assertEquals(listOf("region", "team"), team.columns)
        assertEquals("other" to "teams", team.targetSchema to team.targetTable)
        assertEquals(listOf("region", "id"), team.targetColumns)

        val cheap = schemas.table("catalog", "cheap")
        assertEquals(listOf(TableName("catalog", "items"), TableName("other", "teams")), cheap.derivedFrom.sortedBy { it.schema })
        assertEquals(listOf(ColumnSource("catalog", "items", "name", COPY)), cheap.column("label").derivedFrom)
        assertEquals(listOf(ColumnSource("other", "teams", "id", COPY)), cheap.column("team").derivedFrom)
    }

    @Test
    fun `an account that may only reference reads the structure and not what a view reads`() {
        val schemas = connector.read(target(source.createReader()))
        assertEquals(emptyList(), schemas.table("catalog", "cheap").derivedFrom)
        assertEquals(1, schemas.table("catalog", "items").references.size)
    }

    @Test
    fun `a table that is versioned is a table, with the columns the server shows`() {
        val audit = connector.read(target(reader())).table("catalog", "audit")
        assertTrue(audit.columns.map { it.name }.containsAll(listOf("id", "note")), audit.columns.map { it.name }.toString())
        assertNotNull(audit.column("id").facts)
    }

    @Test
    fun `every kind of failure is told as itself`() {
        val reader = reader()
        assertEquals(
            ConnectionProblem.AUTHENTICATION_FAILED,
            failureOf { connector.test(target(reader, password = "wrong")) }.problem,
        )
        assertEquals(ConnectionProblem.DATABASE_NOT_FOUND, failureOf { connector.test(target(reader, database = "nope")) }.problem)
        assertEquals(
            ConnectionProblem.PERMISSION_DENIED,
            failureOf { connector.test(target(source.createReader("PROCESS"))) }.problem,
        )
    }

    @Test
    fun `the password is given away only where allowed, and an account that proves it is not asked for it`() {
        if (mariaDb) {
            assertEquals(2, connector.test(target(reader(), permitted = false)).schemas.size)
            assertEquals(2, connector.test(target(reader(), tls = TlsMode.DISABLED)).schemas.size)
            return
        }
        // MySQL's default plugin has to see the password once. A fresh account each time: after the first full sign-in the server has the
        // proof cached, and an account then signs in without it.
        val withheld = failureOf { connector.test(target(reader(), permitted = false)) }
        assertEquals(ConnectionProblem.PASSWORD_WITHHELD, withheld.problem)
        assertEquals(2, connector.test(target(reader(), permitted = true)).schemas.size)
        val unencrypted = failureOf { connector.test(target(reader(), tls = TlsMode.DISABLED)) }
        assertEquals(ConnectionProblem.TLS_FAILED, unencrypted.problem)
        if (version.nativePlugin) {
            val native = source.createReader("SELECT, SHOW VIEW", plugin = "mysql_native_password")
            assertEquals(2, connector.read(target(native, permitted = false)).size)
            val wrong = failureOf { connector.test(target(native, "no", permitted = false)) }
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, wrong.problem)
        } else {
            // The plugin is gone from the server, and so is the way to make an account that proves its password with it.
            assertFailsWith<java.sql.SQLException> { source.createReader(plugin = "mysql_native_password") }
        }
    }

    @Test
    fun `a certificate that the JVM trusts is checked for the host`() {
        val target = target(reader(), tls = TlsMode.VERIFIED)
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, failureOf { connector.test(target) }.problem)
        source.trusted {
            assertEquals(2, connector.test(target).schemas.size)
            val elsewhere = target(target.username, tls = TlsMode.VERIFIED, host = "127.0.0.1")
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, failureOf { connector.test(elsewhere) }.problem)
        }
    }

    private companion object {
        /** No more than one container is up: the runner goes through the versions one by one. */
        private val servers = OneAtATime<MySqlTestImages.Version, MySqlSource>(
            make = MySqlSource::of,
            prepare = { version, source -> source.execute(*schema(version)) },
            stop = MySqlSource::stop,
        )

        fun serverOf(version: MySqlTestImages.Version): MySqlSource = servers.of(version)

        @AfterClass
        @JvmStatic
        fun stopTheLast() = servers.release()

        private fun schema(version: MySqlTestImages.Version): Array<String> = buildList {
            val mariaDb = version.mariaDb
            add("CREATE DATABASE catalog CHARACTER SET utf8mb4")
            add("CREATE DATABASE other CHARACTER SET utf8mb4")
            add(
                "CREATE TABLE other.teams (id INT NOT NULL, region INT NOT NULL, PRIMARY KEY (region, id)) " +
                    "CHARACTER SET utf8mb4 COMMENT = 'Zespoły'",
            )
            add(ITEMS)
            // Types a version has and another has not.
            if (mariaDb) add("ALTER TABLE catalog.items ADD COLUMN ident UUID, ADD COLUMN address INET6")
            if (version.vector) add("ALTER TABLE catalog.items ADD COLUMN embedding VECTOR(3)")
            add("ALTER TABLE catalog.items ADD UNIQUE KEY uq_name (name), ADD KEY ix_name_desc (name DESC)")
            // The one word differs: MySQL hides an index from the optimizer, MariaDB ignores it.
            add("ALTER TABLE catalog.items ADD KEY ix_hidden (price) ${if (mariaDb) "IGNORED" else "INVISIBLE"}")
            if (!mariaDb) add("ALTER TABLE catalog.items ADD INDEX ix_lower ((lower(name)))")
            add(
                "CREATE TABLE catalog.wide (id INT, day INT) PARTITION BY RANGE (day) " +
                    "(PARTITION p0 VALUES LESS THAN (10), PARTITION p1 VALUES LESS THAN MAXVALUE)",
            )
            if (mariaDb) {
                add("CREATE TABLE catalog.audit (id INT, note VARCHAR(10)) WITH SYSTEM VERSIONING")
                add("CREATE SEQUENCE catalog.numbers")
            } else {
                add("CREATE TABLE catalog.audit (id INT, note VARCHAR(10))")
            }
            add(
                "CREATE VIEW catalog.cheap AS SELECT i.name AS label, t.id AS team FROM catalog.items i " +
                    "JOIN other.teams t ON t.region = i.region AND t.id = i.team WHERE i.price < 10",
            )
        }.toTypedArray()

        /** Three bytes at most: the servers keep comments in utf8mb3 and turn a character of four into `?` themselves. */
        const val COMMENT = "Rzeczy, których szukamy: 日本語, русский"

        @JvmStatic
        @Parameters(name = "{0}")
        fun versions(): List<Array<Any>> {
            // `MYSQL_VERSIONS="8.4,MariaDB 11"`: the versions whose label has one of these words, for a look at one of them.
            val wanted = System.getenv("MYSQL_VERSIONS")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            return MySqlTestImages.VERSIONS.filter { v -> wanted.isEmpty() || wanted.any { it in v.label } }.map { arrayOf(it) }
        }

        val ITEMS = """
            CREATE TABLE catalog.items (
              id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY COMMENT '$COMMENT',
              name VARCHAR(40) NOT NULL COMMENT '名前 / имя',
              price DECIMAL(8,2) NOT NULL DEFAULT 0,
              total DECIMAL(10,2) GENERATED ALWAYS AS (price * 2) VIRTUAL,
              name_upper VARCHAR(40) GENERATED ALWAYS AS (upper(name)) STORED,
              secret INT INVISIBLE,
              doc JSON,
              state ENUM('new', 'old') DEFAULT 'new',
              slug VARCHAR(10) DEFAULT (left(name, 3)),
              created DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6),
              team INT,
              region INT,
              CONSTRAINT ck_price CHECK (price >= 0),
              CONSTRAINT fk_team FOREIGN KEY (region, team) REFERENCES other.teams (region, id) ON DELETE CASCADE
            ) CHARACTER SET utf8mb4 COMMENT = '$COMMENT'""".trimIndent()
    }
}
