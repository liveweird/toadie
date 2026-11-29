package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.AttestationRequest
import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.attest
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The attestation write takes `LOCK_CONFORMANCE_RULES` and resolves the record INSIDE it (2.40.0, `persistence.md`): with the table
 * held by another connection the write is observed WAITING (`pg_locks`, no sleeps), the record is closed meanwhile from another
 * connection, and once released the write answers the not-in-scope `409` and stores nothing; with no change meanwhile it succeeds.
 */
class ConformanceAttestationConcurrencyTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private lateinit var app: Application

    private suspend fun ApplicationTestBuilder.enabledApp() {
        configureApp(
            "integration.enabled" to "true",
            "conformance.enabled" to "true",
            "conformance.attestationsPerMinute" to "600",
        )
        application {
            app = this
            attributes.put(ConformanceOverridesKey, ConformanceOverrides(firstCycleDelayMillis = 3_600_000L))
        }
        startApplication()
        TestRefTargets.ensure()
    }

    private val attestation = buildJsonObject {
        put("verdict", "PASS")
        put("note", "Reviewed")
    }.toString()

    /** An admin client, one MANUAL rule and one entity in its scope with an open record; cleans up after [block]. */
    private suspend fun ApplicationTestBuilder.withManualRecord(prefix: String, block: suspend (HttpClient, UInt, String) -> Unit) {
        enabledApp()
        val admin = seededClient(prefix, UserRole.ADMIN)
        val bp = unique("bp-$prefix")
        val name = unique("ent-$prefix")
        val key = uniqueRuleKey()
        try {
            admin.postJson(
                "/api/v1/blueprints",
                BlueprintRequest(
                    identifier = bp,
                    title = "T",
                    schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                    ownership = OwnershipDefinition(type = "Direct"),
                ),
            )
            val id = admin.postJson(
                "/api/v1/entities",
                EntityRequest(blueprint = bp, identifier = name, title = "T", properties = buildJsonObject { put("tier", "x") }),
            ).body<EntityResponse>().id
            TestConformance.service().pushRule(
                key,
                conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30),
                TestUsers.seed(uniqueEmail("$prefix-by"), "pw"),
            )
            app.attributes[ConformanceReconcilerKey].runCycle(setOf(key))
            block(admin, id, key)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    /** Posts the attestation, observes it parked on the rule lock, runs [whileWaiting], releases the lock and answers the response. */
    private suspend fun attestBehindRuleLock(
        admin: HttpClient,
        id: UInt,
        key: String,
        whileWaiting: suspend () -> Unit = {},
    ): HttpResponse = coroutineScope {
        val barrier = ConformanceRulesWriteBarrier.acquire()
        val pending = async {
            admin.post("/api/v1/entities/$id/conformance/$key/attestations") {
                contentType(ContentType.Application.Json)
                setBody(attestation)
            }
        }
        try {
            barrier.awaitWriters(1)
            whileWaiting()
        } finally {
            barrier.release()
        }
        withTimeout(15_000) { pending.await() }
    }

    @Test
    fun `an attestation waits for the rule lock and sees a record closed meanwhile as not in scope, storing nothing`() = testApplication {
        withManualRecord("cf-attc-close") { admin, id, key ->
            // The write is parked on the table lock and has read nothing yet: close the record from another connection.
            val response = attestBehindRuleLock(admin, id, key) { TestConformance.closeRecord(key, id) }
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("The entity is not in the rule's scope", response.body<ProblemDetail>().detail)
            assertEquals(emptyList(), TestConformance.resultRows(key), "a refused attestation stores no row")
        }
    }

    @Test
    fun `an attestation that waited for the rule lock and found nothing changed is stored`() = testApplication {
        withManualRecord("cf-attc-ok") { admin, id, key ->
            assertEquals(HttpStatusCode.Created, attestBehindRuleLock(admin, id, key).status)
            assertEquals(1, TestConformance.resultRows(key).size)
        }
    }

    @Test
    fun `an invalid body never waits for the rule lock - the route and the service both answer before taking it`() = testApplication {
        withManualRecord("cf-attc-bad") { admin, id, key ->
            val barrier = ConformanceRulesWriteBarrier.acquire()
            try {
                val refused = withTimeout(5_000) {
                    admin.post("/api/v1/entities/$id/conformance/$key/attestations") {
                        contentType(ContentType.Application.Json)
                        setBody(buildJsonObject { put("verdict", "ERROR"); put("note", "n") }.toString())
                    }
                }
                assertEquals(HttpStatusCode.BadRequest, refused.status)
                // A direct caller of the service is guarded too, and still before the lock.
                val failure = withTimeout(5_000) {
                    runCatching { TestConformance.service().attest(id, key, AttestationRequest("PASS", "   "), 1u) }.exceptionOrNull()
                }
                assertTrue(failure is BadRequestException, "expected a 400 from the service, got $failure")
            } finally {
                barrier.release()
            }
            assertEquals(emptyList(), TestConformance.resultRows(key))
        }
    }
}
