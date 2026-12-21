package ch.nokillswit

import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.hashPassword
import ch.nokillswit.infra.db.SEED_ADMIN_EMAIL
import ch.nokillswit.infra.db.SEED_PASSWORD_HASH
import ch.nokillswit.plugins.isUniqueViolation
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import ch.nokillswit.users.discardedServiceAccountPasswordHash
import ch.nokillswit.users.insertServiceAccountInTransaction
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.config.mergeWith
import io.ktor.server.testing.ApplicationTestBuilder
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.jetbrains.exposed.v1.r2dbc.batchInsert
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * Points the app at the shared Testcontainers Postgres WITHOUT starting it —
 * callers that assert startup behavior (fail-closed checks) add their own overrides and call
 * `startApplication()` themselves. Later duplicate keys win in [MapApplicationConfig], so
 * [overrides] may replace the defaults listed first.
 */
fun ApplicationTestBuilder.configureApp(vararg overrides: Pair<String, String>) {
    environment {
        config = ApplicationConfig("application.yaml").mergeWith(
            MapApplicationConfig(
                "postgres.jdbcUrl" to PostgresTestSupport.jdbcUrl,
                "postgres.r2dbcUrl" to PostgresTestSupport.r2dbcUrl,
                "postgres.user" to PostgresTestSupport.user,
                "postgres.password" to PostgresTestSupport.password,
                "mail.appUrl" to "http://localhost:8081",
                // The suite starts no telemetry sampler: every test app must not sample into the one shared container
                // (.claude/docs/testing.md "Telemetry"); telemetry tests build the sampler directly or opt in with "true".
                "telemetry.enabled" to "false",
                // Contention answers at once unless a test opts into the 2.48.0 wait (EntityReadWaitTest): the suite's 429 tests stay
                // deterministic, and no request sits out a three-second wait behind a sibling test's read.
                "entityRead.waitMillis" to "0",
                "entityRead.integrationWaitMillis" to "0",
                "catalogRead.waitMillis" to "0",
                // 2.49.0: the suite reads unshared (.claude/docs/testing.md): fixtures write entity and blueprint rows without the ontology
                // bump, every test app builds its own service (each would decode the whole shared database), and the 2.48.0 budget suites
                // pin the unshared arithmetic. The shared-workspace suites opt in with "true".
                "entityRead.sharedWorkspace" to "false",
                // 2.66.0: no source-host token ever reaches a test app, whatever the developer's shell exports (the application.yaml
                // `$SOURCE_GITHUB_TOKEN:` substitution reads the environment); token tests publish their own `SourceTokensKey`.
                "sourceHosts.github.token" to "",
                "sourceHosts.gitlab.tokens" to "",
                // 2.67.0: the provider checks are on whatever SOURCE_CHECKS_ENABLED the developer's shell exports; the switch's tests
                // pass their own.
                "sourceHosts.checksEnabled" to "true",
                *overrides,
            )
        )
    }
}

suspend fun ApplicationTestBuilder.usePostgresTestcontainer() {
    configureApp()
    startApplication()
    TestRefTargets.ensure()
}

/**
 * Shared config for every test HTTP client: JSON (+ problem+json) negotiation and the
 * [OpenApiConformance] plugin, which validates each /api/ interaction against the OpenAPI spec.
 */
fun HttpClientConfig<*>.toadieTestClientDefaults() {
    install(ContentNegotiation) { json(); json(contentType = ContentType.parse("application/problem+json")) }
    install(OpenApiConformance)
}

fun ApplicationTestBuilder.jsonClient(): HttpClient = createClient { toadieTestClientDefaults() }

/** A unique throwaway email so tests never collide on the partial-unique active-email index. */
fun uniqueEmail(prefix: String) = "$prefix-${java.util.UUID.randomUUID()}@test"

/** POSTs [body] as JSON — the contentType+setBody ceremony, owned once. */
suspend inline fun <reified T> HttpClient.postJson(path: String, body: T): HttpResponse =
    post(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

/** PUTs [body] as JSON. */
suspend inline fun <reified T> HttpClient.putJson(path: String, body: T): HttpResponse =
    put(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

/** The raw login POST — for tests asserting login behavior itself ([authedClient] wraps it). */
suspend fun HttpClient.login(email: String, password: String): HttpResponse =
    postJson("/api/v1/login", LoginRequest(email, password))

/** Logs in as [email] and returns a client that sends the bearer token on every request. */
suspend fun ApplicationTestBuilder.authedClient(email: String, password: String): HttpClient {
    val token = jsonClient().login(email, password).body<LoginResponse>().token
    return createClient {
        toadieTestClientDefaults()
        install(DefaultRequest) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }
}

/** Seeds a unique throwaway user and logs them in — the standard per-test caller fixture. */
suspend fun ApplicationTestBuilder.seededClient(prefix: String, role: UserRole = UserRole.USER): HttpClient {
    val email = uniqueEmail(prefix)
    TestUsers.seed(email = email, password = "pw", role = role)
    return authedClient(email, "pw")
}

/**
 * Captures a logger's events with a thread-safe Logback appender (the audit trail on
 * `ch.nokillswit.audit`). Use in a try/finally with [detach]; [awaitEvent] polls for
 * asynchronously produced events.
 */
class LogCapture(loggerName: String) {
    private val logger = org.slf4j.LoggerFactory.getLogger(loggerName) as ch.qos.logback.classic.Logger
    // A copy-on-write list rather than Logback's ListAppender (a plain ArrayList): a capture on a
    // busy logger — the ROOT logger during application start, say — is appended to from other
    // threads while a test iterates `events`, which raised ConcurrentModificationException.
    private val captured = java.util.concurrent.CopyOnWriteArrayList<ch.qos.logback.classic.spi.ILoggingEvent>()
    private val appender = object : ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
        override fun append(eventObject: ch.qos.logback.classic.spi.ILoggingEvent) {
            captured.add(eventObject)
        }
    }

    init {
        appender.start()
        logger.addAppender(appender)
    }

    val events: List<ch.qos.logback.classic.spi.ILoggingEvent> get() = captured

    fun detach() = logger.detachAppender(appender)

    suspend fun awaitEvent(
        predicate: (ch.qos.logback.classic.spi.ILoggingEvent) -> Boolean,
    ): ch.qos.logback.classic.spi.ILoggingEvent? =
        // A bounded outer bound around an observed event (.claude/docs/testing.md), not a
        // sleep: the same 5-second default budget as the former repeat(100) { delay(50) },
        // polling every 50ms until the event lands or the deadline passes — null either way
        // a caller already treats a miss (assertNotNull's own message names the missing event).
        kotlinx.coroutines.withTimeoutOrNull(5_000) {
            var found: ch.qos.logback.classic.spi.ILoggingEvent? = null
            while (found == null) {
                found = events.firstOrNull(predicate)
                if (found == null) kotlinx.coroutines.delay(50)
            }
            found
        }
}

/**
 * audit() fields travel as SLF4J key/values, not in the message text — and TYPED: ids arrive
 * as Longs, flags as Booleans, so compare with the same type the emitter used.
 */
fun ch.qos.logback.classic.spi.ILoggingEvent.hasKeyValue(key: String, value: Any?) =
    keyValuePairs?.any { it.key == key && it.value == value } == true

/** The audit-trail capture scaffold: attaches to the audit logger and always detaches. */
suspend fun <T> withAuditCapture(block: suspend (LogCapture) -> T): T {
    val capture = LogCapture("ch.nokillswit.audit")
    return try {
        block(capture)
    } finally {
        capture.detach()
    }
}

/** Bootstrap/prod-mode scaffold: whatever [block] does to the seed admin is restored after. */
suspend fun withSeedRestored(block: suspend () -> Unit) {
    try {
        block()
    } finally {
        TestSeedState.restoreSeedAccounts()
    }
}

/** Asserts the app refuses to start and that the failure cause chain mentions [messagePart]. */
suspend fun assertStartupFails(messagePart: String, start: suspend () -> Unit) {
    val failure = runCatching { start() }.exceptionOrNull()
    kotlin.test.assertNotNull(failure, "startup must fail closed")
    val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
    kotlin.test.assertTrue(messagePart in messages, "unexpected startup failure: $messages")
}

/** A fresh blocklist service (own cache) over the shared container DB, with an injected clock. */
internal fun newTokenBlocklistService(clock: () -> Long): ch.nokillswit.auth.TokenBlocklistService =
    ch.nokillswit.auth.TokenBlocklistService(sharedTestDatabase, clock)

internal fun newAuthSessionService(clock: () -> Long): ch.nokillswit.auth.AuthSessionService =
    ch.nokillswit.auth.AuthSessionService(sharedTestDatabase, clock)

internal fun newPasswordResetService(ttlMillis: Long = 900_000, clock: () -> Long = System::currentTimeMillis) =
    ch.nokillswit.auth.PasswordResetService(sharedTestDatabase, ttlMillis, clock)

internal suspend fun resetTokenHashes(userId: UInt): List<String> = suspendTransaction(sharedTestDatabase) {
    with(ch.nokillswit.auth.PasswordResetService.Tokens) {
        selectAll().where { this@with.userId eq userId }.toList().map { it[tokenHash] }
    }
}

/** [PasswordResetService.complete]'s own digest, duplicated here so a test can insert a raw
 *  grant row `issue` would never produce (e.g. one targeting a service account) — the only way
 *  to exercise `complete`'s defense-in-depth `lockUser` check for a row that could never be
 *  issued in the first place. */
private fun rawResetTokenDigest(token: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))
        .joinToString("") { "%02x".format(it) }

/** Inserts a `password_reset_tokens` row directly, bypassing [ch.nokillswit.auth.PasswordResetService.issue]
 *  (and the `lockUser` check it applies before ever minting a token) — the `TestUsers.forcePromoteToAdmin`
 *  idiom applied to reset grants. */
internal suspend fun deleteRawResetGrants(userId: UInt) {
    suspendTransaction(sharedTestDatabase) {
        with(ch.nokillswit.auth.PasswordResetService.Tokens) {
            deleteWhere { this@with.userId eq userId }
        }
    }
}

internal suspend fun insertRawResetGrant(rawToken: String, userId: UInt, authVersion: Long, expiresAt: Long) {
    suspendTransaction(sharedTestDatabase) {
        with(ch.nokillswit.auth.PasswordResetService.Tokens) {
            insert {
                it[tokenHash] = rawResetTokenDigest(rawToken)
                it[this@with.userId] = userId
                it[this@with.authVersion] = authVersion
                it[this@with.expiresAt] = expiresAt
            }
        }
    }
}

/**
 * Pooled like the application's own database (`infra/db/Database.kt`): an unpooled `R2dbcDatabase.connect` opens, authenticates and closes
 * one PostgreSQL connection per TRANSACTION, and fixtures and directly built services run tens of thousands of them. Connections are
 * opened on demand, and the pool lives as long as the JVM and its container.
 */
private val sharedTestDatabase: R2dbcDatabase by lazy {
    val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl).mutate()
        .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
        .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
        .build()
    val pool = ConnectionPool(
        ConnectionPoolConfiguration.builder(ConnectionFactories.get(options)).initialSize(0).maxSize(20)
            // A test that ran out of connections fails with a reason instead of hanging.
            .maxAcquireTime(java.time.Duration.ofSeconds(30)).build(),
    )
    R2dbcDatabase.connect(connectionFactory = pool, databaseConfig = R2dbcDatabaseConfig { connectionFactoryOptions = options })
}

/** The shared container database, for fixtures outside this file (`TelemetryFixtures.kt`'s store). */
internal fun sharedDatabaseForTests(): R2dbcDatabase = sharedTestDatabase

/**
 * One transaction on the shared container database — for tests that call a transaction-less
 * reader directly (`CatalogRegistryReader`), which leaves the transaction to its caller.
 */
internal suspend fun <T> inTestTransaction(block: suspend () -> T): T = suspendTransaction(sharedTestDatabase) { block() }

object TestIntegrationClients {
    val service: ch.nokillswit.integration.IntegrationClientService by lazy {
        ch.nokillswit.integration.IntegrationClientService(sharedTestDatabase)
    }
}

object TestUsers {
    val service: UserService by lazy { UserService(sharedTestDatabase) }

    suspend fun seed(
        email: String,
        password: String,
        name: String = "Test",
        role: UserRole = UserRole.ADMIN,
        language: String = "en",
    ): UInt = service.create(
        User(
            name = name,
            email = email,
            passwordHash = hashPassword(password, cost = 4),
            role = role,
            language = language,
        )
    )

    /**
     * Seeds a service account (V41) directly through [insertServiceAccountInTransaction] — the
     * only production writer is `IntegrationClientService` (a later change), so tests exercise
     * this seam the same way. Returns the new row's id.
     */
    suspend fun seedServiceAccount(name: String, email: String): UInt {
        val passwordHash = discardedServiceAccountPasswordHash()
        return suspendTransaction(sharedTestDatabase) {
            insertServiceAccountInTransaction(name, email, passwordHash)
        }
    }

    data class RawRow(
        val id: UInt,
        val email: String,
        val role: UserRole,
        val serviceAccount: Boolean,
        val markedAsDeleted: Boolean,
    )

    /** Direct row read bypassing [UserService]'s human()-only filtering — for asserting on a
     *  service account (V41), which the whole `/api/v1/users` surface hides. */
    suspend fun rawRow(id: UInt): RawRow? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }.map {
            RawRow(
                id = it[UserService.Users.id].value,
                email = it[UserService.Users.email],
                role = UserRole.valueOf(it[UserService.Users.role]),
                serviceAccount = it[UserService.Users.serviceAccount],
                markedAsDeleted = it[UserService.Users.markedAsDeleted],
            )
        }.singleOrNull()
    }

    /**
     * Seeds a PASSWORDLESS SSO-linked account (V48): a NULL `password_hash` and a unique
     * `(issuer, subject)` pair, through the ordinary [UserService.create] path.
     */
    suspend fun seedPasswordless(
        email: String,
        name: String = "SSO Person",
        role: UserRole = UserRole.USER,
        issuer: String = "https://idp.test/${java.util.UUID.randomUUID()}",
        subject: String = java.util.UUID.randomUUID().toString(),
    ): UInt = service.create(
        User(name = name, email = email, passwordHash = null, role = role, ssoIssuer = issuer, ssoSubject = subject),
    )

    /** Direct `UPDATE ... SET password_hash = NULL` — turns a seeded, already-logged-in user passwordless (V48). */
    suspend fun clearPassword(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.passwordHash] = null
            }
        }
    }

    /**
     * A direct, unguarded write of the V48 identity pair — the [forcePromoteToAdmin] idiom for the
     * `ck_users_sso_identity_pair` / `ck_users_service_account_no_sso` constraints. Lets the
     * underlying R2DBC exception propagate.
     */
    suspend fun forceSsoIdentity(id: UInt, issuer: String?, subject: String?) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.ssoIssuer] = issuer
                it[UserService.Users.ssoSubject] = subject
            }
        }
    }

    /** The stored SSO subject, deleted rows included (`service.read` hides them). */
    suspend fun rawSsoSubject(id: UInt): String? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }
            .map { it[UserService.Users.ssoSubject] }.toList().single()
    }

    /** The raw stored hash (null = passwordless), bypassing the `human()` filtering. */
    suspend fun rawPasswordHash(id: UInt): String? = suspendTransaction(sharedTestDatabase) {
        UserService.Users.selectAll().where { UserService.Users.id eq id }
            .map { it[UserService.Users.passwordHash] }.toList().single()
    }

    /**
     * The row-level steps of [UserService.unlinkSso] with a pause in the middle: locks the row (FOR UPDATE), runs [whileLocked]
     * (the test holds the lock open there, given this transaction's backend pid so it can observe a contender blocked behind it
     * through `pg_blocking_pids`), then clears the SSO pair and bumps `auth_version`, committing at the end. Lets a test order a
     * concurrent reader deterministically against an unlink.
     */
    suspend fun unlinkHoldingLock(id: UInt, whileLocked: suspend (holderPid: Int) -> Unit) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.selectAll().where { UserService.Users.id eq id }.forUpdate().toList()
            val pid = exec("SELECT pg_backend_pid()", explicitStatementType = StatementType.SELECT) { row ->
                row.get(0, java.lang.Integer::class.java)!!.toInt()
            }?.toList()?.single() ?: error("pg_backend_pid() returned no row")
            whileLocked(pid)
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.ssoIssuer] = null
                it[UserService.Users.ssoSubject] = null
                it[UserService.Users.authVersion] = UserService.Users.authVersion + 1
            }
        }
    }

    /** Direct soft-delete for fixtures needing to bypass the endpoint's guards. */
    suspend fun softDelete(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.markedAsDeleted] = true
            }
        }
    }

    /**
     * A direct, unguarded `UPDATE ... SET role = 'ADMIN'` bypassing every service-side check —
     * pins the V41 `ck_users_service_account_never_admin` CHECK constraint itself, the last
     * line of defense against a service account ever holding the management role even if
     * application code bypassed every other guard. Lets the underlying R2DBC exception
     * propagate to the caller.
     */
    suspend fun forcePromoteToAdmin(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.role] = UserRole.ADMIN.name
            }
        }
    }

    /**
     * A direct, unguarded `UPDATE ... SET service_account = TRUE` bypassing every service-side
     * write path — the [forcePromoteToAdmin] idiom applied the other way, for a USER-role human
     * the V41 CHECK constraint still permits to flip. Lets a test prove a defense-in-depth
     * `service_account = FALSE` predicate refuses an ALREADY-ESTABLISHED row (a session, a
     * reset grant…), not merely a row that never existed for a fresh id.
     */
    suspend fun forceServiceAccount(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.id eq id }) {
                it[UserService.Users.serviceAccount] = true
            }
        }
    }

    /**
     * Runs [block] while the users in [soloAdminIds] are the ONLY active admins — every other
     * active ADMIN row (the seed admin and other tests' fixtures included) is temporarily
     * soft-deleted and restored in a finally. Backs the last-admin-protection tests, which
     * need the active-administrator count to be exact in the shared container.
     */
    suspend fun withSoloAdmins(soloAdminIds: Set<UInt>, block: suspend () -> Unit) {
        val parked: List<UInt> = suspendTransaction(sharedTestDatabase) {
            val others = UserService.Users.selectAll()
                .where {
                    (UserService.Users.role eq UserRole.ADMIN.name) and
                        (UserService.Users.markedAsDeleted eq false)
                }
                .map { it[UserService.Users.id].value }
                .toList()
                .filter { it !in soloAdminIds }
            UserService.Users.update({ UserService.Users.id inList others }) {
                it[UserService.Users.markedAsDeleted] = true
            }
            others
        }
        try {
            block()
        } finally {
            suspendTransaction(sharedTestDatabase) {
                UserService.Users.update({ UserService.Users.id inList parked }) {
                    it[UserService.Users.markedAsDeleted] = false
                }
            }
        }
    }
}

/** Direct service handle for contracts the routes can't exercise (e.g. blank-filter rules). */
object TestCatalogFiles {
    val service: ch.nokillswit.catalog.CatalogFileService by lazy {
        ch.nokillswit.catalog.CatalogFileService(sharedTestDatabase, readLedger = ch.nokillswit.infra.concurrency.ReadLedger())
    }

    /**
     * A private service instance with the read ledger injected (the [TestEntities.tunedService]
     * shape): a small capacity makes the whole-workspace read budget cases deterministic.
     */
    fun tunedService(
        readLedger: ch.nokillswit.infra.concurrency.ReadLedger = ch.nokillswit.infra.concurrency.ReadLedger(),
        readWaitMillis: Long = 0,
        // 2.88.0: how many History entries of one file stay (`history.kept`, 50..10000).
        historyKept: Int = ch.nokillswit.infra.db.DEFAULT_HISTORY_ENTRIES_KEPT,
    ): ch.nokillswit.catalog.CatalogFileService = ch.nokillswit.catalog.CatalogFileService(
        sharedTestDatabase,
        eventService = ch.nokillswit.catalog.CatalogFileEventService(sharedTestDatabase, historyKept),
        readLedger = readLedger,
        readWaitMillis = readWaitMillis,
    )

    /**
     * Direct content overwrite bypassing the write path's validation (the TestUsers.softDelete
     * bypass precedent) — for planting legacy rows the API can no longer produce, e.g. a
     * stored self-reference for the Errors report tests.
     */
    suspend fun overwriteContent(id: UInt, file: ch.nokillswit.catalog.CatalogFile) {
        val table = ch.nokillswit.catalog.CatalogFileService.CatalogFiles
        suspendTransaction(sharedTestDatabase) {
            table.update({ table.id eq id }) {
                it[table.content] = Json.encodeToString(file)
            }
        }
    }

    /**
     * The stored `params` JSON of one file's history events, read straight from the column —
     * the params-stay-content-free invariant can only be pinned below the API (which decodes
     * them into a map).
     */
    suspend fun rawEventParams(fileId: UInt): List<String> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.catalog.CatalogFileEventService.CatalogFileEvents
        t.selectAll().where { t.catalogFileId eq fileId }.map { it[t.params] }.toList()
    }
}

/**
 * The well-known reference targets the catalog fixtures point at — catalog writes reject
 * unresolved references, so the fixtures' default `owner = "group:default/platform"` needs
 * that Group STORED (a test seed analogous to the V3 admin). [ensure] is idempotent across
 * tests (JVM once-guard) and runs (create races lose to the identity index and are fine);
 * invoked from [usePostgresTestcontainer], so every ordinary test can rely on it.
 */
object TestRefTargets {
    @Volatile
    private var seeded = false

    suspend fun ensure() {
        if (seeded) return
        val creator = TestUsers.service.findWithIdByEmail("ref-targets@toadie.test")?.first
            ?: TestUsers.seed(email = "ref-targets@toadie.test", password = "pw", name = "Ref Targets")
        try {
            TestCatalogFiles.service.create(groupFile("platform"), createdByUserId = creator)
        } catch (e: Exception) {
            if (!e.isUniqueViolation()) throw e // already stored by an earlier run
        }
        seeded = true
    }
}

/**
 * The namespaces dictionary is SHARED suite state (like the seed admin) — tests append
 * unique throwaway values via [ensure] rather than replacing the whole document, so the
 * seeded entries (`default` from V8, `external` from V22) and other tests' values survive.
 * [rawRows] reads soft-deleted rows too (the API read filters active) to assert flagging
 * over physical removal.
 */
object TestNamespaces {
    val service: ch.nokillswit.dictionaries.DictionaryService by lazy {
        ch.nokillswit.dictionaries.DictionaryService(sharedTestDatabase)
    }

    private val DICT = ch.nokillswit.dictionaries.Dictionary.NAMESPACE

    data class RawEntry(
        val id: UInt,
        val value: String,
        val position: Int,
        val isDefault: Boolean,
        val markedAsDeleted: Boolean,
    )

    suspend fun rawRows(): List<RawEntry> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.dictionaries.DictionaryService.Entries
        t.selectAll()
            .where { t.dictionary eq DICT.name }
            .map { RawEntry(it[t.id].value, it[t.value], it[t.position], it[t.isDefault], it[t.markedAsDeleted]) }
            .toList()
    }

    /** The active document as replayable inputs — ids AND default flags preserved. */
    private suspend fun currentInputs(): List<ch.nokillswit.dictionaries.DictionaryEntryInput> =
        service.read(DICT).map {
            ch.nokillswit.dictionaries.DictionaryEntryInput(it.id, it.value, isDefault = it.isDefault)
        }

    /**
     * Ensures every value in [values] is an active namespace entry (append-preserving
     * whole-document replace keeping every existing flag) and returns their ids in
     * [values] order.
     */
    suspend fun ensure(vararg values: String): List<UInt> {
        val current = service.read(DICT)
        val missing = values.filterNot { v -> current.any { it.value == v } }
        if (missing.isNotEmpty()) {
            service.replace(
                DICT,
                ch.nokillswit.dictionaries.DictionaryUpdateRequest(
                    currentInputs() + missing.map { ch.nokillswit.dictionaries.DictionaryEntryInput(value = it) },
                ),
            )
        }
        val byValue = service.read(DICT).associate { it.value to it.id }
        return values.map { byValue.getValue(it) }
    }

    /** Removes [values] from the active document (a no-op for values not present; flags kept). */
    suspend fun remove(vararg values: String) {
        service.replace(
            DICT,
            ch.nokillswit.dictionaries.DictionaryUpdateRequest(currentInputs().filterNot { it.value in values }),
        )
    }

    /**
     * Snapshot of the active document as id-LESS inputs (flags kept) — replay with
     * [replaceDocument] to restore after a document-mutating test (ids are reminted;
     * nothing keys on them).
     */
    suspend fun snapshotValues(): List<ch.nokillswit.dictionaries.DictionaryEntryInput> =
        service.read(DICT).map {
            ch.nokillswit.dictionaries.DictionaryEntryInput(value = it.value, isDefault = it.isDefault)
        }

    suspend fun replaceDocument(items: List<ch.nokillswit.dictionaries.DictionaryEntryInput>) {
        service.replace(DICT, ch.nokillswit.dictionaries.DictionaryUpdateRequest(items))
    }

    /**
     * Runs [block] with [value] as the flagged DEFAULT namespace (registered if missing),
     * restoring the prior flag — and removing [value] again if this call added it — in a
     * finally. The flag is SHARED suite state exactly like the seed admin.
     */
    suspend fun withDefaultNamespace(value: String, block: suspend () -> Unit) {
        val before = service.read(DICT)
        val prior = before.firstOrNull { it.isDefault }?.value
        val added = before.none { it.value == value }
        ensure(value)
        setDefault(value)
        try {
            block()
        } finally {
            if (prior != null && prior != value) {
                setDefault(prior)
                if (added) remove(value)
            }
        }
    }

    private suspend fun setDefault(value: String) {
        service.replace(
            DICT,
            ch.nokillswit.dictionaries.DictionaryUpdateRequest(
                service.read(DICT).map {
                    ch.nokillswit.dictionaries.DictionaryEntryInput(it.id, it.value, isDefault = it.value == value)
                },
            ),
        )
    }
}

/**
 * The lifecycles dictionary is SHARED suite state too (V16 seeds experimental/production/
 * deprecated and V22 adds sunsetting — every catalog fixture's lifecycle rides those):
 * tests append unique throwaway values via [ensure] and remove only what they added, so the
 * seeds and other tests' values survive. No default-flag plumbing — the LIFECYCLE
 * dictionary has none.
 */
object TestLifecycles {
    val service: ch.nokillswit.dictionaries.DictionaryService by lazy {
        ch.nokillswit.dictionaries.DictionaryService(sharedTestDatabase)
    }

    private val DICT = ch.nokillswit.dictionaries.Dictionary.LIFECYCLE

    private suspend fun currentInputs(): List<ch.nokillswit.dictionaries.DictionaryEntryInput> =
        service.read(DICT).map { ch.nokillswit.dictionaries.DictionaryEntryInput(it.id, it.value) }

    /** Ensures every value in [values] is an active lifecycle entry (append-preserving replace). */
    suspend fun ensure(vararg values: String) {
        val current = service.read(DICT)
        val missing = values.filterNot { v -> current.any { it.value == v } }
        if (missing.isNotEmpty()) {
            service.replace(
                DICT,
                ch.nokillswit.dictionaries.DictionaryUpdateRequest(
                    currentInputs() + missing.map { ch.nokillswit.dictionaries.DictionaryEntryInput(value = it) },
                ),
            )
        }
    }

    /** Removes [values] from the active document (a no-op for values not present). */
    suspend fun remove(vararg values: String) {
        service.replace(
            DICT,
            ch.nokillswit.dictionaries.DictionaryUpdateRequest(currentInputs().filterNot { it.value in values }),
        )
    }
}

/**
 * The hierarchies dictionary (V33) is SHARED suite state too, the [TestLifecycles] shape:
 * seeded with `composition` (the one hierarchy the pre-1.32 single `hierarchyRelation`
 * always described); tests append unique throwaway values via [ensure] and remove only what
 * they added. No default-flag plumbing — the HIERARCHY dictionary has none. Purely additive
 * today (`hierarchyRelations`, next release) — nothing consumes it yet.
 */
object TestHierarchies {
    val service: ch.nokillswit.dictionaries.DictionaryService by lazy {
        ch.nokillswit.dictionaries.DictionaryService(sharedTestDatabase)
    }

    private val DICT = ch.nokillswit.dictionaries.Dictionary.HIERARCHY

    private suspend fun currentInputs(): List<ch.nokillswit.dictionaries.DictionaryEntryInput> =
        service.read(DICT).map { ch.nokillswit.dictionaries.DictionaryEntryInput(it.id, it.value) }

    /** Ensures every value in [values] is an active hierarchy entry (append-preserving replace). */
    suspend fun ensure(vararg values: String) {
        val current = service.read(DICT)
        val missing = values.filterNot { v -> current.any { it.value == v } }
        if (missing.isNotEmpty()) {
            service.replace(
                DICT,
                ch.nokillswit.dictionaries.DictionaryUpdateRequest(
                    currentInputs() + missing.map { ch.nokillswit.dictionaries.DictionaryEntryInput(value = it) },
                ),
            )
        }
    }

    /** Removes [values] from the active document (a no-op for values not present). */
    suspend fun remove(vararg values: String) {
        service.replace(
            DICT,
            ch.nokillswit.dictionaries.DictionaryUpdateRequest(currentInputs().filterNot { it.value in values }),
        )
    }
}

/**
 * Direct access to the SHARED label registry (V10, seeded by V22) — like the namespaces
 * dictionary, suite state every catalog write is checked against. Tests only ever mint
 * UNIQUE keys (the `uniqueLabel` fixture) and remove them when a test's assertions depend
 * on absence. That rule is load-bearing: [ensure] matches an existing key case-insensitively
 * and UPDATES it in place, so a fixed key colliding with one of V22's eight seeded keys
 * would silently overwrite the seeded row for the whole shared container.
 */
object TestLabels {
    val service: ch.nokillswit.labels.LabelService by lazy {
        ch.nokillswit.labels.LabelService(sharedTestDatabase)
    }

    data class RawRow(val id: UInt, val key: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.labels.LabelService.Labels
        t.selectAll().map { RawRow(it[t.id].value, it[t.key], it[t.markedAsDeleted]) }.toList()
    }

    /** Registers [key] (create-if-missing; an existing active label is updated) and returns its id. */
    suspend fun ensure(key: String, values: List<String>, kinds: List<String>): UInt {
        val request = ch.nokillswit.labels.LabelRequest(key = key, values = values, kinds = kinds)
        val existing = service.list().firstOrNull { it.key.equals(key, ignoreCase = true) }
        if (existing != null) {
            service.update(existing.id, request)
            return existing.id
        }
        return service.create(request)
    }

    /** Soft-deletes the active labels holding [keys] (a no-op for keys not present). */
    suspend fun remove(vararg keys: String) {
        service.list().filter { label -> keys.any { it.equals(label.key, ignoreCase = true) } }
            .forEach { service.delete(it.id) }
    }
}

/**
 * Raw-row access to the lenses table (V20) — soft-delete asserts only; lenses themselves
 * are created through the routes (every test mints unique names, so no shared-state fixture
 * is needed).
 */
object TestLenses {
    data class RawRow(val id: UInt, val name: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.lenses.LensService.Lenses
        t.selectAll().map { RawRow(it[t.id].value, it[t.name], it[t.markedAsDeleted]) }.toList()
    }
}

/**
 * Raw-row access to the saved-entity-queries table (V35) — the `TestLenses` shape one level
 * down (saved queries are the same per-owner CRUD template, PR3). Tests mint unique
 * `eq-<uuid8>` names and clean up in `finally` via [remove], a direct table update bypassing
 * the ownership/verdict guards (the `TestUsers.softDelete` idiom) so a test can also clean up
 * a row it deliberately could not delete through the API (e.g. a foreign-owned fixture).
 */
object TestSavedEntityQueries {
    data class RawRow(
        val id: UInt,
        val name: String,
        val createdBy: UInt,
        val markedAsDeleted: Boolean,
        val isCheck: Boolean = false,
    )

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entityquery.SavedEntityQueryService.EntityQueries
        t.selectAll().map {
            RawRow(it[t.id].value, it[t.name], it[t.createdBy].value, it[t.markedAsDeleted], it[t.isCheck])
        }.toList()
    }

    /**
     * Inserts [count] ACTIVE saved queries created by [userId] straight into the table (no cap, no validation: a row the API could
     * not have produced past the per-user cap), named `<prefix>-<n>`. Returns their ids for [remove].
     */
    suspend fun insertFor(userId: UInt, count: Int, prefix: String): List<UInt> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entityquery.SavedEntityQueryService.EntityQueries
        val now = System.currentTimeMillis()
        List(count) { n ->
            t.insert {
                it[name] = "$prefix-$n"
                it[visibility] = "PRIVATE"
                it[query] = "MATCH (a) RETURN a"
                it[createdBy] = userId
                it[createdAt] = now
                it[updatedAt] = now
            }[t.id].value
        }
    }

    /** Flags [id] as a check directly, bypassing the cap and every endpoint rule (a row the API could not have produced). */
    suspend fun forceCheck(id: UInt) {
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.entityquery.SavedEntityQueryService.EntityQueries
            t.update({ t.id eq id }) { it[isCheck] = true }
        }
    }

    /** Soft-deletes the given ids directly, regardless of owner (a no-op for an absent id); clears the check flag too. */
    suspend fun remove(vararg ids: UInt) {
        if (ids.isEmpty()) return
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.entityquery.SavedEntityQueryService.EntityQueries
            t.update({ t.id inList ids.toList() }) {
                it[markedAsDeleted] = true
                it[isCheck] = false
            }
        }
    }
}

/**
 * Raw-row access to the conversion-mappings table (V45). Tests mint unique `cm-<uuid8>`
 * names and clean up in `finally` via [remove]; the cap test fills only the free slots with its
 * own rows, so no test ever touches another test's mappings.
 */
object TestConversionMappings {
    data class RawRow(val id: UInt, val name: String, val markedAsDeleted: Boolean)

    /** A service over the shared test database - the export-service tests wire it beside tuned entity/catalog services. */
    val service: ch.nokillswit.conversion.ConversionMappingService by lazy {
        ch.nokillswit.conversion.ConversionMappingService(sharedTestDatabase, TestBlueprints.service)
    }

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.conversion.ConversionMappingService.ConversionMappings
        t.selectAll().map { RawRow(it[t.id].value, it[t.name], it[t.markedAsDeleted]) }.toList()
    }

    /** Soft-deletes the given ids directly (a no-op for an absent id). */
    suspend fun remove(vararg ids: UInt) {
        if (ids.isEmpty()) return
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.conversion.ConversionMappingService.ConversionMappings
            t.update({ t.id inList ids.toList() }) { it[markedAsDeleted] = true }
        }
    }

    /** The stored document TEXT of one row — what the column actually holds. */
    suspend fun rawDocument(id: UInt): String = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.conversion.ConversionMappingService.ConversionMappings
        t.selectAll().where { t.id eq id }.map { it[t.document] }.toList().single()
    }
}

/**
 * Direct access to the SHARED annotation-key registry (V17, seeded by V22) — the label
 * registry's sibling (keys + kinds, no values), suite state every catalog write's annotation
 * keys are checked against. Tests only ever mint UNIQUE keys (the `uniqueAnnotationKey`
 * fixture) and remove them when a test's assertions depend on absence — [ensure] updates a
 * same-named row in place, so a fixed key would overwrite one of V22's four seeded ones.
 */
object TestAnnotationKeys {
    val service: ch.nokillswit.annotations.AnnotationKeyService by lazy {
        ch.nokillswit.annotations.AnnotationKeyService(sharedTestDatabase)
    }

    data class RawRow(val id: UInt, val key: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.annotations.AnnotationKeyService.AnnotationKeys
        t.selectAll().map { RawRow(it[t.id].value, it[t.key], it[t.markedAsDeleted]) }.toList()
    }

    /** Registers [key] (create-if-missing; an existing active row is updated) and returns its id. */
    suspend fun ensure(key: String, kinds: List<String>): UInt {
        val request = ch.nokillswit.annotations.AnnotationKeyRequest(key = key, kinds = kinds)
        val existing = service.list().firstOrNull { it.key.equals(key, ignoreCase = true) }
        if (existing != null) {
            service.update(existing.id, request)
            return existing.id
        }
        return service.create(request)
    }

    /** Soft-deletes the active rows holding [keys] (a no-op for keys not present). */
    suspend fun remove(vararg keys: String) {
        service.list().filter { row -> keys.any { it.equals(row.key, ignoreCase = true) } }
            .forEach { service.delete(it.id) }
    }
}

/**
 * Direct access to the SHARED tag-category registry (V11, seeded by V22) — like the label
 * registry, suite state every catalog write is checked against. Tests only ever mint UNIQUE
 * names and tags (the `uniqueTagCategory` fixture) and remove them when assertions depend on
 * absence. Doubly load-bearing here: [ensure] updates a same-named category in place (a
 * fixed name would overwrite one of V22's four seeded categories), and a fixed TAG already
 * claimed by another category is a 409 out of the one-category-per-tag rule.
 */
object TestTagCategories {
    val service: ch.nokillswit.tags.TagCategoryService by lazy {
        ch.nokillswit.tags.TagCategoryService(sharedTestDatabase)
    }

    data class RawRow(val id: UInt, val name: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.tags.TagCategoryService.TagCategories
        t.selectAll().map { RawRow(it[t.id].value, it[t.name], it[t.markedAsDeleted]) }.toList()
    }

    /** Registers [name] (create-if-missing; an existing active category is updated) and returns its id. */
    suspend fun ensure(name: String, tags: List<String>, kinds: List<String>): UInt {
        val request = ch.nokillswit.tags.TagCategoryRequest(name = name, tags = tags, kinds = kinds)
        val existing = service.list().firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (existing != null) {
            service.update(existing.id, request)
            return existing.id
        }
        return service.create(request)
    }

    /** Soft-deletes the active categories holding [names] (a no-op for names not present). */
    suspend fun remove(vararg names: String) {
        service.list().filter { category -> names.any { it.equals(category.name, ignoreCase = true) } }
            .forEach { service.delete(it.id) }
    }
}

/**
 * Direct access to the SHARED per-kind type dictionaries (V14, seeded by V15, curated by
 * V22) — suite state
 * every catalog write's spec.type is checked against. Unlike labels/tags, the rows are
 * per-kind SINGLETONS (at most six, all seeded), so tests cannot mint unique registries:
 * anything that must change a kind's dictionary goes through [withKindTypes], which
 * restores the prior state in a finally (the TestNamespaces.withDefaultNamespace idiom).
 */
object TestEntityTypes {
    val service: ch.nokillswit.types.EntityTypesService by lazy {
        ch.nokillswit.types.EntityTypesService(sharedTestDatabase)
    }

    data class RawRow(val id: UInt, val kind: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.types.EntityTypesService.EntityTypes
        t.selectAll().map { RawRow(it[t.id].value, it[t.kind], it[t.markedAsDeleted]) }.toList()
    }

    /** The kind's active dictionary, or null when it has none. */
    suspend fun current(kind: String): ch.nokillswit.types.EntityTypesResponse? =
        service.list().singleOrNull { it.kind == kind }

    private suspend fun apply(kind: String, types: List<String>?) {
        val existing = current(kind)
        when {
            existing == null && types != null ->
                service.create(ch.nokillswit.types.EntityTypesRequest(kind = kind, types = types))
            existing != null && types == null -> service.delete(existing.id)
            existing != null && types != null ->
                service.update(existing.id, ch.nokillswit.types.EntityTypesRequest(kind = kind, types = types))
            else -> {} // absent stays absent
        }
    }

    /**
     * Runs [block] with [kind]'s dictionary temporarily set to [types] (null = no dictionary
     * at all), restoring the previous list afterwards — a delete/recreate may mint a new row
     * id, so tests must not pin the seed ids.
     */
    suspend fun withKindTypes(kind: String, types: List<String>?, block: suspend () -> Unit) {
        val snapshot = current(kind)?.types
        apply(kind, types)
        try {
            block()
        } finally {
            apply(kind, snapshot)
        }
    }
}

/**
 * Direct access to the blueprint registry (V27) — a Toadie-first feature (no shared seed
 * state, unlike labels/tags/entity-types: the registry starts empty). Every test mints a
 * unique `bp-<uuid8>` identifier and removes what it created via [remove] (soft-delete
 * only — there is nothing to "ensure" in place of, unlike the seeded registries above).
 */
object TestBlueprints {
    val service: ch.nokillswit.blueprints.BlueprintService by lazy {
        ch.nokillswit.blueprints.BlueprintService(sharedTestDatabase)
    }

    data class RawRow(val id: UInt, val identifier: String, val markedAsDeleted: Boolean)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.blueprints.BlueprintService.Blueprints
        t.selectAll().map { RawRow(it[t.id].value, it[t.identifier], it[t.markedAsDeleted]) }.toList()
    }

    /**
     * Soft-deletes the active blueprints holding [identifiers] (a no-op for identifiers not
     * present) — ORDER-INDEPENDENT: a blueprint targeted by another in the same set 409s until
     * its referrer is removed first, so this loops, catching that conflict and retrying the
     * survivors, until a full pass makes no further progress (a real leftover referrer outside
     * this call's set, or nothing left to do).
     */
    suspend fun remove(vararg identifiers: String) {
        // `_`-prefixed identifiers are the system blueprints (V31) — BlueprintService.delete
        // always 409s on them, so skip them rather than let the retry loop churn on a
        // guaranteed-losing case; tests restore their base shape via [restoreSystemBlueprints]
        // instead of removing them.
        var remaining = identifiers.filterNot { ch.nokillswit.blueprints.isSystemIdentifier(it) }.toSet()
        while (remaining.isNotEmpty()) {
            val toDelete = service.list().filter { bp -> remaining.any { it.equals(bp.identifier, ignoreCase = true) } }
            if (toDelete.isEmpty()) return
            val survivors = mutableSetOf<String>()
            var progressed = false
            for (blueprint in toDelete) {
                try {
                    // BlueprintService.delete 409s while the blueprint still has active
                    // entities (v1.24.0) — a direct table update here bypasses that guard
                    // (and TestEntities' own referrer check), so a test fixture never has to
                    // enumerate and remove its own entities before its blueprints.
                    softDeleteEntitiesOf(blueprint.id)
                    service.delete(blueprint.id)
                    progressed = true
                } catch (_: ch.nokillswit.authz.ConflictException) {
                    survivors += blueprint.identifier
                }
            }
            if (!progressed) return
            remaining = survivors
        }
    }

    /**
     * Plants active blueprints verbatim: [definitionJson] per identifier is the stored `blueprints.definition` text, so a definition the
     * validators would refuse (an ownership path through a `many` relation, a chain longer than the hop budget, a mirror through an unknown
     * relation, an aggregation naming a blueprint that is not there) can exist — the fixture of a test whose subject is how a READ treats
     * it. One transaction; bumps the ontology revision once. Pair it with [removeInBulk].
     */
    suspend fun plant(definitions: Map<String, String>, creatorId: UInt) {
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.blueprints.BlueprintService.Blueprints
            val now = System.currentTimeMillis()
            t.batchInsert(definitions.entries.toList(), shouldReturnGeneratedValues = false) { (identifier, json) ->
                this[t.identifier] = identifier
                this[t.title] = identifier
                this[t.definition] = json
                this[t.createdBy] = creatorId
                this[t.createdAt] = now
                this[t.updatedAt] = now
            }
            ch.nokillswit.infra.db.bumpOntologyRevision()
        }
    }

    /**
     * Soft-deletes the active blueprints holding [identifiers], and their active entities, in ONE
     * transaction — the bulk fixture cleanup for tests that load the whole sample ontology. [remove]
     * loops (a `list` per pass, one locked `BlueprintService.delete` per blueprint, retrying referrer
     * conflicts); this is the same bypass (entities soft-deleted straight off the table, as
     * `softDeleteEntitiesOf` does) with no referrer ordering, so a reference CYCLE needs no
     * [SampleData.stripAggregationsForCleanup]. System (`_`-prefixed) identifiers are skipped, as in
     * [remove]; the ontology revision is bumped once, as `BlueprintService.delete` does per row.
     * Case-insensitive; a no-op for absent identifiers.
     */
    suspend fun removeInBulk(vararg identifiers: String) {
        val wanted = identifiers.filterNot { ch.nokillswit.blueprints.isSystemIdentifier(it) }.map { it.lowercase() }.toSet()
        if (wanted.isEmpty()) return
        val ids = rawRows()
            .filter { !it.markedAsDeleted && it.identifier.lowercase() in wanted }
            .map { it.id }
        if (ids.isEmpty()) return
        suspendTransaction(sharedTestDatabase) {
            val entities = ch.nokillswit.entities.EntityService.Entities
            entities.update({ (entities.blueprintId inList ids) and (entities.markedAsDeleted eq false) }) {
                it[entities.markedAsDeleted] = true
            }
            val blueprints = ch.nokillswit.blueprints.BlueprintService.Blueprints
            blueprints.update({ (blueprints.id inList ids) and (blueprints.markedAsDeleted eq false) }) {
                it[blueprints.markedAsDeleted] = true
            }
            ch.nokillswit.infra.db.bumpOntologyRevision()
        }
    }

    private suspend fun softDeleteEntitiesOf(blueprintId: UInt) = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityService.Entities
        t.update({ (t.blueprintId eq blueprintId) and (t.markedAsDeleted eq false) }) { it[t.markedAsDeleted] = true }
    }

    /**
     * PUTs `_team`/`_user` back to their [ch.nokillswit.blueprints.SYSTEM_BLUEPRINT_BASES]
     * shape — the shared-suite-state restore for the two system blueprints (V31), the
     * `TestNamespaces`/`TestSeedState` idiom: a test that extends a system blueprint's base
     * (extra properties/relations/`hierarchyRelation`) calls this in `finally` instead of
     * removing the row, which [remove] refuses to do.
     */
    suspend fun restoreSystemBlueprints() {
        // The V31-seeded (V34-backfilled) hierarchyRelations per identifier (only `_team`
        // names one, under the seeded `composition` hierarchy) — restored explicitly rather
        // than read back from the current row, since a test may have changed or cleared it.
        val seededHierarchyRelations = mapOf(ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT to mapOf("composition" to "parent"))
        val rows = service.list()
        ch.nokillswit.blueprints.SYSTEM_BLUEPRINT_BASES.forEach { (identifier, base) ->
            val row = rows.firstOrNull { it.identifier.equals(identifier, ignoreCase = true) } ?: return@forEach
            service.update(
                row.id,
                ch.nokillswit.blueprints.BlueprintRequest(
                    identifier = identifier,
                    title = row.title,
                    description = row.description,
                    icon = row.icon,
                    schema = base.schema,
                    relations = base.relations,
                    mirrorProperties = base.mirrorProperties,
                    calculationProperties = base.calculationProperties,
                    aggregationProperties = base.aggregationProperties,
                    ownership = base.ownership,
                    hierarchyRelations = seededHierarchyRelations[identifier],
                ),
            )
        }
    }
}

/**
 * The entity registry (v1.24.0) — a Toadie-first feature, the [TestBlueprints] shape: no shared
 * seed state, every test mints a unique `ent-<uuid8>` identifier per blueprint and cleans up via
 * [remove]. Unlike blueprints, entities have no cross-referrer soft-delete concern to bypass
 * here — [EntityService.delete]'s 409 only fires while a REFERRER still exists, so the same
 * order-independent retry loop suffices without a direct table update.
 */
object TestEntities {
    val service: ch.nokillswit.entities.EntityService by lazy {
        ch.nokillswit.entities.EntityService(sharedTestDatabase, readLedger = ch.nokillswit.infra.concurrency.ReadLedger())
    }

    /**
     * A private service instance with the entity-query seams injected —
     * `EntityQueryRouteTest`'s deadline/cancellation/saturation cases.
     */
    fun queryService(
        queryClock: () -> Long,
        queryPermits: Int = ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES,
    ): ch.nokillswit.entities.EntityService = tunedService(queryClock = queryClock, queryPermits = queryPermits)

    /**
     * A private service instance with any of the five seams injected (2.4.0 + 2.5.0's [jq] —
     * `EntityErrorsTest`'s `CALCULATION_QUARANTINED` case, a latch-held private [ch.nokillswit.entities.JqEvaluator]
     * pool): the read ledger and the workspace byte budget (`EntityReadBudget.kt`,
     * `MAX_WORKSPACE_DOCUMENT_BYTES`) beside the entity-query clock/permits and the jq evaluator —
     * a small capacity makes the budget cases deterministic without multi-megabyte fixtures.
     */
    fun tunedService(
        readLedger: ch.nokillswit.infra.concurrency.ReadLedger = ch.nokillswit.infra.concurrency.ReadLedger(),
        workspaceDocumentBytes: Long = ch.nokillswit.entities.MAX_WORKSPACE_DOCUMENT_BYTES,
        queryClock: () -> Long = System::nanoTime,
        queryPermits: Int = ch.nokillswit.entityquery.MAX_CONCURRENT_ENTITY_QUERIES,
        jq: ch.nokillswit.entities.JqEvaluator = ch.nokillswit.entities.JqEvaluator(),
        conformanceFacts: ch.nokillswit.entities.ConformanceFactsSource? = null,
        onWriteCommitted: (() -> Unit)? = null,
        readWaits: ch.nokillswit.infra.concurrency.ReadWaitSettings = ch.nokillswit.infra.concurrency.ReadWaitSettings(),
        // 2.49.0: off like the whole suite (`.claude/docs/testing.md`); the shared-workspace suites turn it on.
        sharedWorkspace: Boolean = false,
        // 2.60.0: ON like production, so the suite exercises the narrowed read; the parity suite builds the false twin.
        narrowReads: Boolean = true,
        narrowLimits: ch.nokillswit.entities.NarrowReadLimits = ch.nokillswit.entities.NarrowReadLimits(),
        // 2.70.0: how many versions of one entity stay (`entityVersions.kept`); a small window makes the prune cases cheap.
        versionsKept: Int = ch.nokillswit.entities.DEFAULT_ENTITY_VERSIONS_KEPT,
        // 2.88.0: how many History entries of one entity stay (`history.kept`); the floor is 50, so the cases seed rows directly.
        historyKept: Int = ch.nokillswit.infra.db.DEFAULT_HISTORY_ENTRIES_KEPT,
    ): ch.nokillswit.entities.EntityService = ch.nokillswit.entities.EntityService(
        sharedTestDatabase,
        jq = jq,
        queryClock = queryClock,
        queryPermits = queryPermits,
        workspaceDocumentBytes = workspaceDocumentBytes,
        readLedger = readLedger,
        conformanceFacts = conformanceFacts,
        onWriteCommitted = onWriteCommitted,
        readSettings = ch.nokillswit.entities.EntityReadSettings(readWaits, sharedWorkspace, narrowReads, narrowLimits),
        versionService = ch.nokillswit.entities.EntityVersionService(sharedTestDatabase, versionsKept, readLedger),
        eventService = ch.nokillswit.entities.EntityEventService(sharedTestDatabase, historyKept),
    )

    /** Twenty years before now: a row last reviewed then is OVERDUE under every valid review policy (the thresholds stop at ten years). */
    fun twentyYearsAgo(): Long = System.currentTimeMillis() - 20L * 365 * 86_400_000L

    /** An entity's review columns (V65) beside the write stamp, read raw: [lastReviewedAt] 0 = never, [lastReviewedBy] null = none. */
    data class RawReview(val lastReviewedAt: Long, val lastReviewedBy: UInt?, val updatedAt: Long)

    suspend fun reviewOf(id: UInt): RawReview = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityService.Entities
        t.selectAll().where { t.id eq id }
            .map { RawReview(it[t.lastReviewedAt], it[t.lastReviewedBy]?.value, it[t.updatedAt]) }
            .toList().single()
    }

    /**
     * Sets an entity's review columns directly, as if it had last been reviewed at [to] by [by]: the way a test ages an entity (a row
     * backdated 20 years is OVERDUE under any valid policy, a fresh one is CURRENT). Touches nothing else, `updated_at` included.
     */
    suspend fun backdateReview(id: UInt, to: Long, by: UInt? = null) {
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.entities.EntityService.Entities
            t.update({ t.id eq id }) {
                it[t.lastReviewedAt] = to
                it[t.lastReviewedBy] = by
            }
        }
    }

    data class RawRow(val id: UInt, val identifier: String, val blueprintId: UInt, val markedAsDeleted: Boolean, val createdBy: UInt)

    suspend fun rawRows(): List<RawRow> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityService.Entities
        t.selectAll()
            .map { RawRow(it[t.id].value, it[t.identifier], it[t.blueprintId].value, it[t.markedAsDeleted], it[t.createdBy].value) }
            .toList()
    }

    /** The stored content columns of an ACTIVE entity (what its newest version must equal), or null when it is gone or deleted. */
    data class RawContent(val identifier: String, val title: String, val icon: String?, val team: String?, val document: String)

    suspend fun rawContent(id: UInt): RawContent? = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityService.Entities
        t.selectAll().where { (t.id eq id) and (t.markedAsDeleted eq false) }
            .map { RawContent(it[t.identifier], it[t.title], it[t.icon], it[t.team], it[t.document]) }
            .singleOrNull()
    }

    /**
     * Plants [identifiers] as bare, active entities of [blueprintIdentifier] (title = identifier, no properties,
     * relations or team; valid only for a blueprint with no required property or relation, else they read stale) in ONE
     * transaction — the volume fixture for a test whose subject is the READ of many stored entities, not their
     * creation (a service create is a locked transaction of a dozen statements, ~tens of milliseconds each). Bumps the ontology
     * revision once, like a committed write; mints no history events. Pair it with [removeInBulk]; a test that is about the write
     * path creates through [service] or the routes.
     */
    suspend fun seedBare(blueprintIdentifier: String, identifiers: List<String>, creatorId: UInt) {
        suspendTransaction(sharedTestDatabase) {
            val blueprints = ch.nokillswit.blueprints.BlueprintService.Blueprints
            val blueprintId = blueprints.selectAll()
                .where { (blueprints.identifier eq blueprintIdentifier) and (blueprints.markedAsDeleted eq false) }
                .map { it[blueprints.id].value }.toList().single()
            val empty = kotlinx.serialization.json.JsonObject(emptyMap())
            val document = ch.nokillswit.blueprints.blueprintJson.encodeToString(ch.nokillswit.entities.EntityDocument(empty, empty))
            val now = System.currentTimeMillis()
            val t = ch.nokillswit.entities.EntityService.Entities
            t.batchInsert(identifiers, shouldReturnGeneratedValues = false) { id ->
                this[t.blueprintId] = blueprintId
                this[t.identifier] = id
                this[t.title] = id
                this[t.document] = document
                this[t.createdBy] = creatorId
                this[t.createdAt] = now
                this[t.updatedAt] = now
            }
            ch.nokillswit.infra.db.bumpOntologyRevision()
        }
    }

    /** One entity [plant]ed verbatim: [documentJson] is the stored `{properties, relations}` text, [team] the stored team column text. */
    data class Planted(
        val blueprint: String,
        val identifier: String,
        val documentJson: String = "{\"properties\":{},\"relations\":{}}",
        val team: String? = null,
        val title: String = identifier,
        val deleted: Boolean = false,
    )

    /**
     * Plants [rows] exactly as given — no validation, no history event, any document text (a dangling or hostile reference, an
     * unpaired surrogate written as its JSON escape, a team naming nobody), a soft-deleted row — in ONE transaction: the fixture of
     * a test whose subject is how a READ treats data a write would have refused (`EntityNarrowReadParityTest`). The blueprints must
     * be active and already exist (plant them with [TestBlueprints.plant]); bumps the ontology revision once. Pair it with
     * [removeInBulk].
     */
    suspend fun plant(rows: List<Planted>, creatorId: UInt) {
        suspendTransaction(sharedTestDatabase) {
            val blueprints = ch.nokillswit.blueprints.BlueprintService.Blueprints
            val idByIdentifier = blueprints.selectAll().where { blueprints.markedAsDeleted eq false }
                .map { it[blueprints.identifier] to it[blueprints.id].value }.toList().toMap()
            val now = System.currentTimeMillis()
            val t = ch.nokillswit.entities.EntityService.Entities
            t.batchInsert(rows, shouldReturnGeneratedValues = false) { row ->
                this[t.blueprintId] = idByIdentifier.getValue(row.blueprint)
                this[t.identifier] = row.identifier
                this[t.title] = row.title
                this[t.team] = row.team
                this[t.document] = row.documentJson
                this[t.createdBy] = creatorId
                this[t.createdAt] = now
                this[t.updatedAt] = now
                this[t.markedAsDeleted] = row.deleted
            }
            ch.nokillswit.infra.db.bumpOntologyRevision()
        }
    }

    /**
     * Soft-deletes the active entities holding [identifiers] (order-independent — the
     * [TestBlueprints.remove] retry shape). Scans [rawRows] directly — the [TestBlueprints.remove]
     * unpaged idiom — rather than a single `service.list` page, so fixtures never leak once the
     * suite holds more active entities than one page.
     */
    suspend fun remove(vararg identifiers: String) {
        var remaining = identifiers.toSet()
        while (remaining.isNotEmpty()) {
            val toDelete = rawRows()
                .filter { !it.markedAsDeleted }
                .filter { row -> remaining.any { it.equals(row.identifier, ignoreCase = true) } }
            if (toDelete.isEmpty()) return
            val survivors = mutableSetOf<String>()
            var progressed = false
            for (row in toDelete) {
                try {
                    // The row's creator acts as the deleter: a fixture cleanup needs SOME existing account for the history event.
                    service.delete(row.id, row.createdBy)
                    progressed = true
                } catch (_: ch.nokillswit.authz.ConflictException) {
                    survivors += row.identifier
                }
            }
            if (!progressed) return
            remaining = survivors
        }
    }

    /**
     * Soft-deletes the active entities holding [identifiers] in ONE statement — the bulk fixture
     * cleanup for tests that load dozens of entities (the sample sets). [remove] walks them
     * through [ch.nokillswit.entities.EntityService.delete], whose referrer scan decodes every
     * candidate referrer's document per entity (and re-runs for each 409 survivor), O(n^2) work
     * that dominated the sample tests' wall time. This is the [TestBlueprints.remove]
     * `softDeleteEntitiesOf` bypass: no per-row referrer 409 and no per-row history event (a
     * cleanup needs neither), but the ontology revision is bumped so a shared-workspace cache
     * never serves a purged entity. Case-insensitive like [remove]; a no-op for absent identifiers.
     */
    suspend fun removeInBulk(vararg identifiers: String) {
        val wanted = identifiers.map { it.lowercase() }.toSet()
        if (wanted.isEmpty()) return
        val ids = rawRows()
            .filter { !it.markedAsDeleted && it.identifier.lowercase() in wanted }
            .map { it.id }
        if (ids.isEmpty()) return
        suspendTransaction(sharedTestDatabase) {
            val t = ch.nokillswit.entities.EntityService.Entities
            ids.chunked(500).forEach { chunk ->
                t.update({ (t.id inList chunk) and (t.markedAsDeleted eq false) }) { it[t.markedAsDeleted] = true }
            }
            ch.nokillswit.infra.db.bumpOntologyRevision()
        }
    }
}

/**
 * Reads an entity's history (V51) through the production [ch.nokillswit.entities.EntityEventService] over the shared
 * test database — the events route is a later change, so the minting tests read the log the way the route will.
 */
object TestEntityEvents {
    val service: ch.nokillswit.entities.EntityEventService by lazy { ch.nokillswit.entities.EntityEventService(sharedTestDatabase) }

    /** Every event of [entityId], OLDEST first (the order they were minted in). */
    suspend fun of(entityId: UInt): List<ch.nokillswit.entities.EntityEventResponse> {
        val newestFirst = service.listForEntity(
            entityId,
            ch.nokillswit.infra.paging.PageRequest(1, 200, ch.nokillswit.infra.db.EVENT_LOG_DEFAULT_SORT),
        )
        return newestFirst.items.reversed()
    }

    /** Raw event count for [entityId], read by SQL of the test's own. */
    suspend fun count(entityId: UInt): Long = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityEventService.EntityEvents
        t.selectAll().where { t.ownerId eq entityId }.count()
    }

    // The planting log keeps the most the setting allows (2.88.0): a planted history longer than the default window must not trim itself.
    private val planter: ch.nokillswit.entities.EntityEventService by lazy {
        ch.nokillswit.entities.EntityEventService(sharedTestDatabase, ch.nokillswit.infra.db.MAX_HISTORY_ENTRIES_KEPT)
    }

    /** Appends UPDATED events with these params straight to the table, for a history longer than a test wants to write. */
    suspend fun plant(entityId: UInt, byUserId: UInt, params: List<Map<String, String>>): Unit = suspendTransaction(sharedTestDatabase) {
        val type = ch.nokillswit.entities.EntityEventType.UPDATED
        params.forEach { planter.recordInTransaction(entityId, byUserId, ch.nokillswit.entities.EntityEventDescriptor(type, it)) }
    }
}

/**
 * Reads an entity's stored versions (V64) straight off `entity_versions` over the shared test database — raw rows, so a test can
 * compare them with the entity row they must equal.
 */
object TestEntityVersions {
    data class Row(
        val version: Int,
        val eventId: UInt?,
        val createdBy: UInt?,
        val createdAt: Long,
        val origin: String,
        val changedFields: Int?,
        val identifier: String,
        val title: String,
        val icon: String?,
        val team: String?,
        val document: String,
    )

    /** Every stored version of [entityId], OLDEST first. */
    suspend fun of(entityId: UInt): List<Row> = suspendTransaction(sharedTestDatabase) {
        val t = ch.nokillswit.entities.EntityVersionService.EntityVersions
        t.selectAll().where { t.entityId eq entityId }.orderBy(t.version to SortOrder.ASC).map {
            Row(
                it[t.version], it[t.eventId], it[t.createdBy]?.value, it[t.createdAt], it[t.origin], it[t.changedFields],
                it[t.identifier], it[t.title], it[t.icon], it[t.team], it[t.document],
            )
        }.toList()
    }

    suspend fun count(entityId: UInt): Int = of(entityId).size

    /**
     * Overwrites what one stored version holds, below the API (2.71.0 field history: a key the write path would refuse, a team stored
     * as a list, a value `jsonb` cannot read). Only the arguments given are written; [clearTeam] sets the team column to NULL.
     */
    suspend fun plant(entityId: UInt, version: Int, document: String? = null, team: String? = null, clearTeam: Boolean = false) {
        val t = ch.nokillswit.entities.EntityVersionService.EntityVersions
        suspendTransaction(sharedTestDatabase) {
            t.update({ (t.entityId eq entityId) and (t.version eq version) }) {
                if (document != null) it[t.document] = document
                if (team != null) it[t.team] = team
                if (clearTeam) it[t.team] = null
            }
        }
    }

    /**
     * Marks the entity row deleted WITHOUT purging its versions (the service's own delete purges them): the state a version read must
     * still refuse, because it requires the entity to be ACTIVE itself.
     */
    suspend fun markEntityDeletedKeepingVersions(entityId: UInt) {
        val e = ch.nokillswit.entities.EntityService.Entities
        suspendTransaction(sharedTestDatabase) { e.update({ e.id eq entityId }) { it[e.markedAsDeleted] = true } }
    }

    /** Removes one stored version, below the API (what a prune or an ADMIN's delete leaves behind). */
    suspend fun unstore(entityId: UInt, version: Int) {
        val t = ch.nokillswit.entities.EntityVersionService.EntityVersions
        suspendTransaction(sharedTestDatabase) { t.deleteWhere { (t.entityId eq entityId) and (t.version eq version) } }
    }

    /** The numbers only, oldest first. */
    suspend fun numbers(entityId: UInt): List<Int> = of(entityId).map { it.version }

    /**
     * The invariants of `.claude/docs/persistence.md` "Entity versions", for each ACTIVE entity in [ids] that has any version: numbers
     * strictly increasing and at most [kept] stored; the NEWEST version equals the stored row (identifier, title, icon exactly; team and
     * document as JSON values); a version's `changedFields` is null or positive; only the first-recorded state has none.
     */
    suspend fun assertInvariants(vararg ids: UInt, kept: Int = ch.nokillswit.entities.DEFAULT_ENTITY_VERSIONS_KEPT) {
        for (id in ids) {
            val versions = of(id)
            if (versions.isEmpty()) continue
            val numbers = versions.map { it.version }
            check(numbers == numbers.sorted().distinct()) { "entity $id: version numbers are not strictly increasing: $numbers" }
            check(versions.size <= kept) { "entity $id holds ${versions.size} versions, more than the $kept kept" }
            check(versions.all { it.changedFields == null || it.changedFields >= 1 }) { "entity $id: a zero changed-field count" }
            val row = TestEntities.rawContent(id) ?: continue
            val newest = versions.last()
            check(newest.identifier == row.identifier && newest.title == row.title && newest.icon == row.icon) {
                "entity $id: the newest version does not carry the stored identifier/title/icon"
            }
            check(jsonOrNull(newest.team) == jsonOrNull(row.team)) { "entity $id: the newest version's team differs from the stored row" }
            check(jsonOrNull(newest.document) == jsonOrNull(row.document)) {
                "entity $id: the newest version's document differs from the stored row"
            }
        }
    }

    /** The stored row of an active entity as comparable JSON values (identifier, title, icon, team, document), or null when it is gone. */
    suspend fun snapshot(entityId: UInt): List<Any?>? = TestEntities.rawContent(entityId)?.let {
        listOf(it.identifier, it.title, it.icon, jsonOrNull(it.team), jsonOrNull(it.document))
    }

    private fun jsonOrNull(text: String?) = text?.let { ch.nokillswit.blueprints.blueprintJson.parseToJsonElement(it) }
}

/**
 * Direct read of the V39 monotonic ontology-revision counter (`ch.nokillswit.infra.db.OntologyRevision.kt`)
 * — a tiny query-only helper for [OntologyRevisionTest], since the counter has no HTTP surface
 * of its own (it rides GraphQL page/report responses only).
 */
object TestOntologyRevision {
    suspend fun current(): Long = suspendTransaction(sharedTestDatabase) { ch.nokillswit.infra.db.currentOntologyRevision() }
}

// Bootstrap tests (and prod-mode boot tests) rotate the seed admin password in the SHARED
// container. Call this afterwards to put the V3 seed state back so later tests (and re-runs)
// see the pristine seed.
object TestSeedState {
    suspend fun restoreSeedAccounts() {
        suspendTransaction(sharedTestDatabase) {
            UserService.Users.update({ UserService.Users.email eq SEED_ADMIN_EMAIL }) {
                it[UserService.Users.passwordHash] = SEED_PASSWORD_HASH
                it[UserService.Users.markedAsDeleted] = false
                it[UserService.Users.passwordChangedAt] = 0
                // A test flipping the seed admin's language must not leak into other tests.
                it[UserService.Users.language] = "en"
            }
        }
    }
}

/** Whether this or a cause is PostgreSQL's `query_canceled` (SQLSTATE 57014), what `statement_timeout` raises. */
fun Throwable.isQueryCanceled(): Boolean =
    generateSequence(this) { it.cause }.any { it is io.r2dbc.spi.R2dbcException && it.sqlState == "57014" }

/**
 * Whether this or a cause is the client-side response deadline (`infra/db/ResponseDeadline.kt`, SQLSTATE 08006), what a frozen
 * database raises after `postgres.responseTimeoutSeconds`; never `isQueryCanceled()`, which is the server's own cancel.
 */
fun Throwable.isResponseTimeout(): Boolean =
    generateSequence(this) { it.cause }.any { it is ch.nokillswit.infra.db.DatabaseResponseTimeoutException }
