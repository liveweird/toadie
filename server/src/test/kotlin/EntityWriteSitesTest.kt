package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The construction-site pin behind `.claude/docs/persistence.md` "Entity mutations and product
 * history": every write to the `entities` table happens at one of exactly FIVE sites, and each of
 * them mints its history event in the same transaction. A sixth writer fails this test until it is
 * either routed through one of the five or added here AFTER it mints its own event (and its
 * rollback regression lands in `EntityAtomicHistoryTest`). The fifth is 2.72.0's "mark as reviewed"
 * (`EntityReviewMark.kt`): it stamps two review columns, mints a REVIEWED event, and by design stores
 * no version and bumps no ontology revision. The `SsoConfigTest` source-grep idiom,
 * hardened: the scan reads each file as ONE whitespace-joined string (a write split across lines
 * is still seen), recognises every receiver that names the table — `Entities`, `EntityService.Entities`,
 * any `typealias`/`val`/import alias of it and any other Exposed object declared over `"entities"` —
 * and every write-shaped verb. [writeSites] is itself tested on synthetic sources, so the pin is
 * proven to discriminate rather than merely to pass.
 */
class EntityWriteSitesTest {

    private val root = Path.of("src/main/kotlin")

    private val tableAlias = Regex(
        """(?:typealias|val|var)\s+(\w+)\s*(?::\s*[\w.]+\s*)?=\s*(?:[\w.]*\.)?EntityService\.Entities\b""",
    )
    private val importAlias = Regex("""import\s+[\w.]*EntityService\.Entities\s+as\s+(\w+)""")
    private val tableObject = Regex("""object\s+(\w+)\s*:\s*\w*Table\(\s*"entities"""")
    private val rawSql = Regex("""(?i)\b(?:insert\s+into|update|delete\s+from)\s+entities\b""")
    // `update` is exact (+ `Returning`): a bare `update\w*` would also swallow the `updatedAt` column.
    private val writeVerb = """(?:insert\w*|batchInsert\w*|upsert\w*|batchUpsert\w*|replace\w*|update(?:Returning)?|delete\w*)"""

    /** Block comments opening a line (KDoc and `/* */` prose) and `//` comments: prose that names a call is not a call. */
    private fun withoutComments(source: String): String = source
        .replace(Regex("""(?m)^\s*/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""(?m)(?:^|\s)//.*$"""), " ")

    /** Every write against the `entities` table in [source], as a normalized `receiver.verb` / raw-SQL snippet. */
    private fun writeSites(source: String): List<String> {
        val code = withoutComments(source).replace(Regex("""\s+"""), " ")
        val receivers = buildSet {
            add("Entities")
            add("EntityService.Entities")
            tableAlias.findAll(code).forEach { add(it.groupValues[1]) }
            importAlias.findAll(code).forEach { add(it.groupValues[1]) }
            tableObject.findAll(code).forEach { add(it.groupValues[1]) }
        }
        val receiver = receivers.joinToString("|") { Regex.escape(it) }
        // `Receiver.verb(...)` — also a function taking the table first (`insertRows(Entities, …)`).
        val member = Regex("""(?<![\w.])($receiver)\s*\.\s*($writeVerb)\b""")
        val argument = Regex("""\b($writeVerb)\s*\(\s*($receiver)\b""")
        return buildList {
            member.findAll(code).forEach { add("${it.groupValues[1]}.${it.groupValues[2]}") }
            argument.findAll(code).forEach { add("${it.groupValues[1]}(${it.groupValues[2]}") }
            rawSql.findAll(code).forEach { add(it.value.lowercase()) }
        }
    }

    private fun kotlinSources(): List<Path> = Files.walk(root).use { stream -> stream.filter { it.name.endsWith(".kt") }.toList() }

    private fun relative(path: Path) = root.relativize(path).invariantSeparatorsPathString

    @Test
    fun `the entities table is written at exactly five sites`() {
        val sites = kotlinSources().flatMap { path -> writeSites(path.readText()).map { relative(path) to it } }
        assertEquals(
            listOf(
                // insertRow: the create (and every import-created row)
                "entities/EntityService.kt" to "Entities.insert",
                // cascadeRename: a referrer rewritten by a rename
                "entities/EntityService.kt" to "Entities.update",
                // delete: the soft delete
                "entities/EntityService.kt" to "Entities.update",
                // replaceRow: update / sync / import replace / pass two
                "entities/EntitySync.kt" to "EntityRows.update",
                // markReviewed (2.72.0): the review stamp alone
                "entities/EntityReviewMark.kt" to "ReviewMarkRows.update",
            ).sortedBy { it.first + it.second },
            sites.sortedBy { it.first + it.second },
            "a new writer of `entities` must mint a history event in its own transaction (persistence.md)",
        )
    }

    @Test
    fun `the replace write is reached from applyUpdate only`() {
        val callers = Files.walk(root.resolve("entities")).use { stream ->
            stream.filter { it.name.endsWith(".kt") }.toList()
        }.flatMap { path ->
            Regex("""\breplaceRow\s*\(""").findAll(withoutComments(path.readText())).map { relative(path) }.toList()
        }
        // The declaration (EntitySync.kt) and the ONE call, inside EntityService.applyUpdate — which mints the event right after it.
        assertEquals(listOf("entities/EntityService.kt", "entities/EntitySync.kt"), callers.sorted())
        val service = root.resolve("entities/EntityService.kt").readText()
        val applyUpdate = service.substringAfter("internal suspend fun applyUpdate(").substringBefore("private suspend fun cascadeRename(")
        assertTrue("replaceRow(" in applyUpdate && "replaceEvent(" in applyUpdate, "the one replaceRow call mints through replaceEvent")
    }

    @Test
    fun `each write site mints its history event in the write transaction`() {
        val service = root.resolve("entities/EntityService.kt").readText()
        // create, the replace (through replaceEvent), the cascade rewrite and the soft delete: one record call each.
        assertEquals(4, Regex("""eventService\.recordInTransaction\(""").findAll(service).count())
        assertTrue(service.contains("entityCreationEvent("), "insert mints CREATED")
        assertTrue(service.contains("replaceEvent("), "the replace mints UPDATED/SYNCED")
        assertTrue(service.contains("cascadeEvent("), "the cascade rewrite mints one UPDATED per referrer")
        assertTrue(service.contains("entityDeletionEvent()"), "delete mints DELETED")
    }

    @Test
    fun `the review mark mints exactly one event, stores no version and bumps no revision`() {
        val mark = withoutComments(root.resolve("entities/EntityReviewMark.kt").readText())
        assertEquals(1, Regex("""eventService\.recordInTransaction\(""").findAll(mark).count(), "one REVIEWED event per mark")
        assertTrue("EntityEventType.REVIEWED" in mark)
        assertFalse("versionService" in mark || "versionChangedFields" in mark, "a mark changes nothing a version holds")
        assertFalse("bumpOntologyRevision" in mark, "no cached read consults the review columns (persistence.md \"V65\")")
        // The update names the two review columns and nothing else.
        val update = mark.substringAfter("ReviewMarkRows.update(").substringBefore("val params")
        assertTrue("lastReviewedAt" in update && "lastReviewedBy" in update)
        assertFalse("updatedAt" in update || "document" in update || "lastSyncedAt" in update || "sourceUrl" in update, update)
    }

    @Test
    fun `no cached or shared read and no graph mapping names the review columns`() {
        // The ontology revision keys every cached whole-workspace read; the review columns change without a bump, so a cached read that
        // carried them could go stale. They stay on the entity DTO (list/read) and the review overlay only.
        val files = listOf(
            "entities/SharedWorkspace.kt", "entities/EntityWorkspaceRead.kt", "entities/EntityGraph.kt", "entities/EntityGraphRead.kt",
            "entities/EntitySharedRead.kt", "entities/EntityScopeRead.kt", "entities/EntityMergeRead.kt", "entities/EntityExportRead.kt",
            "entities/EntityErrors.kt", "entities/EntityErrorFindings.kt",
        )
        for (file in files) {
            val code = withoutComments(root.resolve(file).readText())
            assertFalse(
                Regex("""(?i)last_?reviewed|reviewerAlias|ReviewScope|reviewStatus""").containsMatchIn(code),
                "$file must not read the review columns: a mark bumps no revision, so a cached read of them would go stale",
            )
        }
    }

    @Test
    fun `the graph and Errors filter reads review status from the database through the route's own scope, never from a generation`() {
        // 2.73.0: the generation, its rows and the graph mapping hold no review data at all (a mark bumps no revision), so not even the
        // word `review` appears in their code; the filter reaches the reads only as `EntityGraphFilter.review`, read by the SQL predicate.
        for (file in listOf("entities/SharedWorkspace.kt", "entities/EntityWorkspaceRead.kt", "entities/EntityGraph.kt")) {
            val code = withoutComments(root.resolve(file).readText())
            assertFalse(Regex("""(?i)review""").containsMatchIn(code), "$file holds no review data: a mark bumps no revision")
        }
        // The shared read asks the database for the matching ids (`sharedMatches`), whatever the cached generation holds.
        val shared = withoutComments(root.resolve("entities/EntitySharedRead.kt").readText())
        val noMatchRead = "filter.q == null && filter.team == null && filter.review == null"
        assertTrue(noMatchRead in shared, "a review filter is read from the database like `q` and `team`")
        // The kept unfiltered body is only the unfiltered graph: a review filter is a filter.
        val graphRead = withoutComments(root.resolve("entities/EntityGraphRead.kt").readText())
        assertTrue("query == null && review == null" in graphRead, "a review-filtered graph never serves or fills the kept body")
        // The scope is attached by the graph and Errors routes only: the shared filter parser and the conversion export never read it.
        val routes = withoutComments(root.resolve("entities/EntityRoutes.kt").readText())
        assertEquals(2, Regex("""copy\(review = call\.reviewScope\(""").findAll(routes).count(), "the graph route and the Errors route")
        val parser = routes.substringAfter("fun ApplicationCall.entityGraphFilter(").substringBefore("fun requireIdentifierFilterLength(")
        assertFalse("review" in parser, "the shared parser (the conversion export reads it too) never parses reviewStatus")
        for (file in listOf("conversion/ConversionMappingRoutes.kt", "entities/EntityExportRead.kt")) {
            assertFalse(
                Regex("""reviewScope|reviewStatus|\.review\b""").containsMatchIn(withoutComments(root.resolve(file).readText())),
                "$file never filters by review status",
            )
        }
    }

    @Test
    fun `every site that mints a history event also stores a version, and the delete purges them`() {
        val service = withoutComments(root.resolve("entities/EntityService.kt").readText())
        val eventSites = Regex("""eventService\.recordInTransaction\(""").findAll(service).count()
        val versionSites = Regex("""versionService\.recordInTransaction\(""").findAll(service).count()
        // create, the replace and the cascade rewrite store a version; the soft delete mints DELETED and purges instead.
        assertEquals(eventSites - 1, versionSites,
            "each event site but the delete has a version site (2.70.0, persistence.md \"Entity versions\")")
        assertEquals(1, Regex("""versionService\.purgeInTransaction\(""").findAll(service).count())
        val delete = service.substringAfter("suspend fun delete(").substringBefore("private suspend fun findReferrers(")
        assertTrue("versionService.purgeInTransaction(" in delete && "versionService.recordInTransaction(" !in delete,
            "the delete purges, never records")
        val create = service.substringAfter("internal suspend fun storeCreated(").substringBefore("private suspend fun insertRow(")
        assertTrue("versionService.recordInTransaction(" in create, "the create stores its first version")
        val applyUpdate = service.substringAfter("private suspend fun recordReplaceHistory(")
            .substringBefore("private suspend fun cascadeRename(")
        assertTrue("versionChangedFields(" in applyUpdate && "versionService.recordInTransaction(" in applyUpdate,
            "the replace stores its version when a field changed")
        val cascade = service.substringAfter("private suspend fun cascadeRename(").substringBefore("private fun referrerBlueprintIds(")
        assertTrue("versionChangedFields(" in cascade && "versionService.recordInTransaction(" in cascade,
            "each rewritten referrer stores a CASCADE version")
    }

    @Test
    fun `entity_versions is written only by its own service`() {
        val rawSql = Regex("""(?i)\b(?:insert\s+into|update|delete\s+from)\s+entity_versions\b""")
        val dsl = Regex("""\bEntityVersions\s*\.\s*(?:insert\w*|batchInsert\w*|upsert\w*|replace\w*|update\w*|delete\w*)""")
        val recorder = Regex("""\bversionService\s*\.\s*(?:recordInTransaction|purgeInTransaction)\(""")
        val offenders = kotlinSources().flatMap { path ->
            val code = withoutComments(path.readText()).replace(Regex("""\s+"""), " ")
            val writes = rawSql.findAll(code).count() + dsl.findAll(code).count()
            val calls = recorder.findAll(code).count()
            val name = relative(path)
            buildList {
                if (writes > 0 && name != "entities/EntityVersionService.kt") add("$name writes entity_versions")
                if (calls > 0 && name != "entities/EntityService.kt") add("$name calls the recorder")
            }
        }
        assertEquals(emptyList(), offenders,
            "a version is recorded by EntityService's four sites only; the table is written by EntityVersionService only")
        val service = root.resolve("entities/EntityVersionService.kt").readText()
        assertTrue(rawSql.containsMatchIn(service) && dsl.containsMatchIn(service), "the scanner sees the service's own writes")
    }

    // ---- the scanner itself: it must SEE the evasions, and ignore prose ----------------------------------------------------

    @Test
    fun `the scanner sees a write split across lines, behind an alias and through other receivers`() {
        assertEquals(listOf("Entities.update"), writeSites("Entities\n    .update({ x }) { }"))
        assertEquals(listOf("EntityService.Entities.insertAndGetId"), writeSites("EntityService.Entities . insertAndGetId { }"))
        assertEquals(listOf("Rows.deleteWhere"), writeSites("private typealias Rows = EntityService.Entities\nRows.deleteWhere { x }"))
        assertEquals(listOf("Alias.upsert"), writeSites("import ch.nokillswit.entities.EntityService.Entities as Alias\nAlias.upsert { }"))
        assertEquals(listOf("Mirror.update"), writeSites("val Mirror = EntityService.Entities\nMirror.update { }"))
        assertEquals(
            listOf("ReadEntities.insertReturning"),
            writeSites("object ReadEntities : UIntIdTable(\"entities\") { }\nReadEntities.insertReturning { }"),
        )
        assertEquals(listOf("Entities.insertRowsIgnoringConflicts"), writeSites("Entities.insertRowsIgnoringConflicts(rows) { }"))
        assertEquals(listOf("batchInsert(Entities"), writeSites("batchInsert(Entities, rows)"))
        assertEquals(listOf("update entities"), writeSites("""val sql = "UPDATE   entities SET x = 1""""))
    }

    @Test
    fun `the scanner ignores reads, comments, other tables and look-alike names`() {
        assertEquals(
            emptyList(),
            writeSites(
                "Entities.selectAll().where { active() }\nEntities.select(Entities.id, Entities.updatedAt).count()\nit[Entities.updatedAt]",
            ),
        )
        val prose = "/**\n * Entities.update is the write\n */\n// Entities.insert { } elsewhere\nval x = 1 // Entities.delete"
        assertEquals(emptyList(), writeSites(prose))
        assertEquals(emptyList(), writeSites("ReadEntities.update { }\nBlueprints.update { }\nMyEntities.insert { }"))
        assertEquals(emptyList(), writeSites("val Other = Something.Else\nOther.update { }"))
    }
}
