package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.conformance.ConformanceReconciler
import ch.nokillswit.conformance.CycleResult
import ch.nokillswit.conformance.MAX_REPOSITORY_LENGTH
import ch.nokillswit.conformance.normalizeRepository
import ch.nokillswit.conformance.refreshRepositoryIndex
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The repository index (`conformance/ConformanceRepository.kt`, V54): the pure normaliser as a table, then the refresh over the shared
 * container. The index is global, so every test mints unique addresses and asserts only its own entities' rows.
 */
class ConformanceRepositoryTest {
    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    // -- The normaliser (pure) ----------------------------------------------------------------------

    @Test
    fun `the normaliser lowercases scheme and host, drops credentials and strips the trailing slash and every trailing dot-git`() {
        val cases = listOf(
            "https://github.com/acme/app" to "https://github.com/acme/app",
            "  https://github.com/acme/app \n" to "https://github.com/acme/app",
            "HTTPS://GitHub.COM/Acme/App" to "https://github.com/Acme/App",
            "Git://Host/x" to "git://host/x",
            "https://github.com/acme/app.git" to "https://github.com/acme/app",
            "https://github.com/acme/app/" to "https://github.com/acme/app",
            "https://github.com/acme/app.git/" to "https://github.com/acme/app",
            "https://github.com/acme/app.git.git" to "https://github.com/acme/app",
            "https://github.com/acme/app.git/.git" to "https://github.com/acme/app",
            "https://github.com/acme/app.git/.git/" to "https://github.com/acme/app",
            "https://github.com/acme/app//" to "https://github.com/acme/app",
            "https://github.com" to "https://github.com",
            "https://github.com/" to "https://github.com",
            "https://user:secret@github.com/acme/app" to "https://github.com/acme/app",
            "https://token@GitHub.com:8443/acme/app.git" to "https://github.com:8443/acme/app",
            "https://a:b@c@host/x" to "https://host/x",
            // The query and the fragment are dropped from the indexed and served form (a token placed there must not be stored).
            "https://h/x?ref=1" to "https://h/x",
            "https://h/x#frag" to "https://h/x",
            "https://h/x.git?a=b#c" to "https://h/x",
            "https://h/?a=b" to "https://h",
            "https://[::1]:8080/Repo" to "https://[::1]:8080/Repo",
            // An `@` after the authority is a path or query character when the authority is a plain host: kept as written.
            "https://github.com/@scope/pkg" to "https://github.com/@scope/pkg",
            "https://H:80/x?mail=a@b" to "https://h:80/x",
            // Not a URL and no scp shape: compared as an opaque string, only trimmed and cleaned.
            "  acme/app  " to "acme/app",
            "acme/App" to "acme/App",
        )
        cases.forEach { (raw, expected) -> assertEquals(expected, normalizeRepository(raw), "normalizeRepository(\"$raw\")") }
    }

    @Test
    fun `an opaque value with a colon before its at sign reads as user and password and is refused, the ssh form is folded to https`() {
        listOf("ci:pw@acme", "user:secret@host/x", "a:b@c:d", ":@x").forEach { assertNull(normalizeRepository(it), it) }
        assertEquals("https://github.com/acme/app", normalizeRepository("git@github.com:acme/app.git"))
        assertEquals("acme/app@v1:x", normalizeRepository("acme/app@v1:x"))
    }

    @Test
    fun `only printable ASCII without whitespace or a leading dash is matchable, a control character is refused`() {
        listOf(
            "https://h/\u0000x", "https://h/a\u0007b", "acme/a\u0000", "https://h/a b", "acme/a\tb", "https://h/a\nb", "a\u007Fb",
            "https://h/caf\u00e9", "https://h\u2028/x", "https://h/\u202Ex", "-acme/app", "--upload-pack=x", " -x", "-https://h/x",
        ).forEach { assertNull(normalizeRepository(it), it.replace(Regex("\\p{Cntrl}"), "?")) }
        // A dash inside is fine, and so is a leading dash after a scheme (a host is not an option).
        assertEquals("acme/a-b", normalizeRepository("acme/a-b"))
        assertEquals("https://h/-x", normalizeRepository("https://h/-x"))
    }

    @Test
    fun `a blank value, a bare separator and a value over 500 characters are not matchable`() {
        listOf("", "   ", "\n", "/", "//", ".git", "/.git/", "https://", "https:///x", "file:///").forEach {
            assertNull(normalizeRepository(it), "normalizeRepository(\"$it\")")
        }
        val atTheBound = "https://h/" + "a".repeat(MAX_REPOSITORY_LENGTH - "https://h/".length)
        assertEquals(MAX_REPOSITORY_LENGTH, atTheBound.length)
        assertEquals(atTheBound, normalizeRepository(atTheBound))
        assertNull(normalizeRepository(atTheBound + "a"))
        // The bound is on the value as written: padding that a trim would remove still makes it too long.
        assertNull(normalizeRepository(" $atTheBound "))
    }

    @Test
    fun `a credential that the authority cannot be read around is refused, never stored`() {
        listOf(
            "https://ci:pa/ss@github.com/acme/app", // a `/` in the userinfo
            "https://ci:p#ss@github.com/x", // a `#`
            "https://ci:p?ss@github.com/x", // a `?`
            "https://tok@", // an empty host after the userinfo
            "https://tok@/x",
            "https://user:secret@", // ditto, with a password
            "https://us er/x@host", // not a plain host before the path's `@`
            "ci:pw@host://x", // a non-URL holding `://`
            "x https://ci:pw@host/y", // ditto
        ).forEach { assertNull(normalizeRepository(it), "normalizeRepository(\"$it\")") }
    }

    @Test
    fun `no normalised value has an at sign in its authority`() {
        val inputs = listOf(
            "https://a@b@c/x", "https://a:b@c.com:8080/x@y", "HTTP://U@H/p@q", "https://u@h", "https://u:p@[::1]:80/x",
            "https://h/@x", "https://h:99/a@b?c=d@e#f@g", "https://ci:pa/ss@h/x", "https://t@", "https://@h/x",
        )
        inputs.mapNotNull { normalizeRepository(it) }.forEach { value ->
            val rest = value.substringAfter("://")
            val authority = rest.substring(0, rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it })
            assertTrue('@' !in authority, "$value leaks an authority with an at sign")
        }
        assertEquals("https://h/x", normalizeRepository("https://@h/x"))
    }

    @Test
    fun `a value whose lowercase form is longer than 500 characters is not matchable`() {
        // U+0130 lowercases to two characters, so a 250-character host written within the bound doubles past it.
        val written = "https://" + "İ".repeat(MAX_REPOSITORY_LENGTH / 2) + "/x"
        assertTrue(written.length <= MAX_REPOSITORY_LENGTH)
        assertNull(normalizeRepository(written))
    }

    // -- One canonical address (2.45.0) -------------------------------------------------------------

    /** Every spelling of the three clone forms and what each folds to: `https://host/path`, lower-cased scheme and host. */
    private val canonicalVectors = listOf(
        // https stays; http folds to https with its port kept.
        "https://github.com/acme/app" to "https://github.com/acme/app",
        "http://GitHub.com/acme/app.git" to "https://github.com/acme/app",
        "HTTP://github.com:8080/acme/app/" to "https://github.com:8080/acme/app",
        "http://user:pw@github.com/acme/app?x=1#y" to "https://github.com/acme/app",
        // ssh:// drops the user and a numeric port.
        "ssh://git@github.com/acme/app.git" to "https://github.com/acme/app",
        "ssh://git@GitHub.com:22/acme/app.git" to "https://github.com/acme/app",
        "SSH://github.com:2222/acme/app" to "https://github.com/acme/app",
        "ssh://github.com/acme/app" to "https://github.com/acme/app",
        "ssh://git@[::1]:22/acme/App" to "https://[::1]/acme/App",
        "ssh://git@host.example:/acme/app" to "https://host.example/acme/app",
        // A non-numeric "port" in an ssh URL is the scp path (case kept), and the rest of the path follows.
        "ssh://git@github.com:acme/app" to "https://github.com/acme/app",
        "ssh://git@GitHub.com:Acme/App.git" to "https://github.com/Acme/App",
        "ssh://git@github.com:acme/sub/app.git/" to "https://github.com/acme/sub/app",
        // The scp form: user dropped, host lower-cased, a leading `/` of the path stripped, `?` and `#` cut like a URL's.
        "git@github.com:acme/app.git" to "https://github.com/acme/app",
        "git@GitHub.COM:Acme/App" to "https://github.com/Acme/App",
        "github.com:acme/app" to "https://github.com/acme/app",
        "git@github.com:/acme/app" to "https://github.com/acme/app",
        "git@github.com:acme/app/" to "https://github.com/acme/app",
        "  git@github.com:acme/app.git  " to "https://github.com/acme/app",
        "git@github.com:acme/app?ref=1#frag" to "https://github.com/acme/app",
        "a@b@host:acme/app" to "https://host/acme/app",
        "git@[::1]:acme/app" to "https://[::1]/acme/app",
        "git@github.com:acme/@scope/pkg" to "https://github.com/acme/@scope/pkg",
        // `host:2222/x` is the path `2222/x`, never a port.
        "git@host.example:2222/x" to "https://host.example/2222/x",
        "host.example:2222/x" to "https://host.example/2222/x",
    )

    @Test
    fun `the clone forms of one repository fold to one canonical https address`() {
        canonicalVectors.forEach { (raw, expected) -> assertEquals(expected, normalizeRepository(raw), "normalizeRepository(\"$raw\")") }
        val forms = listOf(
            "https://github.com/acme/app", "https://GitHub.com/acme/app.git/", "http://github.com/acme/app",
            "ssh://git@github.com/acme/app.git",
            "ssh://git@github.com:22/acme/app", "ssh://git@github.com:acme/app", "git@github.com:acme/app.git", "github.com:acme/app",
        )
        assertEquals(setOf("https://github.com/acme/app"), forms.map { normalizeRepository(it) }.toSet())
    }

    @Test
    fun `values that are not an scp form or a clone URL keep their opaque form`() {
        listOf(
            "host:" to "host:", "host:/" to "host:", "acme/app" to "acme/app", "no-colon" to "no-colon",
            "a\$b:c" to "a\$b:c", "acme/app:x" to "acme/app:x", "[::1" to "[::1", "git@" to "git@",
        ).forEach { (raw, expected) -> assertEquals(expected, normalizeRepository(raw), "normalizeRepository(\"$raw\")") }
        // A refused credential shape stays refused, and so does an ssh URL without a host.
        // `host:///` holds `://`, so it is refused with the credential shapes.
        listOf("ci:pw@host:acme/app", "host:///", "ssh://git@", "ssh://:22/x", "ssh://git@:acme/x", "ssh:///x")
            .forEach { assertNull(normalizeRepository(it), it) }
    }

    /** Values that normalised before 2.45.0 (the table above, the refusal tests): none may turn unmatchable. */
    private val priorValues = listOf(
        "https://github.com/acme/app", "HTTPS://GitHub.COM/Acme/App", "Git://Host/x", "https://token@GitHub.com:8443/acme/app.git",
        "https://h/x?ref=1", "https://[::1]:8080/Repo", "https://github.com/@scope/pkg", "git@github.com:acme/app.git", "  acme/app  ",
        "acme/App", "acme/app@v1:x", "acme/a-b", "https://h/-x", "ssh://git@host/x", "ssh://host:22/x", "http://host/x", "host:path",
        "a\$b:c", "git@h:",
    )

    /** Values that stress the tail and the opaque form: repeated `.git`, an `@` or a `?` in a value that is not a URL. */
    private val stressValues = listOf(
        "x.git.git", "x.git/.git", "x.git/.git/", "x.git//.git.git/", "host.git:.git", "git@host.git:.git", "https://host.git/.git",
        "https://h/x.git.git/", "ssh://git@h/x.git/.git", "git@github.com:acme/app.git/.git", "a@b", "a@b?c", "a?b", "a?b@c", "acme/app@v1",
        "acme/app?ref=a@b", "x@y.git", "x?.git", "?", "@", ".git.git", "/.git/.git/", "host:.git", "host:/.git/",
    )

    @Test
    fun `normalising is idempotent over every vector, loses no value that normalised before and keeps equal values equal`() {
        val all = canonicalVectors.map { it.first } + priorValues + stressValues
        all.forEach { raw ->
            val once = normalizeRepository(raw)
            if (once != null) assertEquals(once, normalizeRepository(once), "idempotence of \"$raw\"")
        }
        // The same over the whole first column of the other tables, each as written and once normalised again.
        listOf("x.git.git" to "x", "x.git/.git" to "x", "host.git:.git" to "https://host").forEach { (raw, expected) ->
            assertEquals(expected, normalizeRepository(raw), "normalizeRepository(\"$raw\")")
        }
        // An opaque value holding an at sign or a question mark is compared as written (only trimmed and cleaned), and it is stable.
        assertEquals("a@b", normalizeRepository("a@b"))
        assertEquals("a@b?c", normalizeRepository("a@b?c"))
        assertEquals("a?b@c", normalizeRepository("a?b@c"))
        // Nothing that normalised under the pre-2.45.0 rules becomes null: the prior forms were opaque or https; the rewrite only folds.
        priorValues.forEach { assertTrue(normalizeRepository(it) != null, "\"$it\" is still matchable") }
        // Values equal before stay equal: the trim, the case of scheme and host, the `.git` and `/` tail and the dropped userinfo.
        listOf(
            listOf("https://github.com/a/b", " https://GITHUB.com/a/b.git/ ", "https://u:p@github.com/a/b?x#y"),
            listOf("acme/app", "  acme/app/", "acme/app.git"),
            listOf("Git://Host/x", "git://host/x/"),
        ).forEach { group -> assertEquals(1, group.map { normalizeRepository(it) }.toSet().size, "$group") }
    }

    @Test
    fun `an scp value within eight characters of the 500 limit is the one input that can become unmatchable`() {
        val path = "a".repeat(MAX_REPOSITORY_LENGTH - "h:".length)
        val raw = "h:$path"
        assertEquals(MAX_REPOSITORY_LENGTH, raw.length)
        assertNull(normalizeRepository(raw), "the rewrite adds `https://` and `/`, so a value that fills the bound no longer fits")
        val fits = "h:" + "a".repeat(MAX_REPOSITORY_LENGTH - "https://h/".length)
        assertEquals("https://h/" + "a".repeat(MAX_REPOSITORY_LENGTH - "https://h/".length), normalizeRepository(fits))
    }

    // -- The refresh --------------------------------------------------------------------------------

    private fun blueprint(id: String, repositoryType: String? = "string", property: String = "repository") = BlueprintRequest(
        identifier = id,
        title = "T",
        schema = BlueprintSchema(
            properties = buildMap {
                put("tier", PropertyDefinition(type = "string"))
                if (repositoryType != null) put(property, PropertyDefinition(type = repositoryType))
            },
        ),
        ownership = OwnershipDefinition(type = "Direct"),
    )

    private fun entity(bp: String, id: String, repository: JsonElement?, property: String = "repository") = EntityRequest(
        blueprint = bp,
        identifier = id,
        title = "Title $id",
        properties = buildJsonObject {
            put("tier", JsonPrimitive("x"))
            if (repository != null) put(property, repository)
        },
    )

    private suspend fun HttpClient.createBlueprint(request: BlueprintRequest) =
        assertEquals(HttpStatusCode.Created, postJson("/api/v1/blueprints", request).status)

    private suspend fun HttpClient.update(id: UInt, request: EntityRequest) =
        assertEquals(HttpStatusCode.NoContent, putJson("/api/v1/entities/$id", request).status)

    private suspend fun HttpClient.create(request: EntityRequest): UInt =
        postJson("/api/v1/entities", request).also { assertEquals(HttpStatusCode.Created, it.status) }.body<EntityResponse>().id

    private suspend fun refresh(property: String = "repository") =
        refreshRepositoryIndex(sharedDatabaseForTests(), TestEntities.service, property)

    @Test
    fun `the refresh indexes the normalised value of an entity whose blueprint declares the string property, and only those`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-repo", UserRole.ADMIN)
            val declaring = unique("bp-cf-repo")
            val numeric = unique("bp-cf-repon")
            val undeclared = unique("bp-cf-repou")
            val names = List(7) { unique("ent-cf-repo$it") }
            val tag = unique("acme")
            try {
                admin.createBlueprint(blueprint(declaring))
                admin.createBlueprint(blueprint(numeric, repositoryType = "number"))
                admin.createBlueprint(blueprint(undeclared, repositoryType = null))
                val plain = admin.create(entity(declaring, names[0], JsonPrimitive("https://GitHub.com/$tag/plain.git/")))
                val credentials = admin.create(entity(declaring, names[1], JsonPrimitive("https://ci:s3cret@github.com/$tag/creds")))
                val absent = admin.create(entity(declaring, names[2], null))
                val blank = admin.create(entity(declaring, names[3], JsonPrimitive("   ")))
                val longValue = "https://h/$tag/" + "a".repeat(MAX_REPOSITORY_LENGTH)
                val tooLong = admin.create(entity(declaring, names[4], JsonPrimitive(longValue)))
                val notString = admin.create(entity(numeric, names[5], JsonPrimitive(42)))
                val noProperty = admin.create(entity(undeclared, names[6], null))
                val all = listOf(plain, credentials, absent, blank, tooLong, notString, noProperty)

                refresh()
                assertEquals(
                    mapOf(plain to "https://github.com/$tag/plain", credentials to "https://github.com/$tag/creds"),
                    TestConformance.repositories(all),
                    "an absent, blank, over-long, non-string or undeclared value is not indexed, and no credential is stored",
                )

                // A second refresh over unchanged data changes nothing.
                refresh()
                assertEquals(2, TestConformance.repositories(all).size)

                // A changed value is replaced, a new one inserted, a removed value and a soft-deleted entity deleted.
                admin.update(plain, entity(declaring, names[0], JsonPrimitive("https://github.com/$tag/renamed")))
                admin.update(absent, entity(declaring, names[2], JsonPrimitive("git@GitHub.com:$tag/new.git")))
                admin.update(tooLong, entity(declaring, names[4], JsonPrimitive("https://github.com/$tag/short")))
                TestEntities.remove(names[1])
                refresh()
                assertEquals(
                    mapOf(
                        plain to "https://github.com/$tag/renamed",
                        absent to "https://github.com/$tag/new",
                        tooLong to "https://github.com/$tag/short",
                    ),
                    TestConformance.repositories(all),
                )

                // Clearing the property removes the row.
                admin.update(plain, entity(declaring, names[0], null))
                refresh()
                assertEquals(setOf(absent, tooLong), TestConformance.repositories(all).keys)

                // A property the configuration names that no blueprint declares indexes nothing for these entities.
                refresh("not_declared_anywhere")
                assertEquals(emptyMap(), TestConformance.repositories(all))
            } finally {
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(declaring, numeric, undeclared)
            }
        }

    private suspend fun setDocument(entityId: UInt, document: String) {
        suspendTransaction(sharedDatabaseForTests()) {
            TransactionManager.current().exec("UPDATE entities SET document = '$document' WHERE id = $entityId")
        }
    }

    @Test
    fun `a document jsonb cannot cast, or a value that is not a string, is not indexed and breaks neither the refresh nor the cycle`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = seededClient("cf-repocast", UserRole.ADMIN)
            val by = TestUsers.seed(uniqueEmail("cf-repocast-by"), "pw")
            val bp = unique("bp-cf-rcast")
            val names = List(7) { unique("ent-cf-rcast$it") }
            val key = uniqueRuleKey()
            val tag = unique("acme")
            try {
                admin.createBlueprint(blueprint(bp))
                val ids = names.mapIndexed { i, n -> admin.create(entity(bp, n, JsonPrimitive("https://github.com/$tag/e$i"))) }
                val good = ids[0]
                // Entity property values are not control-character sanitised: a stored NUL escape makes jsonb refuse the whole document.
                setDocument(ids[1], """{"properties":{"repository":"https://h/$tag/a\u0000b"},"relations":{}}""")
                // A stale entity (the blueprint's property type changed after it was written) holds a non-string value.
                setDocument(ids[2], """{"properties":{"repository":42},"relations":{}}""")
                setDocument(ids[3], """{"properties":{"repository":{"a":1}},"relations":{}}""")
                setDocument(ids[4], """{"properties":{"repository":["https://h/$tag/x"]},"relations":{}}""")
                setDocument(ids[5], """{"properties":{"repository":null},"relations":{}}""")
                // A literal backslash followed by u0000 is escaped as two backslashes; the guard may refuse it too (not indexed).
                setDocument(ids[6], """{"properties":{"repository":"https://h/$tag/c\\u0000"},"relations":{}}""")

                refresh()
                assertEquals(mapOf(good to "https://github.com/$tag/e0"), TestConformance.repositories(ids))

                TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)
                val reconciler = ConformanceReconciler(sharedDatabaseForTests(), TestEntities.service, 5000)
                assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(key)), "one uncastable entity does not fail the cycle")
                assertEquals(setOf(good), TestConformance.repositories(ids).keys)
            } finally {
                TestConformance.purge(key)
                TestEntities.remove(*names.toTypedArray())
                TestBlueprints.remove(bp)
            }
        }

    @Test
    fun `a cycle with no ACTIVE rule leaves the index untouched`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-repoidle", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cf-repoidle-by"), "pw")
        val bp = unique("bp-cf-ridle")
        val name = unique("ent-cf-ridle")
        val withdrawn = uniqueRuleKey()
        try {
            admin.createBlueprint(blueprint(bp, repositoryType = null))
            val id = admin.create(entity(bp, name, null))
            // A row the refresh would delete (the blueprint does not declare the property): only a refresh could remove it.
            TestConformance.setRepository(id, "https://h/${unique("kept")}")
            TestConformance.service().pushRule(withdrawn, conformanceRule(withdrawn, status = "WITHDRAWN", deleted = true), by)
            val reconciler = ConformanceReconciler(sharedDatabaseForTests(), TestEntities.service, 5000)
            assertEquals(CycleResult.COMPLETED, reconciler.runCycle(setOf(withdrawn, "ADR-99999999")))
            val kept = TestConformance.repositories(listOf(id)).keys
            assertEquals(setOf(id), kept, "no ACTIVE rule: nothing to reconcile, nothing refreshed")
        } finally {
            TestConformance.purge(withdrawn)
            TestEntities.remove(name)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a cycle refreshes the index, and a failing refresh still reconciles the rules and ends FAILED`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("cf-repocycle", UserRole.ADMIN)
        val by = TestUsers.seed(uniqueEmail("cf-repocycle-by"), "pw")
        val bp = unique("bp-cf-rc")
        val broken = unique("bp-cf-rcb")
        val name = unique("ent-cf-rc")
        val brokenName = unique("ent-cf-rcb")
        val secondName = unique("ent-cf-rc2")
        val key = uniqueRuleKey()
        val tag = unique("acme")
        try {
            admin.createBlueprint(blueprint(bp))
            // `bad-id` is a legal blueprint property id but not a simple JSON path segment: the projection refuses it.
            admin.createBlueprint(blueprint(broken, property = "bad-id"))
            val id = admin.create(entity(bp, name, JsonPrimitive("https://github.com/$tag/cycle.git")))
            val brokenId = admin.create(entity(broken, brokenName, JsonPrimitive("https://github.com/$tag/broken"), property = "bad-id"))
            TestConformance.service().pushRule(key, conformanceRule(key, query = "MATCH (s:`$bp`) RETURN s"), by)

            val healthy = ConformanceReconciler(sharedDatabaseForTests(), TestEntities.service, 5000)
            assertEquals(CycleResult.COMPLETED, healthy.runCycle(setOf(key)))
            assertEquals(mapOf(id to "https://github.com/$tag/cycle"), TestConformance.repositories(listOf(id, brokenId)))
            assertEquals(setOf(id), TestConformance.records(key).map { it.first }.toSet())

            // The same cycle with a property the projection refuses: the rule is still reconciled (a new member joins), the cycle FAILED.
            val second = admin.create(entity(bp, secondName, null))
            val failing = ConformanceReconciler(sharedDatabaseForTests(), TestEntities.service, 5000, repositoryProperty = "bad-id")
            assertEquals(CycleResult.FAILED, failing.runCycle(setOf(key)))
            val members = TestConformance.records(key).map { it.first }.toSet()
            assertEquals(setOf(id, second), members, "the rules reconcile despite the failed refresh")
            assertTrue(TestConformance.repositories(listOf(id)).isNotEmpty(), "a failed refresh leaves the index as it was")
        } finally {
            TestConformance.purge(key)
            TestEntities.remove(name, brokenName, secondName)
            TestBlueprints.remove(bp, broken)
        }
    }
}
