package ch.nokillswit

import org.testcontainers.postgresql.PostgreSQLContainer

object PostgresTestSupport {
    /** The one PostgreSQL image every test container uses (the shared one and `DatabaseHangTest`'s dedicated one). */
    const val IMAGE = "postgres:18-alpine"

    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer(IMAGE).apply {
            withDatabaseName("toadie_test")
            withUsername("toadie")
            withPassword("toadie")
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
