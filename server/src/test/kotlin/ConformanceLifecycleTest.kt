package ch.nokillswit

import ch.nokillswit.conformance.ConformanceOverrides
import ch.nokillswit.conformance.ConformanceOverridesKey
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.conformance.ConformanceReconcilerKey
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.users.UserRole
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconciler's lifecycle (`conformance/Conformance.kt`): with `conformance.enabled` the application starts it and publishes it, a
 * push-style request reconciles the named rule through the loop (first-cycle delay made zero here), and once the application stops the
 * loop is completed, not left running against a disposed pool; with the flag off nothing starts.
 */
class ConformanceLifecycleTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun <T : Any> await(read: suspend () -> T?): T {
        repeat(200) {
            read()?.let { return it }
            delay(100)
        }
        error("the reconciler never reached the awaited state")
    }

    @Test
    fun `an enabled application reconciles a requested rule through its loop and stops with it`() {
        var reconciler: ConformanceReconciler? = null
        val key = uniqueRuleKey()
        val bp = unique("bp-cl-loop")
        val name = unique("ent-cl-loop")
        runBlocking {
            lateinit var app: Application
            testApplication {
                configureApp("conformance.enabled" to "true")
                application {
                    app = this
                    attributes.put(ConformanceOverridesKey, ConformanceOverrides(firstCycleDelayMillis = 0))
                }
                startApplication()
                TestRefTargets.ensure()
                val admin = seededClient("cl-loop", UserRole.ADMIN)
                val by = TestUsers.seed(uniqueEmail("cl-loop-by"), "pw")
                val running = assertNotNull(app.attributes.getOrNull(ConformanceReconcilerKey), "the reconciler is published once started")
                reconciler = running
                assertTrue(assertNotNull(running.loop).isActive, "the loop is running")
                try {
                    admin.postJson(
                        "/api/v1/blueprints",
                        BlueprintRequest(
                            identifier = bp,
                            title = "T",
                            schema = BlueprintSchema(properties = mapOf("tier" to PropertyDefinition(type = "string"))),
                        ),
                    )
                    admin.postJson("/api/v1/entities", EntityRequest(bp, name, "T", properties = buildJsonObject { put("tier", "a") }))
                    // The first (full) cycle is provably over before the push, so only the request can reconcile the new rule.
                    await { running.fullCycleCount.takeIf { it >= 1 } }
                    val service = TestConformance.service()
                    service.pushRule(key, conformanceRule(key, 1, "MATCH (s:`$bp`) RETURN s"), by)
                    running.requestReconcile(key)
                    await { service.readRule(key)?.lastReconciledAt }
                    assertTrue(TestConformance.openRecordCount(key) == 1)
                } finally {
                    TestConformance.purge(key)
                    TestEntities.remove(name)
                    TestBlueprints.remove(bp)
                }
            }
        }
        assertTrue(assertNotNull(reconciler).loop?.isCompleted == true, "the application's stop completed the loop")
    }

    @Test
    fun `a disabled application starts no reconciler`() = runBlocking {
        lateinit var app: Application
        testApplication {
            configureApp("conformance.enabled" to "false")
            application { app = this }
            startApplication()
            assertFalse(app.attributes.contains(ConformanceReconcilerKey))
            assertNull(app.attributes.getOrNull(ConformanceReconcilerKey))
        }
    }
}
