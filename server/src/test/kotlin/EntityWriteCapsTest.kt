package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.MAX_ENTITIES_PER_BLUEPRINT
import ch.nokillswit.entities.MAX_ENTITIES_TOTAL
import ch.nokillswit.entities.documentByteSize
import ch.nokillswit.infra.db.octetLength
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.single
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Sum
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select

/**
 * The create caps (2.69.0: one aggregate statement, `EntityWriteRead.kt` `readWorkspaceTotals`) refuse with the SAME messages in the SAME
 * order as 2.68.0's three statements (`narrowReads = false`): the workspace entity count first, then the blueprint's, then the byte
 * budget. Both twins are asked every question; the boundaries (one below, at the cap) are crossed on the narrowed service, whose
 * statement the change replaced. The workspace is filled with bare rows planted in one transaction (`seedBare`).
 */
class EntityWriteCapsTest {

    private val run = UUID.randomUUID().toString().substring(0, 6)

    private fun request(blueprint: String, identifier: String) = EntityRequest(blueprint, identifier, identifier)

    private val registryFull = "The entity registry is full ($MAX_ENTITIES_TOTAL entities)"
    private val blueprintFull = "This blueprint's entities are full ($MAX_ENTITIES_PER_BLUEPRINT entities)"
    private val workspaceFull = "The entity workspace is full (1 bytes of documents)"

    private suspend fun refusal(service: EntityService, userId: UInt, blueprint: String, identifier: String): String =
        assertFailsWith<BadRequestException> { service.create(request(blueprint, identifier), userId) }.message.orEmpty()

    @Test
    fun `the caps refuse with the same messages in the same order as the three separate statements did, and cross each boundary exactly`() =
        testApplication {
            usePostgresTestcontainer()
            val userId = TestUsers.seed(uniqueEmail("ew-caps"), "pw")
            val narrow = TestEntities.tunedService(narrowReads = true)
            val whole = TestEntities.tunedService(narrowReads = false)
            val narrowBytes = TestEntities.tunedService(narrowReads = true, workspaceDocumentBytes = 1)
            val wholeBytes = TestEntities.tunedService(narrowReads = false, workspaceDocumentBytes = 1)
            val full = "ewc$run-full"
            val roomy = "ewc$run-roomy"
            val fillers = (0 until 6).map { "ewc$run-fill$it" }
            val identifiers = mutableListOf<String>()
            try {
                val empty = blueprintJson.encodeToString(BlueprintDefinition.serializer(), BlueprintDefinition())
                TestBlueprints.plant((listOf(full, roomy) + fillers).associateWith { empty }, userId)

                // The byte budget alone: both twins refuse with the same text, whatever the counts.
                assertEquals(workspaceFull, refusal(narrowBytes, userId, roomy, "ewc$run-b1"))
                assertEquals(workspaceFull, refusal(wholeBytes, userId, roomy, "ewc$run-b2"))

                // The blueprint boundary: 1,999 stored, one more fits, the next is refused — by the narrowed and the whole twin alike.
                val bulk = (1 until MAX_ENTITIES_PER_BLUEPRINT).map { "ewc$run-f$it" }
                identifiers += bulk
                TestEntities.seedBare(full, bulk, userId)
                narrow.create(request(full, "ewc$run-last"), userId)
                identifiers += "ewc$run-last"
                assertEquals(blueprintFull, refusal(narrow, userId, full, "ewc$run-over1"))
                assertEquals(blueprintFull, refusal(whole, userId, full, "ewc$run-over2"))
                // Both caps and the byte budget are over: the blueprint's wins over the bytes, as the statements' order made it.
                assertEquals(blueprintFull, refusal(narrowBytes, userId, full, "ewc$run-over3"))
                assertEquals(blueprintFull, refusal(wholeBytes, userId, full, "ewc$run-over4"))

                // The workspace boundary: fill the rest of the registry but one, one more fits, the next is refused.
                val active = TestEntities.rawRows().count { !it.markedAsDeleted }
                val missing = MAX_ENTITIES_TOTAL - active - 1
                val room = fillers.size * (MAX_ENTITIES_PER_BLUEPRINT - 1)
                assertTrue(missing in 1..room, "the fixture can fill the registry ($active active)")
                var remaining = missing
                fillers.forEachIndexed { index, filler ->
                    val count = minOf(remaining, MAX_ENTITIES_PER_BLUEPRINT - 1)
                    if (count <= 0) return@forEachIndexed
                    val rows = (0 until count).map { "ewc$run-g$index-$it" }
                    identifiers += rows
                    TestEntities.seedBare(filler, rows, userId)
                    remaining -= count
                }
                assertEquals(0, remaining, "the registry is one below its cap")
                narrow.create(request(roomy, "ewc$run-fits"), userId)
                identifiers += "ewc$run-fits"
                assertEquals(registryFull, refusal(narrow, userId, roomy, "ewc$run-r1"))
                assertEquals(registryFull, refusal(whole, userId, roomy, "ewc$run-r2"))
                // The registry's count wins over the blueprint's (a full blueprint) and over the bytes.
                assertEquals(registryFull, refusal(narrow, userId, full, "ewc$run-r3"))
                assertEquals(registryFull, refusal(whole, userId, full, "ewc$run-r4"))
                assertEquals(registryFull, refusal(narrowBytes, userId, full, "ewc$run-r5"))
                assertEquals(registryFull, refusal(wholeBytes, userId, roomy, "ewc$run-r6"))
            } finally {
                TestEntities.removeInBulk(*identifiers.toTypedArray())
                TestBlueprints.removeInBulk(full, roomy, *fillers.toTypedArray())
            }
        }

    /** `SUM(document) + SUM(team)` over the active rows, as PostgreSQL counts them. */
    private suspend fun activeBytes(): Long = inTestTransaction {
        val table = EntityService.Entities
        val documents = Sum(octetLength(table.document), LongColumnType())
        val teams = Sum(octetLength(table.team), LongColumnType())
        val row = table.select(documents, teams).where { table.markedAsDeleted eq false }.single()
        (row.getOrNull(documents) ?: 0L) + (row.getOrNull(teams) ?: 0L)
    }

    @Test
    fun `the byte budget counts the team bytes of active rows and nothing of a soft-deleted row, to the byte`() = testApplication {
        usePostgresTestcontainer()
        val userId = TestUsers.seed(uniqueEmail("ew-bytes"), "pw")
        val blueprint = "ewb$run-bp"
        val identifiers = listOf("ewb$run-active", "ewb$run-gone")
        val created = mutableListOf<String>()
        try {
            val empty = blueprintJson.encodeToString(BlueprintDefinition.serializer(), BlueprintDefinition())
            TestBlueprints.plant(mapOf(blueprint to empty), userId)
            // An ACTIVE row with a team (its bytes count) and a SOFT-DELETED one with a large document and team (none of its bytes do).
            TestEntities.plant(
                listOf(
                    TestEntities.Planted(blueprint, identifiers[0], team = "\"ewb$run-team-of-the-active-row\""),
                    TestEntities.Planted(
                        blueprint, identifiers[1], deleted = true,
                        documentJson = "{\"properties\":{\"filler\":\"${"x".repeat(500)}\"},\"relations\":{}}",
                        team = "\"ewb$run-team-of-the-deleted-row-${"y".repeat(100)}\"",
                    ),
                ),
                userId,
            )
            val request = request(blueprint, "ewb$run-incoming")
            val incoming = documentByteSize(request).toLong()
            val current = activeBytes()
            val narrowFlags = listOf(true, false)
            val tight = narrowFlags.map { TestEntities.tunedService(narrowReads = it, workspaceDocumentBytes = current + incoming - 1) }
            val exact = narrowFlags.map { TestEntities.tunedService(narrowReads = it, workspaceDocumentBytes = current + incoming) }
            val refusal = "The entity workspace is full (${current + incoming - 1} bytes of documents)"
            // One byte too few: refused by both twins (a dropped team sum, or a soft-deleted row counted, moves the total).
            tight.forEach { service ->
                assertEquals(refusal, assertFailsWith<BadRequestException> { service.create(request, userId) }.message)
            }
            // Exactly the room the active rows leave: created by both twins (each created row is removed again before the next tries).
            exact.forEachIndexed { index, service ->
                val response = service.create(request.copy(identifier = "ewb$run-in-$index"), userId)
                created += response.identifier
                TestEntities.remove(response.identifier)
                assertEquals(current, activeBytes(), "the created row's bytes are gone again")
            }
        } finally {
            TestEntities.removeInBulk(*(identifiers + created).toTypedArray())
            TestBlueprints.removeInBulk(blueprint)
        }
    }
}
