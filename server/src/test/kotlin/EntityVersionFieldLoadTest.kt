package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityEventService
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityVersionField
import ch.nokillswit.entities.EntityVersionPageResponse
import ch.nokillswit.entities.EntityVersionService
import ch.nokillswit.entities.EntityVersionSummary
import ch.nokillswit.infra.concurrency.ReadWait
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Batch
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Statement
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.reactivestreams.Publisher

/**
 * What the field history (2.71.0) costs and what it refuses: the text pattern that decides "the database cannot read this document"
 * (an UNESCAPED `\u0000`/lone-surrogate escape only — a text that merely CONTAINS the letters is ordinary), the places the projection
 * runs in (two at once, then a short wait, then the `429`), the active-entity rule, and the statements a History page executes (one
 * read of the version pairs however many entries it lists).
 */
class EntityVersionFieldLoadTest {

    private val service get() = TestEntities.service

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun blueprint(id: String, owner: UInt) {
        TestBlueprints.service.create(
            BlueprintRequest(
                identifier = id, title = "T",
                schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "number"))),
            ),
            owner,
        )
    }

    private fun request(bp: String, id: String, tier: Int) =
        EntityRequest(bp, id, "T", properties = buildJsonObject { put("tier", tier) })

    private suspend fun fieldPage(client: HttpClient, id: UInt, field: String): List<EntityVersionSummary> {
        val response = client.get("/api/v1/entities/$id/versions?pageSize=100&field=$field")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<EntityVersionPageResponse>().items
    }

    /** A document whose property values are RAW JSON text (a Kotlin raw string: no escape is processed). */
    private fun rawDoc(properties: String) = """{"properties":{$properties},"relations":{}}"""

    @Test
    fun `a backslash in front of u0000 or a surrogate is ordinary text, only an unescaped one makes a document unreadable`() =
        testApplication {
            usePostgresTestcontainer()
            val email = uniqueEmail("vfield-esc")
            val user = TestUsers.seed(email, "pw", role = UserRole.USER)
            val client = authedClient(email, "pw")
            val bp = unique("bp-vfield-esc")
            val id = unique("ent-vfield-esc")
            try {
                blueprint(bp, user)
                val created = service.create(request(bp, id, 1), user)
                for (n in 2..5) service.update(created.id, request(bp, id, n), user)
                // v1: every kind of escaped-backslash text jsonb ACCEPTS (an OpenAPI text with an escaped emoji, a regex, an even run)
                plant(created.id, 1, rawDoc(""""a":"\\ud83d","b":"[^\\u0000]","c":"ok","d":"\\\\ud83d","e":"x\\u0000""""))
                // v2: three backslashes then ud83d = an escaped backslash and an UNESCAPED lone surrogate: jsonb refuses it
                plant(created.id, 2, rawDoc(""""a":"x","c":"p\\\ud83dq""""))
                // v3: a plain NUL escape
                plant(created.id, 3, rawDoc(""""a":"x","c":"p\u0000q""""))
                // v4, v5: readable again
                plant(created.id, 4, rawDoc(""""a":"x","c":"ok""""))
                plant(created.id, 5, rawDoc(""""a":"y","c":"ok2""""))

                val c = fieldPage(client, created.id, "properties.c").associateBy { it.version }
                // the oldest readable document: ANOTHER property of the same document reads normally despite its siblings' texts
                assertEquals(JsonPrimitive("ok"), c.getValue(1).fieldValue)
                assertNull(c.getValue(1).fieldValueOmitted, "not 'too long'")
                assertNull(c.getValue(1).fieldUnreadable)
                assertEquals(false, c.getValue(1).fieldChanged)
                for (version in listOf(2, 3)) {
                    val row = c.getValue(version)
                    assertEquals(
                        listOf(true, null, null, null),
                        listOf(row.fieldUnreadable, row.fieldPresent, row.fieldChanged, row.fieldValue),
                        "v$version",
                    )
                    assertNull(row.fieldValueOmitted)
                }
                assertNull(c.getValue(4).fieldChanged, "the version after an unreadable one is not compared")
                assertEquals(JsonPrimitive("ok"), c.getValue(4).fieldValue)
                assertEquals(true, c.getValue(5).fieldChanged)

                // the escaped texts themselves come back as the text they are
                suspend fun first(field: String) = fieldPage(client, created.id, field).first { it.version == 1 }.fieldValue
                assertEquals(JsonPrimitive("\\ud83d"), first("properties.a"))
                assertEquals(JsonPrimitive("[^\\u0000]"), first("properties.b"))
                assertEquals(JsonPrimitive("\\\\ud83d"), first("properties.d"))
                assertEquals(JsonPrimitive("x\\u0000"), first("properties.e"))
                // the envelope fields never read the document, so an unreadable one does not touch them
                assertTrue(fieldPage(client, created.id, "title").none { it.fieldUnreadable == true })
            } finally {
                TestEntities.remove(id)
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `an unreadable team text is unreadable for the team field only`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-team")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-team")
        val id = unique("ent-vfield-team")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            plant(created.id, 1, team = "\"\\ud800\"")
            val team = fieldPage(client, created.id, "team").associateBy { it.version }
            assertEquals(true, team.getValue(1).fieldUnreadable)
            assertNull(team.getValue(2).fieldUnreadable)
            assertNull(team.getValue(2).fieldChanged, "not compared with an unreadable version")
            assertTrue(fieldPage(client, created.id, "properties.tier").none { it.fieldUnreadable == true })
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    private suspend fun plant(entityId: UInt, version: Int, document: String? = null, team: String? = null) =
        TestEntityVersions.plant(entityId, version, document, team)

    @Test
    fun `a field history needs the entity itself to be active, whatever versions are left behind`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-active")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = authedClient(email, "pw")
        val bp = unique("bp-vfield-active")
        val id = unique("ent-vfield-active")
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            service.update(created.id, request(bp, id, 2), user)
            assertEquals(2, TestEntityVersions.count(created.id))
            TestEntityVersions.markEntityDeletedKeepingVersions(created.id)
            // the route answers 404 first; the SQL refuses on its own too, with the versions still stored
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entities/${created.id}/versions?field=title").status)
            val direct = service.versionService.listWithField(
                created.id,
                PageRequest(1, 10, listOf(SortField("version", descending = true))),
                EntityVersionField("title", ""),
            )
            assertEquals(0, direct.items.size)
            assertEquals(0L, direct.total.toLong())
        } finally {
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `only the configured number of field histories run at once, the next waits briefly and is then refused with Retry-After`() =
        testApplication {
            usePostgresTestcontainer()
            val versions = EntityVersionService(sharedDatabaseForTests(), fieldPermits = 1)
            val paging = PageRequest(1, 10, listOf(SortField("version", descending = true)))
            val field = EntityVersionField("title", "")
            assertTrue(versions.fieldSlots.tryAcquire(), "the only place is taken")

            // no wait: refused at once, with the heavy reads' Retry-After
            val refused = assertFailsWith<TooManyRequestsException> { versions.listWithField(2_000_000_000u, paging, field, ReadWait.NONE) }
            assertEquals(1, refused.retryAfterSeconds)
            // a short wait that no release answers ends in the same refusal, the waiter gone from the count
            assertFailsWith<TooManyRequestsException> { versions.listWithField(2_000_000_000u, paging, field, ReadWait(120)) }
            assertEquals(0, versions.fieldWaiters.get())
            assertEquals(0, versions.fieldSlots.availablePermits, "a refusal takes nothing")

            // a place that frees up within the wait is used, and given back
            coroutineScope {
                val later = async { versions.listWithField(2_000_000_000u, paging, field, ReadWait(5_000)) }
                delay(100)
                versions.fieldSlots.release()
                assertEquals(0, later.await().items.size, "the entity does not exist: an empty page, but the read ran")
            }
            assertEquals(1, versions.fieldSlots.availablePermits, "the place is given back, also after the read")
            assertFailsWith<IllegalArgumentException> { EntityVersionService(sharedDatabaseForTests(), fieldPermits = 0) }
        }

    // -- the statements a History page executes ------------------------------------------------------------------------------------

    private val sql = CopyOnWriteArrayList<String>()

    private class RecordingFactory(private val delegate: ConnectionFactory, private val log: MutableList<String>) :
        ConnectionFactory by delegate {
        override fun create(): Publisher<out Connection> =
            reactor.core.publisher.Mono.from(delegate.create()).map { RecordingConnection(it, log) }
    }

    private class RecordingConnection(private val delegate: Connection, private val log: MutableList<String>) : Connection by delegate {
        override fun createStatement(sql: String): Statement {
            log += sql
            return delegate.createStatement(sql)
        }

        override fun createBatch(): Batch = delegate.createBatch()
    }

    @Test
    fun `resolving the versions of a History page is one statement, whether it lists two entries or twenty-five`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("vfield-stmts")
        val user = TestUsers.seed(email, "pw", role = UserRole.USER)
        val bp = unique("bp-vfield-stmts")
        val id = unique("ent-vfield-stmts")
        val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        val pool = ConnectionPool(
            ConnectionPoolConfiguration.builder(RecordingFactory(ConnectionFactories.get(options), sql)).maxSize(2).build(),
        )
        try {
            blueprint(bp, user)
            val created = service.create(request(bp, id, 1), user)
            for (n in 2..25) service.update(created.id, request(bp, id, n), user)
            val database = R2dbcDatabase.connect(
                connectionFactory = pool,
                databaseConfig = R2dbcDatabaseConfig.Builder().apply {
                    connectionFactoryOptions = options
                    defaultMaxAttempts = 1
                },
            )
            val events = EntityEventService(database)
            val versions = EntityVersionService(database)
            suspend fun statementsFor(pageSize: Int): Int {
                sql.clear()
                val page = events.listForEntity(created.id, PageRequest(1, pageSize, emptyList()))
                assertEquals(pageSize, page.items.size)
                val pairs = versions.versionsByEvent(created.id)
                assertTrue(page.items.all { it.id in pairs })
                return sql.size
            }
            val two = statementsFor(2)
            val many = statementsFor(25)
            assertEquals(two, many, "the statements of a History page do not grow with its entries: $two against $many")
            assertEquals(1, sql.count { it.contains("entity_versions") && it.contains("event_id") }, "ONE read of the version pairs")
            // and the route itself answers with a version on every entry of the page
            val client = authedClient(email, "pw")
            val body = client.get("/api/v1/entities/${created.id}/events?pageSize=25").bodyAsText()
            assertEquals(25, Regex("\"version\":").findAll(body).count())
        } finally {
            pool.dispose()
            TestEntities.remove(id)
            TestBlueprints.remove(bp)
        }
    }
}
