package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchService
import ch.nokillswit.switches.AppSwitchServiceKey
import ch.nokillswit.switches.AppSwitchState
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.server.testing.testApplication
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig

private const val ROWS = "SELECT name, enabled, updated_at, updated_by FROM app_switches ORDER BY name"

/** A switch changed in the shared database would change what every later test there does, so these have a database of their own. */
internal object AppSwitchDatabase {
    private val name = "app_switches_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    val jdbcUrl: String by lazy {
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        Flyway.configure().dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration").load().migrate()
        url
    }

    /** The rows as the migration made them, read before anything can change them. */
    val asMigrated: List<String> by lazy { rows(ROWS) }

    val r2dbcUrl: String by lazy {
        asMigrated
        PostgresTestSupport.r2dbcUrl.replace("/hypatia_test", "/$name")
    }

    val database: R2dbcDatabase by lazy {
        val options = ConnectionFactoryOptions.parse(r2dbcUrl).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        R2dbcDatabase.connect(
            connectionFactory = ConnectionFactories.get(options),
            databaseConfig = R2dbcDatabaseConfig.Builder().apply { connectionFactoryOptions = options },
        )
    }

    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    fun sql(vararg statements: String) = connect().use { db ->
        db.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
    }

    /** Each row as its columns with a bar between them. */
    fun rows(query: String): List<String> = connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(query).use { result ->
                val width = result.metaData.columnCount
                generateSequence {
                    if (result.next()) (1..width).joinToString("|") { result.getString(it) ?: "-" } else null
                }.toList()
            }
        }
    }

    /** The two rows as a new installation has them. */
    fun reset() {
        asMigrated
        sql(
            "DELETE FROM app_switches",
            "INSERT INTO app_switches (name, enabled) VALUES ('AGENT_ACCESS', FALSE), ('TELEMETRY', TRUE)",
        )
    }

    /** The rows, with the version of each, which every write changes. */
    fun versions(): List<String> = rows("SELECT name, enabled, updated_at, updated_by, xmin FROM app_switches ORDER BY name")

    /** Waits until [count] statements of this database wait for a lock. */
    suspend fun awaitLockWaiters(count: Int) = withTimeout(20.seconds) {
        val waiting = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
        while (rows(waiting).single().toInt() < count) delay(20)
    }

    suspend fun administrator(name: String): UInt = UserService(database).create(
        User(name = name, email = uniqueEmail("switch"), passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN),
    )
}

/** The switches that an administrator sets (`switches/AppSwitchService.kt`). */
class AppSwitchServiceTest {
    private val service = AppSwitchService(AppSwitchDatabase.database)

    @BeforeTest
    fun newInstallation() {
        AppSwitchDatabase.reset()
    }

    private suspend fun state(switch: AppSwitch): AppSwitchState = service.states().single { it.name == switch }

    @Test
    fun `a migrated database has agent access off and telemetry on, changed by nobody`() = runBlocking<Unit> {
        assertEquals(listOf("AGENT_ACCESS|f|-|-", "TELEMETRY|t|-|-"), AppSwitchDatabase.asMigrated)
        assertEquals(
            listOf(
                AppSwitchState(AppSwitch.AGENT_ACCESS, false, null, null),
                AppSwitchState(AppSwitch.TELEMETRY, true, null, null),
            ),
            service.states(),
        )
        assertFalse(service.isOn(AppSwitch.AGENT_ACCESS))
        assertTrue(service.isOn(AppSwitch.TELEMETRY))
    }

    @Test
    fun `a change answers what was before and says who and when, and another instance follows at its next use`() =
        runBlocking<Unit> {
            val admin = AppSwitchDatabase.administrator("Ada")
            val elsewhere = AppSwitchService(AppSwitchDatabase.database)
            assertFalse(elsewhere.isOn(AppSwitch.AGENT_ACCESS))
            val before = System.currentTimeMillis()

            assertFalse(service.set(AppSwitch.AGENT_ACCESS, true, admin))

            assertTrue(elsewhere.isOn(AppSwitch.AGENT_ACCESS))
            val on = state(AppSwitch.AGENT_ACCESS)
            assertTrue(on.enabled)
            assertEquals("Ada", on.updatedByName)
            assertTrue(checkNotNull(on.updatedAt) in before..System.currentTimeMillis())
            assertNull(state(AppSwitch.TELEMETRY).updatedAt, "the other switch is as it was")

            assertTrue(service.set(AppSwitch.AGENT_ACCESS, false, admin))
            assertFalse(elsewhere.isOn(AppSwitch.AGENT_ACCESS))
        }

    @Test
    fun `a save of the state a switch has writes nothing`() = runBlocking<Unit> {
        val first = AppSwitchDatabase.administrator("Ada")
        val second = AppSwitchDatabase.administrator("Grace")
        service.set(AppSwitch.AGENT_ACCESS, true, first)
        val stored = AppSwitchDatabase.versions()

        assertTrue(service.set(AppSwitch.AGENT_ACCESS, true, second))
        assertTrue(service.set(AppSwitch.TELEMETRY, true, second))

        assertEquals(stored, AppSwitchDatabase.versions())
    }

    @Test
    fun `a save that waits behind another is told what that one made of the switch`() = runBlocking<Unit> {
        val admin = AppSwitchDatabase.administrator("Ada")
        val holder = holdLocks(
            "UPDATE app_switches SET enabled = TRUE, updated_at = 1 WHERE name = 'AGENT_ACCESS'",
            url = AppSwitchDatabase.jdbcUrl,
        )
        try {
            val saved = async { service.set(AppSwitch.AGENT_ACCESS, true, admin) }
            AppSwitchDatabase.awaitLockWaiters(1)
            holder.connection.commit()

            assertTrue(saved.await(), "the state as the other save left it, not as it was read before")
            assertEquals(1, state(AppSwitch.AGENT_ACCESS).updatedAt, "nothing was left to write")
        } finally {
            holder.release()
        }
    }

    @Test
    fun `a save that cannot have the row in time is refused and changes nothing`() = runBlocking<Unit> {
        val admin = AppSwitchDatabase.administrator("Ada")
        val stored = AppSwitchDatabase.versions()
        val holder = holdLocks("SELECT 1 FROM app_switches FOR UPDATE", url = AppSwitchDatabase.jdbcUrl)
        try {
            val refused = assertFailsWith<DatabaseBusyException> { service.set(AppSwitch.AGENT_ACCESS, true, admin) }
            assertEquals(emptyList(), refused.databases)
        } finally {
            holder.release()
        }
        assertEquals(stored, AppSwitchDatabase.versions())
    }

    @Test
    fun `a switch with no row is off, and a save makes the row again`() = runBlocking<Unit> {
        val admin = AppSwitchDatabase.administrator("Ada")
        AppSwitchDatabase.sql("DELETE FROM app_switches")

        for (switch in AppSwitch.entries) {
            assertFalse(service.isOn(switch), switch.name)
            assertEquals(AppSwitchState(switch, false, null, null), state(switch))
        }

        assertFalse(service.set(AppSwitch.AGENT_ACCESS, true, admin))
        assertTrue(service.isOn(AppSwitch.AGENT_ACCESS))
        assertEquals("Ada", state(AppSwitch.AGENT_ACCESS).updatedByName)
    }

    @Test
    fun `the application publishes the service over its database`() = testApplication {
        configureApp("postgres.jdbcUrl" to AppSwitchDatabase.jdbcUrl, "postgres.r2dbcUrl" to AppSwitchDatabase.r2dbcUrl)
        startApplication()
        AppSwitchDatabase.sql("UPDATE app_switches SET enabled = TRUE WHERE name = 'AGENT_ACCESS'")

        assertTrue(application.attributes[AppSwitchServiceKey].isOn(AppSwitch.AGENT_ACCESS))
    }
}
