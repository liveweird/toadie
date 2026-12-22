package ch.nokillswit

import ch.nokillswit.blueprints.ArrayItems
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityImportBlueprint
import ch.nokillswit.entities.EntityImportSnapshot
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntitySourceSyncChoice
import ch.nokillswit.entities.EntitySourceSyncPlan
import ch.nokillswit.entities.EntitySourceSyncRow
import ch.nokillswit.entities.EntitySourceSyncStatus
import ch.nokillswit.entities.SYNC_AMBIGUOUS_MESSAGE
import ch.nokillswit.entities.SYNC_DUPLICATE_MESSAGE
import ch.nokillswit.entities.SyncStoredEntity
import ch.nokillswit.entities.choices
import ch.nokillswit.entities.decodeSyncBaseline
import ch.nokillswit.entities.defaultChoice
import ch.nokillswit.entities.planEntitySourceSync
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pure source-sync classifier (`entities/EntitySourceSyncPlan.kt`, 2.65.0): one case per row of the first-match table in its KDoc,
 * the precedence between rows, apply order, duplicates, ambiguity, the normalisation of "same document" (absent = null = any key order)
 * and the default/choices each status implies. No database. The tests that need the stored side's real columns are
 * `EntitySourceWriteTest`.
 */
class EntitySourceSyncPlanTest {

    private val location = "https://github.com/acme/catalog/blob/main/entities.json"
    private val elsewhere = "https://github.com/acme/other/blob/main/entities.json"

    private val bpDefinition = BlueprintDefinition(
        schema = BlueprintSchema(
            properties = mapOf(
                "size" to PropertyDefinition(type = "string"),
                "note" to PropertyDefinition(type = "string"),
                "count" to PropertyDefinition(type = "number"),
                "deep" to PropertyDefinition(type = "object"),
                "tags" to PropertyDefinition(type = "array", items = ArrayItems(type = "string")),
            ),
        ),
        relations = mapOf("peer" to RelationDefinition(title = "Peer", target = "bp", required = false, many = false)),
    )
    private val blueprints = listOf(
        EntityImportBlueprint(1u, "bp", bpDefinition),
        EntityImportBlueprint(2u, "other", BlueprintDefinition(schema = bpDefinition.schema)),
        EntityImportBlueprint(3u, "_team", BlueprintDefinition()),
    )
    private val blueprintIds = mapOf("bp" to 1u, "other" to 2u, "_team" to 3u)

    /** Entities of no address that documents may reference (a reference to nothing is a finding, hence INVALID). */
    private val referenceTargets = listOf("y", "parent", "boss", "other").mapIndexed { i, id ->
        stored(90u + i.toUInt(), req(id), baseline = null, sourceUrl = null)
    } + stored(99u, req("t", blueprint = "_team"), baseline = null, sourceUrl = null)

    private fun props(vararg pairs: Pair<String, String>): JsonObject = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })

    private fun req(
        identifier: String,
        blueprint: String = "bp",
        title: String = "T",
        properties: JsonObject = JsonObject(emptyMap()),
        peer: String? = null,
    ) = EntityRequest(
        blueprint = blueprint, identifier = identifier, title = title, properties = properties,
        relations = if (peer == null) JsonObject(emptyMap()) else buildJsonObject { put("peer", peer) },
    )

    private fun doc(request: EntityRequest): JsonObject = blueprintJson.encodeToJsonElement(request).jsonObject

    private fun stored(
        id: UInt,
        local: EntityRequest,
        baseline: EntityRequest? = local,
        sourceUrl: String? = location,
        updatedAt: Long = 1_000L + id.toLong(),
    ) = SyncStoredEntity(id, updatedAt, sourceUrl, local, baseline)

    private fun snapshot(entities: List<SyncStoredEntity>, requestFolds: Map<String, String> = emptyMap()): EntityImportSnapshot {
        val triples = entities.map { Triple(blueprintIds.getValue(it.document.blueprint), it.document.identifier, it.id) }
        val byBlueprint = triples.groupBy({ it.first }, { it.second to it.third })
        val counts = triples.groupingBy { it.first }.eachCount().mapValues { it.value.toLong() }
        return EntityImportSnapshot(
            blueprints, byBlueprint, triples.size.toLong(), counts, 0L, emptyMap(), entities.associate { it.id to it.updatedAt },
            requestFolds = requestFolds,
        )
    }

    private fun plan(
        documents: List<JsonObject>,
        entities: List<SyncStoredEntity>,
        workspaceBytes: Long = 16L * 1024 * 1024,
        snapshotEntities: List<SyncStoredEntity> = entities,
    ): EntitySourceSyncPlan = planEntitySourceSync(documents, location, snapshot(snapshotEntities), entities, workspaceBytes)

    private fun statuses(plan: EntitySourceSyncPlan) = plan.rows.map { it.status }

    private fun only(plan: EntitySourceSyncPlan): EntitySourceSyncRow = plan.rows.single()

    /** The status of ONE linked entity `x` whose stored copy is [local], baseline [baseline] and remote document [remote]. */
    private fun linked(local: EntityRequest, baseline: EntityRequest?, remote: EntityRequest): EntitySourceSyncStatus =
        only(plan(listOf(doc(remote)), listOf(stored(1u, local, baseline)) + referenceTargets)).status

    private val v1 = req("x", properties = props("size" to "one"))
    private val v2 = req("x", properties = props("size" to "two"))
    private val v3 = req("x", properties = props("size" to "three"))

    // -- the table, one row each ------------------------------------------------------------------------------------

    @Test
    fun `IN_SYNC - stored, baseline and remote are one document`() {
        val row = only(plan(listOf(doc(v1)), listOf(stored(1u, v1, v1))))
        assertEquals(EntitySourceSyncStatus.IN_SYNC, row.status)
        assertEquals(true, row.sameContent)
        assertEquals(1u, row.id)
        assertEquals(0, row.index)
        assertEquals(0, row.order)
        assertEquals(1_001L, row.updatedAt)
        assertNull(row.linkedSourceUrl)
    }

    @Test
    fun `REMOTE_CHANGED - only the file moved`() {
        assertEquals(EntitySourceSyncStatus.REMOTE_CHANGED, linked(local = v1, baseline = v1, remote = v2))
    }

    @Test
    fun `LOCAL_CHANGED - only Toadie moved`() {
        assertEquals(EntitySourceSyncStatus.LOCAL_CHANGED, linked(local = v2, baseline = v1, remote = v1))
    }

    @Test
    fun `CONFLICT - both moved and to different places`() {
        val row = only(plan(listOf(doc(v3)), listOf(stored(1u, v2, v1))))
        assertEquals(EntitySourceSyncStatus.CONFLICT, row.status)
        assertEquals(false, row.sameContent)
    }

    @Test
    fun `CONVERGED - both moved to the same place`() {
        val row = only(plan(listOf(doc(v2)), listOf(stored(1u, v2, v1))))
        assertEquals(EntitySourceSyncStatus.CONVERGED, row.status)
        assertEquals(true, row.sameContent)
    }

    @Test
    fun `UNTRACKED_SAME and UNTRACKED_DIFFERENT - no baseline at all`() {
        assertEquals(EntitySourceSyncStatus.UNTRACKED_SAME, linked(local = v1, baseline = null, remote = v1))
        assertEquals(EntitySourceSyncStatus.UNTRACKED_DIFFERENT, linked(local = v1, baseline = null, remote = v2))
    }

    @Test
    fun `NEW - the document matches no active entity, and takes its place in the order`() {
        val row = only(plan(listOf(doc(v1)), emptyList()))
        assertEquals(EntitySourceSyncStatus.NEW, row.status)
        assertNull(row.id)
        assertNull(row.updatedAt)
        assertEquals("x", row.identifier)
        assertEquals(0, row.order)
    }

    @Test
    fun `UNLINKED - the entity exists and has no source`() {
        val row = only(plan(listOf(doc(v2)), listOf(stored(1u, v1, baseline = null, sourceUrl = null))))
        assertEquals(EntitySourceSyncStatus.UNLINKED, row.status)
        assertEquals(false, row.sameContent)
        assertNull(row.linkedSourceUrl)
        assertEquals(1u, row.id)
    }

    @Test
    fun `LINKED_ELSEWHERE - the entity exists and is linked to another address, shown on the row`() {
        val row = only(plan(listOf(doc(v1)), listOf(stored(1u, v1, v1, sourceUrl = elsewhere))))
        assertEquals(EntitySourceSyncStatus.LINKED_ELSEWHERE, row.status)
        assertEquals(elsewhere, row.linkedSourceUrl)
        assertEquals(true, row.sameContent)
    }

    @Test
    fun `MISSING - a linked entity no document names, after the documents, never an entity of another address`() {
        val here = stored(1u, req("here"))
        val gone = stored(2u, req("gone"))
        val other = stored(3u, req("other-file"), sourceUrl = elsewhere)
        val unlinked = stored(4u, req("loose"), baseline = null, sourceUrl = null)
        val plan = plan(listOf(doc(req("here"))), listOf(here, gone, other, unlinked))
        assertEquals(listOf(EntitySourceSyncStatus.IN_SYNC, EntitySourceSyncStatus.MISSING), statuses(plan))
        val missing = plan.rows.last()
        assertNull(missing.index)
        assertNull(missing.order)
        assertEquals(2u, missing.id)
        assertEquals("gone", missing.identifier)
        assertEquals("bp", missing.blueprint)
        assertEquals(1_002L, missing.updatedAt)
    }

    @Test
    fun `NOT_YET_IN_FILE - a linked entity no document names that was never synced with the file, ordered with the MISSING ones`() {
        val synced = stored(1u, req("b-synced"))
        val added = stored(2u, req("a-added"), baseline = null)
        val plan = plan(listOf(doc(req("else"))), listOf(synced, added))
        assertEquals(
            listOf(EntitySourceSyncStatus.NEW, EntitySourceSyncStatus.NOT_YET_IN_FILE, EntitySourceSyncStatus.MISSING), statuses(plan),
        )
        val row = plan.rows[1]
        assertNull(row.index)
        assertNull(row.order)
        assertEquals(2u, row.id)
        assertEquals(1_002L, row.updatedAt, "the stamp an unlink or a delete must send back")
        // Once the file holds it, it is an ordinary never-synced entity.
        val committed = plan(listOf(doc(req("a-added"))), listOf(added))
        assertEquals(listOf(EntitySourceSyncStatus.UNTRACKED_SAME), statuses(committed))
    }

    @Test
    fun `MISSING rows are ordered by blueprint then identifier, whatever order they were read in`() {
        val plan = plan(
            emptyList(),
            listOf(
                stored(1u, req("b")),
                stored(2u, req("z", blueprint = "bp")),
                stored(3u, req("a", blueprint = "other")),
                stored(4u, req("a")),
            ),
        )
        assertEquals(listOf("bp/a", "bp/b", "bp/z", "other/a"), plan.rows.map { "${it.blueprint}/${it.identifier}" })
        assertTrue(plan.rows.all { it.status == EntitySourceSyncStatus.MISSING })
    }

    @Test
    fun `AMBIGUOUS - a document without a blueprint that no linked entity, or several, carries`() {
        val noBlueprint = buildJsonObject { put("identifier", "x"); put("title", "T") }
        val none = plan(listOf(noBlueprint), emptyList())
        assertEquals(EntitySourceSyncStatus.AMBIGUOUS, only(none).status)
        assertEquals(SYNC_AMBIGUOUS_MESSAGE, only(none).message)
        assertEquals("x", only(none).identifier)

        val twoBlueprints = listOf(stored(1u, req("x")), stored(2u, req("x", blueprint = "other")))
        val several = plan(listOf(noBlueprint), twoBlueprints)
        assertEquals(EntitySourceSyncStatus.AMBIGUOUS, several.rows.first().status)
        // The entities it could have meant are not "missing from the file": the user has to look at the document.
        assertEquals(listOf(EntitySourceSyncStatus.AMBIGUOUS), statuses(several))

        // An entity of ANOTHER address with that identifier is not a candidate.
        val notHere = plan(listOf(noBlueprint), listOf(stored(1u, req("x"), sourceUrl = elsewhere)))
        assertEquals(EntitySourceSyncStatus.AMBIGUOUS, only(notHere).status)
    }

    @Test
    fun `exactly one linked match fills the blueprint in, and the document is then classified like any other`() {
        val noBlueprint = buildJsonObject { put("identifier", "x"); put("title", "T"); put("properties", props("size" to "two")) }
        val plan = plan(listOf(noBlueprint), listOf(stored(1u, v1, v1), stored(2u, req("y", blueprint = "other"))))
        val row = plan.rows.first()
        assertEquals(EntitySourceSyncStatus.REMOTE_CHANGED, row.status)
        assertEquals(EntitySourceSyncStatus.MISSING, plan.rows.last().status, "the other linked entity is not named")
        assertEquals("bp", row.blueprint)
        assertEquals(1u, row.id)
    }

    @Test
    fun `INVALID - shape, unknown blueprint, strict findings and the workspace budget, each with its message`() {
        val badShape = buildJsonObject { put("blueprint", "bp"); put("identifier", "keep"); put("title", 123) }
        val unknownBlueprint = doc(req("u", blueprint = "nope"))
        val findings = doc(req("f", peer = "does-not-exist"))
        val plan = plan(listOf(badShape, unknownBlueprint, findings), emptyList())
        assertEquals(List(3) { EntitySourceSyncStatus.INVALID }, statuses(plan))
        assertEquals("keep", plan.rows[0].identifier)
        assertEquals("Unknown blueprint", plan.rows[1].message)
        assertEquals("peer", plan.rows[2].findings?.single()?.field?.removePrefix("relations."))
        assertTrue(plan.rows.all { it.order == null })

        val big = plan(listOf(doc(req("big", properties = props("note" to "x".repeat(200))))), emptyList(), workspaceBytes = 100)
        assertEquals(EntitySourceSyncStatus.INVALID, only(big).status)
        assertTrue(only(big).message!!.contains("workspace is full"), only(big).message!!)

        val withSourceUrl = plan(listOf(doc(req("s").copy(sourceUrl = "https://example.com/x.json"))), emptyList())
        assertEquals(EntitySourceSyncStatus.INVALID, only(withSourceUrl).status)
    }

    @Test
    fun `DUPLICATE - every occurrence of one identity, stricter than the import's first-wins`() {
        val plan = plan(listOf(doc(v1), doc(req("other-doc")), doc(v2)), listOf(stored(1u, v1, v1)))
        assertEquals(
            listOf(EntitySourceSyncStatus.DUPLICATE, EntitySourceSyncStatus.NEW, EntitySourceSyncStatus.DUPLICATE),
            statuses(plan),
        )
        assertEquals(SYNC_DUPLICATE_MESSAGE, plan.rows[0].message)
        assertEquals("x", plan.rows[2].identifier)
        // Nothing is written for it, and the entity it names is neither written nor missing.
        assertEquals(listOf(1), plan.order)
        assertEquals(3, plan.rows.size)
    }

    @Test
    fun `DUPLICATE folds the identifier the way the database does, and the same identifier in two blueprints is not one`() {
        val folded = plan(listOf(doc(req("Dup")), doc(req("dup"))), emptyList())
        assertEquals(List(2) { EntitySourceSyncStatus.DUPLICATE }, statuses(folded))
        val across = plan(listOf(doc(req("dup")), doc(req("dup", blueprint = "other"))), emptyList())
        assertEquals(List(2) { EntitySourceSyncStatus.NEW }, statuses(across))
    }

    @Test
    fun `a duplicated identity takes no part in anybody's findings or ordering`() {
        // `child` points at `parent`, which appears twice and so is never written: the preview must not pretend it will exist.
        val plan = plan(listOf(doc(req("parent")), doc(req("parent")), doc(req("child", peer = "parent"))), emptyList())
        assertEquals(
            listOf(EntitySourceSyncStatus.DUPLICATE, EntitySourceSyncStatus.DUPLICATE, EntitySourceSyncStatus.INVALID),
            statuses(plan),
        )
    }

    @Test
    fun `STALE - the identity exists in the snapshot but its row is gone from the stored read`() {
        val gone = stored(1u, v1, v1)
        val row = only(plan(listOf(doc(v2)), entities = emptyList(), snapshotEntities = listOf(gone)))
        assertEquals(EntitySourceSyncStatus.STALE, row.status)
        assertEquals(1u, row.id)
    }

    // -- first match decides ----------------------------------------------------------------------------------------

    @Test
    fun `INVALID beats DUPLICATE - an invalid occurrence stays INVALID while the valid one is the duplicate`() {
        val invalidTwin = req("x", properties = props("size" to "s")).copy(title = "")
        val plan = plan(listOf(doc(req("x")), doc(invalidTwin)), emptyList())
        assertEquals(listOf(EntitySourceSyncStatus.DUPLICATE, EntitySourceSyncStatus.INVALID), statuses(plan))
    }

    @Test
    fun `INVALID beats IN_SYNC - an in-sync entity whose document now has findings cannot be synced and is not missing`() {
        val dangling = req("x", peer = "vanished")
        val plan = plan(listOf(doc(dangling)), listOf(stored(1u, dangling, dangling)))
        assertEquals(listOf(EntitySourceSyncStatus.INVALID), statuses(plan))
        assertTrue(only(plan).findings!!.isNotEmpty())
    }

    @Test
    fun `an INVALID or unreadable document still accounts for the entity it names - never MISSING`() {
        val entity = stored(1u, v1, v1)
        val unreadable = buildJsonObject { put("blueprint", "bp"); put("identifier", "x"); put("title", 5) }
        val plan = plan(listOf(unreadable), listOf(entity))
        assertEquals(listOf(EntitySourceSyncStatus.INVALID), statuses(plan))
        assertEquals(1, plan.rows.size)
    }

    @Test
    fun `a misspelled blueprint accounts for the linked entity with that identifier - never MISSING`() {
        val misspelled = buildJsonObject { put("blueprint", "bpp"); put("identifier", "x"); put("title", "t") }
        val plan = plan(listOf(misspelled), listOf(stored(1u, v1, v1)))
        assertEquals(listOf(EntitySourceSyncStatus.INVALID), statuses(plan))
    }

    @Test
    fun `a document that names no identity at all cannot account for anyone, so the linked entity is MISSING`() {
        val nothing = buildJsonObject { put("title", 5) }
        val plan = plan(listOf(nothing), listOf(stored(1u, v1, v1)))
        assertEquals(listOf(EntitySourceSyncStatus.AMBIGUOUS, EntitySourceSyncStatus.MISSING), statuses(plan))
    }

    @Test
    fun `linked rows are decided by the baseline before NEW, UNLINKED and LINKED_ELSEWHERE are even asked`() {
        // The same remote document against four stored states: only the linkage differs, so only the table row does.
        val remote = doc(v2)
        val states = listOf(
            stored(1u, v1, baseline = v1) to EntitySourceSyncStatus.REMOTE_CHANGED,
            stored(1u, v1, baseline = v1, sourceUrl = null) to EntitySourceSyncStatus.UNLINKED,
            stored(1u, v1, baseline = v1, sourceUrl = elsewhere) to EntitySourceSyncStatus.LINKED_ELSEWHERE,
        )
        states.forEach { (entity, expected) -> assertEquals(expected, only(plan(listOf(remote), listOf(entity))).status) }
        assertEquals(EntitySourceSyncStatus.NEW, only(plan(listOf(remote), emptyList())).status)
    }

    // -- order, rows, indexes ---------------------------------------------------------------------------------------

    @Test
    fun `rows keep file order and order lists dependencies first`() {
        val parent = req("parent")
        val child = req("child", peer = "parent")
        // The file lists the child first; the apply order puts its new parent before it.
        val plan = plan(listOf(doc(child), doc(parent)), emptyList())
        assertEquals(listOf("child", "parent"), plan.rows.map { it.identifier })
        assertEquals(listOf(1, 0), plan.order)
        assertEquals(listOf(1, 0), plan.rows.map { it.order })
        assertEquals(listOf(0, 1), plan.rows.map { it.index })
    }

    @Test
    fun `a document that references an entity already in Toadie needs no ordering against it`() {
        val plan = plan(listOf(doc(req("child", peer = "x"))), listOf(stored(1u, v1, v1)))
        assertEquals(listOf(EntitySourceSyncStatus.NEW, EntitySourceSyncStatus.MISSING), statuses(plan))
        assertEquals(listOf(0), plan.order)
    }

    // -- what "the same document" means -----------------------------------------------------------------------------

    @Test
    fun `absent, null and key order are the same on every side - top-level and nested`() {
        val local = EntityRequest(
            blueprint = "bp", identifier = "x", title = "T",
            properties = buildJsonObject { put("size", "one"); put("note", "n") },
        )
        val remoteText = """
            {"title":"T","properties":{"note":"n","size":"one","extra":null},"relations":{"peer":null},"icon":null,
             "team":null,"identifier":"x","blueprint":"bp"}
        """.trimIndent()
        val remote = blueprintJson.parseToJsonElement(remoteText).jsonObject
        assertEquals(EntitySourceSyncStatus.IN_SYNC, only(plan(listOf(remote), listOf(stored(1u, local, local)))).status)

        // A baseline carrying explicit nulls and another key order is the same document as the stored one.
        val baselineText = """{"blueprint":"bp","title":"T","identifier":"x","properties":{"note":"n","size":"one","gone":null}}"""
        val baseline = decodeSyncBaseline(baselineText)
        assertNotNull(baseline)
        assertEquals(EntitySourceSyncStatus.IN_SYNC, only(plan(listOf(remote), listOf(stored(1u, local, baseline)))).status)

        // Nested objects: null member = absent member, array order still matters.
        val nestedLocal = local.copy(properties = buildJsonObject { put("size", "one"); put("deep", buildJsonObject { put("a", 1) }) })
        val nestedRemote = nestedLocal.copy(
            properties = buildJsonObject { put("deep", buildJsonObject { put("b", JsonNull); put("a", 1) }); put("size", "one") },
        )
        assertEquals(
            EntitySourceSyncStatus.UNTRACKED_SAME,
            only(plan(listOf(doc(nestedRemote)), listOf(stored(1u, nestedLocal, baseline = null)))).status,
        )
        val listLocal = local.copy(properties = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))) })
        val listRemote = local.copy(properties = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("b"), JsonPrimitive("a")))) })
        assertEquals(
            EntitySourceSyncStatus.UNTRACKED_DIFFERENT,
            only(plan(listOf(doc(listRemote)), listOf(stored(1u, listLocal, baseline = null)))).status,
        )
    }

    @Test
    fun `a title, an icon and a team count as content, the source reference never does`() {
        val base = req("x")
        listOf(base.copy(title = "Other"), base.copy(icon = "Star"), base.copy(team = JsonPrimitive("t"))).forEach { changed ->
            assertEquals(EntitySourceSyncStatus.REMOTE_CHANGED, linked(base, base, changed), "$changed")
        }
        // `sourceUrl` is row state: a stored request that carries one still equals the same document without it.
        val withUrl = base.copy(sourceUrl = location)
        assertEquals(EntitySourceSyncStatus.IN_SYNC, linked(withUrl, base, base))
    }

    @Test
    fun `the identifier is compared in its stored spelling - a case-only difference is no change and no rename`() {
        val local = req("Foo")
        val row = only(plan(listOf(doc(req("FOO"))), listOf(stored(1u, local, local))))
        assertEquals(EntitySourceSyncStatus.IN_SYNC, row.status)
        assertEquals("Foo", row.identifier)
        // A baseline that names the entity under another identifier (renamed in Toadie since the sync) is a local change; a file that
        // made the same rename agrees with it, while a file still saying `x` matches nothing (see the rename cascade test).
        assertEquals(EntitySourceSyncStatus.CONVERGED, linked(local = req("x2"), baseline = req("x"), remote = req("x2")))
    }

    @Test
    fun `number literals are compared as written - 1 and 1 point 0 are two values`() {
        val one = buildJsonObject { put("count", JsonPrimitive(1)) }
        val oneAndZero = buildJsonObject { put("count", JsonPrimitive(1.0)) }
        assertEquals(
            EntitySourceSyncStatus.REMOTE_CHANGED,
            linked(local = req("x", properties = one), baseline = req("x", properties = one), remote = req("x", properties = oneAndZero)),
        )
    }

    @Test
    fun `an unreadable baseline is no baseline - the entity is asked about, never overwritten`() {
        assertNull(decodeSyncBaseline(null))
        assertNull(decodeSyncBaseline("not json"))
        assertNull(decodeSyncBaseline("""{"blueprint":"bp","identifier":"x","title":"T","unexpected":true}"""))
        assertNull(decodeSyncBaseline("""{"title":"T"}"""))
        assertNotNull(decodeSyncBaseline("""{"blueprint":"bp","identifier":"x","title":"T"}"""))
    }

    // -- the meaning the user asked for -----------------------------------------------------------------------------

    @Test
    fun `local change is decided by content against the baseline, never by updatedAt`() {
        // The same entity at two very different write-versions: an edit that moved updatedAt but left the content alone is no local change.
        listOf(1L, Long.MAX_VALUE / 2).forEach { stamp ->
            fun statusAt(local: EntityRequest, baseline: EntityRequest, remote: EntityRequest) =
                only(plan(listOf(doc(remote)), listOf(stored(1u, local, baseline, updatedAt = stamp)))).status
            assertEquals(EntitySourceSyncStatus.REMOTE_CHANGED, statusAt(local = v1, baseline = v1, remote = v2))
            assertEquals(EntitySourceSyncStatus.LOCAL_CHANGED, statusAt(local = v2, baseline = v1, remote = v1))
            assertEquals(EntitySourceSyncStatus.IN_SYNC, statusAt(local = v1, baseline = v1, remote = v1))
        }
    }

    @Test
    fun `after keeping the Toadie version the same conflict is not asked again, and a later remote change is`() {
        // Toadie moved v1 -> v2, the file moved v1 -> v3: a CONFLICT. Keeping records the declined v3 as the baseline.
        assertEquals(EntitySourceSyncStatus.CONFLICT, linked(local = v2, baseline = v1, remote = v3))
        assertEquals(
            EntitySourceSyncStatus.LOCAL_CHANGED, linked(local = v2, baseline = v3, remote = v3), "the same file is not asked again",
        )
        val v4 = req("x", properties = props("size" to "four"))
        assertEquals(EntitySourceSyncStatus.CONFLICT, linked(local = v2, baseline = v3, remote = v4), "a LATER remote change is")
    }

    @Test
    fun `a baseline written by pass two is the complete document, one stranded after pass one is the stripped one`() {
        val complete = req("x", properties = props("size" to "one"), peer = "y")
        val stripped = complete.copy(relations = JsonObject(emptyMap()))
        // Pass two ran: stored = baseline = the complete document.
        assertEquals(EntitySourceSyncStatus.IN_SYNC, linked(local = complete, baseline = complete, remote = complete))
        // Pass two failed (an ERROR row): stored and baseline are both the stripped document, so the file reads as a remote change
        // that restores the withheld reference - the way the missing piece gets repaired.
        assertEquals(EntitySourceSyncStatus.REMOTE_CHANGED, linked(local = stripped, baseline = stripped, remote = complete))
    }

    @Test
    fun `a rename cascade reads as a local change of the referrer - no special rule`() {
        // `child` pointed at `parent`; `parent` was renamed to `boss` in Toadie and the cascade rewrote child's stored relation.
        val before = req("child", peer = "parent")
        val cascaded = req("child", peer = "boss")
        // The file still says what the baseline says: Toadie holds the change, nothing is asked.
        assertEquals(EntitySourceSyncStatus.LOCAL_CHANGED, linked(local = cascaded, baseline = before, remote = before))
        // The file moved the field somewhere else too: a conflict the user decides.
        assertEquals(EntitySourceSyncStatus.CONFLICT, linked(local = cascaded, baseline = before, remote = req("child", peer = "other")))
        // The file made the same rename: both agree.
        assertEquals(EntitySourceSyncStatus.CONVERGED, linked(local = cascaded, baseline = before, remote = cascaded))

        // And the renamed entity itself: the file's `parent` document matches nothing, so it is NEW, and `boss` is MISSING.
        val renamed = stored(1u, req("boss"), baseline = req("parent"))
        val plan = plan(listOf(doc(req("parent"))), listOf(renamed))
        assertEquals(listOf(EntitySourceSyncStatus.NEW, EntitySourceSyncStatus.MISSING), statuses(plan))
    }

    // -- the defaults each status implies ---------------------------------------------------------------------------

    @Test
    fun `defaults and choices follow the table - one row per status`() {
        val none = emptyList<EntitySourceSyncChoice>()
        val expected = mapOf(
            EntitySourceSyncStatus.AMBIGUOUS to (null to none),
            EntitySourceSyncStatus.INVALID to (null to none),
            EntitySourceSyncStatus.DUPLICATE to (null to none),
            EntitySourceSyncStatus.IN_SYNC to (null to none),
            EntitySourceSyncStatus.STALE to (null to none),
            EntitySourceSyncStatus.REMOTE_CHANGED to (
                EntitySourceSyncChoice.TAKE_REMOTE to listOf(EntitySourceSyncChoice.TAKE_REMOTE, EntitySourceSyncChoice.SKIP)
                ),
            EntitySourceSyncStatus.LOCAL_CHANGED to (
                EntitySourceSyncChoice.SKIP to listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.TAKE_REMOTE)
                ),
            EntitySourceSyncStatus.CONFLICT to (
                EntitySourceSyncChoice.DECIDE_LATER to
                    listOf(EntitySourceSyncChoice.DECIDE_LATER, EntitySourceSyncChoice.KEEP_LOCAL, EntitySourceSyncChoice.TAKE_REMOTE)
                ),
            EntitySourceSyncStatus.CONVERGED to (
                EntitySourceSyncChoice.TAKE_REMOTE to listOf(EntitySourceSyncChoice.TAKE_REMOTE, EntitySourceSyncChoice.SKIP)
                ),
            EntitySourceSyncStatus.UNTRACKED_SAME to (
                EntitySourceSyncChoice.TAKE_REMOTE to listOf(EntitySourceSyncChoice.TAKE_REMOTE, EntitySourceSyncChoice.SKIP)
                ),
            EntitySourceSyncStatus.UNTRACKED_DIFFERENT to (
                EntitySourceSyncChoice.DECIDE_LATER to
                    listOf(EntitySourceSyncChoice.DECIDE_LATER, EntitySourceSyncChoice.KEEP_LOCAL, EntitySourceSyncChoice.TAKE_REMOTE)
                ),
            EntitySourceSyncStatus.NEW to (
                EntitySourceSyncChoice.CREATE to listOf(EntitySourceSyncChoice.CREATE, EntitySourceSyncChoice.SKIP)
                ),
            EntitySourceSyncStatus.MISSING to (
                EntitySourceSyncChoice.SKIP to
                    listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.UNLINK, EntitySourceSyncChoice.DELETE)
                ),
            EntitySourceSyncStatus.NOT_YET_IN_FILE to (
                EntitySourceSyncChoice.SKIP to
                    listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.UNLINK, EntitySourceSyncChoice.DELETE)
                ),
            EntitySourceSyncStatus.UNLINKED to (
                EntitySourceSyncChoice.SKIP to listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.TAKE_REMOTE)
                ),
            EntitySourceSyncStatus.LINKED_ELSEWHERE to (
                EntitySourceSyncChoice.SKIP to listOf(EntitySourceSyncChoice.SKIP, EntitySourceSyncChoice.TAKE_REMOTE)
                ),
        )
        assertEquals(EntitySourceSyncStatus.entries.toSet(), expected.keys, "every status has a row in the table")
        expected.forEach { (status, want) ->
            assertEquals(want.first, status.defaultChoice(), "$status default")
            assertEquals(want.second, status.choices(), "$status choices")
            status.defaultChoice()?.let { assertEquals(it, status.choices().first(), "$status offers its default first") }
        }
        // A status that can write is only ever offered writing choices the apply knows; a read-only one offers nothing.
        assertTrue(EntitySourceSyncStatus.entries.filter { it.choices().isEmpty() }.all { it.defaultChoice() == null })
    }
}
