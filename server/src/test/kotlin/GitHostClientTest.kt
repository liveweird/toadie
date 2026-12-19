package ch.nokillswit

import ch.nokillswit.infra.fetch.CommitLookup
import ch.nokillswit.infra.fetch.GitHostClient
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.parseSourceReference
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The provider metadata client (2.64.0): the GitHub and GitLab commit lookups against the local TLS fixture
 * ([SourceProviderFixture]) — no Docker, no real provider. The answers modelled are the ones observed live without a token:
 * GitHub found = 200 with one item, unknown path = 200 `[]`, unknown ref = 404; GitLab found = 200 with one item (a zone-offset
 * date), unknown path AND unknown ref = 200 `[]`; rate-limit headers in epoch SECONDS on both.
 */
class GitHostClientTest {
    private val sha = "a".repeat(40)
    private val github = "https://github.com/acme/catalog/blob/main/entities/services.json"
    private val gitlab = "https://gitlab.com/acme/platform/catalog/-/blob/main/entities/services.json"

    private fun file(url: String) = parseSourceReference(url) as SourceReference.RepositoryFile

    private fun gitHubItem(date: String = "2026-12-01T10:15:30Z") =
        """[{"sha":"$sha","commit":{"committer":{"date":"$date"},"author":{"date":"2026-11-30T00:00:00Z"}}}]"""

    private fun gitLabItem(date: String = "2026-12-01T05:15:30.000-05:00") = """[{"id":"$sha","committed_date":"$date"}]"""

    private fun client(fixture: SourceProviderFixture, clock: () -> Long = System::currentTimeMillis) =
        GitHostClient(fetcher = { fixture.fetcher(Duration.ofSeconds(5)) }, clock = clock)

    private fun withFixture(block: (SourceProviderFixture) -> Unit) = SourceProviderFixture().use(block)

    @Test
    fun `a GitHub file is found through one call and the commit id and committer date are read`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val outcome = runBlocking { client(fixture).latestCommit(file(github)) }
        assertEquals(CommitLookup.Found(sha, Instant.parse("2026-12-01T10:15:30Z").toEpochMilli()), outcome.lookup)
        assertEquals(1, outcome.calls)
        val seen = fixture.requests.single()
        assertTrue(seen.host.startsWith("api.github.com"), "the call goes to the provider's API host, not the user's URL")
        assertEquals("/repos/acme/catalog/commits", seen.rawPath)
        assertEquals("sha=main&path=entities%2Fservices.json&per_page=1", seen.rawQuery)
    }

    @Test
    fun `a GitLab file is found with its zone offset applied and the project goes as ONE encoded segment`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitLabItem()) }
        val outcome = runBlocking { client(fixture).latestCommit(file(gitlab)) }
        // 05:15:30 at -05:00 is 10:15:30 UTC.
        assertEquals(CommitLookup.Found(sha, Instant.parse("2026-12-01T10:15:30Z").toEpochMilli()), outcome.lookup)
        val seen = fixture.requests.single()
        assertTrue(seen.host.startsWith("gitlab.com"))
        assertEquals("/api/v4/projects/acme%2Fplatform%2Fcatalog/repository/commits", seen.rawPath)
        assertEquals("ref_name=main&path=entities%2Fservices.json&per_page=1", seen.rawQuery)
    }

    @Test
    fun `characters that mean something in an address stay data in every address built from it`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val hostile = file("https://github.com/acme/cat%3Falog/blob/main/a%3Fb%23c%26d/%252e%252e/%C5%BC.json")
        val outcome = runBlocking { client(fixture).latestCommit(hostile) }
        val seen = fixture.requests.single()
        assertTrue(seen.host.startsWith("api.github.com"))
        assertEquals("/repos/acme/cat%3Falog/commits", seen.rawPath)
        assertEquals("sha=main&path=a%3Fb%23c%26d%2F%252e%252e%2F%C5%BC.json&per_page=1", seen.rawQuery)
        val content = GitHostClient.contentUrl(hostile, assertNotNull(outcome.path), sha)
        assertEquals("https://raw.githubusercontent.com/acme/cat%3Falog/$sha/a%3Fb%23c&d/%252e%252e/%C5%BC.json", content)
    }

    @Test
    fun `a commit date no clock can hold is UNAVAILABLE, not an error`() = withFixture { fixture ->
        fixture.handler = {
            SourceProviderFixture.Reply(body = """[{"sha":"$sha","commit":{"committer":{"date":"+999999999-01-01T00:00:00Z"}}}]""")
        }
        assertEquals(CommitLookup.Unavailable, runBlocking { client(fixture).latestCommit(file(github)) }.lookup)
    }

    @Test
    fun `the raw GitHub host and a refs-heads ref resolve to the same API call`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val raw = file("https://raw.githubusercontent.com/acme/catalog/refs/heads/release/entities/services.json")
        val outcome = runBlocking { client(fixture).latestCommit(raw) }
        assertIs<CommitLookup.Found>(outcome.lookup)
        // `refs/heads/<branch>` spans three segments: the shortest candidate is `refs/heads/release`.
        assertEquals("sha=refs%2Fheads%2Frelease&path=entities%2Fservices.json&per_page=1", fixture.requests.first().rawQuery)
        assertTrue(fixture.requests.first().host.startsWith("api.github.com"))
    }

    @Test
    fun `an empty list or a 404 for one ref-path split means try the next, and a later split can find the file`() = withFixture { fixture ->
        // Branch `feature/x`: the first split (ref `feature`) is empty on GitLab and a 404 on GitHub.
        val url = "https://github.com/acme/catalog/blob/feature/x/entities/services.json"
        fixture.handler = { seen ->
            when {
                seen.rawQuery!!.startsWith("sha=feature%2Fx&") -> SourceProviderFixture.Reply(body = gitHubItem())
                seen.rawQuery.startsWith("sha=feature&") -> SourceProviderFixture.Reply(404, """{"message":"No commit found"}""")
                else -> SourceProviderFixture.Reply(body = "[]")
            }
        }
        val outcome = runBlocking { client(fixture).latestCommit(file(url)) }
        assertIs<CommitLookup.Found>(outcome.lookup)
        assertEquals(2, outcome.calls)

        val lab = "https://gitlab.com/acme/catalog/-/blob/feature/x/entities/services.json"
        fixture.requests.clear()
        fixture.handler = { seen ->
            val longRef = seen.rawQuery!!.startsWith("ref_name=feature%2Fx&")
            SourceProviderFixture.Reply(body = if (longRef) gitLabItem() else "[]")
        }
        val gitlabOutcome = runBlocking { client(fixture).latestCommit(file(lab)) }
        assertIs<CommitLookup.Found>(gitlabOutcome.lookup)
        assertEquals(2, gitlabOutcome.calls)
    }

    @Test
    fun `only after the last candidate is the file NOT_FOUND, and at most four splits are tried`() = withFixture { fixture ->
        val deep = "https://github.com/acme/catalog/blob/a/b/c/d/e/f/g/file.json"
        fixture.handler = { SourceProviderFixture.Reply(body = "[]") }
        val outcome = runBlocking { client(fixture).latestCommit(file(deep)) }
        assertEquals(CommitLookup.NotFound, outcome.lookup)
        assertEquals(GitHostClient.MAX_REF_CANDIDATES, outcome.calls)
        assertEquals(
            listOf("a", "a%2Fb", "a%2Fb%2Fc", "a%2Fb%2Fc%2Fd"),
            fixture.requests.map { it.rawQuery!!.substringAfter("sha=").substringBefore("&") },
        )

        // A project that is missing or private answers 404 on every split: the same NOT_FOUND.
        fixture.requests.clear()
        fixture.handler = { SourceProviderFixture.Reply(404, """{"message":"404 Project Not Found"}""") }
        assertEquals(CommitLookup.NotFound, runBlocking { client(fixture).latestCommit(file(gitlab)) }.lookup)
    }

    @Test
    fun `a spent allowance is RATE_LIMITED until the reset, and the provider is then not called`() = withFixture { fixture ->
        val now = 1_800_000_000_000L
        val resetSeconds = now / 1_000 + 900
        fixture.handler = {
            SourceProviderFixture.Reply(
                403,
                """{"message":"API rate limit exceeded"}""",
                mapOf("x-ratelimit-limit" to "60", "x-ratelimit-remaining" to "0", "x-ratelimit-reset" to resetSeconds.toString()),
            )
        }
        val client = client(fixture) { now }
        val first = runBlocking { client.latestCommit(file(github)) }
        assertEquals(CommitLookup.RateLimited(resetSeconds * 1_000), first.lookup)
        assertEquals(1, first.calls)

        fixture.requests.clear()
        val second = runBlocking { client.latestCommit(file(github)) }
        assertEquals(CommitLookup.RateLimited(resetSeconds * 1_000), second.lookup)
        assertEquals(0, second.calls)
        assertTrue(fixture.requests.isEmpty(), "a blocked provider is not called")
        // The other provider is unaffected.
        fixture.handler = { SourceProviderFixture.Reply(body = gitLabItem()) }
        assertIs<CommitLookup.Found>(runBlocking { client.latestCommit(file(gitlab)) }.lookup)
    }

    @Test
    fun `a 429 with Retry-After blocks for that long and a far reset is capped at one hour`() = withFixture { fixture ->
        val now = 1_800_000_000_000L
        fixture.handler = { SourceProviderFixture.Reply(429, "{}", mapOf("Retry-After" to "120")) }
        val retry = runBlocking { client(fixture) { now }.latestCommit(file(gitlab)) }
        assertEquals(CommitLookup.RateLimited(now + 120_000), retry.lookup)

        fixture.handler = {
            SourceProviderFixture.Reply(
                403, "{}", mapOf("ratelimit-remaining" to "0", "ratelimit-reset" to (now / 1_000 + 86_400).toString()),
            )
        }
        val capped = runBlocking { client(fixture) { now }.latestCommit(file(gitlab)) }
        assertEquals(CommitLookup.RateLimited(now + 3_600_000), capped.lookup)
    }

    @Test
    fun `a 200 that spends the last request blocks the provider for the next lookup`() = withFixture { fixture ->
        val now = 1_800_000_000_000L
        val reset = now / 1_000 + 300
        fixture.handler = {
            SourceProviderFixture.Reply(
                body = gitHubItem(), headers = mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()),
            )
        }
        val client = client(fixture) { now }
        assertIs<CommitLookup.Found>(runBlocking { client.latestCommit(file(github)) }.lookup)
        assertEquals(reset * 1_000, client.blockedUntil(SourceProvider.GITHUB))
        assertEquals(CommitLookup.RateLimited(reset * 1_000), runBlocking { client.latestCommit(file(github)) }.lookup)
    }

    @Test
    fun `401 and 403 without a signal are FORBIDDEN, a server error or a redirect is UNAVAILABLE`() = withFixture { fixture ->
        val client = client(fixture)
        fixture.handler = { SourceProviderFixture.Reply(403, """{"message":"Forbidden"}""") }
        assertEquals(CommitLookup.Forbidden, runBlocking { client.latestCommit(file(github)) }.lookup)
        fixture.handler = { SourceProviderFixture.Reply(401, "{}") }
        assertEquals(CommitLookup.Forbidden, runBlocking { client.latestCommit(file(gitlab)) }.lookup)
        fixture.handler = { SourceProviderFixture.Reply(502, "bad gateway") }
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(github)) }.lookup)
        // GitHub answers a renamed repository with a redirect; redirects are never followed.
        fixture.handler = { SourceProviderFixture.Reply(301, "", mapOf("Location" to "https://api.github.com/repositories/1/commits")) }
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(github)) }.lookup)
        // A body that is not the expected JSON, or a date or id that does not parse, is also just "unavailable".
        fixture.handler = { SourceProviderFixture.Reply(body = "<html>captive portal</html>") }
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(github)) }.lookup)
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem(date = "yesterday")) }
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(github)) }.lookup)
        fixture.handler = { SourceProviderFixture.Reply(body = """[{"id":"not-hex!","committed_date":"2026-12-01T05:15:30Z"}]""") }
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(gitlab)) }.lookup)
    }

    @Test
    fun `a provider that never answers is UNAVAILABLE within the per-call budget`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem(), delayMillis = 2_000) }
        val client = GitHostClient(fetcher = { fixture.fetcher(Duration.ofSeconds(10)) }, callBudgetMillis = 200)
        val started = System.nanoTime()
        assertEquals(CommitLookup.Unavailable, runBlocking { client.latestCommit(file(github)) }.lookup)
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2), "the budget, not the provider, ends the call")
    }

    @Test
    fun `a page of lookups never has more than two provider calls in flight`() = withFixture { fixture ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem(), delayMillis = 100) }
        val client = client(fixture)
        val outcomes = runBlocking {
            (1..12).map { index ->
                async(Dispatchers.IO) { client.latestCommit(file("https://github.com/acme/catalog/blob/main/file$index.json")) }
            }.awaitAll()
        }
        assertTrue(outcomes.all { it.lookup is CommitLookup.Found })
        assertEquals(12, fixture.requests.size)
        assertEquals(GitHostClient.MAX_CONCURRENT_CALLS, fixture.maxInFlight, "exactly the limit was reached, never exceeded")
    }

    @Test
    fun `two held provider calls leave the fetch pool free for a user's content fetch`() = withFixture { fixture ->
        val held = CountDownLatch(2)
        val release = CountDownLatch(1)
        fixture.handler = { seen ->
            if (seen.rawPath.startsWith("/repos/")) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
                SourceProviderFixture.Reply(body = gitHubItem())
            } else {
                SourceProviderFixture.Reply(body = "{\"content\":true}")
            }
        }
        val fetcher = fixture.fetcher(Duration.ofSeconds(10))
        val client = GitHostClient(fetcher = { fetcher })
        runBlocking {
            // Twelve rows ask at once: two calls hold the provider, ten wait at the semaphore — NOT in the fetch pool's queue.
            val lookups = (1..12).map { index ->
                launch(Dispatchers.IO) { client.latestCommit(file("https://github.com/acme/catalog/blob/main/f$index.json")) }
            }
            withContext(Dispatchers.IO) { assertTrue(held.await(5, TimeUnit.SECONDS)) }
            val stats = fetcher.poolStats()
            assertTrue(stats.active <= GitHostClient.MAX_CONCURRENT_CALLS, "active workers: ${stats.active}")
            assertEquals(0, stats.queued, "waiting lookups queue at the semaphore, not in the url-fetch pool")

            // A user's content fetch (another path on the same fixture) still completes while the provider holds.
            val content = withTimeout(5_000) { fetcher.fetch("https://raw.githubusercontent.com/acme/catalog/main/entity.json") }
            assertEquals("{\"content\":true}", content.content)

            release.countDown()
            lookups.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun `cancelling a lookup propagates the cancellation and is never reported as unavailable`() = withFixture { fixture ->
        val started = CountDownLatch(1)
        fixture.handler = {
            started.countDown()
            SourceProviderFixture.Reply(body = gitHubItem(), delayMillis = 3_000)
        }
        val client = client(fixture)
        runBlocking {
            val job = async(Dispatchers.IO) { client.latestCommit(file(github)) }
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            job.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { job.await() }
            // The permits came back: both can be taken again.
            fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
            fixture.resetPeak()
            val after = List(2) { async(Dispatchers.IO) { client.latestCommit(file(github)) } }.map { it.await() }
            assertTrue(after.all { it.lookup is CommitLookup.Found })
        }
    }

    @Test
    fun `the allowance fact parsing ignores an HTTP-date Retry-After and a negative number`() = withFixture { fixture ->
        val now = 1_800_000_000_000L
        val spent = AtomicLong()
        fixture.handler = {
            spent.incrementAndGet()
            SourceProviderFixture.Reply(429, "{}", mapOf("Retry-After" to "Wed, 21 Oct 2026 07:28:00 GMT", "x-ratelimit-remaining" to "-1"))
        }
        // Neither header is a usable number: the 429 still blocks, for the default minute.
        val outcome = runBlocking { client(fixture) { now }.latestCommit(file(github)) }
        assertEquals(CommitLookup.RateLimited(now + 60_000), outcome.lookup)
        assertEquals(1L, spent.get())
    }
}
