package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntitySourceChange
import ch.nokillswit.entities.EntitySourceChangeBasis
import ch.nokillswit.entities.EntitySourceRemoteStateResponse
import ch.nokillswit.entities.EntitySourcePageResponse
import ch.nokillswit.entities.EntitySourceResponse
import ch.nokillswit.entities.MAX_REVIEW_READ_AGE_MILLIS
import ch.nokillswit.entities.SyncEntityRequest
import ch.nokillswit.infra.fetch.FetchSourceResponse
import ch.nokillswit.infra.fetch.FetchUrlRequest
import ch.nokillswit.infra.fetch.FetchUrlWithSourceResponse
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.fetch.UrlFetcherKey
import ch.nokillswit.infra.fetch.sourceLocationKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.delete
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * Remote state and the review record of a source location (2.64.0, V63): `GET /api/v1/entity-sources/{key}/remote-state`,
 * `PUT …/{key}/review` and the `source` member of `POST /api/v1/entities/fetch`, against the real routes and PostgreSQL with
 * the provider answered by the local TLS fixture ([SourceProviderFixture]) — never a real provider. Every test mints a unique
 * marker that rides its addresses, so shared suite state is never asserted absolutely.
 */
class EntitySourceRemoteTest {
    private val sha1 = "1".repeat(40)
    private val sha2 = "2".repeat(40)

    private fun unique(prefix: String) = "$prefix-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun commit(sha: String, committedAt: Long = System.currentTimeMillis() + 3_600_000) = SourceProviderFixture.Reply(
        body = """[{"sha":"$sha","commit":{"committer":{"date":"${Instant.ofEpochMilli(committedAt)}"}}}]""",
    )

    @Serializable
    private data class Review(val revision: String? = null, val readMillisAgo: Long? = null)

    private suspend fun HttpClient.createBlueprint(identifier: String) =
        postJson("/api/v1/blueprints", BlueprintRequest(identifier = identifier, title = "T", schema = BlueprintSchema()))
            .body<BlueprintResponse>()

    private suspend fun HttpClient.createEntity(blueprint: String, identifier: String, sourceUrl: String?) =
        postJson(
            "/api/v1/entities",
            EntityRequest(blueprint = blueprint, identifier = identifier, title = identifier, sourceUrl = sourceUrl),
        ).body<EntityResponse>()

    private suspend fun HttpClient.syncEntity(entity: EntityResponse, blueprint: String) {
        val document = EntityRequest(blueprint = blueprint, identifier = entity.identifier, title = entity.title)
        val response = postJson("/api/v1/entities/${entity.id}/sync", SyncEntityRequest(document = document))
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    private suspend fun HttpClient.remoteState(key: String, refresh: Boolean? = null) =
        get("/api/v1/entity-sources/$key/remote-state") { refresh?.let { parameter("refresh", it) } }

    private suspend fun HttpClient.review(key: String, revision: String?, readMillisAgo: Long? = null) =
        putJson("/api/v1/entity-sources/$key/review", Review(revision, readMillisAgo))

    private suspend fun HttpClient.location(key: String): EntitySourceResponse = get("/api/v1/entity-sources/$key").body()

    /** Boots the app with the fixture as the shared fetcher, then runs [block] with a signed-in client. */
    private fun withApp(block: suspend ApplicationTestBuilder.(HttpClient, SourceProviderFixture) -> Unit) =
        SourceProviderFixture().use { fixture ->
            testApplication {
                configureApp()
                application { attributes.put(UrlFetcherKey, fixture.fetcher(Duration.ofSeconds(5))) }
                startApplication()
                TestRefTargets.ensure()
                block(seededClient("esrc-remote", UserRole.ADMIN), fixture)
            }
        }

    @Test
    fun `remote-state answers 401, then 404 for an unknown or malformed key, then 400 for a bad refresh`() = withApp { client, fixture ->
        val anonymous = jsonClient()
        val zeros = "0".repeat(64)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/entity-sources/$zeros/remote-state").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.put("/api/v1/entity-sources/$zeros/review").status)
        assertEquals(HttpStatusCode.NotFound, client.remoteState(zeros).status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entity-sources/NOT-A-KEY/remote-state").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entity-sources/$zeros/remote-state?refresh=banana").status)

        val bp = unique("bp-esrc")
        val identifier = unique("ent-esrc")
        val url = "https://github.com/${unique("esrc")}/repo/blob/main/catalog.json"
        try {
            client.createBlueprint(bp)
            client.createEntity(bp, identifier, url)
            val bad = client.get("/api/v1/entity-sources/${sourceLocationKey(url)}/remote-state?refresh=banana")
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            assertTrue(fixture.requests.isEmpty(), "a refused request never reaches the provider")
        } finally {
            TestEntities.remove(identifier)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a file reads its last commit, an unsynced entity keeps change UNKNOWN, no URL is audited`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val identifier = unique("ent-esrc")
        val marker = unique("esrc")
        val url = "https://github.com/$marker/repo/blob/main/secret-path/catalog.json?token=hunter2"
        fixture.handler = { commit(sha1, committedAt = 1_900_000_000_000) }
        try {
            client.createBlueprint(bp)
            client.createEntity(bp, identifier, url)
            val key = sourceLocationKey(url)
            withAuditCapture { capture ->
                val state = client.remoteState(key).body<EntitySourceRemoteStateResponse>()
                assertEquals(SourceRemoteStatus.OK, state.status)
                assertEquals(sha1, state.revision)
                assertEquals(1_900_000_000_000, state.committedAt)
                assertEquals(EntitySourceChange.UNKNOWN, state.change, "an entity that was never synced cannot be called up to date")
                assertNull(state.changeBasis)
                assertNull(state.retryAt)

                val event = assertNotNull(capture.events.firstOrNull { it.message == "entity_source.remote_checked" })
                assertTrue(event.hasKeyValue("host", "github.com"))
                assertTrue(event.hasKeyValue("provider", "GITHUB"))
                assertTrue(event.hasKeyValue("project", "$marker/repo"))
                assertTrue(event.hasKeyValue("status", "OK"))
                val rendered = event.keyValuePairs.joinToString { "${it.key}=${it.value}" }
                assertFalse(rendered.contains("hunter2") || rendered.contains("secret-path") || rendered.contains("catalog.json"), rendered)

                // The cache answers the second read: no provider call, no second event.
                val before = capture.events.count { it.message == "entity_source.remote_checked" }
                assertEquals(SourceRemoteStatus.OK, client.remoteState(key).body<EntitySourceRemoteStateResponse>().status)
                assertEquals(before, capture.events.count { it.message == "entity_source.remote_checked" })
            }
            assertEquals(1, fixture.requests.size)
            // The provider call carries the PARSED reference on the provider's own API, never the user's address or its query.
            val seen = fixture.requests.single()
            assertTrue(seen.host.startsWith("api.github.com") && !seen.rawQuery.orEmpty().contains("hunter2"))
        } finally {
            TestEntities.remove(identifier)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `with the checks switched off remote-state answers DISABLED, the entity fetch reads no commit, and no provider api is called`() =
        SourceProviderFixture().use { fixture ->
            testApplication {
                configureApp("sourceHosts.checksEnabled" to "false")
                application { attributes.put(UrlFetcherKey, fixture.fetcher(Duration.ofSeconds(5))) }
                startApplication()
                TestRefTargets.ensure()
                val client = seededClient("esrc-disabled", UserRole.ADMIN)
                val bp = unique("bp-esrc")
                val identifier = unique("ent-esrc")
                val marker = unique("esrc")
                val url = "https://raw.githubusercontent.com/$marker/repo/main/entity.json"
                val content = """{"blueprint":"bp","identifier":"e1","title":"T"}"""
                fixture.handler = { seen ->
                    if (seen.host.startsWith("api.github.com")) {
                        commit(sha1, committedAt = 1_900_000_000_000)
                    } else {
                        SourceProviderFixture.Reply(body = content)
                    }
                }
                try {
                    client.createBlueprint(bp)
                    client.createEntity(bp, identifier, url)
                    withAuditCapture { capture ->
                        val state = client.remoteState(sourceLocationKey(url), refresh = true).body<EntitySourceRemoteStateResponse>()
                        assertEquals(SourceRemoteStatus.DISABLED, state.status)
                        assertNull(state.revision)
                        assertNull(state.committedAt)
                        assertNull(state.retryAt)
                        assertEquals(EntitySourceChange.UNKNOWN, state.change)
                        assertNull(state.changeBasis)
                        assertTrue(
                            capture.events.none { it.message == "entity_source.remote_checked" },
                            "a check that did not happen is not audited",
                        )

                        // A user-requested fetch of the CONTENT still works; it just names the location with no commit.
                        val fetched = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = url))
                            .body<FetchUrlWithSourceResponse>()
                        assertEquals(content, fetched.content)
                        assertEquals(FetchSourceResponse(sourceLocationKey(url), SourceProvider.GITHUB), fetched.source)
                        assertTrue(capture.events.none { it.message == "entity_source.remote_checked" })
                    }
                    assertEquals(
                        listOf("raw.githubusercontent.com"),
                        fixture.requests.map { it.host.substringBefore(':') },
                        "the content address as given, and nothing for the provider's API",
                    )
                    assertEquals("/$marker/repo/main/entity.json", fixture.requests.single().rawPath)
                } finally {
                    TestEntities.remove(identifier)
                    TestBlueprints.remove(bp)
                }
            }
        }

    @Test
    fun `an address with nothing to look up is answered without a call and without a remote_checked audit`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val ids = listOf(unique("ent-esrc"), unique("ent-esrc"))
        val marker = unique("esrc")
        val repoPage = "https://github.com/$marker-repo"
        val other = "https://example.test/$marker/file.json"
        try {
            client.createBlueprint(bp)
            client.createEntity(bp, ids[0], repoPage)
            client.createEntity(bp, ids[1], other)
            withAuditCapture { capture ->
                val page = client.remoteState(sourceLocationKey(repoPage)).body<EntitySourceRemoteStateResponse>()
                assertEquals(SourceRemoteStatus.NOT_A_FILE, page.status)
                assertEquals(EntitySourceChange.UNKNOWN, page.change)
                val foreign = client.remoteState(sourceLocationKey(other)).body<EntitySourceRemoteStateResponse>()
                assertEquals(SourceRemoteStatus.UNSUPPORTED_HOST, foreign.status)
                assertTrue(capture.events.none { it.message == "entity_source.remote_checked" })
            }
            assertTrue(fixture.requests.isEmpty())
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a rate-limited provider answers RATE_LIMITED with its retry time, then is not asked again`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val identifier = unique("ent-esrc")
        val url = "https://gitlab.com/${unique("esrc")}/repo/-/blob/main/catalog.json"
        val reset = System.currentTimeMillis() / 1_000 + 600
        fixture.handler = {
            SourceProviderFixture.Reply(
                429, "{}", mapOf("ratelimit-limit" to "10", "ratelimit-remaining" to "0", "ratelimit-reset" to reset.toString()),
            )
        }
        try {
            client.createBlueprint(bp)
            client.createEntity(bp, identifier, url)
            val key = sourceLocationKey(url)
            val limited = client.remoteState(key).body<EntitySourceRemoteStateResponse>()
            assertEquals(SourceRemoteStatus.RATE_LIMITED, limited.status)
            assertEquals(reset * 1_000, limited.retryAt)
            assertEquals(EntitySourceChange.UNKNOWN, limited.change)
            val calls = fixture.requests.size
            // The check button's refresh is bounded by the per-provider block as well: nothing leaves the server.
            val refreshed = client.remoteState(key, refresh = true).body<EntitySourceRemoteStateResponse>()
            assertEquals(SourceRemoteStatus.RATE_LIMITED, refreshed.status)
            assertEquals(calls, fixture.requests.size)
        } finally {
            TestEntities.remove(identifier)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a review needs an active entity, then a valid body, and shows on the location and the list`() = withApp { client, _ ->
        val zeros = "0".repeat(64)
        // 404 wins over 400: an unknown location is not told anything about its (invalid) body.
        assertEquals(HttpStatusCode.NotFound, client.review(zeros, "not-a-revision").status)
        assertEquals(HttpStatusCode.NotFound, client.review(zeros, null).status)

        val bp = unique("bp-esrc")
        val identifier = unique("ent-esrc")
        val marker = unique("esrc")
        val url = "https://github.com/$marker/repo/blob/main/catalog.json"
        try {
            client.createBlueprint(bp)
            val entity = client.createEntity(bp, identifier, url)
            val key = sourceLocationKey(url)
            assertNull(client.location(key).reviewedAt)

            assertEquals(HttpStatusCode.BadRequest, client.review(key, "NOT-HEX").status)
            assertEquals(HttpStatusCode.BadRequest, client.review(key, sha1.take(7)).status, "an abbreviated id would never match")
            assertEquals(HttpStatusCode.BadRequest, client.review(key, "AB".repeat(20)).status, "lowercase hex only")
            assertNull(client.location(key).reviewedAt, "a refused review writes nothing")

            var reviewedFirst = 0L
            withAuditCapture { capture ->
                val reviewed = client.review(key, sha1)
                assertEquals(HttpStatusCode.OK, reviewed.status)
                val first = reviewed.body<EntitySourceResponse>()
                assertEquals(key, first.key)
                val firstAt = assertNotNull(first.reviewedAt)
                reviewedFirst = firstAt
                assertEquals(firstAt, client.location(key).reviewedAt)
                val listed = client.get("/api/v1/entity-sources") { parameter("q", marker) }.body<EntitySourcePageResponse>()
                assertEquals(first.reviewedAt, listed.items.single().reviewedAt)

                val event = assertNotNull(capture.events.firstOrNull { it.message == "entity_source.reviewed" })
                assertTrue(event.hasKeyValue("host", "github.com"))
                assertTrue(event.hasKeyValue("sourceKey", key))
                assertTrue(event.hasKeyValue("revision", sha1))
                assertFalse(event.keyValuePairs.joinToString { "${it.key}=${it.value}" }.contains("catalog.json"))
            }

            // Latest wins, and a review without a revision is allowed.
            delay(5)
            val again = client.review(key, null)
            assertEquals(HttpStatusCode.OK, again.status)
            assertTrue(assertNotNull(again.body<EntitySourceResponse>().reviewedAt) > reviewedFirst)

            // Dated by the READ of the file, so a commit made while somebody was still deciding reads as a change.
            val before = System.currentTimeMillis()
            val dated = assertNotNull(client.review(key, null, 20 * 60_000L).body<EntitySourceResponse>().reviewedAt)
            assertTrue(dated in before - 20 * 60_000L..System.currentTimeMillis() - 20 * 60_000L)
            assertEquals(HttpStatusCode.BadRequest, client.review(key, null, -1).status)
            assertEquals(HttpStatusCode.BadRequest, client.review(key, null, MAX_REVIEW_READ_AGE_MILLIS + 1).status)

            // A SHA-256 repository's commit id fits the column.
            assertEquals(HttpStatusCode.OK, client.review(key, "ab".repeat(32)).status)

            // A location that lost its last entity cannot be reviewed any more.
            assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/entities/${entity.id}").status)
            assertEquals(HttpStatusCode.NotFound, client.review(key, sha1).status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/entity-sources/$key").status)
        } finally {
            TestEntities.remove(identifier)
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a recorded revision decides CHANGED or UNCHANGED against the remote's, whatever the dates say`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val ids = listOf(unique("ent-esrc-a"), unique("ent-esrc-b"))
        val marker = unique("esrc")
        val movedUrl = "https://github.com/$marker/repo/blob/main/moved.json"
        val sameUrl = "https://github.com/$marker/repo/blob/main/same.json"
        // The remote's last commit is OLDER than the review for both files — a date comparison would call both unchanged; only the
        // file whose commit id differs from the recorded one (a merge landed after the import) is CHANGED.
        fixture.handler = { seen -> commit(if (seen.rawQuery.orEmpty().contains("moved.json")) sha2 else sha1, committedAt = 1_000_000) }
        try {
            client.createBlueprint(bp)
            val keys = listOf(movedUrl, sameUrl).mapIndexed { index, url ->
                client.syncEntity(client.createEntity(bp, ids[index], url), bp)
                sourceLocationKey(url).also { assertEquals(HttpStatusCode.OK, client.review(it, sha1).status) }
            }
            val moved = client.remoteState(keys[0]).body<EntitySourceRemoteStateResponse>()
            assertEquals(EntitySourceChange.CHANGED, moved.change)
            assertEquals(EntitySourceChangeBasis.REVISION, moved.changeBasis)
            val same = client.remoteState(keys[1]).body<EntitySourceRemoteStateResponse>()
            assertEquals(EntitySourceChange.UNCHANGED, same.change)
            assertEquals(EntitySourceChangeBasis.REVISION, same.changeBasis)
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a single entity's own sync never marks the location reviewed and never clears the changed badge`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val ids = listOf(unique("ent-esrc-a"), unique("ent-esrc-b"))
        val url = "https://github.com/${unique("esrc")}/repo/blob/main/catalog.json"
        try {
            client.createBlueprint(bp)
            val a = client.createEntity(bp, ids[0], url)
            val b = client.createEntity(bp, ids[1], url)
            client.syncEntity(a, bp)
            delay(5)
            client.syncEntity(b, bp)
            val key = sourceLocationKey(url)
            val synced = client.location(key)
            assertTrue(synced.oldestSyncedAt > 0 && synced.lastSyncedAt > synced.oldestSyncedAt)

            // The file changed after the OLDER sync but before nothing else: only the oldest stamp is the yardstick.
            fixture.handler = { commit(sha2, committedAt = synced.oldestSyncedAt + 1) }
            val state = client.remoteState(key, refresh = true).body<EntitySourceRemoteStateResponse>()
            assertEquals(EntitySourceChange.CHANGED, state.change)
            assertEquals(EntitySourceChangeBasis.DATE, state.changeBasis)

            // Syncing ONE entity again moves its stamp, but the location was not reviewed: the record stays absent, the oldest stamp
            // (the other entity's) is unmoved, and the badge keeps asking.
            delay(5)
            client.syncEntity(b, bp)
            val after = client.location(key)
            assertNull(after.reviewedAt, "a per-entity sync writes no review")
            assertEquals(synced.oldestSyncedAt, after.oldestSyncedAt)
            assertTrue(after.lastSyncedAt > synced.lastSyncedAt)
            val stillChanged = client.remoteState(key, refresh = true).body<EntitySourceRemoteStateResponse>()
            assertEquals(EntitySourceChange.CHANGED, stillChanged.change)

            // After an explicit review at the CURRENT revision the question is answered; a later sync of one entity leaves it so.
            assertEquals(HttpStatusCode.OK, client.review(key, sha2).status)
            val reviewedAt = client.location(key).reviewedAt
            client.syncEntity(a, bp)
            assertEquals(reviewedAt, client.location(key).reviewedAt, "a per-entity sync leaves the review untouched")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `a page of locations checked at once never has more than two provider calls in flight`() = withApp { client, fixture ->
        val bp = unique("bp-esrc")
        val marker = unique("esrc")
        val urls = (1..8).map { "https://github.com/$marker/repo/blob/main/f$it.json" }
        val ids = urls.indices.map { unique("ent-esrc-$it") }
        fixture.handler = { commit(sha1).copy(delayMillis = 120) }
        try {
            client.createBlueprint(bp)
            urls.forEachIndexed { index, url -> client.createEntity(bp, ids[index], url) }
            fixture.resetPeak()
            val states = coroutineScope {
                urls.map { url -> async { client.remoteState(sourceLocationKey(url)).body<EntitySourceRemoteStateResponse>() } }.awaitAll()
            }
            assertTrue(states.all { it.status == SourceRemoteStatus.OK })
            assertEquals(8, fixture.requests.size)
            assertEquals(2, fixture.maxInFlight, "the limit was reached and never exceeded")
        } finally {
            TestEntities.remove(*ids.toTypedArray())
            TestBlueprints.remove(bp)
        }
    }

    @Test
    fun `the entity fetch names the repository commit read BEFORE the download, and never fails for it`() = withApp { client, fixture ->
        val marker = unique("esrc")
        val url = "https://raw.githubusercontent.com/$marker/repo/main/entity.json"
        val body = """{"blueprint":"bp","identifier":"e1","title":"T"}"""
        fixture.handler = { seen ->
            if (seen.host.startsWith("api.github.com")) {
                commit(sha1, committedAt = 1_900_000_000_000)
            } else {
                SourceProviderFixture.Reply(body = body)
            }
        }
        val response = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = url))
        assertEquals(HttpStatusCode.OK, response.status)
        val fetched = response.body<FetchUrlWithSourceResponse>()
        assertEquals(body, fetched.content)
        val source = assertNotNull(fetched.source)
        assertEquals(sourceLocationKey(url), source.key)
        assertEquals(SourceProvider.GITHUB, source.provider)
        assertEquals(sha1, source.revision)
        assertEquals(1_900_000_000_000, source.committedAt)
        // The recording rule: the metadata call precedes the content download.
        assertEquals(listOf("api.github.com", "raw.githubusercontent.com"), fixture.requests.map { it.host.substringBefore(':') })
        // The content is read AT the recorded commit: the branch address may serve an older cached copy.
        assertEquals("/$marker/repo/$sha1/entity.json", fixture.requests.last().rawPath)

        // A failing lookup names the location without a commit; the content still arrives.
        fixture.requests.clear()
        fixture.handler = { seen ->
            val provider = seen.host.startsWith("api.github.com")
            if (provider) SourceProviderFixture.Reply(500, "boom") else SourceProviderFixture.Reply(body = body)
        }
        val degraded = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = url))
        assertEquals(HttpStatusCode.OK, degraded.status)
        assertFalse(degraded.bodyAsText().contains("\"revision\""), "no member rather than a null one")
        val unread = degraded.body<FetchUrlWithSourceResponse>()
        assertEquals(body, unread.content)
        assertEquals(FetchSourceResponse(sourceLocationKey(url), SourceProvider.GITHUB), unread.source)

        // A commit address that cannot be read — refused, or failing outright (a redirect is a 502 on its own): the given URL is
        // fetched, and no commit is claimed for its content.
        val unusable = listOf(
            SourceProviderFixture.Reply(404, ""),
            SourceProviderFixture.Reply(302, "", mapOf("Location" to "https://example.test/")),
        )
        for (answer in unusable) {
            fixture.requests.clear()
            fixture.handler = { seen ->
                when {
                    seen.host.startsWith("api.github.com") -> commit(sha1)
                    sha1 in seen.rawPath -> answer
                    else -> SourceProviderFixture.Reply(body = body)
                }
            }
            val unpinned = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = url)).body<FetchUrlWithSourceResponse>()
            assertEquals(body, unpinned.content)
            assertNull(assertNotNull(unpinned.source).revision)
            assertEquals("/$marker/repo/main/entity.json", fixture.requests.last().rawPath)
        }

        // GitLab raw addresses are looked up through GitLab's API, by the same rule.
        fixture.requests.clear()
        val lab = "https://gitlab.com/$marker/repo/-/raw/main/a.json"
        fixture.handler = { seen ->
            if (seen.rawPath.startsWith("/api/v4/")) {
                SourceProviderFixture.Reply(body = """[{"id":"$sha2","committed_date":"2026-12-01T05:15:30.000-05:00"}]""")
            } else {
                SourceProviderFixture.Reply(body = body)
            }
        }
        val gitlab = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = lab))
        val labSource = assertNotNull(gitlab.body<FetchUrlWithSourceResponse>().source)
        assertEquals(sourceLocationKey(lab), labSource.key)
        assertEquals(SourceProvider.GITLAB, labSource.provider)
        assertEquals(sha2, labSource.revision)
        assertEquals("/$marker/repo/-/raw/$sha2/a.json", fixture.requests.last().rawPath)
        assertEquals(Instant.parse("2026-12-01T10:15:30Z").toEpochMilli(), labSource.committedAt)
    }

    @Test
    fun `a stuck provider cannot hold the entity fetch beyond the lookup budget`() = withApp { client, fixture ->
        val url = "https://raw.githubusercontent.com/${unique("esrc")}/repo/main/entity.json"
        fixture.handler = { seen ->
            if (seen.host.startsWith("api.github.com")) commit(sha1).copy(delayMillis = 8_000) else SourceProviderFixture.Reply(body = "{}")
        }
        val started = System.nanoTime()
        val response = withTimeout(8_000) { client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url = url)) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(assertNotNull(response.body<FetchUrlWithSourceResponse>().source).revision)
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(6), "bounded by the lookup budget, not the provider")
    }
}
