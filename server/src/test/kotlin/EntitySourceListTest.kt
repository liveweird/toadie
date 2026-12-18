package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityPageResponse
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntitySourcePageResponse
import ch.nokillswit.entities.EntitySourceResponse
import ch.nokillswit.entities.SyncEntityRequest
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.sourceLocationKey
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source locations (2.63.0): `GET /api/v1/entity-sources`, `GET /api/v1/entity-sources/{key}` and the `sourceKey` filter of
 * `GET /api/v1/entities` — grouping, counts, the oldest and newest stamps, the never-synced count, `q`, sort, paging, the
 * soft-deleted exclusion, the key shared by Kotlin and SQL (on a non-ASCII URL), the 404 and the filter's 400. Every test
 * mints a unique `esrc-<uuid8>` marker that rides every URL, so the shared suite state is never asserted absolutely.
 */
class EntitySourceListTest {

    /** Sync stamps are epoch milliseconds: waits until the clock has moved, so the next stamp is a later one. */
    private suspend fun awaitNextMillisecond() {
        val now = System.currentTimeMillis()
        while (System.currentTimeMillis() <= now) delay(1)
    }

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private suspend fun HttpClient.createBlueprint(identifier: String) =
        postJson("/api/v1/blueprints", BlueprintRequest(identifier = identifier, title = "T", schema = BlueprintSchema()))
            .body<BlueprintResponse>()

    private suspend fun HttpClient.createEntity(blueprint: String, identifier: String, sourceUrl: String?) =
        postJson(
            "/api/v1/entities",
            EntityRequest(blueprint = blueprint, identifier = identifier, title = identifier, sourceUrl = sourceUrl),
        )
            .body<EntityResponse>()

    private suspend fun HttpClient.syncEntity(entity: EntityResponse, blueprint: String) {
        val document = EntityRequest(blueprint = blueprint, identifier = entity.identifier, title = entity.title)
        val response = postJson("/api/v1/entities/${entity.id}/sync", SyncEntityRequest(document = document))
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    private suspend fun HttpClient.locations(marker: String, vararg params: Pair<String, String>): EntitySourcePageResponse =
        get("/api/v1/entity-sources") {
            parameter("q", marker)
            params.forEach { (name, value) -> parameter(name, value) }
        }.body()

    private suspend fun HttpClient.entitiesAt(key: String, vararg params: Pair<String, String>): EntityPageResponse =
        get("/api/v1/entities") {
            parameter("sourceKey", key)
            params.forEach { (name, value) -> parameter(name, value) }
        }.body()

    @Test
    fun `locations group the active entities by their address with counts, stamps and the kind of address`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-group", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        fun id(prefix: String) = unique("ent-$prefix").also { identifiers += it }
        // One address shared by three entities (two synced at different moments, one never), a non-ASCII one, a GitHub
        // file, a GitHub repository page and an address that will lose its only entity.
        val shared = "https://example.test/$marker/a.json"
        val nonAscii = "https://example.test/$marker/zrodlo/żółw.json?x=ä"
        val githubFile = "https://github.com/$marker/repo/blob/main/catalog.json"
        val githubRepo = "https://github.com/$marker-repo"
        val deleted = "https://example.test/$marker/gone.json"
        try {
            client.createBlueprint(bp)
            val first = client.createEntity(bp, id("a1"), shared)
            val second = client.createEntity(bp, id("a2"), shared)
            client.createEntity(bp, id("a3"), shared)
            client.syncEntity(first, bp)
            awaitNextMillisecond()
            client.syncEntity(second, bp)
            val onlyAscii = client.createEntity(bp, id("b1"), nonAscii)
            client.createEntity(bp, id("c1"), githubFile)
            client.createEntity(bp, id("d1"), githubRepo)
            val gone = client.createEntity(bp, id("e1"), deleted)
            client.createEntity(bp, id("f1"), null)
            assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/entities/${gone.id}").status)

            val firstStamp = client.get("/api/v1/entities/${first.id}").body<EntityResponse>().lastSyncedAt
            val secondStamp = client.get("/api/v1/entities/${second.id}").body<EntityResponse>().lastSyncedAt
            assertTrue(firstStamp > 0 && secondStamp > firstStamp, "the two syncs carry distinct stamps")

            val page = client.locations(marker)
            // Four live locations: the soft-deleted entity's address and the source-less entity add none.
            assertEquals(4L, page.total)
            val byUrl = page.items.associateBy { it.sourceUrl }
            assertEquals(setOf(shared, nonAscii, githubFile, githubRepo), byUrl.keys)

            val a = byUrl.getValue(shared)
            assertEquals(sourceLocationKey(shared), a.key)
            assertEquals(3L, a.entityCount)
            assertEquals(secondStamp, a.lastSyncedAt)
            assertEquals(firstStamp, a.oldestSyncedAt)
            assertEquals(1L, a.neverSyncedCount)
            assertEquals(SourceProvider.OTHER, a.reference.provider)
            assertFalse(a.reference.file)

            val c = byUrl.getValue(githubFile)
            assertEquals(1L, c.entityCount)
            assertEquals(0L, c.lastSyncedAt)
            assertEquals(0L, c.oldestSyncedAt)
            assertEquals(1L, c.neverSyncedCount)
            assertEquals(SourceProvider.GITHUB, c.reference.provider)
            assertTrue(c.reference.file)

            val repo = byUrl.getValue(githubRepo)
            assertEquals(SourceProvider.GITHUB, repo.reference.provider)
            assertFalse(repo.reference.file, "a repository page is not a file")

            // The key computed in Kotlin finds the location in SQL, non-ASCII included — the two hashes agree.
            val ascii = byUrl.getValue(nonAscii)
            assertEquals(sourceLocationKey(nonAscii), ascii.key)
            assertEquals(64, ascii.key.length)
            assertEquals(ascii, client.get("/api/v1/entity-sources/${ascii.key}").body<EntitySourceResponse>())
            assertEquals(a, client.get("/api/v1/entity-sources/${a.key}").body<EntitySourceResponse>())
            assertEquals(listOf(onlyAscii.id), client.entitiesAt(ascii.key).items.map { it.id })
            assertEquals(3L, client.entitiesAt(a.key).total)

            // The soft-deleted entity's address is gone; deleting a location's last entity removes the location.
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entity-sources/${sourceLocationKey(deleted)}").status)
            assertEquals(0L, client.entitiesAt(sourceLocationKey(deleted)).total)
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `q sorts and pages the locations, and the count agrees with the rows`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-page", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        try {
            client.createBlueprint(bp)
            // Location sizes 1, 2 and 3 — the entity counts give the sort a total order.
            val urls = (1..3).map { "https://example.test/$marker/f$it.json" }
            urls.forEachIndexed { index, url ->
                repeat(index + 1) { n ->
                    val identifier = unique("ent-p$index$n").also { identifiers += it }
                    client.createEntity(bp, identifier, url)
                }
            }
            val entities = client.get("/api/v1/entities") { parameter("q", "ent-p") }.body<EntityPageResponse>()
            assertTrue(entities.total >= 6)

            val all = client.locations(marker)
            assertEquals(3L, all.total)
            assertEquals(urls.toSet(), all.items.map { it.sourceUrl }.toSet())

            assertEquals(listOf(3L, 2L, 1L), client.locations(marker, "sort" to "-entityCount").items.map { it.entityCount })
            assertEquals(listOf(1L, 2L, 3L), client.locations(marker, "sort" to "entityCount").items.map { it.entityCount })
            assertEquals(
                client.locations(marker, "sort" to "sourceUrl").items.map { it.key },
                client.locations(marker, "sort" to "-sourceUrl").items.map { it.key }.reversed(),
            )

            // Paging: the page and the total come from one predicate, so the pages tile the whole set.
            val firstPage = client.locations(marker, "pageSize" to "2", "sort" to "-entityCount")
            val secondPage = client.locations(marker, "pageSize" to "2", "page" to "2", "sort" to "-entityCount")
            assertEquals(3L, firstPage.total)
            assertEquals(3L, secondPage.total)
            assertEquals(2, firstPage.items.size)
            assertEquals(1, secondPage.items.size)
            assertEquals(all.items.map { it.key }.toSet(), (firstPage.items + secondPage.items).map { it.key }.toSet())

            // q narrows by a case- and accent-insensitive substring of the address.
            assertEquals(1L, client.locations(marker.uppercase() + "/F2").total)
            assertEquals(0L, client.locations("$marker-no-such-address").total)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entity-sources") { parameter("sort", "title") }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entity-sources") { parameter("pageSize", "101") }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entity-sources") { parameter("page", "0") }.status)
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `lastSyncedAt sorts by the newest stamp in both directions, and never-synced locations tie by address`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-sort", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        // Created out of address order, so a missing tiebreak would surface the insertion order.
        fun address(name: String) = "https://example.test/$marker/$name.json"
        val older = address("z")
        val newer = address("y")
        val neverB = address("c")
        val neverA = address("b")
        try {
            client.createBlueprint(bp)
            val entities = listOf(older, newer, neverB, neverA).map { url ->
                client.createEntity(bp, unique("ent-s").also { identifiers += it }, url)
            }
            client.syncEntity(entities[0], bp)
            awaitNextMillisecond()
            client.syncEntity(entities[1], bp)

            assertEquals(
                listOf(neverA, neverB, older, newer),
                client.locations(marker, "sort" to "lastSyncedAt").items.map { it.sourceUrl },
            )
            assertEquals(
                listOf(newer, older, neverA, neverB),
                client.locations(marker, "sort" to "-lastSyncedAt").items.map { it.sourceUrl },
            )
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `an unknown or malformed key is 404, an anonymous caller 401, and every signed-in user may read`() = testApplication {
        usePostgresTestcontainer()
        val user = seededClient("esrc-authz", UserRole.USER)
        val anonymous = jsonClient()
        val zeros = "0".repeat(64)

        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entity-sources").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entity-sources/$zeros").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entity-sources/not-a-key").status)

        assertEquals(HttpStatusCode.OK, user.get("/api/v1/entity-sources").status)
        for (key in listOf(zeros, zeros.uppercase().replace('0', 'A'), "abc", "g".repeat(64), "0".repeat(65))) {
            assertEquals(HttpStatusCode.NotFound, user.get("/api/v1/entity-sources/$key").status, key)
        }
    }

    @Test
    fun `the sourceKey filter is a 400 unless it is 64 lowercase hex, blank is absent, and no match is an empty page`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-filter", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        try {
            client.createBlueprint(bp)
            val url = "https://example.test/$marker/f.json"
            val key = sourceLocationKey(url)
            val linked = unique("ent-f1").also { identifiers += it }
            val other = unique("ent-f2").also { identifiers += it }
            val plain = unique("ent-f3").also { identifiers += it }
            client.createEntity(bp, linked, url)
            client.createEntity(bp, other, "https://example.test/$marker/other.json")
            client.createEntity(bp, plain, null)

            assertEquals(listOf(linked), client.entitiesAt(key).items.map { it.identifier })
            // Combines with the other filters: the blueprint, the identifier and q narrow it further, never widen it.
            assertEquals(listOf(linked), client.entitiesAt(key, "blueprint" to bp).items.map { it.identifier })
            assertEquals(1L, client.entitiesAt(key, "identifier" to linked.uppercase()).total)
            assertEquals(0L, client.entitiesAt(key, "q" to other).total)
            assertEquals(0L, client.entitiesAt(key, "blueprint" to "no-such-blueprint").total)
            // A well-formed key nobody has, and an entity with no reference, never match.
            assertEquals(0L, client.entitiesAt("f".repeat(64)).total)

            // Blank is absent: the unfiltered page (the blueprint's three entities).
            val blank = client.get("/api/v1/entities") { parameter("blueprint", bp); parameter("sourceKey", "") }.body<EntityPageResponse>()
            assertEquals(3L, blank.total)

            for (bad in listOf("abc", key.uppercase(), key.dropLast(1), key + "0", "g".repeat(64), "$key ")) {
                assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/entities") { parameter("sourceKey", bad) }.status, bad)
            }
            val repeated: HttpResponse = client.get("/api/v1/entities?sourceKey=$key&sourceKey=$key")
            assertEquals(HttpStatusCode.BadRequest, repeated.status)
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the narrowed and the whole list read answer the sourceKey filter identically`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-narrow", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        try {
            client.createBlueprint(bp)
            val url = "https://example.test/$marker/narrow.json"
            repeat(3) { index ->
                val identifier = unique("ent-n$index").also { identifiers += it }
                client.createEntity(bp, identifier, url)
            }
            val filter = EntityFilter(blueprint = null, q = null, sourceKey = sourceLocationKey(url))
            val paging = PageRequest(1, 20, listOf(SortField("identifier", false), SortField("id", false)))
            val whole = TestEntities.tunedService(narrowReads = false)
            val narrow = TestEntities.tunedService(narrowReads = true)
            val expected = whole.list(filter, paging)
            val actual = narrow.list(filter, paging)
            assertEquals(3L, expected.total)
            assertEquals(expected.total, actual.total)
            assertEquals(expected.items.map { it.id }, actual.items.map { it.id })
            assertEquals(expected.items, actual.items)
            assertEquals(0L, narrow.narrowReads.totalAbandons, "the narrowed read never fell back to the whole path")
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a location without any active entity does not exist, and a never-reviewed one reports a null reviewedAt`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("esrc-shape", UserRole.ADMIN)
        val marker = unique("esrc")
        val bp = unique("bp-esrc")
        val identifiers = mutableListOf<String>()
        try {
            client.createBlueprint(bp)
            val url = "https://example.test/$marker/shape.json"
            val identifier = unique("ent-s").also { identifiers += it }
            val created = client.createEntity(bp, identifier, url)
            val raw = client.get("/api/v1/entity-sources/${sourceLocationKey(url)}").bodyAsText()
            // Never reviewed (V63, 2.64.0): the member is present and null — only `PUT …/review` ever sets it.
            assertTrue(raw.contains("\"reviewedAt\":null"), raw)
            assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/entities/${created.id}").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entity-sources/${sourceLocationKey(url)}").status)
            assertEquals(0L, client.locations(marker).total)
        } finally {
            TestEntities.remove(*identifiers.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }
}
