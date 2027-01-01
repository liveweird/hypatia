package ch.nokillswit

import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceService
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieRefresh
import ch.nokillswit.toadie.ToadieRelationEnd
import ch.nokillswit.toadie.ToadieSink
import ch.nokillswit.toadie.ToadieSource
import ch.nokillswit.toadie.toadieFailure
import ch.nokillswit.toadie.toadieSourceDigest
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import java.sql.Connection
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig

private const val ADDRESS = "https://toadie.example"
private const val INTERVAL_SECONDS = 300
private const val INTERVAL = INTERVAL_SECONDS * 1_000L
private val PATIENT = 15.minutes.inWholeMilliseconds
private val REVISION_HOLD = ToadieProblem.REVISION_WENT_BACK
private const val ENTITIES = "toadie_entities"
private const val REFERENCES = "asset_toadie_references"
private val SOURCE_HOLD = ToadieProblem.SOURCE_IS_ANOTHER

/**
 * The copy has one status row and a publish reaches every reference there is, so these tests have a database of their own. Its
 * statements are cancelled after 30 s, as production's are.
 */
private object CopyDatabase {
    private val name = "toadie_refresh_${UUID.randomUUID().toString().replace("-", "").take(10)}"
    val jdbcUrl: String by lazy {
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        Flyway.configure().dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration").load().migrate()
        url
    }
    val database: R2dbcDatabase by lazy {
        jdbcUrl
        val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl.replace("/hypatia_test", "/$name")).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        R2dbcDatabase.connect(
            connectionFactory = ConnectionFactories.get(options),
            databaseConfig = R2dbcDatabaseConfig.Builder().apply {
                connectionFactoryOptions = options
                defaultMaxAttempts = 1
                defaultQueryTimeout = 30
            },
        )
    }

    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)
}

/** A Toadie held in memory. */
private class InMemoryToadie(var revision: Long = 1, var entities: List<ToadieEntity> = emptyList()) : ToadieSource {
    var pageSize = 100
    var probeFailure: ToadieProblem? = null
    var readFailure: ToadieProblem? = null

    /** What a reading says its revision is, where that is not what the probe said. */
    var readRevision: Long? = null

    /** Handed over first and then forgotten, as by a Toadie that changed under the reading. */
    var forgotten = emptyList<ToadieEntity>()
    var beforeReturn: suspend () -> Unit = {}
    var probes = 0
    var reads = 0

    override suspend fun revision(): Long {
        probes++
        probeFailure?.let { toadieFailure(it) }
        return revision
    }

    override suspend fun read(sink: ToadieSink): ToadieReading {
        reads++
        if (forgotten.isNotEmpty()) {
            sink.accept(forgotten)
            sink.forget()
        }
        entities.chunked(pageSize).forEach { sink.accept(it) }
        beforeReturn()
        readFailure?.let { toadieFailure(it) }
        return ToadieReading(readRevision ?: revision, entities.size, entities.sumOf { it.relations.size }, 0)
    }
}

private fun entity(
    id: Int,
    identifier: String,
    blueprint: String = "service",
    title: String = "The $identifier",
    teams: List<String> = emptyList(),
    relations: List<ToadieRelationEnd> = emptyList(),
) = ToadieEntity(id.toUInt(), blueprint, identifier, title, teams, relations)

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

private fun uses(identifier: String, blueprint: String = "service", relation: String = "uses") =
    ToadieRelationEnd(relation, blueprint, identifier)

/** Claiming, staging, publishing and reporting a reading of Toadie, against an in-memory [ToadieSource]. */
class ToadieRefreshTest {
    private var clock = 1_000_000L
    private val toadie = InMemoryToadie()

    private fun refresher(source: ToadieSource = toadie, address: String = ADDRESS) =
        ToadieRefresh(CopyDatabase.database, source, address, INTERVAL_SECONDS, connectionRevision = 0) { clock }

    private val refresh = refresher()

    @BeforeTest
    fun emptyCopy() {
        sql(
            "TRUNCATE toadie_entities, toadie_entity_teams, toadie_relations, toadie_staged_entities, toadie_staged_relations, " +
                "asset_toadie_references",
            "UPDATE toadie_status SET last_success_at = NULL, last_attempt_at = NULL, problem = NULL, revision = NULL, " +
                "source_address_sha256 = NULL, entity_count = 0, claimed_until = NULL, next_reading_at = 0, held_back = NULL, " +
                "revision_hold_covered = FALSE",
            "UPDATE toadie_connection SET base_url = NULL, api_key_enc = NULL, enabled = FALSE",
        )
    }

    private fun sql(vararg statements: String) {
        CopyDatabase.connect().use { db -> db.createStatement().use { statement -> statements.forEach { statement.execute(it) } } }
    }

    /** Each row as its columns with a space between them. */
    private fun rows(query: String): List<String> = CopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(query).use { result ->
                val width = result.metaData.columnCount
                generateSequence {
                    if (result.next()) (1..width).joinToString(" ") { result.getString(it) ?: "-" } else null
                }.toList()
            }
        }
    }

    private fun entities() = rows("SELECT id, blueprint, identifier, title, gone_since FROM toadie_entities ORDER BY id")

    private fun names() = rows("SELECT id, blueprint, identifier, gone_since FROM toadie_entities ORDER BY id")

    private fun teams() = rows("SELECT entity_id, team FROM toadie_entity_teams ORDER BY entity_id, team")

    private fun relations() = rows("SELECT from_id, relation, to_id FROM toadie_relations ORDER BY from_id, relation, to_id")

    private fun staged() = rows(
        "SELECT (SELECT count(*) FROM toadie_staged_entities), (SELECT count(*) FROM toadie_staged_relations)",
    ).single()

    private fun asset(): Long {
        val name = "db-${UUID.randomUUID()}"
        sql(
            "INSERT INTO databases (name, engine, created_by, created_at) SELECT '$name', 'POSTGRESQL', id, 0 FROM users LIMIT 1",
        )
        return rows(
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) " +
                "SELECT 'DATABASE', id, name, 0, 0 FROM databases WHERE name = '$name' RETURNING id",
        ).first().toLong()
    }

    private fun reference(
        asset: Long,
        identifier: String,
        kind: String = "SAME",
        toadieId: Long? = null,
        blueprint: String = "service",
        createdAt: Long = 1,
    ): Long = rows(
        "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, toadie_id, created_by, created_at) " +
            "SELECT $asset, '$kind', '$blueprint', '$identifier', ${toadieId ?: "NULL"}, id, $createdAt FROM users LIMIT 1 RETURNING id",
    ).first().toLong()

    private fun idOf(reference: Long) = rows("SELECT toadie_id FROM asset_toadie_references WHERE id = $reference").single()

    /** Each reference's state: its id, or the id and the names it is set aside with. */
    private fun meant(vararg references: Long) = references.map {
        rows(
            "SELECT toadie_id, toadie_last_id, toadie_last_blueprint, toadie_last_identifier FROM asset_toadie_references " +
                "WHERE id = $it",
        ).single()
    }

    private fun found(id: Int) = "$id - - -"

    private fun aside(id: Int, identifier: String, blueprint: String = "service") = "- $id $blueprint $identifier"

    private fun lastTitle(reference: Long) =
        rows("SELECT toadie_last_title FROM asset_toadie_references WHERE id = $reference").single()

    private val neverFound = "- - - -"

    /** The next reading by the clock, past the longest wait, at [revision] when given. */
    private suspend fun later(revision: Long? = null, on: ToadieRefresh = refresh): ToadieAttempt {
        clock += PATIENT
        revision?.let { toadie.revision = it }
        return on.refresh()
    }

    private suspend fun publishes(revision: Long? = null, on: ToadieRefresh = refresh): ToadieAttempt.Published {
        val attempt = later(revision, on)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
        return attempt
    }

    @Test
    fun `the first reading is the copy, with its teams and the relations that name an entity`() = runBlocking<Unit> {
        toadie.pageSize = 1
        toadie.entities = listOf(
            // A team twice, a target on a later page, one that nobody has, and one that is there only in another case.
            entity(1, "checkout", teams = listOf("pay", "pay", "web"), relations = listOf(uses("orders"), uses("nobody"))),
            entity(2, "orders", relations = listOf(uses("Checkout"), uses("checkout", relation = "feeds"), uses("pay", "_team", "owns"))),
            entity(3, "pay", "_team"),
        )
        val start = refresh.status()
        assertNull(start.lastSuccessAt)
        assertEquals(0, start.entityCount)

        val attempt = publishes(revision = 7)

        assertEquals(ToadieReading(7, 3, 5, 0), attempt.reading)
        assertEquals(false, attempt.idsForgotten)
        assertEquals(
            listOf("1 service checkout The checkout -", "2 service orders The orders -", "3 _team pay The pay -"),
            entities(),
        )
        assertEquals(listOf("1 pay", "1 web"), teams())
        assertEquals(listOf("1 uses 2", "2 feeds 1", "2 owns 3"), relations())
        assertEquals("0 0", staged())
        val status = refresh.status()
        assertEquals(clock, status.lastSuccessAt)
        assertEquals(clock, status.lastAttemptAt)
        assertNull(status.problem)
        assertEquals(3, status.entityCount)
        assertEquals(7, status.revision)
        assertEquals(false, status.running)
        assertEquals(clock + INTERVAL, status.nextReadingAt)
        assertEquals(listOf(toadieSourceDigest(ADDRESS)), rows("SELECT source_address_sha256 FROM toadie_status"))
    }

    @Test
    fun `renames, a swap, deletions and a name taken again follow the ids`() = runBlocking<Unit> {
        toadie.entities = listOf(
            entity(1, "a", teams = listOf("pay"), relations = listOf(uses("b"))),
            entity(2, "b"),
            entity(3, "kept", relations = listOf(uses("a"))),
            entity(4, "unused"),
            entity(5, "reborn", teams = listOf("web"), relations = listOf(uses("a"))),
            entity(6, "x", "old-blueprint"),
        )
        publishes()
        val asset = asset()
        val toKept = reference(asset, "kept")
        val toReborn = reference(asset, "reborn")
        later()

        toadie.entities = listOf(
            entity(1, "b", teams = listOf("web"), relations = listOf(uses("a"))),
            entity(2, "a"),
            entity(6, "x", "new-blueprint"),
            entity(7, "reborn"),
        )
        publishes(revision = 2)

        assertEquals(
            listOf(
                "1 service b -",
                "2 service a -",
                "3 service kept $clock",
                "5 service reborn $clock",
                "6 new-blueprint x -",
                "7 service reborn -",
            ),
            names(),
        )
        assertEquals(listOf("1 web"), teams())
        assertEquals(listOf("1 uses 2"), relations())
        assertEquals(4, refresh.status().entityCount)
        // The reference keeps the entity it meant: the one that now has its names is another.
        assertEquals("3", idOf(toKept))
        assertEquals("5", idOf(toReborn))

        val gone = clock
        toadie.entities = listOf(entity(3, "kept"))
        publishes(revision = 3)
        assertTrue("5 service reborn $gone" in names(), "when it went does not move: ${names()}")
        assertTrue("3 service kept -" in names(), "back again: ${names()}")

        // A Toadie with nothing in it is published too; what is pointed at is only marked, and comes back.
        toadie.entities = emptyList()
        publishes(revision = 4)
        assertEquals(listOf("3 service kept $clock", "5 service reborn $gone"), names())
        assertEquals(0, refresh.status().entityCount)
    }

    @Test
    fun `an unchanged revision only moves the time of the last success`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"))
        publishes(revision = 4)
        val before = entities()
        toadie.entities = listOf(entity(1, "changed-without-a-revision"))

        assertEquals(ToadieAttempt.Unchanged, later())

        assertEquals(1, toadie.reads)
        assertEquals(1, toadie.probes)
        assertEquals(before, entities())
        assertEquals(clock, refresh.status().lastSuccessAt)
        assertEquals(clock + INTERVAL, refresh.status().nextReadingAt)
    }

    @Test
    fun `it reads when its time has come or a person asks`() = runBlocking<Unit> {
        publishes()
        clock += INTERVAL - 1
        assertEquals(ToadieAttempt.NotClaimed, refresh.refresh())
        assertEquals(0, toadie.probes)
        // Asking only skips the wait: an unchanged revision is still not read.
        assertEquals(ToadieAttempt.Unchanged, refresh.refresh(asked = true))
        assertEquals(1, toadie.reads)
    }

    @Test
    fun `what a reading handed over before it started again is not published`() = runBlocking<Unit> {
        toadie.forgotten = listOf(entity(1, "stale", relations = listOf(uses("stale"))), entity(9, "gone-meanwhile"))
        toadie.entities = listOf(entity(1, "fresh"))

        publishes()

        assertEquals(listOf("1 service fresh -"), names())
        assertEquals(emptyList(), relations())
    }

    @Test
    fun `every failure of Toadie is recorded and keeps the copy`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a", teams = listOf("pay"), relations = listOf(uses("a"))))
        publishes(revision = 2)
        val published = entities() + teams() + relations()
        val success = clock

        val thrownBySources = ToadieProblem.entries - setOf(REVISION_HOLD, SOURCE_HOLD, ToadieProblem.INTERNAL_FAILURE)
        for (problem in thrownBySources) {
            toadie.entities = listOf(entity(8, "half-read"))
            for (inProbe in listOf(true, false)) {
                toadie.probeFailure = problem.takeIf { inProbe }
                toadie.readFailure = problem.takeUnless { inProbe }
                assertEquals(ToadieAttempt.Failed(problem), later(revision = 3), "$problem")
                val status = refresh.status()
                assertEquals(problem, status.problem)
                assertNull(status.heldBack)
                assertEquals(success, status.lastSuccessAt)
                assertEquals(clock, status.lastAttemptAt)
                assertEquals(false, status.running)
                // A probe costs one request, a reading that started may have cost hundreds. A Toadie that was busy is no fault.
                val wait = if (inProbe || problem == ToadieProblem.SOURCE_CHANGED) INTERVAL else PATIENT
                assertEquals(clock + wait, status.nextReadingAt, "$problem in probe: $inProbe")
                assertEquals(published, entities() + teams() + relations())
                assertEquals("0 0", staged())
            }
        }
        clock += PATIENT
        toadie.probeFailure = null
        toadie.readFailure = null
        toadie.entities = listOf(entity(1, "a"))
        publishes(revision = 4)
        assertNull(refresh.status().problem)
    }

    @Test
    fun `a failure of our own keeps the copy and has a code of its own`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"), entity(2, "b"))
        publishes()
        val published = entities()

        // While staging: the same id twice. While publishing: a database that refuses, after the entities were written.
        toadie.entities = listOf(entity(1, "changed"), entity(1, "changed-too"))
        assertEquals(ToadieAttempt.Failed(ToadieProblem.INTERNAL_FAILURE), later(revision = 2))
        assertEquals(clock + PATIENT, refresh.status().nextReadingAt)
        sql(
            "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''refused''; END'",
            "CREATE TRIGGER refuse BEFORE INSERT ON toadie_relations FOR EACH ROW EXECUTE FUNCTION refuse()",
        )
        try {
            toadie.entities = listOf(entity(1, "changed", relations = listOf(uses("changed"))))
            assertEquals(ToadieAttempt.Failed(ToadieProblem.INTERNAL_FAILURE), later(revision = 3))
            assertEquals(ToadieProblem.INTERNAL_FAILURE, refresh.status().problem)
            assertEquals(false, refresh.status().running)
            assertEquals(published, entities())
            assertEquals("0 0", staged())

            // When not even that can be written down, the claim runs out by itself.
            sql(
                "CREATE TRIGGER refuse_problem BEFORE UPDATE ON toadie_status FOR EACH ROW WHEN (NEW.problem = 'TIMEOUT') " +
                    "EXECUTE FUNCTION refuse()",
            )
            toadie.readFailure = ToadieProblem.TIMEOUT
            assertEquals(ToadieAttempt.Failed(ToadieProblem.TIMEOUT), later(revision = 4))
            assertEquals(true, refresh.status().running)
            assertEquals(ToadieAttempt.NotClaimed, refresh.refresh(asked = true))
        } finally {
            sql("DROP FUNCTION refuse() CASCADE")
        }
        toadie.readFailure = null
        toadie.entities = listOf(entity(1, "a"))
        clock += 11.minutes.inWholeMilliseconds
        publishes()
    }

    @Test
    fun `of instances that ask at once one reads`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"))
        toadie.beforeReturn = { delay(200) }

        val attempts = coroutineScope { List(4) { async { refresher().refresh() } }.awaitAll() }

        assertEquals(1, toadie.reads)
        assertEquals(1, attempts.count { it is ToadieAttempt.Published })
        assertEquals(3, attempts.count { it == ToadieAttempt.NotClaimed })
    }

    @Test
    fun `a reading that was overtaken after its lease changes nothing`() = runBlocking<Unit> {
        for (failing in listOf(false, true)) {
            emptyCopy()
            val release = CompletableDeferred<Unit>()
            val staged = CompletableDeferred<Unit>()
            val slow = InMemoryToadie(revision = 1, entities = listOf(entity(1, "slow"), entity(2, "only-slow")))
            slow.beforeReturn = {
                staged.complete(Unit)
                release.await()
            }
            if (failing) slow.readFailure = ToadieProblem.TIMEOUT
            val first = refresher(slow)
            coroutineScope {
                val overtaken = async { first.refresh(asked = true) }
                withTimeout(10.seconds) { staged.await() }
                assertEquals(true, refresh.status().running)
                clock += 9.minutes.inWholeMilliseconds
                assertEquals(ToadieAttempt.NotClaimed, refresh.refresh(asked = true), "the claim still holds")
                clock += 1.minutes.inWholeMilliseconds
                toadie.entities = listOf(entity(1, "fast"))
                assertTrue(refresh.refresh(asked = true) is ToadieAttempt.Published)
                val status = refresh.status()
                release.complete(Unit)

                assertEquals(ToadieAttempt.Overtaken, overtaken.await())
                assertEquals(status, refresh.status())
            }
            assertEquals(listOf("1 service fast -"), names())
            assertEquals("0 0", staged())
        }
    }

    @Test
    fun `a reading that is stopped gives its claim back`() = runBlocking<Unit> {
        val staged = CompletableDeferred<Unit>()
        toadie.entities = listOf(entity(1, "a"))
        toadie.beforeReturn = {
            staged.complete(Unit)
            awaitCancellation()
        }
        val reading = launch { refresh.refresh() }
        withTimeout(10.seconds) { staged.await() }

        reading.cancelAndJoin()

        assertEquals(false, refresh.status().running)
        assertNull(refresh.status().problem)
        assertEquals("0 0", staged())
    }

    /** A copy of [entities] at revision 10, and a Toadie at the same address that has gone back to revision 5. */
    private suspend fun goneBack(vararg entities: ToadieEntity) {
        toadie.entities = entities.toList()
        publishes(revision = 10)
        toadie.revision = 5
    }

    private suspend fun accepts(hold: ToadieProblem, on: ToadieRefresh = refresh): ToadieAttempt.Published {
        val attempt = on.refresh(asked = true, accept = hold)
        assertTrue(attempt is ToadieAttempt.Published && attempt.idsForgotten, "$attempt")
        assertNull(on.status().heldBack)
        assertNull(on.status().problem)
        return attempt
    }

    @Test
    fun `a revision that went back is held until it is accepted, whatever the revision becomes`() = runBlocking<Unit> {
        goneBack(entity(1, "a"))
        val success = clock
        val before = entities()
        toadie.entities = listOf(entity(1, "reused"))

        LogCapture("ch.nokillswit.toadie.ToadieRefresh").let { log ->
            try {
                for (revision in listOf(5L, 10L, 20L)) {
                    assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision), "$revision")
                    assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh(asked = true), "asked at $revision")
                }
                assertEquals(1, log.events.count { "held back" in it.formattedMessage }, "told when it starts")
            } finally {
                log.detach()
            }
        }

        assertEquals(1, toadie.reads)
        assertEquals(1, toadie.probes, "once it is held, nothing Toadie says could be published")
        assertEquals(before, entities())
        val status = refresh.status()
        assertEquals(REVISION_HOLD, status.heldBack)
        assertEquals(success, status.lastSuccessAt)
        assertEquals(10, status.revision)

        // Accepted once Toadie is past the old revision: it is published all the same, as one that was held.
        accepts(REVISION_HOLD)
        assertEquals(listOf("1 service reused -"), names())
        assertEquals(20, refresh.status().revision)
    }

    @Test
    fun `while a reading is held back an attempt takes no claim, so that accepting is never refused for it`() = runBlocking<Unit> {
        goneBack(entity(1, "a"))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later())
        val moved = refresher(InMemoryToadie(), "https://other.example")
        // Refuses whoever takes a claim.
        sql(
            "CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''claimed''; END'",
            "CREATE TRIGGER refuse BEFORE UPDATE ON toadie_status FOR EACH ROW WHEN (NEW.claimed_until IS NOT NULL) " +
                "EXECUTE FUNCTION refuse()",
        )
        try {
            assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later())
            assertEquals(clock, refresh.status().lastAttemptAt)
            assertEquals(clock + INTERVAL, refresh.status().nextReadingAt)
            assertEquals(REVISION_HOLD, refresh.status().problem)
            assertEquals(ToadieAttempt.NotClaimed, refresh.refresh(), "not yet time")
            assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh(asked = true))
        } finally {
            sql("DROP FUNCTION refuse() CASCADE")
        }
        // Another source, and the own one again, change what is held: those do claim.
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        sql("CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''claimed''; END'")
        try {
            sql(
                "CREATE TRIGGER refuse BEFORE UPDATE ON toadie_status FOR EACH ROW WHEN (NEW.claimed_until IS NOT NULL) " +
                    "EXECUTE FUNCTION refuse()",
            )
            assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        } finally {
            sql("DROP FUNCTION refuse() CASCADE")
        }
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later())
        accepts(REVISION_HOLD)
    }

    @Test
    fun `a hold met for the first time is recorded, accepted or not`() = runBlocking<Unit> {
        goneBack(entity(1, "a"))

        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh(asked = true, accept = REVISION_HOLD))
        assertEquals(1, toadie.reads)
        accepts(REVISION_HOLD)

        // And when the revision goes back between the probe and the reading.
        toadie.revision = 9
        toadie.readRevision = 2
        clock += PATIENT
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh(accept = REVISION_HOLD))
        assertEquals("0 0", staged())
        assertEquals(5, refresh.status().revision)
        accepts(REVISION_HOLD)
        assertEquals(2, refresh.status().revision)
    }

    @Test
    fun `only the hold that was seen is accepted, and a later failure does not hide it`() = runBlocking<Unit> {
        goneBack(entity(1, "a"))
        later()
        val moved = refresher(InMemoryToadie(), "https://other.example")

        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh(asked = true, accept = SOURCE_HOLD))
        assertEquals(1, toadie.reads)

        toadie.readFailure = ToadieProblem.TIMEOUT
        assertEquals(ToadieAttempt.Failed(ToadieProblem.TIMEOUT), refresh.refresh(asked = true, accept = REVISION_HOLD))
        assertEquals(ToadieProblem.TIMEOUT, refresh.status().problem)
        assertEquals(REVISION_HOLD, refresh.status().heldBack)
        toadie.readFailure = null
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 30))

        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), moved.refresh(asked = true, accept = REVISION_HOLD))
        assertEquals(listOf("1 service a -"), names())
    }

    @Test
    fun `a hold for another source goes with the address, and leaves the revision that went back under it`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"))
        publishes(revision = 10)
        val other = InMemoryToadie(revision = 30, entities = listOf(entity(1, "b")))
        val moved = refresher(other, "https://other.example")

        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        assertEquals(SOURCE_HOLD, moved.status().heldBack)
        assertEquals(0, other.probes + other.reads, "nothing is asked of another source")
        assertEquals(ToadieAttempt.Unchanged, later())
        assertNull(refresh.status().heldBack)

        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 5))
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        // Back at its own address, and past the old revision: still nobody has accepted what was restored.
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 50))
        assertEquals(REVISION_HOLD, refresh.status().heldBack)
        assertEquals(listOf("1 service a -"), names())
    }

    /** The statement of persistence.md "Another source": accepting would look for the references by the names of before. */
    @Test
    fun `the same Toadie at a new address, once said to be the same, is read as before`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"), entity(2, "billing"))
        publishes(revision = 10)
        val asset = asset()
        val orders = reference(asset, "orders", toadieId = 1)
        val billing = reference(asset, "billing", toadieId = 2)
        toadie.entities = listOf(entity(1, "orders-old"), entity(2, "billing-v2"), entity(4, "orders"))
        toadie.revision = 11
        val moved = refresher(toadie, "https://new.example")
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(on = moved))
        fun itIsTheSame() = sql(
            "UPDATE toadie_status SET source_address_sha256 = NULL, " +
                "held_back = CASE WHEN revision_hold_covered THEN 'REVISION_WENT_BACK' END, " +
                "revision_hold_covered = FALSE, next_reading_at = 0 WHERE id = 1 AND held_back = 'SOURCE_IS_ANOTHER'",
        )

        itIsTheSame()
        moved.refresh().let { assertTrue(it is ToadieAttempt.Published && !it.idsForgotten, "$it") }
        assertEquals(
            listOf("$orders 1", "$billing 2"),
            rows("SELECT id, toadie_id FROM asset_toadie_references WHERE asset_id = $asset ORDER BY id"),
        )
        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later(), "the copy is the new address's now")

        // A revision that went back is still held at the new address.
        itIsTheSame()
        toadie.revision = 3
        clock += INTERVAL
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), moved.refresh())
        accepts(REVISION_HOLD, moved)
    }

    @Test
    fun `an accepted publish finds entities by the names Hypatia knew, not by the typed ones`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"), entity(2, "billing"))
        publishes(revision = 10)
        val asset = asset()
        val renamed = reference(asset, "orders")
        val alone = reference(asset, "billing")
        later()
        toadie.entities = listOf(entity(1, "orders-old"), entity(2, "billing-old"), entity(3, "orders"))
        publishes(revision = 11)
        val successor = reference(asset, "orders")
        later()
        assertEquals(listOf("1", "2", "3"), listOf(renamed, alone, successor).map { idOf(it) })

        // Restored: the same names under other ids.
        toadie.entities = listOf(entity(21, "orders"), entity(22, "billing-old"), entity(23, "orders-old"))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 4))
        accepts(REVISION_HOLD)

        assertEquals(listOf(found(23), found(22), found(21)), meant(renamed, alone, successor))
        assertEquals(listOf("21", "22", "23"), rows("SELECT id FROM toadie_entities ORDER BY id"))
    }

    @Test
    fun `a reference whose entity was gone is never given the one that took its name`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(5, "x"), entity(6, "kept"))
        publishes(revision = 10)
        val asset = asset()
        val gone = reference(asset, "x")
        val kept = reference(asset, "kept")
        later()
        toadie.entities = listOf(entity(6, "kept"), entity(7, "x"))
        publishes(revision = 11)

        later(revision = 4)
        accepts(REVISION_HOLD)

        assertEquals(listOf(aside(5, "x"), found(6)), meant(gone, kept))
        assertEquals("The x", lastTitle(gone))
        later()
        publishes(revision = 5)
        assertEquals(aside(5, "x"), meant(gone).single())
        assertEquals(listOf("6 service kept -", "7 service x -"), names())
    }

    @Test
    fun `accepting a wrong Toadie and coming back restores every reference`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"), entity(2, "b"), entity(3, "Orders"))
        publishes(revision = 10)
        val asset = asset()
        val a = reference(asset, "a")
        val b = reference(asset, "b")
        val orders = reference(asset, "orders")
        val unknown = reference(asset, "unknown")
        later()
        // The wrong one has other entities under the ids of the right one: another source's ids mean nothing.
        val wrong = refresher(
            InMemoryToadie(entities = listOf(entity(1, "zebra"), entity(2, "zzz"), entity(22, "b"))),
            "https://wrong.example",
        )

        later(on = wrong)
        accepts(SOURCE_HOLD, wrong)

        assertEquals(listOf(aside(1, "a"), found(22), aside(3, "Orders"), neverFound), meant(a, b, orders, unknown))

        assertEquals(ToadieAttempt.Failed(SOURCE_HOLD), later())
        accepts(SOURCE_HOLD)

        assertEquals(listOf(found(1), found(2), found(3), neverFound), meant(a, b, orders, unknown))
    }

    @Test
    fun `an empty Toadie that was accepted loses nothing once the good one is read`() = runBlocking<Unit> {
        goneBack(entity(1, "a"))
        val asset = asset()
        val kept = reference(asset, "a")
        assertEquals(ToadieAttempt.Unchanged, later(revision = 10))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 5))
        toadie.entities = emptyList()
        accepts(REVISION_HOLD)
        assertEquals(listOf(aside(1, "a")), meant(kept))
        assertEquals(emptyList(), names())

        toadie.entities = listOf(entity(1, "a"))
        publishes(revision = 11)

        assertEquals(listOf(found(1)), meant(kept))
    }

    @Test
    fun `an entity that was gone by mistake is the same one again when the backup is restored and accepted`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"), entity(2, "b"))
        publishes(revision = 10)
        val asset = asset()
        val a = reference(asset, "a")
        val b = reference(asset, "b")
        later()
        toadie.entities = listOf(entity(2, "b"))
        publishes(revision = 11)

        toadie.entities = listOf(entity(1, "A"), entity(2, "b"))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 9))
        accepts(REVISION_HOLD)

        assertEquals(listOf(found(1), found(2)), meant(a, b))
    }

    @Test
    fun `after a restore a name that another entity had taken over does not take the reference to the taker`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"))
        publishes(revision = 10)
        val asset = asset()
        val original = reference(asset, "orders")
        later()
        toadie.entities = listOf(entity(1, "orders-old"), entity(2, "orders"))
        publishes(revision = 11)
        val taker = reference(asset, "orders", "USED_BY")
        later()
        assertEquals(listOf(found(1), found(2)), meant(original, taker))

        // The backup is from before the rename: 1 is "orders" again, and 2 is not there.
        toadie.entities = listOf(entity(1, "orders"))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 4))
        accepts(REVISION_HOLD)

        assertEquals(listOf(aside(1, "orders-old"), aside(2, "orders")), meant(original, taker))
    }

    @Test
    fun `of two references that would get one entity on acceptance the exact names win, then the oldest`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "Orders"), entity(2, "orders"), entity(3, "BILLING"), entity(4, "Billing"))
        publishes(revision = 10)
        val asset = asset()
        val older = reference(asset, "a", toadieId = 1, createdAt = 1)
        val exact = reference(asset, "b", toadieId = 2, createdAt = 2)
        val oldest = reference(asset, "c", "USED_BY", toadieId = 4, createdAt = 3)
        val younger = reference(asset, "d", "USED_BY", toadieId = 3, createdAt = 4)

        toadie.entities = listOf(entity(9, "orders"), entity(10, "billing"))
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 5))
        accepts(REVISION_HOLD)

        assertEquals(
            listOf(aside(1, "Orders"), found(9), found(10), aside(3, "BILLING")),
            meant(older, exact, oldest, younger),
        )
    }

    @Test
    fun `a set aside reference comes back at a publish, by its id and names together and never by names alone`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(9, "elsewhere"))
        publishes()
        val asset = asset()
        fun setAside(id: Int, known: String, createdAt: Long, kind: String = "SAME"): Long {
            val reference = reference(asset, "typed-$createdAt", kind, createdAt = createdAt)
            sql(
                "UPDATE asset_toadie_references SET toadie_last_id = $id, toadie_last_blueprint = 'service', " +
                    "toadie_last_identifier = '$known', toadie_last_title = '' WHERE id = $reference",
            )
            return reference
        }
        val older = setAside(1, "ORDERS", 1)
        val exact = setAside(1, "orders", 2)
        val oldest = setAside(2, "BILLING", 3, "USED_BY")
        val younger = setAside(2, "BiLLing", 4, "USED_BY")
        val otherId = setAside(7, "orders", 5, "USED_BY")
        val otherNames = setAside(2, "billing-x", 6)
        toadie.entities = listOf(entity(1, "orders"), entity(2, "billing"))
        assertEquals(ToadieAttempt.Unchanged, later())
        assertEquals(listOf(aside(1, "ORDERS")), meant(older))

        publishes(revision = 2)

        assertEquals(
            listOf(aside(1, "ORDERS"), found(1), found(2), aside(2, "BiLLing"), aside(7, "orders"), aside(2, "billing-x")),
            meant(older, exact, oldest, younger, otherId, otherNames),
        )
    }

    @Test
    fun `an operator holds the copy by hand and accepting finds the ids again`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"))
        publishes(revision = 3)
        val asset = asset()
        val kept = reference(asset, "a")
        later()

        // What persistence.md says to run.
        sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK', next_reading_at = 0 WHERE id = 1")
        toadie.entities = listOf(entity(8, "a"))

        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), refresh.refresh())
        accepts(REVISION_HOLD)
        assertEquals("8", idOf(kept))
    }

    @Test
    fun `a reference without an id keeps the entity that had its name before a publish renamed it`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"))
        publishes()
        val asset = asset()
        val typed = reference(asset, "orders")
        toadie.entities = listOf(entity(1, "orders-v2"), entity(2, "orders"))

        publishes(revision = 2)

        assertEquals("1", idOf(typed))
    }

    @Test
    fun `a reference entered after the copy was last current waits for the next one`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"))
        publishes()
        val asset = asset()
        // Toadie was away: meanwhile the entity was renamed and another took its name, which is what the person typed.
        val late = reference(asset, "orders", createdAt = clock + 1)
        toadie.entities = listOf(entity(1, "orders-v2"), entity(2, "orders"))

        publishes(revision = 2)

        assertEquals("2", idOf(late))
    }

    @Test
    fun `a reference entered while a reading runs waits for the next one`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"))
        publishes()
        val asset = asset()
        var during = 0L
        // Entered after Toadie handed over its pages, where "orders" may by now be another than the one they show.
        toadie.entities = listOf(entity(1, "orders"), entity(2, "new"))
        toadie.beforeReturn = {
            clock += 1
            during = reference(asset, "orders", createdAt = clock)
        }
        publishes(revision = 2)
        toadie.beforeReturn = {}
        assertEquals("-", idOf(during))

        assertEquals(ToadieAttempt.Unchanged, later())

        assertEquals("1", idOf(during))
    }

    @Test
    fun `a reference whose names mean an entity the asset has is set aside, so that a rename cannot move it on`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"), entity(2, "billing"))
        publishes()
        val asset = asset()
        val winner = reference(asset, "typed", toadieId = 1)
        val loser = reference(asset, "orders")
        toadie.entities = listOf(entity(1, "orders-old"), entity(2, "orders"))

        publishes(revision = 2)

        assertEquals(listOf(found(1), aside(1, "orders")), meant(winner, loser))
        assertEquals("The orders", lastTitle(loser), "as the entity had it where the clash was found")
        publishes(revision = 3)
        assertEquals(listOf(aside(1, "orders")), meant(loser))

        // Without the winner, and with the entity under those names again, it is that entity.
        sql("DELETE FROM asset_toadie_references WHERE id = $winner")
        toadie.entities = listOf(entity(1, "orders"), entity(2, "billing"))
        publishes(revision = 4)
        assertEquals(listOf(found(1)), meant(loser))
    }

    @Test
    fun `the resolve after a reading sets a loser aside too, so that accepting a hold cannot give it another`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "orders"))
        publishes(revision = 10)
        val asset = asset()
        val winner = reference(asset, "typed", toadieId = 1)
        val loser = reference(asset, "orders")
        assertEquals(ToadieAttempt.Unchanged, later())
        assertEquals(listOf(found(1), aside(1, "orders")), meant(winner, loser))
    }

    /** A connection that holds a lock until it is closed, and the backend it holds it in. */
    private fun holding(statement: String): Pair<Connection, Int> {
        val connection = CopyDatabase.connect()
        connection.autoCommit = false
        val pid = connection.createStatement().use { held ->
            held.execute(statement)
            held.executeQuery("SELECT pg_backend_pid()").use { it.next(); it.getInt(1) }
        }
        return connection to pid
    }

    @Test
    fun `a person adds and removes references while an accepted publish writes the copy`() = runBlocking<Unit> {
        goneBack(entity(1, "a"), entity(2, "b"))
        val asset = asset()
        val removed = reference(asset, "a")
        later()
        // Real time, which is what a reference that a person adds is stamped with.
        clock = System.currentTimeMillis()
        // Toadie is read, as the row of the connection says.
        sql("UPDATE toadie_connection SET base_url = '$ADDRESS', api_key_enc = 'never opened here', enabled = TRUE")
        val people = ToadieReferenceService(CopyDatabase.database)
        val user = rows("SELECT id FROM users LIMIT 1").single().toUInt()
        // The publish stops at the relations, the last thing before it turns to the references.
        val (lock, pid) = holding("LOCK TABLE toadie_relations IN EXCLUSIVE MODE")
        lock.use {
            coroutineScope {
                val publish = async { refresh.refresh(asked = true, accept = REVISION_HOLD) }
                awaitBlockedBy(pid)

                withTimeout(5.seconds) { people.delete(removed.toUInt(), user, Reach.EVERYTHING) }
                // Adding waits for the publish to find its entity, no longer than it may, and goes in without an id.
                val added = withTimeout(15.seconds) {
                    people.create(asset.toUInt(), ToadieReferenceRequest(ToadieReferenceKind.SAME, "service", "b"), user, Reach.EVERYTHING)
                }

                lock.rollback()
                assertTrue(publish.await() is ToadieAttempt.Published)
                assertEquals("-", idOf(added.toLong()), "a reading is held back: the copy is not what was typed against")
                assertEquals(ToadieAttempt.Unchanged, later())
                assertEquals("2", idOf(added.toLong()))
            }
        }
    }

    @Test
    fun `a database is removed while a publish gives ids to its references, without a deadlock`() = runBlocking<Unit> {
        val databases = DatabaseService(CopyDatabase.database, FieldCipher(strongEncryptionKey()))
        val user = rows("SELECT id FROM users LIMIT 1").single().toUInt()
        val count = 3_000
        toadie.entities = (1..count).map { entity(it, "e$it") }
        publishes()
        // A database that stays, with nearly all of the references: the removal of another then finds its own asset by asset, while
        // the publish finds them as they lie, which is the other way round. Two orders are what a deadlock takes.
        databaseWithReferences(user, 1_000, "'other' || ((a.n - 1) * 30 + g)")
        for (round in 1..3) {
            val database = databaseWithReferences(user, 10, "'e' || ((a.n - 1) * 30 + g)")
            sql("ANALYZE asset_toadie_references", "ANALYZE assets")
            clock += PATIENT
            toadie.revision++
            // A reference held by somebody: the publish stops at it, with others already its own.
            val (lock, _) = holding(
                "SELECT x.id FROM asset_toadie_references x WHERE x.identifier = 'e${round * 70 + 15}' FOR UPDATE",
            )
            lock.use {
                coroutineScope {
                    val publish = async { refresh.refresh() }
                    awaitLockWaiters(1)
                    val removal = async(Dispatchers.IO) { databases.delete(database, user) }
                    awaitLockWaiters(2)
                    lock.rollback()
                    removal.await()
                    assertTrue(publish.await() is ToadieAttempt.Published, "round $round")
                }
            }
            assertEquals("30000", rows("SELECT count(*) FROM asset_toadie_references").single())
        }
    }

    /** A new database with [schemas] schemas of 30 references each, those of the newest asset stored first; its id. */
    private fun databaseWithReferences(user: UInt, schemas: Int, identifier: String): UInt {
        val name = "db-${UUID.randomUUID()}"
        sql(
            "INSERT INTO databases (name, engine, created_by, created_at) VALUES ('$name', 'POSTGRESQL', $user, 0)",
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) " +
                "SELECT 'DATABASE', id, name, 0, 0 FROM databases WHERE name = '$name'",
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', d.database_id, d.id, 's' || g, 0, 0 FROM assets d, generate_series(1, $schemas) g " +
                "WHERE d.kind = 'DATABASE' AND d.name = '$name'",
            "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_by, created_at) " +
                "SELECT a.id, 'SAME', 'service', $identifier, $user, 1 FROM " +
                "(SELECT a.id, ROW_NUMBER() OVER (ORDER BY a.id) AS n FROM assets a JOIN databases d ON d.id = a.database_id " +
                "WHERE d.name = '$name' AND a.kind = 'SCHEMA') a, generate_series(1, 30) g ORDER BY a.n DESC, g",
        )
        return rows("SELECT id FROM databases WHERE name = '$name'").single().toUInt()
    }

    /** Waits until [count] statements of this database wait for a lock. */
    private suspend fun awaitLockWaiters(count: Int) = withTimeout(EVENT_LIMIT) {
        val waiting = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
        while (rows(waiting).single().toInt() < count) delay(20)
    }

    /**
     * Statistics that say the [tables] have pages and no row, as an ANALYZE leaves them that comes while many are being inserted:
     * it does not count rows that are not committed. Every plan then takes such a table for empty.
     */
    private fun looksEmpty(vararg tables: String) = tables.forEach { table ->
        sql(
            "DELETE FROM pg_statistic WHERE starelid = '$table'::regclass",
            "UPDATE pg_class SET reltuples = 0, relpages = pg_relation_size(oid) / 8192 WHERE oid = '$table'::regclass",
        )
    }

    /**
     * Fails when a statement meets the limit of 30 s, not when one is merely slower: without the two ANALYZE of the entities, and with
     * NOT EXISTS in `returning`, the last accepted publish ended so after 39 s (2027-01-01).
     */
    @Test
    fun `publishes with thousands of references end in seconds whatever the statistics say`() = runBlocking<Unit> {
        val count = 10_000
        fun reading(offset: Int, renamed: String = "") =
            (0 until count).map { entity(offset + it + 1, "e$it", title = "Entity $it$renamed") }
        toadie.entities = reading(0)
        publishes(revision = 10)
        asset()
        sql(
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', d.database_id, d.id, 's' || g, 0, 0 FROM " +
                "(SELECT database_id, id FROM assets WHERE kind = 'DATABASE' ORDER BY id DESC LIMIT 1) d, generate_series(1, 200) g",
            "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, created_by, created_at) " +
                "SELECT a.id, 'SAME', 'service', 'e' || ((a.n - 1) * 50 + g - 1), (SELECT id FROM users LIMIT 1), 1 FROM " +
                "(SELECT a.id, ROW_NUMBER() OVER (ORDER BY a.id DESC) AS n FROM assets a WHERE a.kind = 'SCHEMA' " +
                "ORDER BY a.id DESC LIMIT 200) a, generate_series(1, 50) g",
        )
        fun resolved() = rows("SELECT count(*) FROM asset_toadie_references WHERE toadie_id IS NOT NULL").single()
        suspend fun timed(what: String, vararg empty: String = arrayOf(REFERENCES), attempt: suspend () -> ToadieAttempt) {
            looksEmpty(*empty)
            val started = TimeSource.Monotonic.markNow()
            val done = attempt()
            println("publish of $count entities and 10000 references, $what: ${started.elapsedNow()}")
            assertTrue(done is ToadieAttempt.Published, "$what: $done")
            assertEquals("10000", resolved(), what)
        }

        toadie.entities = reading(0, " renamed")
        timed("every reference never found") { later(revision = 11) }
        // A restore: every entity under another id, so every reference is found by its names.
        toadie.entities = reading(count)
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 4))
        timed("accepted, every id another") { refresh.refresh(asked = true, accept = REVISION_HOLD) }
        // The same ids, so every reference comes back by its id, and what misleads is known of the entities.
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 3))
        timed("accepted, every id the same", ENTITIES) { refresh.refresh(asked = true, accept = REVISION_HOLD) }
        toadie.entities = reading(0)
        assertEquals(ToadieAttempt.Failed(REVISION_HOLD), later(revision = 2))
        timed("accepted, nothing known of either", ENTITIES, REFERENCES) { refresh.refresh(asked = true, accept = REVISION_HOLD) }
        toadie.entities = reading(0, " again")
        timed("nothing to change in the references") { later(revision = 5) }
    }

    @Test
    fun `a publish that is stopped leaves the copy as it was and gives its claim back`() = runBlocking<Unit> {
        toadie.entities = listOf(entity(1, "a"))
        publishes()
        toadie.entities = listOf(entity(1, "renamed"))
        toadie.revision = 2
        clock += PATIENT
        val (lock, pid) = holding("LOCK TABLE toadie_relations IN EXCLUSIVE MODE")
        lock.use {
            val publish = launch { refresh.refresh() }
            awaitBlockedBy(pid)

            publish.cancel()
            // The statement that is running ends first: only then does the transaction roll back.
            delay(200)
            lock.rollback()
            withTimeout(EVENT_LIMIT) { publish.join() }
            assertTrue(publish.isCancelled)
        }

        assertEquals(listOf("1 service a -"), names())
        assertEquals(false, refresh.status().running)
        assertEquals("0 0", staged())
        assertTrue(refresh.refresh(asked = true) is ToadieAttempt.Published)
    }

    @Test
    fun `the address is one source however its scheme, host and default port are written`() {
        val digest = toadieSourceDigest("https://toadie.example/api")
        assertEquals(digest, toadieSourceDigest("HTTPS://Toadie.Example:443/api/"))
        assertEquals(toadieSourceDigest("http://toadie.example"), toadieSourceDigest("http://toadie.example:80"))
        for (other in listOf("http://toadie.example/api", "https://toadie.example:8443/api", "https://toadie.example/API")) {
            assertNotEquals(digest, toadieSourceDigest(other), other)
        }
        // The stored form: a change of the normalisation would make every copy read as another source.
        assertEquals(sha256("https://toadie.example/api"), digest)
    }

    @Test
    fun `references without an id take the entity their names find`() = runBlocking<Unit> {
        toadie.entities = listOf(
            entity(2, "Orders"),
            entity(3, "orders"),
            entity(4, "checkout"),
            entity(5, "leaving"),
            entity(6, "locked"),
            entity(7, "under-import"),
        )
        publishes()
        val asset = asset()
        val holdsGone = reference(asset(), "leaving", toadieId = 5)
        val exact = reference(asset, "orders")
        val upper = reference(asset, "Orders", "USED_BY")
        val neither = reference(asset(), "ORDERS", blueprint = "Service")
        val held = reference(asset, "old-name", toadieId = 4)
        val doubled = reference(asset, "checkout")
        val sameOtherKind = reference(asset, "checkout", "USED_BY")
        val unknown = reference(asset, "nobody")
        val locked = reference(asset, "locked")
        val imported = reference(asset, "under-import")

        CopyDatabase.connect().use { db ->
            db.autoCommit = false
            db.createStatement().use {
                it.execute("SELECT id FROM asset_toadie_references WHERE id = $locked FOR UPDATE")
                // What an import of the database holds does not stop bookkeeping on its references.
                it.execute("SELECT id FROM databases FOR UPDATE")
                it.execute("SELECT id FROM assets FOR UPDATE")
            }
            try {
                withTimeout(10.seconds) { assertEquals(ToadieAttempt.Unchanged, later()) }
            } finally {
                db.rollback()
            }
        }

        assertEquals("3", idOf(exact))
        assertEquals("2", idOf(upper))
        assertEquals("2", idOf(neither))
        assertEquals(listOf(aside(4, "checkout")), meant(doubled), "the asset has that id for this kind already")
        assertEquals("4", idOf(sameOtherKind))
        assertEquals("4", idOf(held))
        assertEquals(listOf(neverFound), meant(unknown))
        assertEquals("-", idOf(locked))
        assertEquals("7", idOf(imported))
        assertEquals("5", idOf(holdsGone))

        // The revision has not changed, and the one that was locked is found all the same.
        assertEquals(ToadieAttempt.Unchanged, later())
        assertEquals("6", idOf(locked))

        // An entity that is gone is given to nobody.
        toadie.entities = emptyList()
        publishes(revision = 2)
        val tooLate = reference(asset, "leaving")
        later()
        assertEquals("-", idOf(tooLate))
    }

    @Test
    fun `a reading at its limits publishes in seconds whatever the statistics said before`() = runBlocking<Unit> {
        val count = 10_000
        // Statistics about some other reading, as a publish leaves them; nothing may refresh them but the publish itself.
        val tables = listOf("toadie_staged_entities", "toadie_staged_relations")
        sql(
            *tables.map { "ALTER TABLE $it SET (autovacuum_enabled = false)" }.toTypedArray(),
            "INSERT INTO toadie_staged_entities (reading, id, blueprint, identifier, title) " +
                "SELECT 0, g, 'service', 'e' || g, '' FROM generate_series(1, $count) g",
            "INSERT INTO toadie_staged_relations SELECT 0, g, 'uses', 'service', 'e' || g FROM generate_series(1, $count) g",
            *tables.map { "ANALYZE $it" }.toTypedArray(),
            *tables.map { "DELETE FROM $it" }.toTypedArray(),
        )
        fun reading(shift: Int) = (0 until count).map { index ->
            entity(
                index + 1,
                "e$index",
                title = "Entity $index at $shift",
                teams = listOf("team-${index % 100}", "team-${(index + shift) % 100 + 100}"),
                relations = (1..10).map { uses("e${(index + shift + it) % count}") },
            )
        }
        try {
            for (shift in listOf(0, 1_000)) {
                toadie.entities = reading(shift)
                looksEmpty("toadie_relations", "toadie_entity_teams")
                var read = TimeSource.Monotonic.markNow()
                toadie.beforeReturn = { read = TimeSource.Monotonic.markNow() }

                publishes(revision = shift + 1L)

                val took = read.elapsedNow()
                println("Publish of $count entities and ${count * 10} relations, shift $shift: $took")
                assertTrue(took < 30.seconds, "$took")
                assertEquals(
                    listOf("$count 100000 20000"),
                    rows(
                        "SELECT (SELECT count(*) FROM toadie_entities), (SELECT count(*) FROM toadie_relations), " +
                            "(SELECT count(*) FROM toadie_entity_teams)",
                    ),
                )
            }
        } finally {
            sql(*tables.map { "ALTER TABLE $it RESET (autovacuum_enabled)" }.toTypedArray())
        }
    }
}
