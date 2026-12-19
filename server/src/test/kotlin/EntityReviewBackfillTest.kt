package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.users.UserRole
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * V65's backfill, run VERBATIM from the classpath (the `EntityVersionBaselineTest` idiom): the newest history event that would count as a
 * review today supplies an entity's review date and actor, and an entity with none counts from its creation. The fixtures are
 * ordinary created entities plus events planted by SQL with chosen types, params, instants and actors; the review columns are reset to
 * "never" first, the two statements of the migration run, the columns are read, and the whole transaction is rolled back, so nothing of
 * it is committed. The params are the real compact encoding ([encodeParams]), so the text patterns of the migration are tested against
 * exactly what production stores, including a value that tries to impersonate a key.
 */
class EntityReviewBackfillTest {

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    /** The two statements of V65 that rewrite data, cut out of the file the database was built from. */
    private fun backfillStatements(): List<String> {
        val sql = checkNotNull(javaClass.getResource("/db/migration/V65__entity_review.sql")) { "V65 is not on the classpath" }.readText()
        fun statement(start: String): String {
            val from = sql.indexOf(start)
            assertTrue(from >= 0, "V65 has the statement starting $start")
            return sql.substring(from, sql.indexOf(';', from) + 1)
        }
        return listOf(statement("UPDATE entities e"), statement("UPDATE entities SET last_reviewed_at = created_at"))
    }

    private class RollBack(val read: Map<UInt, Pair<Long, UInt?>>) : RuntimeException()

    private fun literal(value: String) = "'${value.replace("'", "''")}'"

    private class Planted(val entityId: UInt, val type: String, val at: Long, val by: UInt, val params: Map<String, String>)

    @Test
    fun `the newest event that counts as a review gives the date and the actor, else the creation`() = testApplication {
        usePostgresTestcontainer()
        val creator = TestUsers.seed(uniqueEmail("ebackfill-creator"), "pw", name = "Creator", role = UserRole.USER)
        val second = TestUsers.seed(uniqueEmail("ebackfill-second"), "pw", name = "Second", role = UserRole.USER)
        val third = TestUsers.seed(uniqueEmail("ebackfill-third"), "pw", name = "Third", role = UserRole.USER)
        val bp = unique("bp-ebackfill")
        val names = listOf(
            "edit-then-noise", "synced-changed", "synced-matched", "kept-local", "source-only", "changed-with-source", "imported",
            "bulk-only", "impersonation", "tie",
        ).associateWith { unique("ent-ebackfill-$it") }
        val bare = unique("ent-ebackfill-bare")
        try {
            TestBlueprints.service.create(BlueprintRequest(identifier = bp, title = "T", schema = BlueprintSchema()), creator)
            val created = names.mapValues { (_, identifier) -> TestEntities.service.create(EntityRequest(bp, identifier, "T"), creator) }
            TestEntities.seedBare(bp, listOf(bare), creator)
            val bareRow = TestEntities.rawRows().first { it.identifier == bare }
            val bareCreatedAt = TestEntities.reviewOf(bareRow.id).updatedAt

            fun id(key: String) = created.getValue(key).id
            // Each entity's own CREATED event instant: the base the planted events are measured from.
            val base = created.mapValues { (_, row) -> TestEntityEvents.of(row.id).single().timestamp }
            fun planted(key: String, type: String, plus: Long, by: UInt, params: Map<String, String>) =
                Planted(id(key), type, base.getValue(key) + plus, by, params)

            val sourceOnly = mapOf("changed" to "sourceUrl", "sourceUrl.to" to "https://example.test/x")
            val plantedEvents = listOf(
                // The newest event that counts is the first update; the later bulk, cascade and source-only events do not.
                planted("edit-then-noise", "UPDATED", 10_000, second, mapOf("changed" to "title", "title.from" to "a", "title.to" to "b")),
                planted("edit-then-noise", "UPDATED", 20_000, third, mapOf("origin" to "bulk", "bulkId" to "x", "changed" to "title")),
                planted(
                    "edit-then-noise", "UPDATED", 30_000, third,
                    mapOf("origin" to "cascade", "causeEntityId" to "1", "changed" to "relations.peer"),
                ),
                planted("edit-then-noise", "UPDATED", 40_000, third, sourceOnly),
                planted("synced-changed", "SYNCED", 10_000, second, mapOf("changed" to "properties.x")),
                planted("synced-matched", "SYNCED", 10_000, second, emptyMap()),
                planted("kept-local", "SYNCED", 10_000, third, mapOf("origin" to "sync-kept-local")),
                planted("source-only", "UPDATED", 10_000, second, sourceOnly),
                planted("changed-with-source", "UPDATED", 10_000, second, mapOf("changed" to "title,sourceUrl")),
                planted("imported", "UPDATED", 10_000, third, mapOf("origin" to "import", "changed" to "title")),
                planted("bulk-only", "UPDATED", 10_000, second, mapOf("origin" to "bulk", "bulkId" to "y", "changed" to "title")),
                // A value that spells out another key inside itself: the encoder escapes its quotes, so it can never read as one.
                planted("impersonation", "UPDATED", 10_000, second, mapOf("changed" to "title", "title.to" to "\",\"origin\":\"bulk")),
                // Two qualifying events at one instant: the later row wins.
                planted("tie", "UPDATED", 10_000, second, mapOf("changed" to "title")),
                planted("tie", "UPDATED", 10_000, third, mapOf("changed" to "title")),
            )
            val expected = mapOf(
                id("edit-then-noise") to (base.getValue("edit-then-noise") + 10_000 to second),
                id("synced-changed") to (base.getValue("synced-changed") + 10_000 to second),
                id("synced-matched") to (base.getValue("synced-matched") to creator),
                id("kept-local") to (base.getValue("kept-local") + 10_000 to third),
                id("source-only") to (base.getValue("source-only") to creator),
                id("changed-with-source") to (base.getValue("changed-with-source") + 10_000 to second),
                id("imported") to (base.getValue("imported") + 10_000 to third),
                id("bulk-only") to (base.getValue("bulk-only") to creator),
                id("impersonation") to (base.getValue("impersonation") + 10_000 to second),
                id("tie") to (base.getValue("tie") + 10_000 to third),
                bareRow.id to (bareCreatedAt to creator),
            )

            var read: Map<UInt, Pair<Long, UInt?>> = emptyMap()
            try {
                suspendTransaction(sharedDatabaseForTests()) {
                    val tx = TransactionManager.current()
                    for (event in plantedEvents) {
                        tx.exec(
                            "INSERT INTO entity_events (entity_id, user_id, created_at, event_type, params) VALUES " +
                                "(${event.entityId}, ${event.by}, ${event.at}, ${literal(event.type)}, " +
                                "${literal(encodeParams(event.params))})",
                        )
                    }
                    // The upgrade's starting point: no entity has been reviewed yet.
                    tx.exec("UPDATE entities SET last_reviewed_at = 0, last_reviewed_by = NULL")
                    backfillStatements().forEach { tx.exec(it) }
                    val t = ch.nokillswit.entities.EntityService.Entities
                    val rows = t.selectAll().where { t.id inList expected.keys.toList() }
                        .map { it[t.id].value to (it[t.lastReviewedAt] to it[t.lastReviewedBy]?.value) }
                        .toList()
                    throw RollBack(rows.toMap())
                }
            } catch (done: RollBack) {
                read = done.read
            }

            for ((entityId, want) in expected) {
                assertEquals(want, read.getValue(entityId), "entity $entityId")
            }
            // Nothing of it was committed: the planted events and the rewritten columns are gone.
            created.values.forEach { assertEquals(1, TestEntityEvents.count(it.id), "only the CREATED event remains") }
            assertEquals(created.getValue("edit-then-noise").createdAt, TestEntities.reviewOf(id("edit-then-noise")).lastReviewedAt)
        } finally {
            TestEntities.remove(*names.values.toTypedArray())
            TestEntities.removeInBulk(bare)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the migration leaves a never-reviewed column default and the thresholds table seeded`() = testApplication {
        usePostgresTestcontainer()
        val sql = checkNotNull(javaClass.getResource("/db/migration/V65__entity_review.sql")).readText()
        assertTrue("last_reviewed_at BIGINT  NOT NULL DEFAULT 0" in sql, "a row written without a reviewer reads as never reviewed")
        assertTrue("VALUES (1, 90, 180, 0, NULL)" in sql, "the shipped thresholds")
    }
}
