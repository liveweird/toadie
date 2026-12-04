package ch.nokillswit

import ch.nokillswit.conformance.AttestationRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The attestation history across records (2.46.0, decision D1 "follow the identity"): `GET …/attestations` lists the attestations of
 * EVERY record of the entity and the rule, the closed ones labelled with `recordClosedAt`, and those of a soft-deleted entity that held
 * the same blueprint and (case-folded) identifier, labelled `entityDeleted`. The same resolution serves the runner history
 * (`ConformanceResultHistoryTest`).
 */
class ConformanceHistoryTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.history(entityId: Any, key: String, query: String = ""): HttpResponse =
        get("/api/v1/entities/$entityId/conformance/$key/attestations$query")

    private suspend fun HttpResponse.items(): List<JsonObject> = jsonObject().getValue("items").jsonArray.map { it.jsonObject }

    private suspend fun HttpClient.attest(entityId: Any, key: String, note: String): Long {
        val response = postJson("/api/v1/entities/$entityId/conformance/$key/attestations", AttestationRequest("PASS", note))
        assertEquals(HttpStatusCode.Created, response.status)
        return response.jsonObject().getValue("id").jsonPrimitive.long
    }

    @Test
    fun `the history follows the entity's records, its closed memberships and its soft-deleted twins, and no other identity`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-hist-id", UserRole.ADMIN)
            val bp = unique("bp-cf-hid")
            val otherBp = unique("bp-cf-hid2")
            val ident = unique("ent-hid")
            val recreated = ident.replaceFirstChar { it.uppercase() }
            val stranger = unique("ent-hid-other")
            val key = uniqueRuleKey()
            val by = TestUsers.seed(uniqueEmail("cf-hist-id-by"), "pw")
            try {
                admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
                admin.postJson("/api/v1/blueprints", runnerBlueprint(otherBp))
                val first = admin.postJson("/api/v1/entities", runnerEntity(bp, ident)).body<EntityResponse>().id
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), by)
                runner.cycle(key)

                // Nothing attested: an empty page.
                assertEquals(0, admin.history(first, key).jsonObject().getValue("total").jsonPrimitive.int)

                // a1 on the first record; the entity leaves the scope and re-enters (a NEW record); a2 on the second.
                runner.now.set(runner.now.get() + 1_000)
                val a1 = admin.attest(first, key, "first membership")
                runner.now.set(runner.now.get() + 1_000)
                val closedAt = runner.now.get()
                TestConformance.closeRecord(key, first, leftAt = closedAt)
                TestConformance.openRecord(key, first, enteredAt = closedAt)
                runner.now.set(runner.now.get() + 1_000)
                val a2 = admin.attest(first, key, "second membership")

                // The SAME identifier under another blueprint, soft-deleted, holding an attestation of its own: never a twin.
                val foreign = admin.postJson("/api/v1/entities", runnerEntity(otherBp, ident)).body<EntityResponse>().id
                TestConformance.openRecord(key, foreign)
                val foreignRecord = TestConformance.openRecordId(key, foreign)
                TestConformance.result(foreignRecord, by, checkedAt = runner.now.get(), note = "other blueprint")
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$foreign").status)
                // A live entity with another identifier in the same blueprint and rule: not a twin either.
                val bystander = admin.postJson("/api/v1/entities", runnerEntity(bp, stranger)).body<EntityResponse>().id
                runner.cycle(key)
                runner.now.set(runner.now.get() + 1_000)
                admin.attest(bystander, key, "somebody else's review")

                val own = admin.history(first, key).items()
                assertEquals(listOf(a2, a1), own.map { it.getValue("id").jsonPrimitive.long }, "newest first, across both records")
                assertEquals(listOf(JsonNull, JsonPrimitive(closedAt)), own.map { it["recordClosedAt"] })
                assertEquals(listOf(JsonPrimitive(false), JsonPrimitive(false)), own.map { it["entityDeleted"] })

                // The entity is deleted and re-created under the same identifier (another case): a NEW entity row, and the reviews of the
                // deleted one are still its history.
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$first").status)
                assertEquals(HttpStatusCode.NotFound, admin.history(first, key).status, "a soft-deleted entity has no history of its own")
                runner.cycle(key)
                val second = admin.postJson("/api/v1/entities", runnerEntity(bp, recreated)).body<EntityResponse>().id
                runner.cycle(key)
                runner.now.set(runner.now.get() + 1_000)
                val a3 = admin.attest(second, key, "after the re-creation")

                val page = admin.history(second, key)
                val items = page.items()
                assertEquals(listOf(a3, a2, a1), items.map { it.getValue("id").jsonPrimitive.long })
                assertEquals(3, page.jsonObject().getValue("total").jsonPrimitive.int)
                assertEquals(listOf(JsonPrimitive(false), JsonPrimitive(true), JsonPrimitive(true)), items.map { it["entityDeleted"] })
                assertEquals(JsonNull, items.first()["recordClosedAt"], "the live entity's open record")
                assertEquals(
                    listOf(true, true),
                    items.drop(1).map { it.getValue("recordClosedAt") != JsonNull },
                    "the deleted entity's records closed (its own leave, and the cycle after its deletion)",
                )

                // Paging and sorting run in SQL over the union of the records.
                val second2 = admin.history(second, key, "?pageSize=2&page=2").items()
                assertEquals(listOf(a1), second2.map { it.getValue("id").jsonPrimitive.long })
                assertEquals(
                    listOf(a1, a2, a3),
                    admin.history(second, key, "?sort=checkedAt").items().map { it.getValue("id").jsonPrimitive.long },
                )

                // Neither the other blueprint's deleted twin nor the bystander's review is listed, whatever the page.
                val notes = items.map { it.getValue("note").jsonPrimitive.content }
                assertEquals(false, notes.any { it in setOf("other blueprint", "somebody else's review") })
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(ident, recreated, stranger)
                TestBlueprints.remove(bp, otherBp)
            }
        }

    @Test
    fun `a rename onto a deleted entity's identifier adopts that entity's history, as a re-creation does`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-hist-rename", UserRole.ADMIN)
        val bp = unique("bp-cf-hrn")
        val old = unique("ent-hrn-old")
        val other = unique("ent-hrn-other")
        val key = uniqueRuleKey()
        val by = TestUsers.seed(uniqueEmail("cf-hist-rn-by"), "pw")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val deleted = admin.postJson("/api/v1/entities", runnerEntity(bp, old)).body<EntityResponse>().id
            val survivor = admin.postJson("/api/v1/entities", runnerEntity(bp, other)).body<EntityResponse>().id
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), by)
            runner.cycle(key)
            runner.now.set(runner.now.get() + 1_000)
            val ofDeleted = admin.attest(deleted, key, "reviewed under the old identity")
            runner.now.set(runner.now.get() + 1_000)
            val ofSurvivor = admin.attest(survivor, key, "reviewed under its own identity")
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/entities/$deleted").status)

            // Before the rename the survivor's history is its own only.
            assertEquals(listOf(ofSurvivor), admin.history(survivor, key).items().map { it.getValue("id").jsonPrimitive.long })

            // The rename is a PUT of another entity onto the deleted one's (case-folded) identifier: the identity is what history follows,
            // so the deleted entity's review is adopted, labelled entityDeleted, as after a re-creation (the documented consequence).
            assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/entities/$survivor", runnerEntity(bp, old.uppercase())).status)
            val adopted = admin.history(survivor, key).items()
            assertEquals(listOf(ofSurvivor, ofDeleted), adopted.map { it.getValue("id").jsonPrimitive.long })
            assertEquals(listOf(JsonPrimitive(false), JsonPrimitive(true)), adopted.map { it["entityDeleted"] })
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(old, other, old.uppercase())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a rule that is not active and an entity out of scope answer their closed records' attestations`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-hist-closed", UserRole.ADMIN)
        val bp = unique("bp-cf-hcl")
        val name = unique("ent-hcl")
        val key = uniqueRuleKey()
        val by = TestUsers.seed(uniqueEmail("cf-hist-cl-by"), "pw")
        try {
            admin.postJson("/api/v1/blueprints", runnerBlueprint(bp))
            val id = admin.postJson("/api/v1/entities", runnerEntity(bp, name)).body<EntityResponse>().id
            val query = "MATCH (s:`$bp`) RETURN s"
            TestConformance.service().pushRule(key, conformanceRule(key, query = query, manualCadence = 30), by)
            runner.cycle(key)
            val attested = admin.attest(id, key, "while in scope")

            // The rule is withdrawn: its records close, the attestation stays history (it used to answer an empty page).
            TestConformance.service().pushRule(key, conformanceRule(key, 2, query = query, manualCadence = 30, status = "WITHDRAWN"), by)
            val afterWithdraw = admin.history(id, key).items()
            assertEquals(listOf(attested), afterWithdraw.map { it.getValue("id").jsonPrimitive.long })
            assertEquals(false, afterWithdraw.single().getValue("recordClosedAt") == JsonNull)

            // 404s are unchanged: an unknown entity first, then a key never pushed.
            assertEquals(HttpStatusCode.NotFound, admin.history(2_000_000_000, key).status)
            assertEquals(HttpStatusCode.NotFound, admin.history(id, uniqueRuleKey()).status)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }
}
