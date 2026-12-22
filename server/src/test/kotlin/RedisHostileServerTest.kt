package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.RedisConnector
import ch.nokillswit.connectors.Unseen
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [RedisConnector] against servers that answer as no Redis would: they get no password they may not have, and not much of the heap. */
class RedisHostileServerTest {
    private val connector = RedisConnector()

    private fun refused(problem: ConnectionProblem, maxSent: Long? = null, answer: FakeRedisServer.(List<String>) -> ByteArray?) =
        FakeRedisServer(answer = answer).use { server ->
            val failure = assertFailsWith<ConnectorException> { connector.import(server.target()) }
            assertEquals(problem, failure.problem, "${failure.cause}")
            if (maxSent != null) assertTrue(server.sentBytes < maxSent, "the server could send ${server.sentBytes} bytes")
            failure
        }

    private fun List<String>.command() = first().uppercase()

    @Test
    fun `a server that behaves is tested and read`() = FakeRedisServer().use { server ->
        val facts = connector.test(server.target())
        assertEquals("Redis 7.2.4" to listOf("db0"), facts.version to facts.schemas)
        val read = connector.import(server.target())
        assertFalse(read.sampled)
        assertEquals(Unseen.KEEP_COLUMNS, read.unseen)
        val table = read.schemas.single().tables.single()
        assertEquals("{x}:{id}", table.name)
        assertEquals("string (ttl: no)", table.dataType)
        assertEquals(3L, table.rowEstimate)
        // Only what the import needs was sent.
        val sent = server.received.map { it.command() }.toSet()
        assertEquals(setOf("AUTH", "INFO", "SELECT", "SCAN", "TYPE", "PTTL"), sent)
    }

    /** A server with [keys] under [prefix], each of the type [type] that [typeOf] gives, expiring where [expires] says. */
    private fun keysOf(
        count: Int,
        typeOf: (Int) -> String = { "hash" },
        expires: (Int) -> Boolean = { false },
        fields: (String) -> ByteArray = { Reply.array(Reply.bulk("a"), Reply.bulk("b")) },
    ): FakeRedisServer.(List<String>) -> ByteArray? = { command ->
        val number = command.getOrNull(1)?.substringAfter(':')?.toIntOrNull() ?: 0
        when (command.command()) {
            "INFO" -> if (command.getOrNull(1) == "keyspace") Reply.bulk("db0:keys=$count,expires=0\r\n") else null
            "SCAN" -> Reply.array(Reply.bulk("0"), Reply.array(*Array(count) { Reply.bulk("k:${it + 1}") }))
            "TYPE" -> Reply.simple(typeOf(number))
            "PTTL" -> Reply.number(if (expires(number)) 1_000 else -1)
            "HRANDFIELD", "JSON.OBJKEYS" -> fields(command[1])
            else -> null
        }
    }

    @Test
    fun `what is said of the type and of the expiry does not flip with a few keys`() {
        fun described(answer: FakeRedisServer.(List<String>) -> ByteArray?) =
            FakeRedisServer(answer = answer).use { connector.import(it.target()).schemas.single().tables.single().dataType }
        // One key in thirty of another type is not a type of the pattern; one in five is.
        assertEquals("hash (ttl: no)", described(keysOf(30, typeOf = { if (it == 7) "string" else "hash" })))
        assertEquals("hash+string (ttl: no)", described(keysOf(30, typeOf = { if (it % 5 == 0) "string" else "hash" })))
        // Expiry: yes from 9 keys in 10, no up to 1 in 10, mixed between.
        assertEquals("hash (ttl: yes)", described(keysOf(30, expires = { it != 4 })))
        assertEquals("hash (ttl: no)", described(keysOf(30, expires = { it <= 3 })))
        assertEquals("hash (ttl: mixed)", described(keysOf(30, expires = { it <= 10 })))
    }

    @Test
    fun `columns need twenty keys of the pattern and twenty sampled keys that share the field`() {
        fun columns(count: Int, fields: (String) -> ByteArray = { Reply.array(Reply.bulk("a"), Reply.bulk("b")) }) =
            FakeRedisServer(answer = keysOf(count, fields = fields)).use { server ->
                val table = connector.import(server.target()).schemas.single().tables.single()
                table.columns.map { it.name } to server.received.count { it.command() == "HRANDFIELD" }
            }
        assertEquals(listOf("a", "b") to 25, columns(40), "25 keys are sampled, and every one of them has the fields")
        assertEquals(emptyList<String>() to 0, columns(MIN_KEYS - 1), "fewer keys than that: the fields are not asked for at all")
        assertEquals(listOf("a", "b") to MIN_KEYS, columns(MIN_KEYS))
        // A field that only some have: named by the key, never by two teams.
        val ownField = columns(40) { key ->
            val number = key.substringAfter(':').toInt()
            Reply.array(Reply.bulk("shared"), Reply.bulk("own${'a' + number / 26 % 26}${'a' + number % 26}"))
        }
        assertEquals(listOf("shared"), ownField.first)
        // `HRANDFIELD` is asked without `WITHVALUES`, and for as many names as a pattern may have columns.
        FakeRedisServer(answer = keysOf(30)).use { server ->
            connector.import(server.target())
            assertTrue(server.received.filter { it.command() == "HRANDFIELD" }.all { it.size == 3 && it[2] == "200" })
        }
    }

    @Test
    fun `a Redis that does not know HRANDFIELD, or a document with more keys than it may, is read without columns`() {
        FakeRedisServer(answer = keysOf(30, fields = { Reply.failure("ERR unknown command 'HRANDFIELD'") })).use { server ->
            assertEquals(emptyList(), connector.import(server.target()).schemas.single().tables.single().columns)
        }
        val huge = Reply.array(*Array(5_000) { Reply.bulk("key$it") })
        FakeRedisServer(answer = keysOf(30, typeOf = { "ReJSON-RL" }, fields = { huge })).use { server ->
            val read = connector.import(server.target())
            assertEquals(emptyList(), read.schemas.single().tables.single().columns)
            assertFalse(read.sampled, "fields that were not read are no sample of the keys")
        }
    }

    @Test
    fun `a database that is named and has no keys is there with no tables, and so is db0 of a Redis with none`() {
        val empty: FakeRedisServer.(List<String>) -> ByteArray? = { command ->
            if (command.command() == "INFO" && command.getOrNull(1) == "keyspace") Reply.bulk("# Keyspace\r\n") else null
        }
        FakeRedisServer(answer = empty).use { server ->
            val read = connector.import(server.target())
            assertEquals(listOf("db0"), read.schemas.map { it.name })
            assertEquals(emptyList(), read.schemas.single().tables)
            assertFalse(read.sampled)
            assertEquals(listOf("db0"), connector.test(server.target()).schemas)
            val named = connector.import(server.target(schemas = listOf("db9", "db2")))
            assertEquals(listOf("db2", "db9"), named.schemas.map { it.name })
            // Nothing is selected: an index that is out of range is refused by `SELECT`.
            assertTrue(server.received.none { it.command() == "SELECT" })
        }
    }

    /** A database of [dbKeys] keys whose scan has more to give: `SCAN` hands over ten keys and a cursor that is not 0. */
    private fun unfinished(dbKeys: Int): FakeRedisServer.(List<String>) -> ByteArray? = { command ->
        when (command.command()) {
            "INFO" -> if (command.getOrNull(1) == "keyspace") Reply.bulk("db0:keys=$dbKeys,expires=0\r\n") else null
            "SCAN" -> Reply.array(Reply.bulk("7"), Reply.array(*Array(10) { Reply.bulk("k:${it + 1}") }))
            else -> null
        }
    }

    @Test
    fun `a word the catalog has stays literal on a scan that stopped, where its count scaled to the database reaches twenty`() {
        val known = mapOf("db0" to setOf("k:{id}"))
        fun tableOf(dbKeys: Int, known: Map<String, Set<String>>) = FakeRedisServer(answer = unfinished(dbKeys)).use { server ->
            val read = connector.import(server.target(scanMaxKeys = 5, known = known))
            assertTrue(read.sampled)
            read.schemas.single().tables.single().name
        }
        // Five keys of a hundred: a count of a hundred. Of ten: ten.
        assertEquals("k:{id}", tableOf(100, known))
        assertEquals("{x}:{id}", tableOf(100, emptyMap()))
        assertEquals("{x}:{id}", tableOf(10, known))
    }

    @Test
    fun `a scan that saw every key does not look at what the catalog has, so that it cannot tell whether a name is there`() =
        FakeRedisServer(answer = keysOf(5)).use { server ->
            assertEquals("{x}:{id}", connector.import(server.target()).schemas.single().tables.single().name)
            val known = mapOf("db0" to setOf("k:{id}"))
            val read = connector.import(server.target(known = known))
            assertFalse(read.sampled)
            assertEquals("{x}:{id}", read.schemas.single().tables.single().name)
        }

    @Test
    fun `a key that is no text is counted once however many times SCAN says it, and names that are too heavy are a sample`() {
        val twice = FakeRedisServer { command ->
            if (command.command() == "SCAN") {
                Reply.array(Reply.bulk("0"), Reply.array(Reply.bulk(byteArrayOf(-1, -2, 65)), Reply.bulk(byteArrayOf(-1, -2, 65))))
            } else {
                null
            }
        }
        twice.use { assertEquals(1L, connector.import(it.target()).schemas.single().tables.single().rowEstimate) }
        // Names of 4,000 bytes without end: the scan stops at what they may weigh, and is no `TOO_LARGE`.
        var next = 0
        FakeRedisServer { command ->
            if (command.command() == "SCAN") {
                Reply.array(Reply.bulk("7"), Reply.array(*Array(500) { Reply.bulk("w".repeat(4_000) + next++) }))
            } else {
                null
            }
        }.use { server ->
            val read = connector.import(server.target())
            assertTrue(read.sampled)
            assertTrue(read.schemas.single().tables.sumOf { it.rowEstimate ?: 0 } < 7_000)
            assertTrue(server.sentBytes < 40L * MEBIBYTE, "${server.sentBytes}")
        }
    }

    @Test
    fun `an error as long as the server likes still has its code`() {
        refused(ConnectionProblem.AUTHENTICATION_FAILED) { "-WRONGPASS ${"x".repeat(100_000)}\r\n".toByteArray() }
        refused(ConnectionProblem.PERMISSION_DENIED) { command ->
            if (command.command() == "SCAN") "-NOPERM ${"y".repeat(100_000)}\r\n".toByteArray() else null
        }
    }

    @Test
    fun `an answer that is not RESP2 is no answer`() {
        for (garbage in listOf("HTTP/1.1 200 OK\r\n", "%1\r\n+a\r\n+b\r\n", "_\r\n", ",1.5\r\n", "~1\r\n+a\r\n", ">1\r\n+a\r\n", "\r\n")) {
            refused(ConnectionProblem.FAILED) { garbage.toByteArray() }
        }
    }

    @Test
    fun `numbers and lengths that no Redis writes are refused`() {
        val impossible = listOf(
            "\$99999999999\r\n", "\$-5\r\n", "\$x\r\n", "*-3\r\n", "*5001\r\n", ":12ab\r\n", ":99999999999999999999999\r\n",
        )
        for (garbage in impossible) {
            refused(ConnectionProblem.FAILED) { garbage.toByteArray() }
        }
    }

    @Test
    fun `a bulk text that is not ended, or a line that is too long, is refused`() {
        refused(ConnectionProblem.FAILED) { "\$3\r\nabcXX".toByteArray() }
        refused(ConnectionProblem.FAILED) { ("+" + "a".repeat(10_000) + "\r\n").toByteArray() }
        refused(ConnectionProblem.FAILED) { "+OK\rX".toByteArray() }
    }

    @Test
    fun `a reply nested deeper than any Redis nests it is refused`() {
        refused(ConnectionProblem.FAILED) { command ->
            if (command.command() == "SCAN") "*1\r\n".repeat(50).toByteArray() + Reply.simple("x") else null
        }
    }

    @Test
    fun `a reply with more values than a reply may hold is refused`() {
        refused(ConnectionProblem.FAILED) { command ->
            if (command.command() == "SCAN") {
                Reply.array(Reply.bulk("0"), Reply.array(*Array(5_000) { Reply.array(Reply.array()) }))
            } else {
                null
            }
        }
    }

    @Test
    fun `a text that never ends stops at what a connection test may read`() {
        FakeRedisServer { command ->
            if (command.command() == "INFO") {
                write("\$100000000\r\n".toByteArray())
                while (true) write(ByteArray(64 * 1024))
            }
            null
        }.use { server ->
            val failure = assertFailsWith<ConnectorException> { connector.test(server.target()) }
            assertEquals(ConnectionProblem.TOO_LARGE, failure.problem)
            assertTrue(server.sentBytes < 32L * 1024 * 1024, "${server.sentBytes}")
        }
    }

    @Test
    fun `a scan that never ends stops at the limit of keys and says it did not see everything`() {
        var next = 0
        FakeRedisServer { command ->
            if (command.command() == "SCAN") {
                Reply.array(Reply.bulk("7"), Reply.array(*Array(500) { Reply.bulk("k:${next++}:$it") }))
            } else {
                null
            }
        }.use { server ->
            val read = connector.import(server.target(scanMaxKeys = 1_200))
            assertTrue(read.sampled)
            assertEquals(Unseen.KEEP_ALL, read.unseen)
            assertEquals(1_200L, read.schemas.single().tables.sumOf { it.rowEstimate ?: 0 })
            assertTrue(server.sentBytes < MEBIBYTE * 8, "${server.sentBytes}")
        }
    }

    @Test
    fun `a scan that is slow stops at the time it may take`() {
        var next = 0
        FakeRedisServer { command ->
            if (command.command() == "SCAN") {
                Thread.sleep(400)
                Reply.array(Reply.bulk("7"), Reply.array(Reply.bulk("k:${next++}")))
            } else {
                null
            }
        }.use { server ->
            val started = System.nanoTime()
            val read = connector.import(server.target(scanMaxSeconds = 1))
            assertTrue(read.sampled)
            assertEquals(Unseen.KEEP_ALL, read.unseen)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 20_000)
        }
    }

    @Test
    fun `a key that is too long to read, or no text, is counted and never read`() = FakeRedisServer { command ->
        if (command.command() == "SCAN") {
            val keys = arrayOf(Reply.bulk("x".repeat(200_000)), Reply.bulk(byteArrayOf(-1, -2, 65)), Reply.bulk("ok"))
            Reply.array(Reply.bulk("0"), Reply.array(*keys))
        } else {
            null
        }
    }.use { server ->
        val read = connector.import(server.target())
        assertEquals(setOf("{x}"), read.schemas.single().tables.map { it.name }.toSet())
        assertEquals(3L, read.schemas.single().tables.single().rowEstimate)
        // The key of 200,000 characters was not asked about, the one that is no text was, with the bytes it has.
        assertEquals(2, server.received.count { it.command() == "TYPE" })
    }

    @Test
    fun `what a server writes in an error is kept nowhere`() {
        val secret = "jan.kowalski@example.com value=s3cret"
        val failure = refused(ConnectionProblem.FAILED) { command ->
            if (command.command() == "SCAN") Reply.failure("ERR unknown key $secret") else null
        }
        val everything = generateSequence<Throwable>(failure) { it.cause }
            .joinToString { "${it.message} ${(it as? ConnectorException)?.detail}" }
        assertFalse("kowalski" in everything || "s3cret" in everything, everything)
    }

    @Test
    fun `refusals are told by their code`() {
        refused(ConnectionProblem.AUTHENTICATION_FAILED) { Reply.failure("WRONGPASS bad") }
        // A plain error to the sign-in is told by one PING: a server with no password takes it, one that wants a password (Redis 5
        // answers a wrong password with "ERR invalid password") does not.
        refused(ConnectionProblem.PASSWORD_NOT_SET) { command ->
            if (command.command() == "AUTH") Reply.failure("ERR AUTH <password> called without any password configured") else null
        }
        refused(ConnectionProblem.AUTHENTICATION_FAILED) { command ->
            when (command.command()) {
                "AUTH" -> Reply.failure("ERR invalid password")
                "PING" -> Reply.failure("NOAUTH Authentication required.")
                else -> null
            }
        }
        // Whatever else the server does after the plain error is no Redis.
        refused(ConnectionProblem.FAILED) { command ->
            when (command.command()) {
                "AUTH" -> Reply.failure("ERR invalid password")
                "PING" -> Reply.bulk("what is this")
                else -> null
            }
        }
        refused(ConnectionProblem.PERMISSION_DENIED) { command ->
            if (command.command() == "SCAN") Reply.failure("NOPERM User x has no permissions to run the 'scan' command") else null
        }
        refused(ConnectionProblem.PERMISSION_DENIED) { command ->
            if (command.command() == "TYPE") Reply.failure("NOPERM no") else null
        }
        refused(ConnectionProblem.FAILED) { command ->
            if (command.command() == "INFO") Reply.failure("LOADING Redis is loading") else null
        }
    }

    @Test
    fun `a Redis Cluster or Sentinel is said not to be supported`() {
        for (mode in listOf("cluster", "sentinel")) {
            val failure = refused(ConnectionProblem.FAILED) { command ->
                if (command.command() == "INFO" && command.getOrNull(1) == "server") {
                    Reply.bulk("redis_version:7.2.4\r\nredis_mode:$mode\r\n")
                } else {
                    null
                }
            }
            assertContains(failure.detail.orEmpty(), "Cluster")
        }
    }

    @Test
    fun `a server that is no Redis at all is told as such`() {
        refused(ConnectionProblem.FAILED) { command -> if (command.command() == "INFO") Reply.bulk("nothing useful") else null }
        refused(ConnectionProblem.FAILED) { command -> if (command.command() == "INFO") Reply.number(5) else null }
    }

    @Test
    fun `the password goes only where it may, and an administrator's word is the one thing that lets it go to an unchecked server`() {
        FakeRedisServer().use { server ->
            for (tls in listOf(TlsMode.DISABLED, TlsMode.REQUIRED)) {
                val failure = assertFailsWith<ConnectorException> { connector.test(server.target(tls = tls, permitted = false)) }
                assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failure.problem)
            }
            assertEquals(0, server.connections, "nobody was called")
            assertTrue(server.received.isEmpty())
        }
        // The canary: with the word it is sent, so that the test above can tell a leak when there is one.
        FakeRedisServer().use { server ->
            connector.test(server.target(permitted = true))
            assertContains(server.received.first(), FakeRedisServer.PASSWORD)
        }
    }

    @Test
    fun `an account other than the default is signed in with its name, and the default with the password alone`() {
        FakeRedisServer().use { server ->
            connector.test(server.target(username = "hypatia"))
            assertEquals(listOf("AUTH", "hypatia", FakeRedisServer.PASSWORD), server.received.first())
        }
        FakeRedisServer().use { server ->
            connector.test(server.target(username = "default"))
            assertEquals(listOf("AUTH", FakeRedisServer.PASSWORD), server.received.first())
        }
    }

    @Test
    fun `a connection with no password sends none and asks for none, and is never held back for it`() {
        // Not by TLS and not by the word: there is nothing secret to hand over, so the server is called.
        for (tls in listOf(TlsMode.DISABLED, TlsMode.REQUIRED)) {
            FakeRedisServer(if (tls == TlsMode.REQUIRED) FakeRedisServer.ownCertificate else null).use { server ->
                val target = server.target(tls = tls, permitted = false, password = "")
                assertEquals("Redis 7.2.4", connector.test(target).version)
                assertEquals(listOf("PING"), server.received.first())
                assertTrue(server.received.none { it.command() == "AUTH" })
                assertFalse(connector.import(target).sampled)
            }
        }
        // An account other than the default is signed in with an empty password, which a user that has none takes.
        FakeRedisServer().use { server ->
            connector.test(server.target(username = "hypatia", password = "", permitted = false))
            assertEquals(listOf("AUTH", "hypatia", ""), server.received.first())
        }
    }

    @Test
    fun `a server that wants a password that was not given, or is no Redis, is told as such`() {
        fun failureOf(answer: FakeRedisServer.(List<String>) -> ByteArray?) = FakeRedisServer(answer = answer).use { server ->
            assertFailsWith<ConnectorException> { connector.test(server.target(password = "")) }.problem
        }
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, failureOf { Reply.failure("NOAUTH Authentication required.") })
        // The word and its text are the server's: only the code is read.
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, failureOf { Reply.failure("NOAUTH ${"x".repeat(10_000)}") })
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, failureOf { Reply.failure("WRONGPASS invalid") })
        assertEquals(ConnectionProblem.FAILED, failureOf { Reply.simple("ANYTHING") })
        assertEquals(ConnectionProblem.FAILED, failureOf { Reply.number(1) })
        assertEquals(ConnectionProblem.FAILED, failureOf { Reply.failure("ERR whatever") })
        // An account that may not PING is judged by what it is asked for next, not turned away for it.
        FakeRedisServer(answer = { if (it.command() == "PING") Reply.failure("NOPERM no ping") else null }).use { server ->
            assertEquals("Redis 7.2.4", connector.test(server.target(password = "")).version)
        }
    }

    @Test
    fun `a server whose certificate is not vouched for never gets the password, and a refusal says what is wrong with it`() {
        val own = FakeRedisServer.ownCertificate
        FakeRedisServer(certificate = own).use { server ->
            val problem = assertFailsWith<ConnectorException> { connector.test(server.target(tls = TlsMode.VERIFIED, permitted = false)) }
            assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, problem.problem)
            assertTrue(server.received.isEmpty(), "nothing was sent")
        }
        val other = TestCertificates.server("elsewhere.example")
        FakeRedisServer(certificate = other).use { server ->
            val target = server.target(tls = TlsMode.VERIFIED, permitted = false, trusted = listOf(other.certificate))
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, assertFailsWith<ConnectorException> { connector.test(target) }.problem)
            assertTrue(server.received.isEmpty())
        }
        val expired = TestCertificates.server("127.0.0.1", dates = TestCertificates.expired())
        FakeRedisServer(certificate = expired).use { server ->
            val target = server.target(tls = TlsMode.VERIFIED, permitted = false, trusted = listOf(expired.certificate))
            assertEquals(ConnectionProblem.CERTIFICATE_EXPIRED, assertFailsWith<ConnectorException> { connector.test(target) }.problem)
            assertTrue(server.received.isEmpty())
        }
    }

    @Test
    fun `a certificate that was given vouches, and the password is then sent without any word`() {
        val own = FakeRedisServer.ownCertificate
        FakeRedisServer(certificate = own).use { server ->
            val target = server.target(tls = TlsMode.VERIFIED, permitted = false, trusted = listOf(own.certificate))
            assertEquals("Redis 7.2.4", connector.test(target).version)
            assertTrue(server.encrypted)
            assertContains(server.received.first(), FakeRedisServer.PASSWORD)
        }
    }

    @Test
    fun `an encrypted connection without a check goes on with any certificate, and says so only with the word`() {
        FakeRedisServer(certificate = FakeRedisServer.ownCertificate).use { server ->
            assertEquals("Redis 7.2.4", connector.test(server.target(tls = TlsMode.REQUIRED, permitted = true)).version)
            assertTrue(server.encrypted)
        }
    }

    @Test
    fun `a server that does not speak TLS is a failure of TLS and gets nothing`() = FakeRedisServer().use { server ->
        val failure = assertFailsWith<ConnectorException> { connector.test(server.target(tls = TlsMode.REQUIRED, permitted = true)) }
        assertEquals(ConnectionProblem.TLS_FAILED, failure.problem)
        assertTrue(server.received.none { FakeRedisServer.PASSWORD in it })
    }

    @Test
    fun `a host that is nobody's, or an address no database has, is refused before anything is sent`() {
        val failure = assertFailsWith<ConnectorException> { connector.test(target("169.254.169.254")) }
        assertEquals(ConnectionProblem.UNREACHABLE, failure.problem)
        assertNull(failure.cause)
    }

    private fun target(host: String) = ConnectionTarget(host, 6379, "0", "default", "pw", TlsMode.DISABLED, emptyList(), true)

    private companion object {
        const val MIN_KEYS = 20
        const val MEBIBYTE = 1024L * 1024
    }
}
