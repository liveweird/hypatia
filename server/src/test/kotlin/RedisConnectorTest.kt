package ch.nokillswit

import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.ConnectorRead
import ch.nokillswit.connectors.RedisConnector
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.connectors.Unseen
import ch.nokillswit.connectors.readCertificates
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [RedisConnector] against a real Redis 8, with RedisJSON: what it reads of one, and that it keeps no name and no value. */
class RedisConnectorTest {
    private val connector = RedisConnector()
    private val source = RedisSource.PLAIN.shop()

    private fun ConnectorRead.table(schema: String, name: String): TableSnapshot =
        schemas.single { it.name == schema }.tables.single { it.name == name }

    private fun problemOf(block: () -> Unit): ConnectionProblem = assertFailsWith<ConnectorException> { block() }.problem

    @Test
    fun `a connection test returns the version and the logical databases that have keys`() {
        val facts = connector.test(source.target())
        assertTrue(facts.version.startsWith("Redis 8."), facts.version)
        assertEquals(listOf("db0", "db1"), facts.schemas)
        // A database that is named is there, with no keys if it has none.
        assertEquals(listOf("db1", "db9"), connector.test(source.target(schemas = listOf("db1", "db9"))).schemas)
    }

    @Test
    fun `key patterns come with their type, whether they expire and how many keys they have`() {
        val read = connector.import(source.target(schemas = listOf("db0")))
        assertFalse(read.sampled)
        assertEquals(Unseen.KEEP_COLUMNS, read.unseen)
        val db0 = read.schemas.single()
        val facts = db0.tables.associate { it.name to (it.dataType to it.rowEstimate) }
        assertEquals(
            mapOf(
                "user:{id}" to ("hash (ttl: no)" to 30L),
                "session:{uuid}" to ("string (ttl: yes)" to 25L),
                "cart:{id}" to ("list (ttl: no)" to 22L),
                "order:{id}" to ("json (ttl: no)" to 25L),
                "audit:{date}" to ("zset (ttl: no)" to 20L),
                "mixed:{id}" to ("hash+string (ttl: no)" to 22L),
                "byname:{id}" to ("hash (ttl: no)" to 25L),
                "{email}" to ("string (ttl: no)" to 1L),
                "{x}-{x}-{x}:{x}-{x}" to ("string (ttl: no)" to 1L),
                "{x}:{x}" to ("hash+stream (ttl: no)" to 3L),
            ),
            facts,
        )
        assertTrue(db0.tables.all { it.type == TableType.KEY_PATTERN })
        assertEquals(listOf("lock:{id}"), connector.import(source.target(schemas = listOf("db1"))).schemas.single().tables.map { it.name })
    }

    @Test
    fun `the fields of hashes and the keys of documents are the columns, and only those the sampled keys share`() {
        val read = connector.import(source.target(schemas = listOf("db0")))
        fun columns(pattern: String) = read.table("db0", pattern).columns.map { it.name to it.dataType }
        // A field with an address in it is one placeholder: `login-jan.kowalski1@example.com` is `{email}`.
        assertEquals(
            setOf("name" to "string", "email" to "string", "age" to "string", "{email}" to "string"),
            columns("user:{id}").toSet(),
        )
        assertEquals(setOf("id" to "json", "customer" to "json", "total" to "json"), columns("order:{id}").toSet())
        // Fifteen of its keys are hashes: fewer than the twenty that have to share a field.
        assertEquals(emptyList(), columns("mixed:{id}"))
        // Each key has a field of its own: none is shared, none is kept.
        assertEquals(emptyList(), columns("byname:{id}"))
        // Nothing of a list, a string, a sorted set or a stream is opened. Two teams that have a field of one person's name
        // (`team:alpha`, `team:beta`) are a pattern of two keys: it has no columns, whatever its fields are.
        for (pattern in listOf("cart:{id}", "session:{uuid}", "audit:{date}", "{x}:{x}", "{email}")) {
            assertEquals(emptyList(), columns(pattern), pattern)
        }
    }

    @Test
    fun `no name of a key, no field of a few keys and no value is in what was read`() {
        val read = connector.import(source.target())
        val everything = read.schemas.toString() + read.schemas.flatMap { s -> s.tables.map { it.dataType } }
        for (word in RedisSource.FORBIDDEN) assertFalse(word in everything.lowercase(), "$word in $everything")
        assertFalse("@" in everything, everything)
    }

    @Test
    fun `an account with only the commands that are documented imports`() {
        source.user("hypatia", RedisSource.READER_RULES)
        // What keeps values out is that Hypatia never asks for one, and not this account: it may send `HRANDFIELD key -5 WITHVALUES`.
        // It cannot `GET`, which is what the documented list takes away; `%R~*` (read access to keys) would take away writes as well.
        val get = source.cli("--user", "hypatia", "--pass", RedisSource.READER_PASSWORD, "--no-auth-warning", "GET", "mixed:20")
        assertTrue("NOPERM" in get, get)
        val read = connector.import(source.target(username = "hypatia", password = RedisSource.READER_PASSWORD))
        assertEquals(11, read.schemas.sumOf { it.tables.size })
        assertFalse(read.sampled)
    }

    @Test
    fun `an account that lacks a command that is needed is a missing grant`() {
        source.user("no-scan", "~* resetchannels -@all +type +pttl +hrandfield +json.objkeys +info +select")
        val target = source.target(username = "no-scan", password = RedisSource.READER_PASSWORD)
        assertEquals(ConnectionProblem.PERMISSION_DENIED, problemOf { connector.import(target) })
        source.user("no-info", "~* resetchannels -@all +scan +type +pttl +hrandfield +json.objkeys +select")
        assertEquals(
            ConnectionProblem.PERMISSION_DENIED,
            problemOf { connector.test(source.target(username = "no-info", password = RedisSource.READER_PASSWORD)) },
        )
    }

    @Test
    fun `a wrong password, or an account that is not there, is a failure to sign in`() {
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(source.target(password = "not-it")) })
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(source.target(username = "nobody")) })
    }

    @Test
    fun `an import that scans less than there is says so, scales its numbers and sees no database it did not reach`() {
        val read = connector.import(source.target(scanMaxKeys = 60))
        assertTrue(read.sampled)
        assertEquals(Unseen.KEEP_ALL, read.unseen)
        val db0 = read.schemas.single { it.name == "db0" }
        assertTrue(db0.tables.isNotEmpty())
        // What was seen stands for the whole of the database: the estimates add up to about its keys.
        assertTrue(abs(db0.tables.sumOf { it.rowEstimate ?: 0 } - DB0_KEYS) <= db0.tables.size, "${db0.tables.map { it.rowEstimate }}")
        // The second database was not reached, and is named all the same: nothing in it is taken for gone.
        assertEquals(emptyList(), read.schemas.single { it.name == "db1" }.tables)
    }

    @Test
    fun `an import that scans every key says it did not stop`() {
        val read = connector.import(source.target(scanMaxKeys = DB0_KEYS + 20))
        assertFalse(read.sampled)
        assertEquals(Unseen.KEEP_COLUMNS, read.unseen)
    }

    @Test
    fun `keys of a pattern that most scanned keys share are told from keys of one`() {
        val own = RedisSource.own()
        own.script(
            "for i = 1, 19 do redis.call('SET', 'almost:' .. i, 'v') end for i = 1, 20 do redis.call('SET', 'enough:' .. i, 'v') end",
        )
        val names = connector.import(own.target()).schemas.single().tables.map { it.name }.toSet()
        assertEquals(setOf("enough:{id}", "{x}:{id}"), names)
    }

    @Test
    fun `a Redis with TLS is read by a connection that checks the certificate, once it is told whom to trust`() {
        val tls = RedisSource.TLS
        tls.script("for i = 1, 3 do redis.call('SET', 'k:' .. i, 'v') end")
        val unknown = tls.target(host = "localhost", permitted = false)
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, problemOf { connector.test(unknown) })
        val trusted = tls.target(host = "localhost", permitted = false, trusted = readCertificates(tls.authorityPem))
        assertTrue(connector.test(trusted).version.startsWith("Redis 8."))
        assertEquals("{x}:{id}", connector.import(trusted).schemas.single().tables.single().name)
        // Without checking, with the administrator's word, it goes on too.
        assertTrue(connector.test(tls.target(host = "localhost", tls = TlsMode.REQUIRED)).schemas.isNotEmpty())
        // A certificate for another name than the one connected to is refused.
        val byAddress = tls.target(host = "127.0.0.1", permitted = false, trusted = readCertificates(tls.authorityPem))
        assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, problemOf { connector.test(byAddress) })
    }

    private companion object {
        /** Keys of db0 in the fixture. */
        const val DB0_KEYS = 30 + 25 + 22 + 25 + 20 + 22 + 25 + 5
    }
}
