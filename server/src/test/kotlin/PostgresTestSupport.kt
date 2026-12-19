package ch.nokillswit

import org.testcontainers.postgresql.PostgreSQLContainer

object PostgresTestSupport {
    /** The one PostgreSQL image every test container uses (the shared one and `DatabaseHangTest`'s dedicated one). */
    const val IMAGE = "postgres:18-alpine"

    /**
     * The data directory on tmpfs: a test database is thrown away with its container, so nothing needs a disk, and the image's
     * `initdb` on tmpfs takes about 2 s off every test JVM's cold start (postgres 18+ keeps PGDATA under this path).
     */
    val DATA_TMPFS: Map<String, String> = mapOf("/var/lib/postgresql" to "rw")

    /**
     * The test role's password verifier takes one SCRAM iteration instead of 4096: the suite opens thousands of connections and every
     * one pays the iterations twice (driver and server), which protects nothing in a database that is thrown away. `initdb` creates the
     * role, so the setting has to reach it.
     */
    const val INITDB_ARGS = "-c scram_iterations=1"

    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer(IMAGE).apply {
            withDatabaseName("toadie_test")
            withUsername("toadie")
            withPassword("toadie")
            withTmpFs(DATA_TMPFS)
            withEnv("POSTGRES_INITDB_ARGS", INITDB_ARGS)
            // `planTest` (server/build.gradle.kts) turns autovacuum off so no background ANALYZE moves the statistics a plan is read from.
            // `withCommand` replaces the image's default command, so the module's own `-c fsync=off` is restated.
            if (System.getProperty("toadie.test.postgres.autovacuum") == "off") {
                withCommand("postgres", "-c", "fsync=off", "-c", "autovacuum=off")
            }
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
