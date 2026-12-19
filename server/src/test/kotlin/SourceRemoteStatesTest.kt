package ch.nokillswit

import ch.nokillswit.infra.fetch.GitHostClient
import ch.nokillswit.infra.fetch.MAX_FETCH_URL_LENGTH
import ch.nokillswit.infra.fetch.SourceRemoteStates
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.fetch.sourceLocationKey
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/**
 * The remote-state policy (2.64.0): which address needs a call at all, how long an answer is believed, the per-location refresh
 * spacing, the retained last-good commit, and the bounded fetch-time lookup. A fake clock moves time; the local TLS fixture
 * answers the provider calls ([SourceProviderFixture]); no Docker and no real provider.
 */
class SourceRemoteStatesTest {
    private val sha = "b".repeat(40)
    private val committed = Instant.parse("2026-12-01T10:15:30Z").toEpochMilli()
    private val fileUrl = "https://github.com/acme/catalog/blob/main/entities/services.json"
    private val otherUrl = "https://github.com/acme/catalog/blob/main/entities/other.json"
    private val key = sourceLocationKey(fileUrl)
    private val minute = 60_000L

    private val found = SourceProviderFixture.Reply(
        body = """[{"sha":"$sha","commit":{"committer":{"date":"2026-12-01T10:15:30Z"}}}]""",
    )

    private class Rig(
        fixture: SourceProviderFixture,
        val now: AtomicLong,
        budget: Long = GitHostClient.CALL_BUDGET_MILLIS,
        checksEnabled: Boolean = true,
    ) {
        val states = SourceRemoteStates(
            GitHostClient(fetcher = { fixture.fetcher(Duration.ofSeconds(5)) }, clock = now::get, callBudgetMillis = budget),
            clock = now::get,
            checksEnabled = checksEnabled,
        )
    }

    private fun rig(budget: Long = GitHostClient.CALL_BUDGET_MILLIS, block: (SourceProviderFixture, Rig) -> Unit) =
        SourceProviderFixture().use { fixture -> block(fixture, Rig(fixture, AtomicLong(1_800_000_000_000L), budget)) }

    private fun switchedOff(block: (SourceProviderFixture, Rig) -> Unit) =
        SourceProviderFixture().use { fixture -> block(fixture, Rig(fixture, AtomicLong(1_800_000_000_000L), checksEnabled = false)) }

    @Test
    fun `with the checks switched off a repository file answers DISABLED at once, without a call or a commit, and nothing is cached`() =
        switchedOff { fixture, rig ->
            fixture.handler = { found }
            val reference = parseSourceReference(fileUrl)
            repeat(2) { attempt ->
                val state = runBlocking { rig.states.check(reference, refresh = attempt == 1, userId = 7L) }
                assertEquals(SourceRemoteStatus.DISABLED, state.status)
                assertNull(state.revision)
                assertNull(state.committedAt)
                assertNull(state.retryAt)
                assertEquals(0, state.calls, "no call, so nothing for the audit to record")
                assertEquals(false, state.authenticated)
            }
            assertTrue(fixture.requests.isEmpty())
        }

    @Test
    fun `with the checks switched off the answers that need no call keep their own statuses`() = switchedOff { fixture, rig ->
        fun status(url: String) = runBlocking { rig.states.check(parseSourceReference(url), refresh = true, userId = 7L) }.status
        assertEquals(SourceRemoteStatus.NOT_A_FILE, status("https://github.com/acme/catalog"))
        assertEquals(SourceRemoteStatus.UNSUPPORTED_HOST, status("https://example.test/acme/file.json"))
        assertEquals(SourceRemoteStatus.PINNED, status("https://github.com/acme/catalog/blob/${"c".repeat(40)}/file.json"))
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `with the checks switched off the fetch-time lookup names the location and reads no commit`() = switchedOff { fixture, rig ->
        fixture.handler = { found }
        val lookup = assertNotNull(runBlocking { rig.states.lookupForFetch("  $fileUrl  ", userId = 1) })
        assertEquals(key, lookup.key, "the location is still named, so an import of it is recorded")
        assertNull(lookup.state)
        assertNull(lookup.contentUrl)
        assertNull(lookup.resolved)
        assertEquals(0, lookup.calls)
        assertEquals(false, lookup.authenticated)
        // The other branches are unchanged: not a file, or pinned, is still no lookup result at all.
        assertNull(runBlocking { rig.states.lookupForFetch("https://github.com/acme/catalog", userId = 1) })
        assertNull(runBlocking { rig.states.lookupForFetch("https://github.com/acme/catalog/blob/${"c".repeat(40)}/f.json", userId = 1) })
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `an address that is not a repository file, another host and a pinned commit are answered without any call`() = rig { fixture, rig ->
        fun status(url: String) = runBlocking { rig.states.check(parseSourceReference(url), refresh = true, userId = 7L) }
        assertEquals(SourceRemoteStatus.NOT_A_FILE, status("https://github.com/acme/catalog").status)
        assertEquals(SourceRemoteStatus.NOT_A_FILE, status("https://gitlab.com/acme/catalog/-/tree/main").status)
        assertEquals(SourceRemoteStatus.UNSUPPORTED_HOST, status("https://example.test/acme/file.json").status)
        val pinned = status("https://github.com/acme/catalog/blob/${"c".repeat(40)}/file.json")
        assertEquals(SourceRemoteStatus.PINNED, pinned.status)
        assertNull(pinned.committedAt)
        assertEquals(0, pinned.calls)
        assertTrue(fixture.requests.isEmpty(), "none of these contacts anything")
    }

    @Test
    fun `a good answer is believed for thirty minutes, then asked again`() = rig { fixture, rig ->
        fixture.handler = { found }
        val reference = parseSourceReference(fileUrl)
        val first = runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }
        assertEquals(SourceRemoteStatus.OK, first.status)
        assertEquals(sha, first.revision)
        assertEquals(committed, first.committedAt)
        assertEquals(1, first.calls)

        rig.now.addAndGet(29 * minute)
        val cached = runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }
        assertEquals(0, cached.calls)
        assertEquals(first.checkedAt, cached.checkedAt)
        assertEquals(1, fixture.requests.size)

        rig.now.addAndGet(2 * minute)
        assertEquals(1, runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }.calls)
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun `two spellings of one file share one cache entry`() = rig { fixture, rig ->
        fixture.handler = { found }
        runBlocking { rig.states.check(parseSourceReference(fileUrl), refresh = false, userId = 7L) }
        val raw = "https://raw.githubusercontent.com/acme/catalog/main/entities/services.json"
        assertEquals(0, runBlocking { rig.states.check(parseSourceReference(raw), refresh = false, userId = 7L) }.calls)
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun `a refresh bypasses the cache at most once per thirty seconds per file, however it is spelled`() = rig { fixture, rig ->
        fixture.handler = { found }
        val reference = parseSourceReference(fileUrl)
        runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }
        assertEquals(1, runBlocking { rig.states.check(reference, refresh = true, userId = 7L) }.calls)
        // Too soon: answered from the cache, never an error.
        assertEquals(0, runBlocking { rig.states.check(reference, refresh = true, userId = 7L) }.calls)
        assertEquals(2, fixture.requests.size)
        // Another file may refresh at once.
        val other = "https://github.com/acme/catalog/blob/main/other.json"
        runBlocking { rig.states.check(parseSourceReference(other), refresh = false, userId = 7L) }
        assertEquals(1, runBlocking { rig.states.check(parseSourceReference(other), refresh = true, userId = 7L) }.calls)

        rig.now.addAndGet(31_000)
        assertEquals(1, runBlocking { rig.states.check(reference, refresh = true, userId = 7L) }.calls)
        // Another spelling of the same file shares the spacing.
        val raw = parseSourceReference("https://raw.githubusercontent.com/acme/catalog/main/entities/services.json?x=1")
        assertEquals(0, runBlocking { rig.states.check(raw, refresh = true, userId = 7L) }.calls)
    }

    @Test
    fun `not found, forbidden and unavailable are believed for an hour, an hour and one minute`() = rig { fixture, rig ->
        val reference = parseSourceReference(fileUrl)
        fun calls() = runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }.calls

        fixture.handler = { SourceProviderFixture.Reply(body = "[]") }
        assertEquals(SourceRemoteStatus.NOT_FOUND, runBlocking { rig.states.check(reference, false, userId = 7L) }.status)
        rig.now.addAndGet(59 * minute)
        assertEquals(0, calls())
        rig.now.addAndGet(2 * minute)
        fixture.handler = { SourceProviderFixture.Reply(403, "{}") }
        assertEquals(SourceRemoteStatus.FORBIDDEN, runBlocking { rig.states.check(reference, false, userId = 7L) }.status)

        rig.now.addAndGet(61 * minute)
        fixture.handler = { SourceProviderFixture.Reply(500, "boom") }
        assertEquals(SourceRemoteStatus.UNAVAILABLE, runBlocking { rig.states.check(reference, false, userId = 7L) }.status)
        rig.now.addAndGet(30_000)
        assertEquals(0, calls())
        rig.now.addAndGet(31_000)
        assertEquals(1, calls())
    }

    @Test
    fun `a rate limit holds until the provider's reset and the last good commit stays visible with its age`() = rig { fixture, rig ->
        val reference = parseSourceReference(fileUrl)
        fixture.handler = { found }
        val good = runBlocking { rig.states.check(reference, false, userId = 7L) }
        rig.now.addAndGet(31 * minute)
        val reset = rig.now.get() / 1_000 + 20 * 60
        fixture.handler = {
            SourceProviderFixture.Reply(403, "{}", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()))
        }
        val limited = runBlocking { rig.states.check(reference, false, userId = 7L) }
        assertEquals(SourceRemoteStatus.RATE_LIMITED, limited.status)
        assertEquals(reset * 1_000, limited.retryAt)
        // The last good answer is still shown, dated by when it was read.
        assertEquals(sha, limited.revision)
        assertEquals(committed, limited.committedAt)
        assertEquals(good.checkedAt, limited.checkedAt)

        val requestsBefore = fixture.requests.size
        rig.now.addAndGet(19 * minute)
        assertEquals(0, runBlocking { rig.states.check(reference, false, userId = 7L) }.calls)
        assertEquals(requestsBefore, fixture.requests.size)
        // After the reset the provider is asked again (and answers).
        rig.now.addAndGet(2 * minute)
        fixture.handler = { found }
        assertEquals(SourceRemoteStatus.OK, runBlocking { rig.states.check(reference, false, userId = 7L) }.status)
    }

    @Test
    fun `the fetch-time lookup reads fresh, names the location key and the commit, and ignores the cache`() = rig { fixture, rig ->
        fixture.handler = { found }
        val reference = parseSourceReference(fileUrl)
        runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }
        val padded = "  $fileUrl  "
        val lookup = assertNotNull(runBlocking { rig.states.lookupForFetch(padded, userId = 1) })
        assertEquals(key, lookup.key, "the key is the one of the TRIMMED address, as the entities will store it")
        assertEquals(sha, assertNotNull(lookup.state).revision)
        assertTrue(sha in assertNotNull(lookup.contentUrl), "the content address is the commit's, not the branch's")
        assertEquals(committed, lookup.state?.committedAt)
        assertEquals(2, fixture.requests.size, "a fresh read, not the cached one")

        // What the fetch read is what the page sees next: an import of a newer commit must not read "changed" against a cached older one.
        val newer = "e".repeat(40)
        fixture.handler = { SourceProviderFixture.Reply(body = found.body.replace(sha, newer)) }
        assertEquals(newer, runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) }?.state?.revision)
        val shown = runBlocking { rig.states.check(reference, refresh = false, userId = 7L) }
        assertEquals(newer, shown.revision)
        assertEquals(0, shown.calls)
    }

    @Test
    fun `identical checks at the same moment spend one provider call and share its answer`() = rig { fixture, rig ->
        fixture.handler = { found.copy(delayMillis = 300) }
        val reference = parseSourceReference(fileUrl)
        val answers = runBlocking(Dispatchers.IO) {
            List(5) { async { rig.states.check(reference, refresh = false, userId = 7L) } }.awaitAll()
        }
        assertEquals(setOf(sha), answers.map { it.revision }.toSet())
        assertEquals(1, answers.sumOf { it.calls })
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun `the fetch-time lookup is null for anything but a branch file, and a failure names no commit`() = rig { fixture, rig ->
        fixture.handler = { found }
        suspend fun lookup(url: String) = rig.states.lookupForFetch(url, userId = 1)
        runBlocking {
            assertNull(lookup("https://github.com/acme/catalog"))
            assertNull(lookup("https://example.test/file.json"))
            assertNull(lookup("https://github.com/acme/catalog/blob/${"c".repeat(40)}/file.json"))
            assertNull(lookup("https://github.com/acme/catalog/blob/main/" + "a".repeat(MAX_FETCH_URL_LENGTH)))
            assertNull(lookup("not a url at all"))
        }
        assertTrue(fixture.requests.isEmpty())

        fixture.handler = { SourceProviderFixture.Reply(500, "boom") }
        assertUnread(runBlocking { lookup(fileUrl) })
        fixture.handler = { SourceProviderFixture.Reply(body = "[]") }
        assertUnread(runBlocking { lookup(fileUrl) })
    }

    @Test
    fun `a slow provider cannot hold the fetch-time lookup past its budget`() = rig(budget = 5_000) { fixture, rig ->
        fixture.handler = { found.copy(delayMillis = 3_000) }
        val started = System.nanoTime()
        assertUnread(runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1, budgetMillis = 200) })
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2), "bounded by the lookup's own budget")
        // The call had left, so it is counted (and audited) although nobody waited for its answer.
        assertEquals(1, runBlocking { rig.states.lookupForFetch(otherUrl, userId = 1, budgetMillis = 200) }?.calls)
    }

    @Test
    fun `a blocked provider fails the fetch-time lookup at once without a call`() = rig { fixture, rig ->
        val reset = rig.now.get() / 1_000 + 600
        fixture.handler = {
            SourceProviderFixture.Reply(429, "{}", mapOf("ratelimit-remaining" to "0", "ratelimit-reset" to reset.toString()))
        }
        assertUnread(runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) })
        val before = fixture.requests.size
        assertUnread(runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) })
        assertEquals(before, fixture.requests.size)
    }

    @Test
    fun `one user's fetch-time lookups stop at their own budget, and another user's go on`() = rig { fixture, rig ->
        fixture.handler = { found }
        val budget = SourceRemoteStates.FETCH_CALLS_PER_USER
        repeat(budget) { assertEquals(1, runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) }?.calls) }
        val refused = runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) }
        assertUnread(refused)
        assertEquals(0, refused?.calls)
        assertEquals(budget, fixture.requests.size)
        assertNotNull(runBlocking { rig.states.lookupForFetch(fileUrl, userId = 2) }?.contentUrl)
        // The window runs from the first call; after it the budget is whole again.
        rig.now.addAndGet(SourceRemoteStates.FETCH_WINDOW_MILLIS + 1)
        assertNotNull(runBlocking { rig.states.lookupForFetch(fileUrl, userId = 1) }?.contentUrl)
    }

    /** The location is named, so an import of it can be recorded — but no commit is claimed for the content. */
    private fun assertUnread(lookup: SourceRemoteStates.FetchLookup?) {
        assertEquals(key, assertNotNull(lookup).key)
        assertNull(lookup.contentUrl)
    }
}
