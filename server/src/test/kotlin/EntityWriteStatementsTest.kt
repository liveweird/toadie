package ch.nokillswit

import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityEventService
import ch.nokillswit.entities.EntityReadSettings
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityWriteIntent
import ch.nokillswit.infra.concurrency.ReadLedger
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
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig
import org.reactivestreams.Publisher

/**
 * What an entity write EXECUTES (2.69.0, `.claude/docs/persistence.md` "A write reads what it judges"). The service under test runs on
 * its OWN database handle whose connection factory records every statement text the driver is asked to prepare, so the test sees the
 * write the way PostgreSQL does: the statements, in order. The `narrowReads = false` twin is exactly 2.68.0's write (the kill switch),
 * which is what makes the before/after comparison a test rather than a claim.
 *
 * Pinned: a create (the import's, and the public one) reads no content row of a related blueprint by anything but its id, executes the
 * same statements in a workspace of a few entities and one of hundreds, and the statement list of the whole twin DOES contain the content
 * read (so this suite's detector would catch a regression).
 */
class EntityWriteStatementsTest {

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

    /** A service on a recording handle over the shared test database ([narrowReads] chooses the write path). */
    private fun recordingService(narrowReads: Boolean): Pair<EntityService, () -> Unit> {
        val options = ConnectionFactoryOptions.parse(PostgresTestSupport.r2dbcUrl).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        val pool = ConnectionPool(
            ConnectionPoolConfiguration.builder(RecordingFactory(ConnectionFactories.get(options), sql)).maxSize(2).build(),
        )
        val database = R2dbcDatabase.connect(
            connectionFactory = pool,
            databaseConfig = R2dbcDatabaseConfig.Builder().apply {
                connectionFactoryOptions = options
                defaultMaxAttempts = 1
            },
        )
        val service = EntityService(
            database,
            readLedger = ReadLedger(),
            eventService = EntityEventService(database),
            readSettings = EntityReadSettings(narrowReads = narrowReads),
        )
        return service to { pool.dispose() }
    }

    private val run = UUID.randomUUID().toString().substring(0, 8)
    private val target = "ws$run-t"
    private val source = "ws$run-s"

    private fun definitions(): Map<String, String> = mapOf(
        target to BlueprintDefinition(),
        source to BlueprintDefinition(
            schema = BlueprintSchema(properties = mapOf("owner" to PropertyDefinition(type = "string", format = "team"))),
            relations = mapOf(
                "one" to RelationDefinition(title = "One", target = target, required = false, many = false),
                "many" to RelationDefinition(title = "Many", target = target, required = false, many = true),
            ),
            mirrorProperties = mapOf("oneTitle" to MirrorPropertyDefinition("M", "one.\$title")),
        ),
    ).mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) }

    private fun sourceRequest(identifier: String, team: String) = EntityRequest(
        blueprint = source,
        identifier = identifier,
        title = identifier,
        properties = buildJsonObject { put("owner", team) },
        relations = buildJsonObject {
            put("one", "ws$run-t1")
            put("many", JsonArray(listOf(JsonPrimitive("ws$run-t1"), JsonPrimitive("ws$run-t2"))))
        },
    )

    /** The statements [block] executes, as the driver was asked to prepare them (the pool's validation pings are not statements). */
    private suspend fun statements(block: suspend () -> Unit): List<String> {
        sql.clear()
        block()
        return sql.toList()
    }

    /** A SELECT that reads an entity row's content for something other than the row itself or a probe's lengths. */
    private fun readsContentWholesale(statement: String): Boolean {
        val text = statement.lowercase()
        val reads = text.startsWith("select") && Regex("""\bentities\b""").containsMatchIn(text) &&
            Regex("""\bdocument\b""").containsMatchIn(text)
        val byIdentity = Regex("""entities\.id\s*(=|in\b)""").containsMatchIn(text)
        return reads && !byIdentity && "octet_length" !in text
    }

    /**
     * The 2.88.0 History append (`EventLog.appendSql`): the event insert and the trim of the older entries are ONE statement. Its
     * keep-forever probe names `entity_versions`, so only the INSERT target tells it from the version recorder.
     */
    private fun String.isHistoryAppend() = "INSERT INTO entity_events" in this

    private fun String.isVersionRecorder() = "INSERT INTO entity_versions" in this

    private fun shape(list: List<String>) = list.map { it.replace(Regex("\\s+"), " ").trim() }

    @Test
    fun `a create reads no content row of a related blueprint and executes the same statements in a small and a large workspace`() =
        testApplication {
            usePostgresTestcontainer()
            val userId = TestUsers.seed(uniqueEmail("ws-stmts"), "pw")
            val (narrow, closeNarrow) = recordingService(narrowReads = true)
            val (whole, closeWhole) = recordingService(narrowReads = false)
            val seeded = mutableListOf<String>()
            try {
                TestBlueprints.plant(definitions(), userId)
                val teamId = "ws$run-team"
                val base = listOf("ws$run-t1", "ws$run-t2", "ws$run-t3")
                TestEntities.plant(
                    base.map { TestEntities.Planted(target, it) } + TestEntities.Planted("_team", teamId),
                    userId,
                )
                seeded += base + teamId

                suspend fun importCreate(service: EntityService, identifier: String) = statements {
                    seeded += identifier
                    service.createStored(sourceRequest(identifier, teamId), userId, EntityWriteIntent.Import(null))
                }

                suspend fun publicCreate(service: EntityService, identifier: String) = statements {
                    seeded += identifier
                    service.create(sourceRequest(identifier, teamId), userId)
                }

                // The small workspace: three targets and a team.
                val smallImport = shape(importCreate(narrow, "ws$run-small-1"))
                val smallPublic = shape(publicCreate(narrow, "ws$run-small-2"))
                val wholeImport = shape(importCreate(whole, "ws$run-whole-1"))
                val wholePublic = shape(publicCreate(whole, "ws$run-whole-2"))

                // The large workspace: 600 more entities of the target blueprint (each one a content row a whole read would load).
                val filler = (1..600).map { "ws$run-fill-$it" }
                TestEntities.seedBare(target, filler, userId)
                seeded += filler
                val largeImport = shape(importCreate(narrow, "ws$run-large-1"))
                val largePublic = shape(publicCreate(narrow, "ws$run-large-2"))
                val wholeLargeImport = shape(importCreate(whole, "ws$run-whole-3"))

                println("STATEMENTS import create, narrow (small workspace):\n" + smallImport.joinToString("\n") { "  $it" })
                println("STATEMENTS import create, whole twin (small workspace):\n" + wholeImport.joinToString("\n") { "  $it" })
                println("STATEMENTS public create, narrow (small workspace):\n" + smallPublic.joinToString("\n") { "  $it" })
                println("STATEMENTS public create, whole twin (small workspace):\n" + wholePublic.joinToString("\n") { "  $it" })
                println(
                    "COUNTS narrow import ${smallImport.size}/${largeImport.size}, " +
                        "narrow public ${smallPublic.size}/${largePublic.size}, " +
                        "whole import ${wholeImport.size}/${wholeLargeImport.size}, whole public ${wholePublic.size}",
                )

                // 2.70.0: the version of the new entity is ONE statement (the recorder CTE, its prune included), however large the
                // workspace.
                listOf(smallImport, largeImport, smallPublic, largePublic, wholeImport, wholePublic).forEach { list ->
                    assertEquals(1, list.count { it.isVersionRecorder() }, "one version statement per create: $list")
                    assertEquals(1, list.count { it.isHistoryAppend() }, "one History append-and-trim per create: $list")
                }
                assertEquals(smallImport, largeImport, "an import create executes the same statements whatever the workspace size")
                assertEquals(smallPublic, largePublic, "a public create executes the same statements whatever the workspace size")
                assertTrue(smallImport.none(::readsContentWholesale), "the import create reads no content row wholesale: $smallImport")
                assertTrue(smallPublic.none(::readsContentWholesale), "the public create reads no content row wholesale: $smallPublic")
                assertTrue(wholeImport.any(::readsContentWholesale), "the whole twin reads target content wholesale: the detector works")
                assertTrue(
                    smallImport.size < wholeImport.size && smallPublic.size <= wholePublic.size,
                    "fewer statements (${smallImport.size} < ${wholeImport.size}, ${smallPublic.size} <= ${wholePublic.size})",
                )
                // The import create never reads its own row back, and caps are ONE statement.
                assertEquals(0, smallImport.count { it.startsWith("SELECT") && "users" in it }, "no read-back join: $smallImport")
                assertEquals(1, smallImport.count { it.contains("octet_length") && it.contains("COUNT(") }, "one aggregate for the caps")
                assertEquals(3, wholeImport.count { it.startsWith("SELECT COUNT") || it.contains("octet_length") },
                    "the whole twin's caps are the three statements of 2.68.0")
                // The switch off IS 2.68.0's import create: the public create's statements, read-back and response index included.
                assertEquals(wholePublic, wholeImport, "the switch off: an import create is exactly the public create's statements")
                assertTrue(wholeImport.any { it.startsWith("SELECT") && "users" in it }, "the whole twin reads its row back: $wholeImport")
            } finally {
                closeNarrow()
                closeWhole()
                TestEntities.removeInBulk(*seeded.toTypedArray())
                TestBlueprints.removeInBulk(target, source)
            }
        }

    @Test
    fun `an update executes the same statements in a small and a large workspace and reads no related content wholesale`() =
        testApplication {
            usePostgresTestcontainer()
            val userId = TestUsers.seed(uniqueEmail("ws-stmts-up"), "pw")
            val (narrow, closeNarrow) = recordingService(narrowReads = true)
            val (whole, closeWhole) = recordingService(narrowReads = false)
            val seeded = mutableListOf<String>()
            try {
                TestBlueprints.plant(definitions(), userId)
                val teamId = "ws$run-team"
                val base = listOf("ws$run-t1", "ws$run-t2", "ws$run-t3")
                TestEntities.plant(base.map { TestEntities.Planted(target, it) } + TestEntities.Planted("_team", teamId), userId)
                seeded += base + teamId
                val identifier = "ws$run-subject"
                seeded += identifier
                val id = TestEntities.service.create(sourceRequest(identifier, teamId), userId).id

                suspend fun updateWith(service: EntityService, note: String) = shape(
                    statements {
                        service.update(id, sourceRequest(identifier, teamId).copy(title = note), userId)
                    },
                )

                val small = updateWith(narrow, "one")
                val wholeSmall = updateWith(whole, "two")
                val filler = (1..600).map { "ws$run-fill-$it" }
                TestEntities.seedBare(target, filler, userId)
                seeded += filler
                val large = updateWith(narrow, "three")
                val wholeLarge = updateWith(whole, "four")

                println("STATEMENTS update, narrow:\n" + small.joinToString("\n") { "  $it" })
                println("STATEMENTS update, whole twin:\n" + wholeSmall.joinToString("\n") { "  $it" })
                println("COUNTS update narrow ${small.size}/${large.size}, whole ${wholeSmall.size}/${wholeLarge.size}")

                listOf(small, large, wholeSmall, wholeLarge).forEach { list ->
                    assertEquals(1, list.count { it.isVersionRecorder() }, "one version statement per update: $list")
                    assertEquals(1, list.count { it.isHistoryAppend() }, "one History append-and-trim per update: $list")
                }
                assertEquals(small, large, "an update executes the same statements whatever the workspace size")
                assertEquals(wholeSmall, wholeLarge, "the whole twin's statements do not depend on the size either: its COST does")
                assertTrue(small.none(::readsContentWholesale), "the update reads no related content wholesale: $small")
                assertTrue(wholeSmall.any(::readsContentWholesale), "the whole twin loads target content wholesale: the detector works")
            } finally {
                closeNarrow()
                closeWhole()
                TestEntities.removeInBulk(*seeded.toTypedArray())
                TestBlueprints.removeInBulk(target, source)
            }
        }

    @Test
    fun `a create on a blueprint with an inbound aggregation asks who names the entity and loads no blueprint whole`() = testApplication {
        usePostgresTestcontainer()
        val userId = TestUsers.seed(uniqueEmail("ws-stmts-in"), "pw")
        val (narrow, closeNarrow) = recordingService(narrowReads = true)
        val (whole, closeWhole) = recordingService(narrowReads = false)
        val seeded = mutableListOf<String>()
        val plain = "ws$run-plain"
        val referrer = "ws$run-ref"
        val subject = "ws$run-agg"
        try {
            val definitions = mapOf(
                plain to BlueprintDefinition(),
                referrer to BlueprintDefinition(
                    relations = mapOf("to" to RelationDefinition(title = "To", target = subject, required = false, many = false)),
                ),
                subject to BlueprintDefinition(
                    relations = mapOf("one" to RelationDefinition(title = "One", target = plain, required = false, many = false)),
                    mirrorProperties = mapOf("oneTitle" to MirrorPropertyDefinition("M", "one.\$title")),
                    aggregationProperties = mapOf(
                        "refs" to AggregationPropertyDefinition("Refs", referrer, AggregationCalculationSpec("entities", "count")),
                    ),
                ),
            ).mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) }
            TestBlueprints.plant(definitions, userId)
            // A referrer already names the entities about to be created (a dangling reference): the inbound count is non-zero.
            val doc = { name: String -> "{\"properties\":{},\"relations\":{\"to\":\"$name\"}}" }
            val rows = listOf("ws$run-a1", "ws$run-a2")
            TestEntities.plant(
                listOf(TestEntities.Planted(plain, "ws$run-p1")) +
                    rows.mapIndexed { i, name -> TestEntities.Planted(referrer, "ws$run-r$i", doc(name)) },
                userId,
            )
            seeded += listOf("ws$run-p1", "ws$run-r0", "ws$run-r1") + rows

            fun request(identifier: String) = EntityRequest(
                blueprint = subject,
                identifier = identifier,
                title = identifier,
                relations = buildJsonObject { put("one", "ws$run-p1") },
            )

            var narrowResponse: EntityResponse? = null
            var wholeResponse: EntityResponse? = null
            val narrowCreate = shape(statements { narrowResponse = narrow.create(request(rows[0]), userId) })
            val wholeCreate = shape(statements { wholeResponse = whole.create(request(rows[1]), userId) })
            println("STATEMENTS public create with an inbound aggregation, narrow:\n" + narrowCreate.joinToString("\n") { "  $it" })
            println("STATEMENTS public create with an inbound aggregation, whole twin:\n" + wholeCreate.joinToString("\n") { "  $it" })

            fun probes(list: List<String>) = list.count { "jsonb_array_elements" in it }
            fun isInboundProbe(statement: String) = "entity_relation_targets" in statement
            val insertAt = narrowCreate.indexOfFirst { it.startsWith("INSERT INTO entities") }
            assertTrue(insertAt > 0, "the row is inserted: $narrowCreate")
            // 2.82.0: who already names the new entity is one index probe BEFORE the insert, and only the rows it found are fetched, by id.
            assertEquals(0, narrowCreate.count(::readsContentWholesale), "no blueprint is loaded whole under the lock: $narrowCreate")
            assertEquals(1, narrowCreate.count(::isInboundProbe), "one inbound probe: $narrowCreate")
            assertTrue(narrowCreate.indexOfFirst(::isInboundProbe) < insertAt, "asked before the insert, as the whole twin reads")
            val byId = narrowCreate.count { it.startsWith("SELECT") && "entities.id IN" in it }
            assertTrue(byId > 0, "the rows found are fetched by id: $narrowCreate")
            assertEquals(1, wholeCreate.count(::readsContentWholesale), "the whole twin loads the same rows once: $wholeCreate")
            assertEquals(0, probes(wholeCreate), "the whole twin probes nothing")
            // And the answer is the whole twin's: the inbound count of the one referrer already naming each, evaluated after the commit.
            assertEquals("1", checkNotNull(narrowResponse).properties["refs"].toString(), "the narrowed create counts its referrer")
            assertEquals("1", checkNotNull(wholeResponse).properties["refs"].toString(), "the whole twin counts its referrer")
        } finally {
            closeNarrow()
            closeWhole()
            TestEntities.removeInBulk(*seeded.toTypedArray())
            TestBlueprints.removeInBulk(plain, referrer, subject)
        }
    }
}
