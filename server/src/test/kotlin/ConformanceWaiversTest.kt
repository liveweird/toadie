package ch.nokillswit

import ch.nokillswit.conformance.ConformanceEntityRef
import ch.nokillswit.conformance.ConformanceRegistryFullException
import ch.nokillswit.conformance.ConformanceWaiverEntry
import ch.nokillswit.conformance.ConformanceWaiverSet
import ch.nokillswit.conformance.replaceWaivers
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Waivers (6.5, V55, 2.42.0) over the real route with the feature clock pinned: the order of answers, the revision rule, the whole-set
 * replace, the database-folded one-per-entity rule, the byte cap, the audit event, and the waiver's effect on every status read — EXEMPT
 * through the `until` day and gone the day after with no push, in the summary, both records twins and the entity's rows, with the
 * runner's due work and the attestation and result writes still accepted for an exempt record.
 */
class ConformanceWaiversTest {
    private val runner = RunnerApp()

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun at(instant: String) = Instant.parse(instant).toEpochMilli()

    private suspend fun pusher(): UInt = TestUsers.seed(uniqueEmail("cf-wv-by"), "pw")

    private fun waiver(
        identifier: String,
        waiverId: Long = 7,
        blueprint: String = "service",
        until: String = "2027-06-30",
        reason: String = "Replaced by billing-v2 in Q2",
        approvedBy: String = "Ada Lovelace",
        url: String = "https://hammurabi.example.com/adrs/42/waivers/7",
    ) = ConformanceWaiverEntry(waiverId, ConformanceEntityRef(blueprint, identifier), until, reason, approvedBy, url)

    private fun body(revision: Long, vararg waivers: ConformanceWaiverEntry): String =
        Json.encodeToString(ConformanceWaiverSet.serializer(), ConformanceWaiverSet(revision, waivers.toList()))

    private suspend fun HttpClient.putWaivers(rule: String, apiKey: String?, body: String): HttpResponse =
        put("/integration/conformance/v1/rules/$rule/waivers") {
            contentType(ContentType.Application.Json)
            apiKey?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.create(blueprint: String, identifier: String): UInt =
        postJson("/api/v1/entities", runnerEntity(blueprint, identifier)).also { assertEquals(HttpStatusCode.Created, it.status) }
            .body<EntityResponse>().id

    private suspend fun HttpClient.records(rulesKey: String, rule: String): Map<String, JsonObject> =
        get("/integration/conformance/v1/rules/$rule/records?pageSize=100") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }
            .jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .associateBy { it.getValue("entity").jsonObject.text("identifier") }

    private suspend fun HttpClient.summary(rulesKey: String, rule: String): JsonObject =
        get("/integration/conformance/v1/rules/$rule/summary") { header(HttpHeaders.Authorization, "Bearer $rulesKey") }.jsonObject()

    private suspend fun HttpClient.entityRow(entityId: UInt, rule: String): JsonObject =
        get("/api/v1/entities/$entityId/conformance").jsonObject().getValue("items").jsonArray.map { it.jsonObject }
            .single { it.text("key") == rule }

    private fun JsonObject.waiverObject() = getValue("waiver").let { if (it == JsonNull) null else it.jsonObject }

    private fun expectedWaiver(waiver: ConformanceWaiverEntry) = buildJsonObject {
        put("waiverId", waiver.waiverId)
        put("until", waiver.until)
        put("reason", waiver.reason)
        put("approvedBy", waiver.approvedBy)
        put("url", waiver.url)
    }

    // -- The route: order of answers, revisions, replace ---------------------------------------------

    @Test
    fun `the order of answers - 401, 403, the body 400 before the 404, then 404 for a key never pushed`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val (readId, readKey, _) = mintScopedKey(IntegrationScope.READ)
        val never = uniqueRuleKey()
        try {
            val good = body(1, waiver("a"))
            assertEquals(HttpStatusCode.Unauthorized, client.putWaivers(never, null, "{").status)
            assertEquals(HttpStatusCode.Forbidden, client.putWaivers(never, readKey, "{").status)
            // A malformed body is a 400 BEFORE the rule is looked up; only a valid one reaches the 404.
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers(never, rulesKey, "{").status)
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers(never, rulesKey, """{"revision":1,"waivers":[],"extra":1}""").status)
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers(never, rulesKey, body(-1, waiver("a"))).status)
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers(never, rulesKey, body(1, waiver("a", until = "2027-02-30"))).status)
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers("ADR-1", rulesKey, good).status)
            // Two spellings the DATABASE folds together are a 400 even for a key never pushed.
            val folded = body(1, waiver("Foo"), waiver("foo", waiverId = 8))
            assertEquals(HttpStatusCode.BadRequest, client.putWaivers(never, rulesKey, folded).status)
            assertEquals(HttpStatusCode.NotFound, client.putWaivers(never, rulesKey, good).status)
            assertEquals(HttpStatusCode.NotFound, client.putWaivers(never, rulesKey, body(0)).status)
        } finally {
            TestIntegrationClients.service.revoke(rulesId)
            TestIntegrationClients.service.revoke(readId)
        }
    }

    @Test
    fun `a set is applied, a stale or equal revision is not and answers the stored one, and a first push of revision 0 applies`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val key = uniqueRuleKey()
            val other = uniqueRuleKey()
            val by = pusher()
            val service = TestConformance.service()
            try {
                service.pushRule(key, conformanceRule(key), by)
                service.pushRule(other, conformanceRule(other), by)
                assertNull(TestConformance.waiverSetHead(key).revision, "no set was ever pushed")

                val first = client.putWaivers(key, rulesKey, body(5, waiver("a")))
                assertEquals(HttpStatusCode.OK, first.status)
                val answered = first.jsonObject().mapValues { it.value.jsonPrimitive.content }
                assertEquals(mapOf("key" to key, "revision" to "5", "applied" to "true"), answered)
                assertEquals(5L, TestConformance.waiverSetHead(key).revision)
                assertEquals(runner.now.get(), TestConformance.waiverSetHead(key).updatedAt)

                // The same revision, and an older one, change nothing and answer the STORED revision.
                listOf(5L, 4L, 0L).forEach { revision ->
                    val stale = client.putWaivers(key, rulesKey, body(revision, waiver("zzz", waiverId = 99))).jsonObject()
                    assertEquals(JsonPrimitive(false), stale["applied"], "revision $revision")
                    assertEquals(JsonPrimitive(5L), stale["revision"], "revision $revision")
                }
                assertEquals(listOf("a"), TestConformance.waiverRows(key).map { it.identifier }, "a stale push stores nothing")

                val newer = client.putWaivers(key, rulesKey, body(6, waiver("b"))).jsonObject()
                assertEquals(JsonPrimitive(true), newer["applied"])
                assertEquals(listOf("b"), TestConformance.waiverRows(key).map { it.identifier }, "a newer set REPLACES the old one")

                // Revision 0 is a first push's, and the rule's own revision is independent of the set's.
                val zero = client.putWaivers(other, rulesKey, body(0, waiver("c"))).jsonObject()
                assertEquals(JsonPrimitive(true), zero["applied"])
                assertEquals(JsonPrimitive(0L), zero["revision"])
                assertEquals(JsonPrimitive(false), client.putWaivers(other, rulesKey, body(0, waiver("d"))).jsonObject()["applied"])
                assertEquals(listOf("c"), TestConformance.waiverRows(other).map { it.identifier })
            } finally {
                TestConformance.purge(key, other)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `a deleted rule keeps its row so the closing empty set is 200, which clears the waivers`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val key = uniqueRuleKey()
        val service = TestConformance.service()
        try {
            service.pushRule(key, conformanceRule(key), pusher())
            assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(1, waiver("a"), waiver("b", waiverId = 8))).status)
            service.pushRule(key, conformanceRule(key, revision = 2, status = "WITHDRAWN", deleted = true), pusher())
            val closing = client.putWaivers(key, rulesKey, body(2))
            assertEquals(HttpStatusCode.OK, closing.status)
            assertEquals(JsonPrimitive(true), closing.jsonObject()["applied"])
            assertEquals(emptyList(), TestConformance.waiverRows(key))
            assertEquals(0L, TestConformance.waiverSetHead(key).bytes)
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    @Test
    fun `a body over 4 MiB is 413`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        try {
            val oversized = """{"revision":1,"waivers":[],"padding":"${"x".repeat(4 * 1024 * 1024 + 1)}"}"""
            assertEquals(HttpStatusCode.PayloadTooLarge, client.putWaivers(uniqueRuleKey(), rulesKey, oversized).status)
        } finally {
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    @Test
    fun `a push is audited by counts only - never a reason, an approver, a URL or an entity`() = testApplication {
        runner.start(this)
        val client = jsonClient()
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val key = uniqueRuleKey()
        val secret = unique("secret-reason")
        try {
            TestConformance.service().pushRule(key, conformanceRule(key), pusher())
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(1, waiver("a", reason = secret))).status)
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(1, waiver("a", reason = secret))).status)
                assertEquals(HttpStatusCode.BadRequest, client.putWaivers(key, rulesKey, body(3, waiver("a", until = "nope"))).status)
                assertEquals(HttpStatusCode.NotFound, client.putWaivers(uniqueRuleKey(), rulesKey, body(1)).status)
                val applied = assertNotNull(
                    capture.awaitEvent { it.message == "conformance.waivers_replaced" && it.hasKeyValue("applied", true) },
                )
                assertTrue(applied.hasKeyValue("key", key) && applied.hasKeyValue("revision", 1L) && applied.hasKeyValue("count", 1))
                assertTrue(applied.hasKeyValue("completed", true))
                assertEquals(
                    setOf("key", "revision", "count", "applied", "completed", "clientId", "byUserId"),
                    applied.keyValuePairs.map { it.key }.toSet(),
                    "counts and ids only",
                )
                assertNotNull(capture.awaitEvent { it.message == "conformance.waivers_replaced" && it.hasKeyValue("applied", false) })
                // Exactly the two pushes that reached the service: the 400 and the 404 emitted nothing.
                assertEquals(2, capture.events.count { it.message == "conformance.waivers_replaced" })
                val everything = capture.events.joinToString("\n") { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                }
                listOf(secret, "Ada Lovelace", "hammurabi.example.com").forEach { assertTrue(it !in everything, it) }
            }
        } finally {
            TestConformance.purge(key)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    // -- The one-per-entity rule is the database's, the byte cap is a total ---------------------------

    @Test
    fun `two spellings the database folds together are a 400 duplicate, never a unique-index 409 - and nothing is stored`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val key = uniqueRuleKey()
            val service = TestConformance.service()
            try {
                service.pushRule(key, conformanceRule(key), pusher())
                // ASCII, and the case Kotlin and PostgreSQL disagree on: lower() of a capital sigma never writes the FINAL sigma, so
                // Kotlin's lowercase() keeps "Σ-ΟΣ" and "σ-οσ" apart while the database folds them to one key.
                val pairs = listOf("Foo" to "foo", "Σ-ΟΣ" to "σ-οσ")
                pairs.forEach { (one, two) ->
                    val response = client.putWaivers(key, rulesKey, body(1, waiver(one), waiver(two, waiverId = 8)))
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$one / $two")
                    assertEquals(
                        HttpStatusCode.BadRequest,
                        client.putWaivers(key, rulesKey, body(1, waiver(two, waiverId = 9), waiver(one))).status,
                        "the other order",
                    )
                }
                assertEquals(emptyList(), TestConformance.waiverRows(key))
                assertNull(TestConformance.waiverSetHead(key).revision, "a refused push stamps no revision")

                // A different blueprint with the same identifier is another entity: not a duplicate.
                assertEquals(
                    HttpStatusCode.OK,
                    client.putWaivers(key, rulesKey, body(1, waiver("same"), waiver("same", blueprint = "other-bp", waiverId = 8))).status,
                )
                // A duplicate is a 400 even when the push would be stale: validation precedes the revision rule.
                val stale = body(1, waiver("Foo"), waiver("foo", waiverId = 8))
                assertEquals(HttpStatusCode.BadRequest, client.putWaivers(key, rulesKey, stale).status)
                // The stored keys are the database's own folding.
                val rows = TestConformance.waiverRows(key)
                assertEquals(listOf("same", "same"), rows.map { it.identifierKey })
                assertEquals(rows.map { TestConformance.dbLower(it.identifier) }, rows.map { it.identifierKey })
            } finally {
                TestConformance.purge(key)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    @Test
    fun `the 64 MiB cap is a total over every rule - the typed 400 names it, the own old set is replaced, nothing is half-written`() =
        testApplication {
            runner.start(this)
            val keyA = uniqueRuleKey()
            val keyB = uniqueRuleKey()
            val by = pusher()
            try {
                val plain = TestConformance.service()
                plain.pushRule(keyA, conformanceRule(keyA), by)
                plain.pushRule(keyB, conformanceRule(keyB), by)
                val big = listOf(waiver("a", reason = "r".repeat(300)), waiver("b", waiverId = 8, reason = "r".repeat(300)))
                val one = listOf(waiver("c", reason = "r".repeat(300)))
                val bigBytes = big.sumOf { ch.nokillswit.conformance.waiverBytes(it) }
                val oneBytes = one.sumOf { ch.nokillswit.conformance.waiverBytes(it) }
                // The cap sits exactly where A's set of two fits and nothing more does (rules of other tests hold none of their own).
                val capped = TestConformance.service(maxWaiverBytes = TestConformance.waiverBytesTotal() + bigBytes)
                assertEquals(true, capped.replaceWaivers(keyA, ConformanceWaiverSet(1, big)).applied)
                assertEquals(bigBytes, TestConformance.waiverSetHead(keyA).bytes)

                val full = assertFailsWith<ConformanceRegistryFullException> { capped.replaceWaivers(keyB, ConformanceWaiverSet(1, one)) }
                assertTrue("exceed" in full.message.orEmpty() && "bytes" in full.message.orEmpty(), full.message)
                assertTrue(full is BadRequestException, "the typed problem is a 400")
                assertEquals(emptyList(), TestConformance.waiverRows(keyB), "a refused push stores nothing")
                assertNull(TestConformance.waiverSetHead(keyB).revision)

                // A's own old set is REPLACED, not added to: the same size again, and a smaller one, fit; the total follows.
                assertEquals(true, capped.replaceWaivers(keyA, ConformanceWaiverSet(2, big)).applied)
                assertEquals(true, capped.replaceWaivers(keyA, ConformanceWaiverSet(3, one)).applied)
                assertEquals(oneBytes, TestConformance.waiverSetHead(keyA).bytes)
                // …and the room A gave back is B's.
                assertEquals(true, capped.replaceWaivers(keyB, ConformanceWaiverSet(1, one)).applied)
                assertEquals(oneBytes, TestConformance.waiverSetHead(keyB).bytes)
            } finally {
                TestConformance.purge(keyA, keyB)
            }
        }

    @Test
    fun `the typed registry-full 400 comes over HTTP when a push would pass the waiver total, and nothing is stored`() = testApplication {
        val capped = RunnerApp(maxWaiverBytes = TestConformance.waiverBytesTotal() + ch.nokillswit.conformance.waiverBytes(waiver("a")) * 2)
        capped.start(this)
        val client = jsonClient()
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val keyA = uniqueRuleKey()
        val keyB = uniqueRuleKey()
        try {
            val service = TestConformance.service()
            service.pushRule(keyA, conformanceRule(keyA), pusher())
            service.pushRule(keyB, conformanceRule(keyB), pusher())
            assertEquals(HttpStatusCode.OK, client.putWaivers(keyA, rulesKey, body(1, waiver("a"), waiver("b", waiverId = 8))).status)
            val full = client.putWaivers(keyB, rulesKey, body(1, waiver("c"), waiver("d", waiverId = 8), waiver("e", waiverId = 9)))
            assertEquals(HttpStatusCode.BadRequest, full.status)
            val problem = full.body<ch.nokillswit.plugins.ProblemDetail>()
            assertEquals("urn:toadie:conformance-registry-full", problem.type)
            assertTrue("exceed" in problem.detail.orEmpty() && "bytes" in problem.detail.orEmpty(), problem.detail)
            assertEquals(emptyList(), TestConformance.waiverRows(keyB))
            // Every other 400 keeps the default type.
            val malformed = client.putWaivers(keyB, rulesKey, body(1, waiver("c", until = "nope")))
            assertEquals("about:blank", malformed.body<ch.nokillswit.plugins.ProblemDetail>().type)
        } finally {
            TestConformance.purge(keyA, keyB)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    @Test
    fun `a non-empty set pushed to a rule that is not ACTIVE is stored and inert`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-wv-inactive", UserRole.ADMIN)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-wv-off")
        val name = unique("ent-off")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
            val id = admin.create(bp, name)
            val service = TestConformance.service()
            service.pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), pusher())
            runner.cycle(key)
            val withdrawn = conformanceRule(key, 2, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30, status = "WITHDRAWN")
            service.pushRule(key, withdrawn, pusher())
            val set = body(1, waiver(name, blueprint = bp, until = "2026-12-31"))
            assertEquals(JsonPrimitive(true), client.putWaivers(key, rulesKey, set).jsonObject()["applied"])
            assertEquals(1, TestConformance.waiverRows(key).size, "stored")
            assertEquals(JsonPrimitive(0), client.summary(rulesKey, key)["total"], "a withdrawn rule has no current records")
            assertEquals(emptyList(), admin.get("/api/v1/entities/$id/conformance").jsonObject().getValue("items").jsonArray.toList())
            // Reactivated, the stored set takes effect with no new push.
            service.pushRule(key, conformanceRule(key, 3, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30), pusher())
            runner.cycle(key)
            assertEquals("EXEMPT", client.records(rulesKey, key).getValue(name).text("status"))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    // -- The route's structural scan caps, over the wire ---------------------------------------------

    @Test
    fun `the waiver body's structural caps are refused before decoding - 9 levels, 12001 values - and a thousand waivers pass`() =
        testApplication {
            runner.start(this)
            val client = jsonClient()
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val key = uniqueRuleKey()
            val scanMessage = "too deeply nested or holds too many values"
            suspend fun refusedByScan(body: String) = client.putWaivers(key, rulesKey, body).let {
                it.status == HttpStatusCode.BadRequest && scanMessage in it.bodyAsText()
            }
            try {
                TestConformance.service().pushRule(key, conformanceRule(key), pusher())
                // Depth: root, the array, a waiver and six more levels is 9 — over the cap; eight is the cap itself (the SCAN passes it and
                // the decoder then refuses the unknown member, a different 400).
                assertTrue(refusedByScan("""{"revision":1,"waivers":[{"x":[[[[[[1]]]]]]}]}"""), "depth 9")
                assertTrue(!refusedByScan("""{"revision":1,"waivers":[{"x":[[[[[1]]]]]}]}"""), "depth 8 passes the scan")
                // Values: root, `revision`, the array and N zeros — 12,000 passes the scan, 12,001 does not.
                assertTrue(!refusedByScan("""{"revision":1,"waivers":[${List(11_997) { "0" }.joinToString(",")}]}"""), "12,000 values")
                assertTrue(refusedByScan("""{"revision":1,"waivers":[${List(11_998) { "0" }.joinToString(",")}]}"""), "12,001 values")
                // A thousand legitimate waivers are well inside both caps (about 9,000 values).
                val thousand = body(1, *Array(1000) { waiver("legit-$it", waiverId = it + 1L) })
                val accepted = client.putWaivers(key, rulesKey, thousand)
                assertEquals(HttpStatusCode.OK, accepted.status)
                assertEquals(1000, TestConformance.waiverRows(key).size)
            } finally {
                TestConformance.purge(key)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    // -- Identity folding is one statement of one text --------------------------------------------------

    @Test
    fun `the fold statement's text is the same for every set size and the folded keys come back in order`() = testApplication {
        runner.start(this)
        fun refs(n: Int) = List(n) { ConformanceEntityRef("BP-$it", "Ent-$it") }
        val texts = listOf(1, 7, 1000).map { ch.nokillswit.conformance.foldIdentitiesStatement(refs(it)).first }
        assertEquals(1, texts.toSet().size, "r2dbc caches every distinct SQL text per connection: the text must not grow with the size")
        assertEquals(1, ch.nokillswit.conformance.foldIdentitiesStatement(refs(1000)).second.size, "one bound argument whatever the size")
        listOf(1, 7, 1000).forEach { n ->
            val keys = suspendTransaction(sharedDatabaseForTests()) { ch.nokillswit.conformance.foldIdentities(refs(n)) }
            assertEquals(List(n) { "bp-$it" to "ent-$it" }, keys, "size $n, in order")
        }
        // The database's lower(), not Kotlin's: a capital final sigma stays a plain sigma.
        val sigma = suspendTransaction(sharedDatabaseForTests()) {
            ch.nokillswit.conformance.foldIdentities(listOf(ConformanceEntityRef("b", "\u03A3-\u039F\u03A3")))
        }
        assertEquals(TestConformance.dbLower("\u03A3-\u039F\u03A3"), sigma.single().second)
    }

    // -- A waiver is read at status time ---------------------------------------------------------------

    private fun zoneBlueprint(id: String) = runnerBlueprint(id)

    @Test
    fun `EXEMPT through the until day and back the day after with no push - in the summary, both records twins and the entity rows`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-wv-admin", UserRole.ADMIN)
            val user = seededClient("cf-wv-user", UserRole.USER)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val client = jsonClient()
            val bp = unique("bp-cf-wv")
            val waivedName = unique("ent-waived")
            val plainName = unique("ent-plain")
            val key = uniqueRuleKey()
            try {
                admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
                val waivedId = admin.create(bp, waivedName)
                admin.create(bp, plainName)
                val manualRule = conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", manualCadence = 30)
                TestConformance.service().pushRule(key, manualRule, pusher())
                runner.cycle(key)
                // The identity is spelled in UPPER case: entities are matched case-insensitively, by the database.
                val entry = waiver(waivedName.uppercase(), blueprint = bp.uppercase(), until = "2026-12-03")
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(1, entry)).status)

                // An attestation is still ACCEPTED while exempt: `latest` and `mode` stay the underlying ones.
                assertEquals(HttpStatusCode.Created, admin.attest(waivedId, key).status)

                var rows = client.records(rulesKey, key)
                val exempt = rows.getValue(waivedName)
                assertEquals("EXEMPT", exempt.text("status"))
                assertEquals("MANUAL", exempt.text("mode"))
                assertEquals(JsonNull, exempt["dueOn"])
                assertEquals(JsonNull, exempt["freshUntil"])
                assertNotNull(exempt["latest"]?.takeIf { it != JsonNull }, "the attestation is still the row's latest")
                assertEquals(expectedWaiver(entry), exempt.waiverObject())
                assertEquals("UNKNOWN", rows.getValue(plainName).text("status"))
                assertNull(rows.getValue(plainName).waiverObject())
                assertEquals(
                    JsonPrimitive(1),
                    client.summary(rulesKey, key).getValue("byStatus").jsonObject["EXEMPT"],
                )

                // The people twins: the rule's records page and the entity's row carry the same status and waiver.
                val twin = user.get("/api/v1/conformance/rules/$key/records?pageSize=100").jsonObject().getValue("items").jsonArray
                    // The people's rows add Toadie's own `discounted` marker (2.45.0): drop it, the twin is otherwise identical.
                    .map { JsonObject(it.jsonObject - "discounted") }.associateBy { it.getValue("entity").jsonObject.text("identifier") }
                assertEquals(rows, twin)
                val entityRow = user.entityRow(waivedId, key)
                assertEquals("EXEMPT", entityRow.text("status"))
                assertEquals(expectedWaiver(entry), entityRow.waiverObject())
                assertEquals(JsonNull, entityRow["dueOn"])
                assertEquals(JsonNull, entityRow["freshUntil"])
                assertEquals(JsonPrimitive("MANUAL"), entityRow["mode"])

                // The until day itself is still exempt, to the last millisecond…
                runner.now.set(at("2026-12-03T23:59:59.999Z"))
                assertEquals("EXEMPT", client.records(rulesKey, key).getValue(waivedName).text("status"))
                // …and at 00:00 UTC the next day the row is back at its underlying status, with no push: the attestation PASSED.
                runner.now.set(at("2026-12-04T00:00:00Z"))
                rows = client.records(rulesKey, key)
                assertEquals("COMPLIANT", rows.getValue(waivedName).text("status"))
                assertNull(rows.getValue(waivedName).waiverObject())
                assertNotNull(rows.getValue(waivedName)["dueOn"]?.takeIf { it != JsonNull })
                assertEquals(1, TestConformance.waiverRows(key).size, "the stored row stays until Hammurabi's next push")
                assertEquals(JsonPrimitive(0), client.summary(rulesKey, key).getValue("byStatus").jsonObject["EXEMPT"])
                assertNull(user.entityRow(waivedId, key).waiverObject())

                // A set naming it again with a later day makes it exempt at once; `[]` at the next revision ends it.
                val later = entry.copy(until = "2026-12-31")
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(2, later)).status)
                assertEquals("EXEMPT", client.records(rulesKey, key).getValue(waivedName).text("status"))
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, body(3)).status)
                assertEquals("COMPLIANT", client.records(rulesKey, key).getValue(waivedName).text("status"))
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(waivedName, plainName)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
            }
        }

    private suspend fun HttpClient.attest(entityId: UInt, key: String, verdict: String = "PASS"): HttpResponse =
        post("/api/v1/entities/$entityId/conformance/$key/attestations") {
            contentType(ContentType.Application.Json)
            setBody("""{"verdict":"$verdict","note":"reviewed"}""")
        }

    @Test
    fun `an ended waiver is stored and inert, and a waiver for an entity not in scope applies when it enters`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-wv-scope", UserRole.ADMIN)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-wv-scope")
        val inName = unique("ent-in")
        val laterName = unique("ent-later")
        val endedName = unique("ent-ended")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
            val laterRepository = uniqueRepository()
            val scoped = "MATCH (s:`$bp`) WHERE s.repository = '$laterRepository' RETURN s"
            admin.postJson("/api/v1/entities", runnerEntity(bp, inName, laterRepository))
            val laterId = admin.postJson("/api/v1/entities", runnerEntity(bp, laterName, uniqueRepository())).body<EntityResponse>().id
            admin.postJson("/api/v1/entities", runnerEntity(bp, endedName, laterRepository))
            TestConformance.service().pushRule(key, conformanceRule(key, query = scoped, manualCadence = 30), pusher())
            runner.cycle(key)
            assertEquals(setOf(inName, endedName), client.records(rulesKey, key).keys)

            // The waiver for the entity outside the scope is KEPT; the one that ended yesterday is stored and does nothing.
            val set = body(
                1,
                waiver(laterName, blueprint = bp, until = "2026-12-31"),
                waiver(endedName, blueprint = bp, waiverId = 8, until = "2026-11-30"),
            )
            assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, set).status)
            assertEquals(2, TestConformance.waiverRows(key).size)
            var rows = client.records(rulesKey, key)
            assertEquals("UNKNOWN", rows.getValue(endedName).text("status"))
            assertNull(rows.getValue(endedName).waiverObject())
            assertNull(rows[laterName])

            // The entity enters the scope: its record is EXEMPT at once, from the waiver pushed before it was in scope.
            assertEquals(
                HttpStatusCode.NoContent,
                admin.putJson("/api/v1/entities/$laterId", runnerEntity(bp, laterName, laterRepository)).status,
            )
            runner.cycle(key)
            rows = client.records(rulesKey, key)
            assertEquals("EXEMPT", rows.getValue(laterName).text("status"))
            assertEquals(JsonPrimitive(7), rows.getValue(laterName).waiverObject()?.get("waiverId"))
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(inName, laterName, endedName)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    @Test
    fun `a waiver writes no record - the stored enforcement and every record row are unchanged by a push`() = testApplication {
        runner.start(this)
        val admin = seededClient("cf-wv-norec", UserRole.ADMIN)
        val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
        val client = jsonClient()
        val bp = unique("bp-cf-wv-norec")
        val name = unique("ent-norec")
        val key = uniqueRuleKey()
        try {
            admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
            val id = admin.create(bp, name)
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), pusher())
            runner.cycle(key)
            val recordsBefore = TestConformance.recordRows(key)
            val enforcementBefore = TestConformance.enforcement(key, id)
            val reconciledBefore = TestConformance.service().readRule(key)?.lastReconciledAt
            assertNotNull(reconciledBefore)
            val waived = body(1, waiver(name, blueprint = bp, until = "2026-12-31"))
            assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, waived).status)
            assertEquals(recordsBefore, TestConformance.recordRows(key))
            assertEquals(enforcementBefore, TestConformance.enforcement(key, id))
            assertEquals(reconciledBefore, TestConformance.service().readRule(key)?.lastReconciledAt)
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
            TestIntegrationClients.service.revoke(rulesId)
        }
    }

    @Test
    fun `an AUTOMATED record is EXEMPT with no freshUntil while waived, keeps its result, and still accepts results and re-checks`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-wv-auto", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val client = jsonClient()
            val bp = unique("bp-cf-wv-auto")
            val name = unique("ent-auto")
            val key = uniqueRuleKey()
            val check = unique("check")
            try {
                admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
                val id = admin.create(bp, name)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                val now = runner.now.get()
                val failing = resultRow(key, check, now - 1000, "FAIL", blueprint = bp, identifier = name)
                assertEquals(HttpStatusCode.OK, client.postResults(reportKey, resultsBody("run-1", failing)).status)
                assertEquals("NON_COMPLIANT", client.records(rulesKey, key).getValue(name).text("status"))

                val waived = body(1, waiver(name, blueprint = bp, until = "2026-12-05"))
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, waived).status)
                val row = client.records(rulesKey, key).getValue(name)
                assertEquals("EXEMPT", row.text("status"))
                assertEquals("AUTOMATED", row.text("mode"))
                assertEquals(JsonNull, row["freshUntil"])
                assertEquals(JsonNull, row["dueOn"])
                assertEquals("FAIL", row.getValue("latest").jsonObject.text("verdict"))

                // Results and re-check requests are still ACCEPTED while exempt: no new refusal, and the record has an underlying
                // status for the day the waiver ends.
                val accepted = client.postResults(
                    reportKey,
                    resultsBody("run-2", resultRow(key, check, runner.now.get() - 500, "PASS", blueprint = bp, identifier = name)),
                )
                assertEquals("ACCEPTED", accepted.answers().single().statusOf())
                assertEquals(HttpStatusCode.OK, admin.post("/api/v1/entities/$id/conformance/$key/recheck").status)

                runner.now.set(at("2026-12-06T00:00:00Z"))
                val after = client.records(rulesKey, key).getValue(name)
                assertEquals("COMPLIANT", after.text("status"), "back at the underlying status: the newest result is a fresh PASS")
                assertNotNull(after["freshUntil"]?.takeIf { it != JsonNull })
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(name)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
                TestIntegrationClients.service.revoke(reportId)
            }
        }

    // -- Due work ---------------------------------------------------------------------------------------

    @Test
    fun `an exempt record is left out of the due work unless flagged, never takes a place of limit, and the SQL agrees with the status`() =
        testApplication {
            runner.start(this)
            val admin = seededClient("cf-wv-due", UserRole.ADMIN)
            val (rulesId, rulesKey, _) = mintScopedKey(IntegrationScope.RULES)
            val (reportId, reportKey, _) = mintScopedKey(IntegrationScope.REPORT)
            val client = jsonClient()
            val bp = unique("bp-cf-wv-due")
            val exemptName = unique("ent-a-exempt")
            val todayName = unique("ent-b-today")
            val endedName = unique("ent-c-ended")
            val plainName = unique("ent-d-plain")
            val key = uniqueRuleKey()
            val check = unique("check")
            suspend fun due(query: String = "") = client.getDue(reportKey, "?checkId=$check$query").jsonObject().getValue("items").jsonArray
                .associate { it.jsonObject.getValue("entity").jsonObject.text("identifier") to it.jsonObject.text("reason") }
            try {
                admin.postJson("/api/v1/blueprints", zoneBlueprint(bp))
                // Created in this order so the record ids ascend: the exempt record would be FIRST in the list.
                val exemptId = admin.create(bp, exemptName)
                admin.create(bp, todayName)
                admin.create(bp, endedName)
                admin.create(bp, plainName)
                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s", checkId = check), pusher())
                runner.cycle(key)
                assertEquals(
                    mapOf(exemptName to "UNKNOWN", todayName to "UNKNOWN", endedName to "UNKNOWN", plainName to "UNKNOWN"),
                    due(),
                )

                // Today's UTC date is 2026-12-01: tomorrow's waiver and today's are in force (the day itself counts), yesterday's is inert.
                val set = body(
                    1,
                    waiver(exemptName, blueprint = bp, until = "2026-12-02"),
                    waiver(todayName, blueprint = bp, waiverId = 8, until = "2026-12-01"),
                    waiver(endedName, blueprint = bp, waiverId = 9, until = "2026-11-30"),
                )
                assertEquals(HttpStatusCode.OK, client.putWaivers(key, rulesKey, set).status)
                assertEquals(mapOf(endedName to "UNKNOWN", plainName to "UNKNOWN"), due())
                // The SQL predicate and the status function agree: the due records are exactly the ones not EXEMPT.
                val statuses = client.records(rulesKey, key).mapValues { it.value.text("status") }
                assertEquals(setOf(exemptName, todayName), statuses.filterValues { it == "EXEMPT" }.keys)
                assertEquals(statuses.filterValues { it != "EXEMPT" }.keys, due().keys)

                // `limit` counts only work: with the exempt record first by id, limit=1 still returns real work.
                assertEquals(1, due("&limit=1").size)
                assertEquals(setOf(endedName, plainName), due("&limit=2").keys)

                // A person's flag brings an exempt record back into the list, as RECHECK.
                assertEquals(HttpStatusCode.OK, admin.post("/api/v1/entities/$exemptId/conformance/$key/recheck").status)
                assertEquals(
                    mapOf(exemptName to "RECHECK", endedName to "UNKNOWN", plainName to "UNKNOWN"),
                    due(),
                )

                // The day after, the waivers of both are over: everything is due again with no push.
                runner.now.set(at("2026-12-03T00:00:00Z"))
                assertEquals(setOf(exemptName, todayName, endedName, plainName), due().keys)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(exemptName, todayName, endedName, plainName)
                TestBlueprints.remove(bp)
                TestIntegrationClients.service.revoke(rulesId)
                TestIntegrationClients.service.revoke(reportId)
            }
        }
}
