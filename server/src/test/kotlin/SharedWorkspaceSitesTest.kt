package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The source pins behind 2.49.0's shared workspace (the `EntityWriteSitesTest` idiom): the ontology revision is the generation's
 * validity key, so every write that changes what a whole-workspace read shows must bump it in its own transaction
 * (`.claude/docs/persistence.md` "A write that changes what a whole-workspace read shows bumps the ontology revision in its own
 * transaction"), and only the shared workspace keeps bytes alive on the read ledger (`.claude/docs/security.md` "A long-lived shared
 * holder is charged to the read ledger and makes way under pressure"). The `entities` table's own four sites are
 * `EntityWriteSitesTest`'s; this suite pins the bumps, the `blueprints` writes and the ledger's shared holder.
 */
class SharedWorkspaceSitesTest {

    private val root = Path.of("src/main/kotlin")

    private val tableAlias = Regex(
        """(?:typealias|val|var)\s+(\w+)\s*(?::\s*[\w.]+\s*)?=\s*(?:[\w.]*\.)?BlueprintService\.Blueprints\b""",
    )
    private val importAlias = Regex("""import\s+[\w.]*BlueprintService\.Blueprints\s+as\s+(\w+)""")
    private val tableObject = Regex("""object\s+(\w+)\s*:\s*\w*Table\(\s*"blueprints"""")
    private val rawSql = Regex("""(?i)\b(?:insert\s+into|update|delete\s+from)\s+blueprints\b""")
    private val writeVerb = """(?:insert\w*|batchInsert\w*|upsert\w*|batchUpsert\w*|replace\w*|update(?:Returning)?|delete\w*)"""

    /** Block comments opening a line (KDoc and block prose) and line comments: prose that names a call is not a call. */
    private fun withoutComments(source: String): String = source
        .replace(Regex("""(?m)^\s*/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""(?m)(?:^|\s)//.*$"""), " ")

    /** Every write against the `blueprints` table in [source], as a normalized `receiver.verb` / raw-SQL snippet. */
    private fun blueprintWrites(source: String): List<String> {
        val code = withoutComments(source).replace(Regex("""\s+"""), " ")
        val receivers = buildSet {
            add("Blueprints")
            add("BlueprintService.Blueprints")
            tableAlias.findAll(code).forEach { add(it.groupValues[1]) }
            importAlias.findAll(code).forEach { add(it.groupValues[1]) }
            tableObject.findAll(code).forEach { add(it.groupValues[1]) }
        }
        val receiver = receivers.joinToString("|") { Regex.escape(it) }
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

    private fun source(relativePath: String) = withoutComments(root.resolve(relativePath).readText())

    private fun calls(pattern: String): List<String> = kotlinSources().flatMap { path ->
        Regex(pattern).findAll(withoutComments(path.readText())).map { relative(path) }.toList()
    }

    @Test
    fun `the ontology revision is bumped at exactly seven sites`() {
        val sites = calls("""(?<!fun )\bbumpOntologyRevision\(\)""")
        assertEquals(
            listOf(
                // create, applyUpdate (update, sync and the rename cascade), delete
                "blueprints/BlueprintService.kt",
                "blueprints/BlueprintService.kt",
                "blueprints/BlueprintService.kt",
                // the HIERARCHY replace only
                "dictionaries/DictionaryService.kt",
                // create, applyUpdate (PUT, sync, bulk row, import, MCP, the rename cascade), delete
                "entities/EntityService.kt",
                "entities/EntityService.kt",
                "entities/EntityService.kt",
            ),
            sites.sorted(),
            "a new ontology write site bumps in its own transaction and is pinned here (persistence.md)",
        )
        val entities = source("entities/EntityService.kt")
        val create = entities.substringAfter("suspend fun create(").substringBefore("private suspend fun insertRow(")
        assertTrue("bumpOntologyRevision()" in create)
        assertTrue(
            "bumpOntologyRevision()" in
                entities.substringAfter("internal suspend fun applyUpdate(").substringBefore("private suspend fun cascadeRename("),
        )
        assertTrue("bumpOntologyRevision()" in entities.substringAfter("suspend fun delete(id: UInt, actingUserId: UInt)"))
        val dictionaries = source("dictionaries/DictionaryService.kt")
        assertTrue("if (dict == Dictionary.HIERARCHY) bumpOntologyRevision()" in dictionaries)
    }

    @Test
    fun `blueprints are written at exactly four sites, each reached from a function that bumps`() {
        val sites = kotlinSources().flatMap { path -> blueprintWrites(path.readText()).map { relative(path) to it } }
        assertEquals(
            listOf(
                // insertRow: the create (and every import-created row)
                "blueprints/BlueprintService.kt" to "Blueprints.insert",
                // cascadeRename: a referrer rewritten by a rename
                "blueprints/BlueprintService.kt" to "Blueprints.update",
                // delete: the soft delete
                "blueprints/BlueprintService.kt" to "Blueprints.update",
                // replaceRow: update and sync
                "blueprints/BlueprintSync.kt" to "BlueprintRows.update",
            ).sortedBy { it.first + it.second },
            sites.sortedBy { it.first + it.second },
            "a new writer of `blueprints` bumps the ontology revision in its own transaction (persistence.md)",
        )
        val service = source("blueprints/BlueprintService.kt")
        val create = service.substringAfter("suspend fun create(").substringBefore("private suspend fun insertRow(")
        assertTrue("insertRow(" in create && "bumpOntologyRevision()" in create, "insertRow is reached from create, which bumps")
        val applyUpdate = service.substringAfter("internal suspend fun applyUpdate(").substringBefore("private suspend fun cascadeRename(")
        assertTrue(
            "replaceRow(" in applyUpdate && "cascadeRename(" in applyUpdate && "bumpOntologyRevision()" in applyUpdate,
            "replaceRow and cascadeRename are reached from applyUpdate, which bumps",
        )
        val delete = service.substringAfter("suspend fun delete(id: UInt)")
        assertTrue("Blueprints.update(" in delete && "bumpOntologyRevision()" in delete, "the soft delete bumps")
        // The helpers have no other caller: their declaration and the one call above.
        val blueprintCalls = { name: String ->
            Files.walk(root.resolve("blueprints")).use { stream -> stream.filter { it.name.endsWith(".kt") }.toList() }
                .sumOf { Regex("""\b$name\s*\(""").findAll(withoutComments(it.readText())).count() }
        }
        assertEquals(2, blueprintCalls("insertRow"))
        assertEquals(2, blueprintCalls("cascadeRename"))
        assertEquals(2, blueprintCalls("replaceRow"))
    }

    @Test
    fun `only the shared workspace settles or adopts ledger bytes`() {
        val settles = calls("""\.\s*settleShared\s*\(""")
        val adopts = calls("""\.\s*adopt\s*\(""")
        assertTrue(settles.isNotEmpty(), "the shared workspace settles its build")
        assertEquals(setOf("entities/SharedWorkspace.kt"), (settles + adopts).toSet(), "no second kind of holder (security.md)")
    }
}
