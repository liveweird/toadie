package ch.nokillswit

import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.BlueprintService
import ch.nokillswit.blueprints.CalculationPropertyDefinition
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.BulkSection
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.EntityWriteKind
import ch.nokillswit.entities.NarrowAbandon
import ch.nokillswit.entities.NarrowReadLimits
import ch.nokillswit.entities.UndeclaredClear
import ch.nokillswit.entities.import
import ch.nokillswit.entities.syncFromSource
import ch.nokillswit.infra.fetch.SourceWrite
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/**
 * The proof that a write answers byte-for-byte what 2.68.0's write answered (2.69.0, `.claude/docs/persistence.md` "A write reads what
 * it judges"). `narrowReads = false` IS 2.68.0's write path (the kill switch), so two service instances over ONE database are driven
 * through the same script of creates, updates, renames with cascades, bulk clears, unlinks, syncs and imports, each in its OWN universe
 * (a private prefix on every blueprint and identifier, normalised away before comparing), and the whole transcript is compared as text:
 * every outcome (a response, the findings in order, a message), then every stored row (document, team, title, source columns) and every
 * history event of the universe.
 *
 * The script is the hostile corpus: a case variant of a target, a soft-deleted target, NUL, a lone surrogate, a self reference (create and
 * update), a rename that also renames its own reference, an undeclared relation and property, an Inherited blueprint given a team, a
 * duplicated `many` value, `format: team|user` values, 3,000 and 5,000 references in one document (the second is over the identity
 * bound: the write falls back to the whole read and answers the same), the lenient stored-side gate of an undeclared-key clear, an
 * unlink, a source sync, and a two-pass import with a deferred cycle, a refused row, an existing row and a replace.
 */
class EntityWriteParityTest {

    private val run = UUID.randomUUID().toString().substring(0, 6)

    private class Universe(val prefix: String, val service: EntityService, val userId: UInt) {
        val target = "${prefix}t"
        val source = "${prefix}s"
        val inherited = "${prefix}i"

        fun id(name: String) = "$prefix-$name"
    }

    private fun relation(target: String, many: Boolean) = RelationDefinition(title = "R", target = target, required = false, many = many)

    private fun definitions(u: Universe): Map<String, String> = mapOf(
        u.target to BlueprintDefinition(
            schema = BlueprintSchema(properties = mapOf("p" to PropertyDefinition(type = "string"))),
            relations = mapOf("peer" to relation(u.target, many = false)),
            mirrorProperties = mapOf("peerTitle" to MirrorPropertyDefinition("PT", "peer.\$title")),
            aggregationProperties = mapOf(
                "sCount" to AggregationPropertyDefinition("SC", u.source, AggregationCalculationSpec("entities", "count")),
            ),
        ),
        u.source to BlueprintDefinition(
            schema = BlueprintSchema(
                properties = mapOf(
                    "name" to PropertyDefinition(type = "string"),
                    "owner" to PropertyDefinition(type = "string", format = "team"),
                    "rev" to PropertyDefinition(type = "string", format = "user"),
                    "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string", format = "team")),
                ),
                required = listOf("name"),
            ),
            relations = mapOf(
                "one" to relation(u.target, many = false),
                "many" to relation(u.target, many = true),
                "self" to relation(u.source, many = false),
            ),
            mirrorProperties = mapOf(
                "oneTitle" to MirrorPropertyDefinition("OT", "one.\$title"),
                "oneTeam" to MirrorPropertyDefinition("OTM", "one.\$team"),
            ),
            calculationProperties = mapOf("c" to CalculationPropertyDefinition(title = "C", type = "string", calculation = ".identifier")),
        ),
        u.inherited to BlueprintDefinition(
            schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))),
            relations = mapOf("one" to relation(u.target, many = false)),
            ownership = OwnershipDefinition("Inherited", path = "one"),
        ),
    ).mapValues { blueprintJson.encodeToString(BlueprintDefinition.serializer(), it.value) }

    // -------------------------------------------------------------------------------------------
    // Requests
    // -------------------------------------------------------------------------------------------

    private fun sourceRequest(
        u: Universe,
        name: String,
        one: String? = u.id("t1"),
        many: List<String> = listOf(u.id("t1"), u.id("t2")),
        self: String? = null,
        owner: String? = u.id("team1"),
        tags: List<String> = listOf(u.id("team1"), u.id("team2")),
        extra: JsonObject = JsonObject(emptyMap()),
        title: String = name,
        withName: Boolean = true,
        team: String? = null,
        sourceUrl: String? = null,
    ) = EntityRequest(
        blueprint = u.source,
        identifier = u.id(name),
        title = title,
        team = team?.let { JsonPrimitive(it) },
        properties = JsonObject(
            buildJsonObject {
                if (withName) put("name", "n-$name")
                owner?.let { put("owner", it) }
                put("rev", u.id("user1"))
                put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
            } + extra,
        ),
        relations = buildJsonObject {
            one?.let { put("one", it) }
            put("many", JsonArray(many.map { JsonPrimitive(it) }))
            self?.let { put("self", it) }
        },
        sourceUrl = sourceUrl,
    )

    private fun targetRequest(u: Universe, name: String, peer: String? = null, team: JsonPrimitive? = null) = EntityRequest(
        blueprint = u.target,
        identifier = u.id(name),
        title = name,
        team = team,
        properties = buildJsonObject { put("p", "p-$name") },
        relations = buildJsonObject { peer?.let { put("peer", it) } },
    )

    // -------------------------------------------------------------------------------------------
    // The transcript
    // -------------------------------------------------------------------------------------------

    private fun EntityResponse.normalised(): EntityResponse =
        copy(
            id = 0u, blueprintId = 0u, createdBy = 0u, creatorName = "", createdAt = 0, updatedAt = 0,
            lastSyncedAt = if (lastSyncedAt > 0) 1 else 0, lastReviewedAt = if (lastReviewedAt > 0) 1 else 0,
        )

    private fun encode(response: EntityResponse): String = blueprintJson.encodeToString(EntityResponse.serializer(), response.normalised())

    /** One outcome line: the value, or the refusal (its type and message — which carries the findings in order). */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(label: String, block: suspend () -> String): String =
        try {
            "$label => ${block()}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "$label => REFUSED ${e::class.simpleName}: ${e.message}"
        }

    private suspend fun stateOf(u: Universe): List<String> {
        data class Row(val id: UInt, val line: String)
        val e = EntityService.Entities
        val b = BlueprintService.Blueprints
        val rows = suspendTransaction(sharedDatabaseForTests()) {
            e.join(b, JoinType.INNER, e.blueprintId, b.id).selectAll()
                .where { e.identifier like "${u.prefix}%" }
                .orderBy(e.id, SortOrder.ASC)
                .map {
                    Row(
                        it[e.id].value,
                        listOf(
                            it[b.identifier], it[e.identifier], it[e.title], it[e.icon], it[e.team], it[e.document], it[e.sourceUrl],
                            if (it[e.lastSyncedAt] > 0) "synced" else "never",
                            if (it[e.lastReviewedAt] > 0) "reviewed" else "unreviewed",
                            if (it[e.syncedContent] != null) "baseline" else "no-baseline",
                            if (it[e.markedAsDeleted]) "deleted" else "active",
                        ).joinToString(" | "),
                    )
                }
                .toList()
        }
        return rows.flatMap { row ->
            listOf("ROW ${row.line}") + TestEntityEvents.of(row.id).map { "  EVENT ${it.type} ${it.params.toSortedMap()}" }
        }
    }

    private fun summarised(universe: Universe, lines: List<String>): List<String> = lines.map { raw ->
        // A cascade event names the renamed entity by its row id, which differs between the universes by construction.
        val line = raw.replace(universe.prefix, "@").replace(universe.prefix.uppercase(), "@U")
            .replace(Regex("causeEntityId=\\d+"), "causeEntityId=#")
        if (line.length > 4000) "${line.length} chars, hash=${line.hashCode()}, head=${line.take(400)}" else line
    }

    // -------------------------------------------------------------------------------------------
    // The script
    // -------------------------------------------------------------------------------------------

    private suspend fun script(u: Universe): List<String> {
        val s = u.service
        val by = u.userId
        val out = mutableListOf<String>()
        suspend fun check(label: String, block: suspend () -> String) {
            out += attempt(label, block)
        }
        suspend fun create(label: String, request: EntityRequest) = check(label) { encode(s.create(request, by)) }
        suspend fun idOf(identifier: String): UInt =
            TestEntities.rawRows().firstOrNull { it.identifier == identifier && !it.markedAsDeleted }?.id
                ?: error("no active entity $identifier; the script so far:\n" + out.joinToString("\n") { it.take(300) })

        // Setup: teams, a user, targets with teams and a peer.
        create("team1", EntityRequest("_team", u.id("team1"), "Team 1"))
        create("team2", EntityRequest("_team", u.id("team2"), "Team 2"))
        create(
            "user1",
            EntityRequest("_user", u.id("user1"), "User 1", properties = buildJsonObject { put("email", "u@example.test") }),
        )
        create("t1", targetRequest(u, "t1", team = JsonPrimitive(u.id("team1"))))
        create("t2", targetRequest(u, "t2", peer = u.id("t1")))
        create("t3", targetRequest(u, "t3", peer = u.id("t1")))
        create("t4", targetRequest(u, "t4"))
        // A dangling reference already names an entity about to be created: its create response counts it (an inbound aggregation).
        TestEntities.plant(
            listOf(
                TestEntities.Planted(
                    u.source, u.id("dangler"),
                    """{"properties":{"name":"n"},"relations":{"one":"${u.id("t5")}","many":[]}}""",
                ),
            ),
            by,
        )
        create("t5 named by a dangling reference", targetRequest(u, "t5"))

        // The valid create, the case variant, the deleted target, NUL, a lone surrogate, a self reference, undeclared names.
        create("s1 valid", sourceRequest(u, "s1"))
        create("s2 case variant", sourceRequest(u, "s2", one = u.id("t1").uppercase(), many = listOf(u.id("T2"))))
        check("t4 delete") { s.delete(idOf(u.id("t4")), by).let { "affected=${it.affected}" } }
        create("s3 deleted target", sourceRequest(u, "s3", one = u.id("t4")))
        create("s4 NUL", sourceRequest(u, "s4", one = u.id("t1") + "\u0000x", many = listOf(u.id("t1"), "a\u0000")))
        create("s5 lone surrogate", sourceRequest(u, "s5", one = u.id("t1") + "\uD800", many = listOf("\uDC00" + u.id("t2"))))
        create("s6 self reference on create", sourceRequest(u, "s6", self = u.id("s6")))
        create("s7 undeclared", sourceRequest(u, "s7", extra = buildJsonObject { put("ghostprop", "x") }).let {
            it.copy(relations = JsonObject(it.relations + ("zzz" to JsonPrimitive(u.id("t1")))))
        })
        create("s8 duplicate references", sourceRequest(u, "s8", many = listOf(u.id("t1"), u.id("t1"))))
        create("s9 teams missing", sourceRequest(u, "s9", owner = "ghost-team").copy(team = JsonPrimitive(u.id("ghost"))))
        create("s10 required missing", sourceRequest(u, "s10", withName = false))
        create("s11 empty and over-long", sourceRequest(u, "s11", one = "", many = listOf("x".repeat(400), u.id("t1"))))

        // Inherited ownership: a team is refused, and the effective team of the target is the response's.
        val viaT1 = buildJsonObject { put("one", u.id("t1")) }
        create("i1 team given", EntityRequest(u.inherited, u.id("i1"), "i1", team = JsonPrimitive(u.id("team1")), relations = viaT1))
        create("i2 inherits", EntityRequest(u.inherited, u.id("i2"), "i2", relations = buildJsonObject { put("one", u.id("t1")) }))
        create("i3 dangling", EntityRequest(u.inherited, u.id("i3"), "i3", relations = buildJsonObject { put("one", u.id("ghost")) }))

        // Very many references: under the identity bound (probed in chunks) and over it (the whole read answers).
        create("many 3000", sourceRequest(u, "m1", many = listOf(u.id("t1"), u.id("t2")) + (1..2998).map { "${u.id("ghost")}-$it" }))
        create("many 5000", sourceRequest(u, "m2", many = listOf(u.id("t1"), u.id("t2")) + (1..4998).map { "${u.id("ghost")}-$it" }))

        // Updates: a self reference on an existing row, a ghost, a rename that renames its own reference, and a cascading rename.
        val s1 = idOf(u.id("s1"))
        check("s1 self reference on update") {
            s.update(s1, sourceRequest(u, "s1", self = u.id("s1")), by).let { "affected=${it.affected}" }
        }
        check("s1 ghost on update") { s.update(s1, sourceRequest(u, "s1", one = u.id("ghost")), by).let { "affected=${it.affected}" } }
        check("s1 rename with its own old name") {
            val renamed = sourceRequest(u, "s1b", self = u.id("s1"))
            s.update(s1, renamed, by).let { "affected=${it.affected} cascaded=${it.cascaded} from=${it.renamedFrom}" }
        }
        check("s1b unchanged") { s.update(s1, sourceRequest(u, "s1b", self = u.id("s1b")), by).let { "affected=${it.affected}" } }
        check("t1 rename cascades") {
            val request = targetRequest(u, "t1b", team = JsonPrimitive(u.id("team1")))
            s.update(idOf(u.id("t1")), request, by)
                .let { "affected=${it.affected} cascaded=${it.cascaded.sorted()} from=${it.renamedFrom}" }
        }
        check("team1 rename cascades") {
            s.update(idOf(u.id("team1")), EntityRequest("_team", u.id("team1b"), "Team 1"), by)
                .let { "affected=${it.affected} cascaded=${it.cascaded.sorted()} from=${it.renamedFrom}" }
        }
        // After the renames the valid references are the new names.
        fun later(
            name: String,
            one: String? = u.id("t1b"),
            many: List<String> = listOf(u.id("t1b"), u.id("t2")),
            self: String? = null,
            sourceUrl: String? = null,
            title: String = name,
        ) = sourceRequest(
            u, name, one = one, many = many, self = self, owner = u.id("team1b"), tags = listOf(u.id("team1b"), u.id("team2")),
            sourceUrl = sourceUrl, title = title,
        )
        create("s12 after the renames", later("s12"))

        // The undeclared-key clear: lenient while the key is undeclared (stored findings stay), strict for a declared one.
        TestEntities.plant(
            listOf(
                TestEntities.Planted(
                    u.source, u.id("old"),
                    """{"properties":{"name":"n","legacy":"x","owner":"${u.id("team2")}"},""" +
                        """"relations":{"one":"${u.id("ghost")}","many":[]}}""",
                ),
            ),
            by,
        )
        val old = idOf(u.id("old"))
        val stored = EntityRequest(
            u.source, u.id("old"), u.id("old"),
            properties = buildJsonObject { put("name", "n"); put("owner", u.id("team2")) },
            relations = buildJsonObject { put("one", u.id("ghost")); put("many", JsonArray(emptyList())) },
        )
        check("clear of an undeclared key keeps the stored findings") {
            s.update(
                old, stored, by, kind = EntityWriteKind.BULK_CLEAR_UNDECLARED, bulkId = "b1",
                clear = UndeclaredClear(BulkSection.PROPERTIES, "legacy"),
            ).let { "affected=${it.affected}" }
        }
        check("clear of a declared key is strict") {
            s.update(
                old, stored.copy(properties = JsonObject(stored.properties - "owner")), by,
                kind = EntityWriteKind.BULK_CLEAR_UNDECLARED, bulkId = "b2", clear = UndeclaredClear(BulkSection.PROPERTIES, "owner"),
            ).let { "affected=${it.affected}" }
        }

        // The source: a created link, an unlink (no lookups), a re-link, a sync (refused with a ghost, then applied).
        val url = "https://example.test/${u.prefix}/s13.json"
        create("s13 linked", later("s13", sourceUrl = url))
        val s13 = idOf(u.id("s13"))
        check("s13 unlink") {
            s.update(s13, later("s13"), by, SourceWrite.FromRequest, kind = EntityWriteKind.UNLINK).let { "affected=${it.affected}" }
        }
        check("s13 relink") { s.update(s13, later("s13", sourceUrl = url), by).let { "affected=${it.affected}" } }
        check("s13 sync with a ghost") {
            s.syncFromSource(s13, later("s13", one = u.id("ghost")), by, url).let { "affected=${it.affected}" }
        }
        check("s13 sync") {
            s.syncFromSource(s13, later("s13", title = "synced", many = listOf(u.id("t3"))), by, url).let { "affected=${it.affected}" }
        }

        // The import: a deferred cycle, a refused row, an existing row, then a replace.
        fun document(request: EntityRequest): JsonObject = Json.encodeToJsonElement(EntityRequest.serializer(), request).jsonObject
        val batch = listOf(
            targetRequest(u, "ia", peer = u.id("ib")),
            targetRequest(u, "ib", peer = u.id("ia")),
            later("is1", one = u.id("ia")),
            later("is2", one = u.id("ghost")),
            later("s12"),
            later("is3", many = listOf(u.id("ib"), u.id("t3")), self = u.id("is1")),
        )
        suspend fun importRows(label: String, replace: Boolean) = check(label) {
            val rows = s.import(batch.map(::document), by, replaceExisting = replace, onCommitted = {})
            rows.joinToString("\n") { "${it.index} ${it.status} ${it.blueprint}/${it.identifier} ${it.message} ${it.findings}" }
        }
        importRows("import", replace = false)
        importRows("import again", replace = false)
        val replacement = batch.map { it.copy(title = "${it.title} again") }
        check("import replacing") {
            s.import(replacement.map(::document), by, replaceExisting = true, onCommitted = {})
                .joinToString("\n") { "${it.index} ${it.status} ${it.blueprint}/${it.identifier} ${it.message} ${it.findings}" }
        }
        return out + stateOf(u)
    }

    private suspend fun cleanUp(u: Universe) {
        val identifiers = TestEntities.rawRows().filter { it.identifier.startsWith(u.prefix) }.map { it.identifier }
        TestEntities.removeInBulk(*identifiers.toTypedArray())
        TestBlueprints.removeInBulk(u.target, u.source, u.inherited)
    }

    private fun compare(narrowLimits: NarrowReadLimits, expectedAbandons: (EntityService) -> Unit) = testApplication {
        usePostgresTestcontainer()
        val userId = TestUsers.seed(uniqueEmail("ew-parity"), "pw")
        val whole = Universe("ww$run", TestEntities.tunedService(narrowReads = false), userId)
        val narrow = Universe("nn$run", TestEntities.tunedService(narrowReads = true, narrowLimits = narrowLimits), userId)
        try {
            val transcripts = listOf(whole, narrow).map { u ->
                TestBlueprints.plant(definitions(u), userId)
                summarised(u, script(u))
            }
            val (expected, actual) = transcripts
            assertTrue(expected.size > 80, "the script ran (${expected.size} lines)")
            assertEquals(expected.size, actual.size, "the transcripts have the same length")
            expected.indices.forEach { assertEquals(expected[it], actual[it], "line $it differs") }
            assertEquals(0L, whole.service.narrowReads.totalAbandons, "the whole twin never narrows")
            expectedAbandons(narrow.service)
            // A control that the corpus is not vacuous: the valid creates stored rows and refusals happened.
            assertTrue(expected.any { it.contains("s1 valid => {") }, "the valid create answered a response")
            assertTrue(
                expected.any { it.startsWith("t5 named by a dangling reference => {") && it.contains("\"sCount\":1") },
                "the create response counted the referrer that already named it",
            )
            assertTrue(expected.count { it.contains("REFUSED") } > 15, "the hostile cases were refused")
        } finally {
            cleanUp(whole)
            cleanUp(narrow)
        }
    }

    @Test
    fun `a narrowed write answers findings, rows, events and responses exactly as the whole read does, falling back only over the bound`() =
        compare(NarrowReadLimits()) { narrow ->
            // Exactly the 5,000-reference document crossed the 4,096-identity bound; nothing else fell back.
            assertEquals(1L, narrow.narrowReads.abandons(NarrowAbandon.IDENTITIES), "only the 5,000-reference write crossed the bound")
            assertEquals(1L, narrow.narrowReads.totalAbandons, "no other write abandoned the narrowed path")
        }

    @Test
    fun `a write that always falls back (a one-identity bound) still answers exactly as the whole read does`() =
        compare(NarrowReadLimits(maxIdentities = 1)) { narrow ->
            assertTrue(narrow.narrowReads.abandons(NarrowAbandon.IDENTITIES) > 10, "most writes crossed the bound and fell back")
            assertEquals(narrow.narrowReads.totalAbandons, narrow.narrowReads.abandons(NarrowAbandon.IDENTITIES), "and only by that bound")
        }
}
