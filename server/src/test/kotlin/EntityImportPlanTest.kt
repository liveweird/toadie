package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.SYSTEM_USER_BLUEPRINT
import ch.nokillswit.entities.EntityImportBlueprint
import ch.nokillswit.entities.EntityImportSnapshot
import ch.nokillswit.entities.EntityPlanVerdict
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.MAX_ENTITIES_PER_BLUEPRINT
import ch.nokillswit.entities.MAX_ENTITIES_TOTAL
import ch.nokillswit.entities.documentByteSize
import ch.nokillswit.entities.planEntityImport
import ch.nokillswit.entities.storageFailureRow
import ch.nokillswit.infra.importing.IMPORT_SCHEMA_MESSAGE
import ch.nokillswit.infra.importing.OntologyImportStatus
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pure entity-import planner (`entities/EntityImport.kt`) — one case per rule from
 * `.claude/docs/port-data-model.md` "Import and export": decode/validate, the unknown-blueprint
 * rule, per-blueprint duplicates (and cross-blueprint reuse), EXISTS/UPDATED, the registry cap,
 * the findings fixpoint cascading a dropped sibling into RELATION_TARGET_MISSING, ordering with
 * an optional back-edge deferred, and a required back-edge refused outright. No database.
 */
class EntityImportPlanTest {

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private fun blueprint(identifier: String, id: UInt, definition: BlueprintDefinition) = EntityImportBlueprint(id, identifier, definition)

    private fun snapshot(
        blueprints: List<EntityImportBlueprint>,
        existing: List<Triple<UInt, String, UInt>> = emptyList(),
        total: Long = existing.size.toLong(),
        documentBytes: Long = 0L,
        bytesById: Map<UInt, Long> = emptyMap(),
        updatedAtById: Map<UInt, Long> = emptyMap(),
        storedFolds: Map<UInt, Map<String, String>> = emptyMap(),
        requestFolds: Map<String, String> = emptyMap(),
    ): EntityImportSnapshot {
        val byBlueprint = existing.groupBy({ it.first }, { it.second to it.third })
        val counts = existing.groupingBy { it.first }.eachCount().mapValues { it.value.toLong() }
        return EntityImportSnapshot(
            blueprints, byBlueprint, total, counts, documentBytes, bytesById, updatedAtById,
            storedFolds = storedFolds, requestFolds = requestFolds,
        )
    }

    private fun request(blueprint: String, identifier: String, relations: JsonObject = JsonObject(emptyMap())) =
        EntityRequest(blueprint = blueprint, identifier = identifier, title = "T", relations = relations)

    private fun relationOnlyDefinition(target: String, required: Boolean = false): BlueprintDefinition {
        val relation = RelationDefinition(title = "Peer", target = target, required = required, many = false)
        return BlueprintDefinition(relations = mapOf("peer" to relation))
    }

    @Test
    fun `decode failure keeps the raw blueprint and identifier and reports the fixed schema message`() {
        val bad = buildJsonObject { put("blueprint", "bp"); put("identifier", "keep-me"); put("title", 123) }
        val plan = planEntityImport(listOf(bad), snapshot(emptyList()), replaceExisting = false)
        val row = (plan.verdicts[0] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertEquals("bp", row.blueprint)
        assertEquals("keep-me", row.identifier)
        assertEquals(IMPORT_SCHEMA_MESSAGE, row.message)
    }

    @Test
    fun `a shape-validation rejection passes its own message through`() {
        val plan = planEntityImport(listOf(doc(request("bp", ""))), snapshot(emptyList()), false)
        val row = (plan.verdicts[0] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("identifier"), row.message!!)
    }

    @Test
    fun `a control character in an identifier or a title refuses its own row, never the batch`() {
        val bp = blueprint("bp", 1u, BlueprintDefinition())
        val documents = listOf(
            doc(request("bp", "line\nbreak")), doc(request("bp", "titled").copy(title = "two\nlines")), doc(request("bp", "fine")),
        )
        val plan = planEntityImport(documents, snapshot(listOf(bp)), false)
        val rows = plan.verdicts.take(2).map { (it as EntityPlanVerdict.Rejected).row }
        assertEquals(List(2) { OntologyImportStatus.INVALID }, rows.map { it.status })
        assertEquals(listOf("identifier", "title").map { "$it must not contain control characters" }, rows.map { it.message })
        assertEquals(listOf("line\nbreak", "titled"), rows.map { it.identifier })
        assertTrue(plan.verdicts[2] is EntityPlanVerdict.Store)
    }

    @Test
    fun `a per-document sourceUrl is INVALID - it is row state for the whole request`() {
        val plan = planEntityImport(
            listOf(doc(request("nope", "x").copy(sourceUrl = "https://example.com/x.json"))),
            snapshot(emptyList()),
            false,
        )
        val row = (plan.verdicts[0] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("sourceUrl"), row.message!!)
    }

    @Test
    fun `an unknown blueprint is INVALID`() {
        val plan = planEntityImport(listOf(doc(request("nope", "x"))), snapshot(emptyList()), false)
        val row = (plan.verdicts[0] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertEquals("Unknown blueprint", row.message)
    }

    @Test
    fun `identifiers are unique per blueprint but freely reused across different blueprints`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val b = blueprint("b", 2u, BlueprintDefinition())
        val plan = planEntityImport(listOf(doc(request("a", "x")), doc(request("b", "x"))), snapshot(listOf(a, b)), false)
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store)
        assertTrue(plan.verdicts[1] is EntityPlanVerdict.Store)
    }

    @Test
    fun `identity resolution is byte-exact first, then the database's pre-folded key, then an ASCII fold - never a Kotlin fold`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        // The database keeps "x-ΟΣ" and "x-ος" apart (it folds the capital to the ordinary sigma "x-οσ"), Kotlin would not.
        val stored = snapshot(
            listOf(a),
            existing = listOf(Triple(1u, "x-ΟΣ", 10u), Triple(1u, "x-ος", 11u), Triple(1u, "Plain", 12u)),
            storedFolds = mapOf(1u to mapOf("x-ΟΣ" to "x-οσ", "x-ος" to "x-ος", "Plain" to "plain")),
            requestFolds = mapOf("x-οσ" to "x-οσ", "X-ΟΣ" to "x-οσ"),
        )
        // 1. byte-exact stored identifier, whatever the folds say
        assertEquals(10u, stored.existingId("a", "x-ΟΣ"))
        assertEquals(11u, stored.existingId("a", "x-ος"))
        // 2. a pre-folded request key meets the stored fold
        assertEquals(10u, stored.existingId("a", "x-οσ"))
        assertEquals(10u, stored.existingId("a", "X-ΟΣ"))
        assertEquals("x-ΟΣ", stored.canonicalIdentifier("a", "x-οσ"))
        // 3. an ASCII-only string folds by ASCII, even when nobody pre-folded it
        assertEquals(12u, stored.existingId("a", "pLAIN"))
        assertEquals("Plain", stored.canonicalIdentifier("a", "PLAIN"))
        // a non-ASCII string nobody folded matches byte-exactly only
        assertEquals(null, stored.existingId("a", "X-ος"))
        assertEquals(null, stored.canonicalIdentifier("a", "x-Οσ"))
        // identity keys: the pre-folded key, the ASCII fold, else the string itself
        assertEquals("x-οσ", stored.identityKey("X-ΟΣ"))
        assertEquals("plain", stored.identityKey("PlAiN"))
        assertEquals("y-ΟΣ", stored.identityKey("y-ΟΣ"))
    }

    @Test
    fun `two spellings the database keeps apart are two documents, two it folds together are a CONFLICT`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val documents = listOf(doc(request("a", "s-ΟΣ")), doc(request("a", "s-ος")), doc(request("a", "s-οσ")))
        val folds = mapOf("s-ΟΣ" to "s-οσ", "s-ος" to "s-ος", "s-οσ" to "s-οσ")

        val folded = planEntityImport(documents, snapshot(listOf(a), requestFolds = folds), false)
        assertTrue(folded.verdicts[0] is EntityPlanVerdict.Store)
        assertTrue(folded.verdicts[1] is EntityPlanVerdict.Store, "the final sigma is its own identity")
        val dup = folded.verdicts[2] as EntityPlanVerdict.Rejected
        assertEquals(OntologyImportStatus.CONFLICT, dup.row.status)
        assertEquals("Duplicate of document 0", dup.row.message)

        // No fold supplied for a non-ASCII string: only a byte-exact repeat is the same document.
        val unfolded = planEntityImport(documents, snapshot(listOf(a)), false)
        assertTrue(unfolded.verdicts.all { it is EntityPlanVerdict.Store })
    }

    @Test
    fun `an in-batch duplicate within the same blueprint is CONFLICT`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val plan = planEntityImport(listOf(doc(request("a", "dup")), doc(request("a", "DUP"))), snapshot(listOf(a)), false)
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store)
        val row = (plan.verdicts[1] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.CONFLICT, row.status)
    }

    @Test
    fun `an existing identity is EXISTS with the flag off and UPDATED with it on`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val existing = listOf(Triple(1u, "x", 99u))
        val offPlan = planEntityImport(listOf(doc(request("a", "x"))), snapshot(listOf(a), existing), false)
        val offRow = (offPlan.verdicts[0] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.EXISTS, offRow.status)
        assertEquals(99u, offRow.id)

        val onPlan = planEntityImport(listOf(doc(request("a", "x"))), snapshot(listOf(a), existing), true)
        val onVerdict = onPlan.verdicts[0] as EntityPlanVerdict.Store
        assertEquals(99u, onVerdict.existingId)
    }

    // -- expected write-versions (2.29.0): one case per cell of the semantics table --------------------------------

    private val stored = 1_000L // the counterpart's updated_at in every snapshot below

    /** The verdict of ONE document `a/x` against a snapshot that holds it ([present]) or not, expecting [expected]. */
    private fun verdictFor(replace: Boolean, present: Boolean, expected: Long?): EntityPlanVerdict {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val snapshot = snapshot(
            listOf(a),
            existing = if (present) listOf(Triple(1u, "x", 99u)) else emptyList(),
            updatedAtById = if (present) mapOf(99u to stored) else emptyMap(),
        )
        return planEntityImport(
            listOf(doc(request("a", "x"))), snapshot, replace, expected = expected?.let { mapOf(0 to it) } ?: emptyMap(),
        ).verdicts.single()
    }

    private fun EntityPlanVerdict.row() = (this as EntityPlanVerdict.Rejected).row

    private fun EntityPlanVerdict.assertStale(id: UInt?) {
        val row = row()
        assertEquals(OntologyImportStatus.STALE, row.status)
        assertEquals(id, row.id, "STALE names the counterpart when there is one")
        assertTrue(!row.message.isNullOrBlank(), "STALE names its reason")
    }

    private fun EntityPlanVerdict.assertStore(existingId: UInt?, expected: Long?) {
        val store = this as EntityPlanVerdict.Store
        assertEquals(existingId, store.existingId)
        assertEquals(expected, store.expectedUpdatedAt)
    }

    @Test
    fun `replaceExisting on - a matching token updates, a differing one or a vanished counterpart is STALE`() {
        verdictFor(replace = true, present = true, expected = stored).assertStore(99u, stored)
        verdictFor(replace = true, present = true, expected = stored + 1).assertStale(99u)
        verdictFor(replace = true, present = false, expected = stored).assertStale(null)
    }

    @Test
    fun `replaceExisting on - expecting none is STALE against a counterpart and creates without one`() {
        verdictFor(replace = true, present = true, expected = 0).assertStale(99u)
        verdictFor(replace = true, present = false, expected = 0).assertStore(null, 0L)
    }

    @Test
    fun `replaceExisting off - EXISTS keeps precedence over a token, a vanished counterpart is STALE, expecting none creates`() {
        listOf(stored, stored + 1, 0L).forEach { token ->
            val row = verdictFor(replace = false, present = true, expected = token).row()
            assertEquals(OntologyImportStatus.EXISTS, row.status, "token $token")
            assertEquals(99u, row.id)
        }
        verdictFor(replace = false, present = false, expected = stored).assertStale(null)
        verdictFor(replace = false, present = false, expected = 0).assertStore(null, 0L)
    }

    @Test
    fun `a row without an expectation is unguarded, exactly as before`() {
        verdictFor(replace = true, present = true, expected = null).assertStore(99u, null)
        verdictFor(replace = true, present = false, expected = null).assertStore(null, null)
        assertEquals(OntologyImportStatus.EXISTS, verdictFor(replace = false, present = true, expected = null).row().status)
    }

    @Test
    fun `STALE does not cascade - an updated counterpart still resolves for its referrers, a vanished one does not`() {
        val bp = blueprint("bp", 1u, relationOnlyDefinition(target = "bp"))
        val referrer = doc(request("bp", "b", relations = buildJsonObject { put("peer", "a") }))
        val replaced = doc(request("bp", "a"))
        val present = snapshot(listOf(bp), existing = listOf(Triple(1u, "a", 99u)), updatedAtById = mapOf(99u to stored))

        val changed = planEntityImport(listOf(replaced, referrer), present, true, expected = mapOf(0 to stored + 1))
        changed.verdicts[0].assertStale(99u)
        assertTrue(changed.verdicts[1] is EntityPlanVerdict.Store, "the stored entity still exists, so the reference resolves")

        val gone = planEntityImport(listOf(replaced, referrer), snapshot(listOf(bp)), true, expected = mapOf(0 to stored))
        gone.verdicts[0].assertStale(null)
        val referrerRow = gone.verdicts[1].row()
        assertEquals(OntologyImportStatus.INVALID, referrerRow.status)
        assertTrue(referrerRow.message!!.contains("peer"), referrerRow.message!!)
    }

    @Test
    fun `a pass-one unique violation is STALE only for a row that expected no counterpart`() {
        val race = R2dbcDataIntegrityViolationException("dup", "23505")
        assertEquals(OntologyImportStatus.STALE, storageFailureRow(race, 0, "a", "x", expectedNone = true).status)
        assertEquals(OntologyImportStatus.EXISTS, storageFailureRow(race, 0, "a", "x").status)
    }

    @Test
    fun `the per-blueprint cap rejects creates past the limit, in batch order`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val existing = (1..(MAX_ENTITIES_PER_BLUEPRINT - 1)).map { Triple(1u, "seed-$it", it.toUInt()) }
        val plan = planEntityImport(listOf(doc(request("a", "fits")), doc(request("a", "no-room"))), snapshot(listOf(a), existing), false)
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store)
        val row = (plan.verdicts[1] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("full"), row.message!!)
    }

    @Test
    fun `a dropped sibling cascades RELATION_TARGET_MISSING onto its referrer`() {
        // "a" of blueprint bp has an unknown property (its own INVALID reason); "b" optionally
        // relates to "a" — once "a" drops out of the batch, "b"'s relation can no longer resolve.
        val bp = blueprint("bp", 1u, relationOnlyDefinition(target = "bp"))
        val badA = buildJsonObject {
            put("blueprint", "bp"); put("identifier", "a"); put("title", "A")
            put("properties", buildJsonObject { put("nope", "x") })
        }
        val b = doc(request("bp", "b", relations = buildJsonObject { put("peer", "a") }))
        val plan = planEntityImport(listOf(badA, b), snapshot(listOf(bp)), false)
        assertEquals(OntologyImportStatus.INVALID, (plan.verdicts[0] as EntityPlanVerdict.Rejected).row.status)
        val bRow = (plan.verdicts[1] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, bRow.status)
        assertTrue(bRow.findings.orEmpty().any { it.code == "RELATION_TARGET_MISSING" }, bRow.findings.toString())
    }

    @Test
    fun `an optional relation cycle is deferred and restored by pass 2`() {
        val bp = blueprint("bp", 1u, relationOnlyDefinition(target = "bp"))
        val a = doc(request("bp", "a", relations = buildJsonObject { put("peer", "b") }))
        val b = doc(request("bp", "b", relations = buildJsonObject { put("peer", "a") }))
        val plan = planEntityImport(listOf(a, b), snapshot(listOf(bp)), false)
        assertEquals(listOf(0, 1), plan.order)
        val storeA = plan.verdicts[0] as EntityPlanVerdict.Store
        assertEquals(setOf("bp/b"), storeA.deferred)
        assertTrue(storeA.pass1.relations.isEmpty(), "pass1 must drop the relation targeting the not-yet-stored sibling")
        assertEquals(1, storeA.request.relations.size, "the full request keeps the relation for pass 2")
    }

    @Test
    fun `a required relation cycle cannot be deferred and is INVALID`() {
        val bp = blueprint("bp", 1u, relationOnlyDefinition(target = "bp", required = true))
        val a = doc(request("bp", "a", relations = buildJsonObject { put("peer", "b") }))
        val b = doc(request("bp", "b", relations = buildJsonObject { put("peer", "a") }))
        val plan = planEntityImport(listOf(a, b), snapshot(listOf(bp)), false)
        val rejected = plan.verdicts.filterIsInstance<EntityPlanVerdict.Rejected>()
        // The lowest-index side is rejected directly for the mandatory cycle; the other then
        // loses its only (now-gone) relation target and is rejected too, via the ordinary
        // findings fixpoint — neither side ever stores.
        assertEquals(2, rejected.size, "both sides of a required cycle must end up rejected")
        assertTrue(
            rejected.any { it.row.message!!.contains("Circular required reference") },
            rejected.map { it.row.message }.toString(),
        )
    }

    @Test
    fun `a forward team reference to a batch _team sibling resolves via ordering, not deferral`() {
        val team = blueprint(SYSTEM_TEAM_BLUEPRINT, 1u, BlueprintDefinition())
        val user = blueprint(
            "bp",
            2u,
            BlueprintDefinition(schema = BlueprintSchema(properties = mapOf("t" to PropertyDefinition(type = "string", format = "team")))),
        )
        val entity = doc(
            EntityRequest(
                blueprint = "bp", identifier = "x", title = "X",
                properties = buildJsonObject { put("t", "acme") },
            ),
        )
        val teamEntity = doc(EntityRequest(blueprint = SYSTEM_TEAM_BLUEPRINT, identifier = "acme", title = "Acme"))
        // The entity is listed BEFORE its team sibling — a pure forward reference.
        val plan = planEntityImport(listOf(entity, teamEntity), snapshot(listOf(team, user)), false)
        assertEquals(listOf(1, 0), plan.order, "the team entity must be written before its referrer")
        plan.verdicts.forEach { verdict ->
            check(verdict is EntityPlanVerdict.Store)
            assertTrue(verdict.deferred.isEmpty())
        }
    }

    @Test
    fun `a many relation cycle defers only its unresolved element, keeping the resolved one`() {
        val manyPeer = RelationDefinition(title = "Peers", target = "bp", required = false, many = true)
        val bp = blueprint("bp", 1u, BlueprintDefinition(relations = mapOf("peers" to manyPeer)))
        val existing = Triple(1u, "already-there", 5u)
        val a = doc(
            request(
                "bp", "a",
                relations = buildJsonObject {
                    put(
                        "peers",
                        buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive("already-there"))
                            add(kotlinx.serialization.json.JsonPrimitive("b"))
                        },
                    )
                },
            ),
        )
        val b = doc(
            request(
                "bp", "b",
                relations = buildJsonObject {
                    put("peers", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("a")) })
                },
            ),
        )
        val plan = planEntityImport(listOf(a, b), snapshot(listOf(bp), listOf(existing)), false)
        val storeA = plan.verdicts[0] as EntityPlanVerdict.Store
        assertEquals(setOf("bp/b"), storeA.deferred)
        val pass1Peers = storeA.pass1.relations["peers"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("already-there"), pass1Peers, "the resolved array element must survive, only the deferred one drops")
    }

    @Test
    fun `a mandatory format-user property cycle is INVALID naming the property field`() {
        val bp = blueprint(
            "bp", 1u,
            BlueprintDefinition(
                schema = BlueprintSchema(
                    properties = mapOf("owner" to PropertyDefinition(type = "string", format = "user")),
                    required = listOf("owner"),
                ),
            ),
        )
        // A fake "_user"-identified blueprint with an OPTIONAL relation back to "bp" — enough to
        // stall Kahn's ordering without needing the real system-blueprint base shape, which the
        // pure planner never inspects.
        val userPeer = RelationDefinition(title = "Peer", target = "bp", required = false, many = false)
        val userBp = blueprint(SYSTEM_USER_BLUEPRINT, 2u, BlueprintDefinition(relations = mapOf("peer" to userPeer)))
        val a = doc(EntityRequest(blueprint = "bp", identifier = "a", title = "A", properties = buildJsonObject { put("owner", "u") }))
        val u = doc(
            EntityRequest(
                blueprint = SYSTEM_USER_BLUEPRINT, identifier = "u", title = "U",
                relations = buildJsonObject { put("peer", "a") },
            ),
        )
        val plan = planEntityImport(listOf(a, u), snapshot(listOf(bp, userBp)), false)
        val rejected = plan.verdicts.filterIsInstance<EntityPlanVerdict.Rejected>()
        assertTrue(rejected.isNotEmpty())
        assertTrue(
            rejected.any { it.row.message!!.contains("Circular required reference 'properties.owner'") },
            rejected.map { it.row.message }.toString(),
        )
    }

    @Test
    fun `the total entity cap rejects creates past the limit`() {
        val bp = blueprint("bp", 1u, BlueprintDefinition())
        // Seeded under a DIFFERENT blueprint id so only the TOTAL cap trips, never the
        // per-blueprint one, for "bp" itself.
        val existing = (1..(MAX_ENTITIES_TOTAL - 1)).map { Triple(999u, "seed-$it", it.toUInt()) }
        val plan = planEntityImport(
            listOf(doc(request("bp", "fits")), doc(request("bp", "no-room"))),
            snapshot(listOf(bp), existing),
            false,
        )
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store)
        val row = (plan.verdicts[1] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("full"), row.message!!)
    }

    @Test
    fun `the workspace byte budget rejects a create that would overflow it`() {
        val a = blueprint("a", 1u, BlueprintDefinition())
        val fits = request("a", "fits")
        val overflow = request("a", "overflow-with-a-longer-identifier-to-add-more-bytes")
        // Exactly enough room for "fits" alone: it lands right at the budget, and "overflow"
        // (any non-zero size) must then overflow it.
        val budget = documentByteSize(fits).toLong()
        val plan = planEntityImport(listOf(doc(fits), doc(overflow)), snapshot(listOf(a)), false, budget)
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store)
        val row = (plan.verdicts[1] as EntityPlanVerdict.Rejected).row
        assertEquals(OntologyImportStatus.INVALID, row.status)
        assertTrue(row.message!!.contains("full"), row.message!!)
    }

    @Test
    fun `an UPDATED row that shrinks its document frees workspace byte budget for a later create`() {
        val definition = BlueprintDefinition(schema = BlueprintSchema(properties = mapOf("note" to PropertyDefinition(type = "string"))))
        val a = blueprint("a", 1u, definition)
        fun withNote(note: String) =
            EntityRequest(blueprint = "a", identifier = "shrink-me", title = "T", properties = buildJsonObject { put("note", note) })
        val bigRequest = withNote("x".repeat(100))
        val bigBytes = documentByteSize(bigRequest).toLong()
        val shrunkRequest = withNote("x")
        val shrunkBytes = documentByteSize(shrunkRequest).toLong()
        val createRequest = request("a", "new-one")
        val createBytes = documentByteSize(createRequest).toLong()
        // Room for the SHRUNK update plus the create, but not for the ORIGINAL (bigger) size
        // plus the create — proving the shrink's freed bytes are what let the create land.
        val budget = shrunkBytes + createBytes
        assertTrue(bigBytes + createBytes > budget, "fixture must actually need the shrink to fit")
        val existing = listOf(Triple(1u, "shrink-me", 99u))
        val snap = snapshot(listOf(a), existing, documentBytes = bigBytes, bytesById = mapOf(99u to bigBytes))
        val plan = planEntityImport(
            listOf(doc(shrunkRequest), doc(createRequest)), snap, replaceExisting = true, workspaceDocumentBytes = budget,
        )
        assertTrue(plan.verdicts[0] is EntityPlanVerdict.Store, plan.verdicts[0].toString())
        assertTrue(plan.verdicts[1] is EntityPlanVerdict.Store, plan.verdicts[1].toString())
    }

    // storageFailureRow — the pass-1/pass-2 shared storage-failure classifier (no database:
    // isUniqueViolation walks the exception's cause chain for an R2dbcException sqlState).

    @Test
    fun `storageFailureRow classifies a pass-1 unique violation as EXISTS`() {
        val row = storageFailureRow(R2dbcDataIntegrityViolationException("duplicate key", "23505"), 0, "bp", "e1")
        assertEquals(OntologyImportStatus.EXISTS, row.status)
        assertEquals("created concurrently", row.message)
    }

    @Test
    fun `storageFailureRow classifies a plain exception as ERROR with the safe storage-failed message`() {
        val row = storageFailureRow(RuntimeException("connection reset by peer"), 0, "bp", "e1")
        assertEquals(OntologyImportStatus.ERROR, row.status)
        assertEquals("Storage failed", row.message)
        assertTrue(row.message?.contains("connection reset") != true, "never the raw exception message")
    }

    @Test
    fun `storageFailureRow keeps pass-2 failures ERROR with the committed id and safe prefix`() {
        val uniqueRow =
            storageFailureRow(R2dbcDataIntegrityViolationException("dup", "23505"), 0, "bp", "e1", id = 7u) { "prefix: $it" }
        assertEquals(OntologyImportStatus.ERROR, uniqueRow.status)
        assertEquals("prefix: Storage failed", uniqueRow.message)
        assertEquals(7u, uniqueRow.id)

        val errorRow = storageFailureRow(RuntimeException("boom"), 0, "bp", "e1", id = 7u) { "prefix: $it" }
        assertEquals(OntologyImportStatus.ERROR, errorRow.status)
        assertEquals("prefix: Storage failed", errorRow.message)
        assertEquals(7u, errorRow.id)
    }
}
