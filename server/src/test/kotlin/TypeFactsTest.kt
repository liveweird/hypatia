package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.ReadCounter
import ch.nokillswit.connectors.TypeFacts
import ch.nokillswit.connectors.clickHouseTypeFacts
import ch.nokillswit.connectors.deriveTypeFacts
import ch.nokillswit.connectors.isHostSyntax
import ch.nokillswit.connectors.isNullableClickHouseType
import ch.nokillswit.connectors.jsonTexts
import ch.nokillswit.connectors.numericBytes
import ch.nokillswit.connectors.postgresTypeFacts
import ch.nokillswit.connectors.requireConnectableHost
import ch.nokillswit.connectors.urlHost
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnName
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.TableName
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a column type says about its values (`connectors/TypeFacts.kt`) and the small pure helpers of `connectors/`. */
class TypeFactsTest {
    private fun postgres(type: String) = deriveTypeFacts(DatabaseEngine.POSTGRESQL, type)

    @Test
    fun `fixed size types of SQL engines carry their byte length`() {
        val fixed = mapOf(
            "boolean" to 1L, "smallint" to 2L, "integer" to 4L, "int" to 4L, "bigint" to 8L, "real" to 4L, "double precision" to 8L,
            "date" to 4L, "uuid" to 16L, "money" to 8L, "timestamp without time zone" to 8L, "timestamp with time zone" to 8L,
            "time with time zone" to 12L, "interval" to 16L, "BIGINT" to 8L, "  integer  " to 4L,
        )
        for ((type, bytes) in fixed) {
            assertEquals(TypeFacts(type.trim(), byteLength = bytes), postgres(type), type)
        }
    }

    @Test
    fun `types without a known size keep their name and nothing else`() {
        for (type in listOf("text", "jsonb", "bytea", "geometry(Point,4326)", "integer[]", "custom_enum")) {
            assertEquals(TypeFacts(type), postgres(type), type)
        }
    }

    @Test
    fun `character types read their length and take the widest encoding for the byte length`() {
        assertEquals(TypeFacts("character varying", byteLength = 256, charLength = 64), postgres("character varying(64)"))
        assertEquals(TypeFacts("varchar", byteLength = 40, charLength = 10), postgres("varchar(10)"))
        assertEquals(TypeFacts("char", byteLength = 12, charLength = 3), postgres("char(3)"))
        assertEquals(TypeFacts("nvarchar2", byteLength = 80, charLength = 20), postgres("nvarchar2( 20 )"))
    }

    @Test
    fun `binary and decimal types read their modifiers`() {
        assertEquals(TypeFacts("binary", byteLength = 16), postgres("binary(16)"))
        assertEquals(TypeFacts("varbinary", byteLength = 255), postgres("varbinary(255)"))
        assertEquals(TypeFacts("numeric", byteLength = numericBytes(10), precision = 10, scale = 2), postgres("numeric(10,2)"))
        assertEquals(TypeFacts("decimal", byteLength = numericBytes(5), precision = 5, scale = 0), postgres("decimal(5)"))
        assertEquals(TypeFacts("number", byteLength = numericBytes(8), precision = 8, scale = -2), postgres("number(8, -2)"))
    }

    @Test
    fun `a modifier before a suffix is folded into the name`() {
        assertEquals(TypeFacts("timestamp without time zone", byteLength = 8), postgres("timestamp(3) without time zone"))
        assertEquals(TypeFacts("time with time zone", byteLength = 12), postgres("time(0) with time zone"))
    }

    @Test
    fun `an array only looks parameterised so its sizes say nothing about the value`() {
        assertEquals(TypeFacts("character varying []"), postgres("character varying(64)[]"))
        assertEquals(TypeFacts("bit"), postgres("bit(5)"))
    }

    @Test
    fun `MySQL's types have their own sizes, also in a document`() {
        fun mySql(type: String) = deriveTypeFacts(DatabaseEngine.MYSQL, type)
        val sizes = mapOf(
            "int unsigned" to 4L, "bigint(20)" to 8L, "mediumint" to 3L, "date" to 3L, "datetime" to 5L, "datetime(6)" to 8L,
            "time(3)" to 5L,
            "timestamp" to 4L, "year(4)" to 1L, "bit(9)" to 2L, "longtext" to 4_294_967_295L, "char" to 4L, "varbinary(16)" to 16L,
            "uuid" to 16L, "json" to null, "geometry" to null, "int8" to 8L, "serial" to 8L, "character varying(64)" to 256L,
            "character(10)" to 40L, "nvarchar(64)" to 256L, "national varchar(2)" to 8L, "bit(2147483647)" to 268_435_456L,
        )
        for ((type, bytes) in sizes) assertEquals(bytes, mySql(type).byteLength, type)
        assertEquals("int unsigned", mySql("int(10) unsigned").typeName)
        assertEquals(TypeFacts("decimal", byteLength = 5, precision = 10, scale = 2), mySql("decimal(10,2)"))
        assertEquals(TypeFacts("decimal", byteLength = 5, precision = 10, scale = 0), mySql("decimal"))
        assertEquals(TypeFacts("varchar", byteLength = 40, charLength = 10), mySql("varchar(10)"))
        val enumeration = deriveTypeFacts(DatabaseEngine.MARIADB, """enum('a''b','c\\\\d')""")
        assertEquals(TypeFacts("enum", allowedValues = """["a'b","c\\\\d"]"""), enumeration)
    }

    @Test
    fun `sources of columns past the limit are left out view by view, before they take any memory`() {
        val counter = ReadCounter()
        val many = (1..SchemaLimits.MAX_COLUMN_SOURCES / 10).associateWith { LinkTransformation.COPY }
        fun sources(columns: Int) = counter.columnSources((1..columns).associateWith { many }) { column ->
            ColumnName(TableName("s", "t"), "c$column").takeIf { column > 1 }
        }
        assertEquals(emptyMap(), sources(1_000_000))
        val nine = sources(9)
        assertEquals(setOf(many.size - 1), nine.values.map { it.size }.toSet(), "one was not read")
        assertEquals(emptyMap(), sources(2))
        assertEquals(1, sources(1).size)
    }

    @Test
    fun `an absurdly long type name is cut to 200 characters`() {
        assertEquals(200, postgres("x".repeat(500)).typeName.length)
        assertEquals(200, postgres("x".repeat(500) + "(5)").typeName.length)
    }

    @Test
    fun `numeric storage is two bytes per four digits plus a group and the header`() {
        assertEquals(12, numericBytes(1))
        assertEquals(12, numericBytes(4))
        assertEquals(14, numericBytes(5))
        assertEquals(16, numericBytes(10))
        assertEquals(numericBytes(38), 8 + (10 + 1) * 2L)
    }

    @Test
    fun `ClickHouse spells its sizes differently from SQL`() {
        fun clickHouse(type: String) = deriveTypeFacts(DatabaseEngine.CLICKHOUSE, type)
        // PostgreSQL's int8 is eight bytes; ClickHouse's Int8 is one.
        assertEquals(8L, postgres("int8").byteLength)
        assertEquals(TypeFacts("Int8", byteLength = 1), clickHouse("Int8"))
        val sizes = mapOf(
            "UInt8" to 1L, "Int16" to 2L, "UInt32" to 4L, "Int64" to 8L, "Int128" to 16L, "UInt256" to 32L, "Float32" to 4L,
            "Float64" to 8L, "Date" to 2L, "Date32" to 4L, "DateTime" to 4L, "DateTime64(3, 'UTC')" to 8L, "UUID" to 16L,
            "IPv4" to 4L, "IPv6" to 16L, "Bool" to 1L, "Enum8('a' = 1, 'b' = 2)" to 1L, "Enum16('a' = 1)" to 2L,
        )
        for ((type, bytes) in sizes) {
            assertEquals(bytes, clickHouse(type).byteLength, type)
        }
        assertEquals(TypeFacts("String"), clickHouse("String"))
        assertEquals(TypeFacts("Array"), clickHouse("Array(Int32)"))
        assertEquals(TypeFacts("Decimal"), clickHouse("Decimal"))
    }

    @Test
    fun `ClickHouse wrappers are looked through and its parameters read`() {
        assertEquals(TypeFacts("Int32", byteLength = 4), clickHouseTypeFacts("Nullable(Int32)"))
        assertEquals(TypeFacts("String"), clickHouseTypeFacts("LowCardinality(Nullable(String))"))
        assertEquals(TypeFacts("FixedString", byteLength = 16), clickHouseTypeFacts("FixedString(16)"))
        assertEquals(TypeFacts("Decimal", byteLength = 4, precision = 9, scale = 3), clickHouseTypeFacts("Decimal(9, 3)"))
        assertEquals(TypeFacts("Decimal", byteLength = 8, precision = 10, scale = 0), clickHouseTypeFacts("Decimal(10)"))
        assertEquals(TypeFacts("Decimal", byteLength = 16, precision = 38, scale = 4), clickHouseTypeFacts("Decimal(38,4)"))
        assertEquals(TypeFacts("Decimal", byteLength = 32, precision = 76, scale = 0), clickHouseTypeFacts("Decimal(76, 0)"))
        assertEquals(TypeFacts("Decimal", byteLength = null, precision = 77, scale = 0), clickHouseTypeFacts("Decimal(77, 0)"))
    }

    @Test
    fun `a type that lists its values gives them, quotes and all`() {
        fun values(engine: DatabaseEngine, type: String) =
            deriveTypeFacts(engine, type).allowedValues?.let { Json.decodeFromString<List<String>>(it) }
        val clickHouse = DatabaseEngine.CLICKHOUSE
        assertEquals(listOf("new", "paid"), values(clickHouse, "Enum8('new' = 1, 'paid' = 2)"))
        assertEquals(
            listOf("a'b", "c\\d", "e,f = (1)", "x\ny"),
            values(clickHouse, """Enum16('a\'b' = -1, 'c\\d' = 2, 'e,f = (1)' = 3, 'x\ny' = 4)"""),
        )
        assertEquals(listOf("a"), values(clickHouse, "LowCardinality(Nullable(Enum8('a' = 1)))"))
        assertEquals(listOf("a"), values(clickHouse, "Array(Enum8('a' = 1))"))
        assertEquals(listOf("a"), values(clickHouse, "Array(Array(Nullable(Enum8('a' = 1))))"))
        assertNull(values(clickHouse, "DateTime64(3, 'UTC')"), "a time zone is no value")
        assertNull(values(clickHouse, "Map(String, Enum8('a' = 1))"), "a map is more than its values")

        val other = DatabaseEngine.OTHER
        assertEquals(listOf("new", "it's", "", "a\\b"), values(other, """enum('new','it''s','','a\b')"""))
        assertEquals(TypeFacts("SET", allowedValues = """["a","b"]"""), deriveTypeFacts(other, "SET ('a','b')"))
        assertEquals(listOf("new", "paid"), values(other, "enum('new','paid') COLLATE 'utf8mb4_bin' DEFAULT 'new'"), "only the list")
        assertEquals(listOf("a)", "b"), values(other, "enum('a)','b')"))
        assertNull(values(other, "enum"))
        assertNull(values(other, "enum()"))
        assertNull(values(other, "varchar(20)"))
    }

    @Test
    fun `a long enumeration is cut and says so, and NUL never gets through`() {
        val long = Json.decodeFromString<List<String>>(jsonTexts(List(501) { "v$it" }))
        assertEquals(501, long.size)
        assertEquals(listOf("v499", "…"), long.takeLast(2))
        assertEquals(500, Json.decodeFromString<List<String>>(jsonTexts(List(500) { "v$it" })).size)
        assertEquals("""["ab"]""", jsonTexts(listOf("a\u0000b")))
        assertEquals("""["a"]""", jsonTexts(listOf("a", "a")), "one name for one value")
        val wide = Json.decodeFromString<List<String>>(jsonTexts(List(100) { "$it".padEnd(150, 'x') }))
        assertEquals(67, wide.size, "ten thousand characters and the mark")
        assertEquals("…", wide.last())
        assertEquals("x".repeat(198) + "…", Json.decodeFromString<List<String>>(jsonTexts(listOf("x".repeat(198) + "😀😀"))).single())
        assertEquals(200, Json.decodeFromString<List<String>>(jsonTexts(listOf("x".repeat(300)))).single().length)
    }

    @Test
    fun `only a Nullable ClickHouse type is nullable`() {
        assertTrue(isNullableClickHouseType("Nullable(Int32)"))
        assertTrue(isNullableClickHouseType("LowCardinality(Nullable(String))"))
        assertFalse(isNullableClickHouseType("Int32"))
        assertFalse(isNullableClickHouseType("LowCardinality(String)"))
        assertFalse(isNullableClickHouseType("Array(Nullable(Int32))"))
    }

    @Test
    fun `a PostgreSQL type modifier is decoded per base type`() {
        fun facts(base: String, modifier: Int, fixed: Int = -1, bytesPerChar: Long = 4) =
            postgresTypeFacts("t", base, fixed, modifier, bytesPerChar)
        assertEquals(TypeFacts("t", byteLength = 4), facts("int4", modifier = -1, fixed = 4))
        assertEquals(TypeFacts("t"), facts("varchar", modifier = -1))
        assertEquals(TypeFacts("t", byteLength = 40, charLength = 10), facts("varchar", modifier = 14))
        assertEquals(TypeFacts("t", byteLength = 20, charLength = 5), facts("bpchar", modifier = 9))
        assertEquals(TypeFacts("t", byteLength = 10, charLength = 10), facts("varchar", modifier = 14, bytesPerChar = 1))
        val packed = (10 shl 16 or 2) + 4
        assertEquals(TypeFacts("t", byteLength = numericBytes(10), precision = 10, scale = 2), facts("numeric", packed))
        val negativeScale = (8 shl 16 or (-2 and 0x7ff)) + 4
        assertEquals(TypeFacts("t", byteLength = numericBytes(8), precision = 8, scale = -2), facts("numeric", negativeScale))
        assertEquals(TypeFacts("t", byteLength = 1), facts("bit", modifier = 8))
        assertEquals(TypeFacts("t", byteLength = 3), facts("varbit", modifier = 17))
        assertEquals(TypeFacts("t"), facts("timestamp", modifier = 3))
    }

    @Test
    fun `host syntax admits names and IP literals and nothing that could change a JDBC URL`() {
        for (host in listOf("localhost", "db.example.com", "10.0.0.1", "my_host", "a", "::1", "2001:db8::1", "fe80::1", "DB-1.internal")) {
            assertTrue(isHostSyntax(host), host)
        }
        val invalid = listOf("", " ", "a b", "host/path", "a,b", "host?x=1", "host#x", "-bad", "bad-", "[::1]", "::g", "a:b", "x@y", "h\n")
        for (host in invalid) {
            assertFalse(isHostSyntax(host), "<$host>")
        }
    }

    @Test
    fun `an IPv6 host is bracketed in a URL and an IPv4 one is not`() {
        assertEquals("[::1]", urlHost("::1"))
        assertEquals("db.example.com", urlHost("db.example.com"))
        assertEquals("10.0.0.1", urlHost("10.0.0.1"))
    }

    @Test
    fun `hosts no database has are refused and ordinary private ones are not`() {
        requireConnectableHost("127.0.0.1")
        requireConnectableHost("10.1.2.3")
        for (host in listOf("169.254.169.254", "0.0.0.0", "224.0.0.1", "::", "fe80::1")) {
            val failure = assertFailsWith<ConnectorException>(host) { requireConnectableHost(host) }
            assertEquals(ConnectionProblem.UNREACHABLE, failure.problem, host)
        }
        val unresolvable = assertFailsWith<ConnectorException> { requireConnectableHost("no-such-host.invalid") }
        assertEquals(ConnectionProblem.UNREACHABLE, unresolvable.problem)
        assertEquals("The host name does not resolve", unresolvable.detail)
    }

    @Test
    fun `the read counter refuses the database the moment a limit is passed`() {
        val counter = ReadCounter()
        repeat(3) { counter.count("tables", 3) }
        counter.count("columns", 3)
        val refused = assertFailsWith<ConnectorException> { counter.count("tables", 3) }
        assertEquals(ConnectionProblem.TOO_LARGE, refused.problem)
        assertEquals("More than 3 tables", refused.detail)
    }

    @Test
    fun `a connection target never prints its password`() {
        val target = ConnectionTarget("h", 5432, "d", "u", "s3cret-password", TlsMode.DISABLED, emptyList())
        assertFalse("s3cret-password" in target.toString())
        assertFalse("s3cret-password" in ConnectorException(ConnectionProblem.FAILED).toString())
    }
}
