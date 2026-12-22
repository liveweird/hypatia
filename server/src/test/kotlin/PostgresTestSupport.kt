package ch.nokillswit

import org.testcontainers.postgresql.PostgreSQLContainer

object PostgresTestSupport {
    /** The version that the project is built on, and the default of [IMAGE]. */
    const val PINNED_IMAGE = "postgres:18-alpine"

    /**
     * The one PostgreSQL image every test container uses (the shared one and `DatabaseHangTest`'s dedicated one): the pinned one,
     * unless `-Dpostgres.image=...` is given to Gradle (`server/build.gradle.kts` hands it to the test JVMs). That is for running
     * `PostgresTypesTest` against an older server (`.claude/docs/testing.md`); a run of the whole suite on another image proves nothing.
     */
    val IMAGE: String = System.getProperty("postgres.image")?.takeIf { it.isNotBlank() } ?: PINNED_IMAGE

    /**
     * The data directory on tmpfs: a test database is thrown away with its container, so nothing needs a disk, and the image's
     * `initdb` on tmpfs takes about 2 s off every test JVM's cold start (postgres 18+ keeps PGDATA under this path).
     */
    val DATA_TMPFS: Map<String, String> = mapOf("/var/lib/postgresql" to "rw")

    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer(IMAGE).apply {
            withDatabaseName("hypatia_test")
            withUsername("hypatia")
            // Not the demo password: a test of production mode would be refused for it (infra/db/Flyway.kt).
            withPassword("hypatia-in-a-test")
            withTmpFs(DATA_TMPFS)
            start()
            Runtime.getRuntime().addShutdownHook(Thread { stop() })
        }
    }

    val jdbcUrl: String get() = container.jdbcUrl
    val user: String get() = container.username
    val password: String get() = container.password
    val r2dbcUrl: String
        get() = "r2dbc:postgresql://${container.host}:${container.firstMappedPort}/${container.databaseName}"
}
