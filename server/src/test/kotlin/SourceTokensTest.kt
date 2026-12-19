package ch.nokillswit

import ch.nokillswit.authz.BadGatewayException
import ch.nokillswit.infra.fetch.CommitLookup
import ch.nokillswit.infra.fetch.GitHostClient
import ch.nokillswit.infra.fetch.ResolvedSourceFile
import ch.nokillswit.infra.fetch.SourceHostsConfig
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.SourceRemoteStates
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.fetch.SourceToken
import ch.nokillswit.infra.fetch.SourceTokens
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.fetch.tokenBinding
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The source-host tokens at the client level (2.66.0, `.claude/docs/security.md` "Source host tokens"): where a token goes and where
 * it never goes, the fixed GET templates, the rejected-token fallback and its once-per-window log line, and the shorter freshness of
 * an authenticated answer. Local TLS fixture only (no Docker, never a real provider); every token here is an obviously fake value.
 */
class SourceTokensTest {
    private val githubToken = "fake-github-token-for-tests"
    private val gitlabToken = "fake-gitlab-token-for-tests"
    private val sha = "a".repeat(40)
    private val github = "https://github.com/acme/catalog/blob/main/entities/services.json"
    private val gitlab = "https://gitlab.com/acme/platform/catalog/-/blob/main/entities/services.json"

    private fun file(url: String) = parseSourceReference(url) as SourceReference.RepositoryFile

    private fun gitHubItem() = """[{"sha":"$sha","commit":{"committer":{"date":"2026-12-01T10:15:30Z"}}}]"""

    private fun gitLabItem() = """[{"id":"$sha","committed_date":"2026-12-01T10:15:30.000Z"}]"""

    private val bothTokens = SourceHostsConfig(SourceToken.parse(githubToken), SourceToken.parse(gitlabToken))

    /** The client, its tokens and the log lines the tokens emitted, over one fixture and one controllable clock. */
    private class Rig(fixture: SourceProviderFixture, config: SourceHostsConfig, val now: AtomicLong = AtomicLong(1_800_000_000_000L)) {
        val warnings = mutableListOf<String>()
        val tokens = SourceTokens(
            config,
            clock = now::get,
            warn = { synchronized(warnings) { warnings += it } },
            factory = { provider, token -> fixture.fetcher(Duration.ofSeconds(5), tokenBinding(provider, token)) },
        )
        val client = GitHostClient(fetcher = { fixture.fetcher(Duration.ofSeconds(5)) }, clock = now::get, tokens = { tokens })
    }

    private fun ttl(tokens: SourceTokens, provider: SourceProvider) =
        if (tokens.inUse(provider)) SourceRemoteStates.OK_TTL_AUTHENTICATED_MILLIS else SourceRemoteStates.OK_TTL_MILLIS

    private fun rig(config: SourceHostsConfig = bothTokens, block: (SourceProviderFixture, Rig) -> Unit) =
        SourceProviderFixture().use { fixture -> block(fixture, Rig(fixture, config)) }

    // ---- where the token goes ------------------------------------------------------------------------------------------------

    @Test
    fun `a token rides only the provider's own API origin, in the provider's own header`() = rig { fixture, rig ->
        fixture.handler = { seen ->
            SourceProviderFixture.Reply(body = if (seen.host.startsWith("gitlab.com")) gitLabItem() else gitHubItem())
        }
        val hub = runBlocking { rig.client.latestCommit(file(github)) }
        val lab = runBlocking { rig.client.latestCommit(file(gitlab)) }
        assertTrue(hub.authenticated && lab.authenticated)
        val (hubSeen, labSeen) = fixture.requests.toList()
        assertTrue(hubSeen.host.startsWith("api.github.com"))
        assertEquals("/repos/acme/catalog/commits", hubSeen.rawPath)
        assertEquals("Bearer $githubToken", hubSeen.authorization)
        assertNull(hubSeen.privateToken)
        assertTrue(labSeen.host.startsWith("gitlab.com"))
        assertEquals("/api/v4/projects/acme%2Fplatform%2Fcatalog/repository/commits", labSeen.rawPath)
        assertEquals(gitlabToken, labSeen.privateToken)
        assertNull(labSeen.authorization)
    }

    @Test
    fun `without a token every call is exactly the unauthenticated one`() = rig(SourceHostsConfig.NONE) { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val outcome = runBlocking { rig.client.latestCommit(file(github)) }
        assertFalse(outcome.authenticated)
        assertNull(fixture.requests.single().authorization)
        assertNull(fixture.requests.single().privateToken)
        assertNull(runBlocking { rig.client.download(file(github), null) }, "no token, no download through the API: the caller's own path")
        assertEquals(1, fixture.requests.size)
        assertFalse(rig.tokens.inUse(SourceProvider.GITHUB))
        assertFalse(rig.tokens.configured(SourceProvider.GITLAB))
    }

    @Test
    fun `a token-bound client refuses every other host, path and provider before sending a byte`() = rig { fixture, _ ->
        val hub = fixture.fetcher(Duration.ofSeconds(5), tokenBinding(SourceProvider.GITHUB, SourceToken.parse(githubToken)!!))
        val lab = fixture.fetcher(Duration.ofSeconds(5), tokenBinding(SourceProvider.GITLAB, SourceToken.parse(gitlabToken)!!))
        val refusedByGithub = listOf(
            "https://raw.githubusercontent.com/acme/catalog/main/x.yaml",
            "https://github.com/acme/catalog/blob/main/x.yaml",
            "https://api.github.com/user",
            "https://api.github.com/repositories/1/contents/x",
            "https://gitlab.com/api/v4/projects/acme%2Fcatalog/repository/files/x/raw?ref=main",
        )
        for (url in refusedByGithub) assertFailsWith<BadGatewayException>(url) { runBlocking { hub.exchange(url) } }
        val refusedByGitlab = listOf(
            "https://gitlab.com/acme/platform/catalog/-/raw/main/x.yaml",
            "https://gitlab.com/api/v4/user",
            "https://api.github.com/repos/acme/catalog/commits",
        )
        for (url in refusedByGitlab) assertFailsWith<BadGatewayException>(url) { runBlocking { lab.exchange(url) } }
        assertTrue(fixture.requests.isEmpty(), "nothing was sent: ${fixture.requests}")
    }

    @Test
    fun `a redirect answer is not followed and the token goes nowhere else`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(302, "",
            mapOf("Location" to "https://raw.githubusercontent.com/acme/catalog/main/x")) }
        val resolved = ResolvedSourceFile("entities/services.json", sha)
        val failure = assertFailsWith<BadGatewayException> { runBlocking { rig.client.download(file(github), resolved) } }
        assertFalse(failure.message.orEmpty().contains(githubToken))
        assertEquals(1, fixture.requests.size, "the Location was not requested")
        assertTrue(fixture.requests.single().host.startsWith("api.github.com"))
        // The metadata call fares the same: a redirect is UNAVAILABLE and no second request is made.
        fixture.requests.clear()
        assertEquals(CommitLookup.Unavailable, runBlocking { rig.client.latestCommit(file(github)) }.lookup)
        assertEquals(1, fixture.requests.size)
    }

    // ---- the fixed templates ----------------------------------------------------------------------------------------------

    @Test
    fun `a download reads the one fixed template for the resolved commit and path`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = "title: services") }
        val resolved = ResolvedSourceFile("entities/services.json", sha)
        val hub = assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github), resolved) })
        assertEquals("title: services", hub.fetched.content)
        assertTrue(hub.atRevision)
        val hubSeen = fixture.requests.single()
        assertTrue(hubSeen.host.startsWith("api.github.com"))
        assertEquals("/repos/acme/catalog/contents/entities/services.json", hubSeen.rawPath)
        assertEquals("ref=$sha", hubSeen.rawQuery)
        assertEquals("application/vnd.github.raw+json", hubSeen.accept)
        assertEquals("Bearer $githubToken", hubSeen.authorization)

        fixture.requests.clear()
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(gitlab), resolved) })
        val labSeen = fixture.requests.single()
        assertTrue(labSeen.host.startsWith("gitlab.com"))
        assertEquals("/api/v4/projects/acme%2Fplatform%2Fcatalog/repository/files/entities%2Fservices.json/raw", labSeen.rawPath)
        assertEquals("ref=$sha", labSeen.rawQuery)
        assertEquals(gitlabToken, labSeen.privateToken)
    }

    @Test
    fun `an address can only fill the project, ref and path of a template, whatever it holds`() {
        val hostile = SourceReference.RepositoryFile(
            provider = SourceProvider.GITHUB,
            host = "github.com",
            project = "own er/re&po",
            segments = listOf("main"),
            minRefSegments = 1,
            pinnedCommit = false,
        )
        for (provider in listOf(SourceProvider.GITHUB, SourceProvider.GITLAB)) {
            val url = GitHostClient.contentApiUrl(hostile.copy(provider = provider), "ref&x=1#frag?/../%2e", "a b/c?d#e&f=g/h%2Fi/ü")
                .toHttpUrl()
            assertEquals("https", url.scheme)
            assertEquals(if (provider == SourceProvider.GITLAB) "gitlab.com" else "api.github.com", url.host)
            assertEquals(443, url.port)
            assertTrue(url.encodedPath.startsWith(if (provider == SourceProvider.GITLAB) "/api/v4/projects/" else "/repos/"),
                url.encodedPath)
            assertEquals(listOf("ref"), url.queryParameterNames.toList(), "the one query value is the ref")
            assertEquals("ref&x=1#frag?/../%2e", url.queryParameter("ref"))
            assertNull(url.fragment)
            assertFalse(url.pathSegments.any { it == ".." || it == "." }, url.encodedPath)
        }
    }

    @Test
    fun `without a resolved commit each ref and path split is tried in turn, and a pinned commit is its own ref`() = rig { fixture, rig ->
        fixture.handler = { seen -> if (seen.rawQuery == "ref=main") SourceProviderFixture.Reply(404,
            "{}") else SourceProviderFixture.Reply(body = "ok: 1") }
        val split = assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github), null) })
        assertFalse(split.atRevision, "no commit was resolved: the content is not tied to one")
        assertEquals(listOf("ref=main", "ref=main%2Fentities"), fixture.requests.map { it.rawQuery })
        assertEquals("/repos/acme/catalog/contents/services.json", fixture.requests.last().rawPath)

        fixture.requests.clear()
        val pinned = file("https://github.com/acme/catalog/blob/$sha/entities/services.json")
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(pinned, null) })
        assertEquals("ref=$sha", fixture.requests.single().rawQuery)
        assertEquals("/repos/acme/catalog/contents/entities/services.json", fixture.requests.single().rawPath)
    }

    @Test
    fun `a directory listing is never served as a file, a JSON array of the user's own is`() = rig { fixture, rig ->
        val resolved = ResolvedSourceFile("entities", sha)
        fixture.handler = {
            val entry = """{"type":"file","sha":"$sha","path":"entities/a.json","git_url":"https://api.github.com/x"}"""
            SourceProviderFixture.Reply(body = "[$entry]")
        }
        val failure = assertFailsWith<BadGatewayException> { runBlocking { rig.client.download(file(github), resolved) } }
        assertEquals("The URL could not be fetched (HTTP 404)", failure.message)

        val entities = """[{"blueprint":"service","identifier":"a","title":"A"}]"""
        fixture.handler = { SourceProviderFixture.Reply(body = entities) }
        assertEquals(entities, assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github),
            resolved) }).fetched.content)
    }

    @Test
    fun `a failed download is the plain 502 with the status, a spent allowance blocks the provider, and no token is ever in a message`() =
        rig { fixture, rig ->
            val resolved = ResolvedSourceFile("entities/services.json", sha)
            fixture.handler = { SourceProviderFixture.Reply(500, "boom $githubToken") }
            val server = assertFailsWith<BadGatewayException> { runBlocking { rig.client.download(file(github), resolved) } }
            assertEquals("The URL could not be fetched (HTTP 500)", server.message)

            val reset = rig.now.get() / 1_000 + 600
            fixture.handler = {
                SourceProviderFixture.Reply(403, "{}", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()))
            }
            val limited = assertFailsWith<BadGatewayException> { runBlocking { rig.client.download(file(github), resolved) } }
            assertEquals("The URL could not be fetched (HTTP 403)", limited.message)
            assertNotNull(rig.client.blockedUntil(SourceProvider.GITHUB))
            assertTrue(rig.warnings.isEmpty(), "a 403 is not a rejected token")
        }

    // ---- a rejected token -------------------------------------------------------------------------------------------------

    @Test
    fun `a rejected token falls back to the unauthenticated read, logs once per window, and is tried again after it`() = rig { fixture,
        rig ->
        fixture.handler = { seen -> if (seen.authorization != null) SourceProviderFixture.Reply(401,
            "{}") else SourceProviderFixture.Reply(body = gitHubItem()) }
        val first = runBlocking { rig.client.latestCommit(file(github)) }
        assertIs<CommitLookup.Found>(first.lookup, "a public file stays readable")
        assertEquals(2, first.calls)
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(1, rig.warnings.size)
        assertTrue(rig.warnings.single().contains("SOURCE_GITHUB_TOKEN") && !rig.warnings.single().contains(githubToken))

        // Inside the window the token is left alone: one plain call, no second line, no download through the API.
        fixture.requests.clear()
        val second = runBlocking { rig.client.latestCommit(file(github)) }
        assertEquals(1, second.calls)
        assertFalse(second.authenticated)
        assertEquals(listOf<String?>(null), fixture.requests.map { it.authorization })
        assertNull(runBlocking { rig.client.download(file(github), null) })
        assertEquals(1, rig.warnings.size)
        assertTrue(rig.tokens.rejected(SourceProvider.GITHUB) && !rig.tokens.inUse(SourceProvider.GITHUB))

        // After the window the token is tried once more, and the next 401 is reported once more.
        rig.now.addAndGet(SourceTokens.REJECTED_WINDOW_MILLIS + 1)
        fixture.requests.clear()
        runBlocking { rig.client.latestCommit(file(github)) }
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(2, rig.warnings.size)
    }

    @Test
    fun `a file the unauthenticated read cannot see reads as FORBIDDEN while the token is rejected, not as missing`() = rig { fixture,
        rig ->
        fixture.handler = { seen -> if (seen.authorization != null) SourceProviderFixture.Reply(401,
            "{}") else SourceProviderFixture.Reply(404, "{}") }
        assertEquals(CommitLookup.Forbidden, runBlocking { rig.client.latestCommit(file(github)) }.lookup)
        assertEquals(CommitLookup.Forbidden, runBlocking { rig.client.latestCommit(file(github)) }.lookup)
        // A provider without a token is untouched: a 404 there is a 404.
        val none = Rig(fixture, SourceHostsConfig.NONE)
        assertEquals(CommitLookup.NotFound, runBlocking { none.client.latestCommit(file(github)) }.lookup)
    }

    @Test
    fun `a download answered 401 is Rejected, noted once, and the next one is left to the unauthenticated path`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(401, "{}") }
        val resolved = ResolvedSourceFile("entities/services.json", sha)
        assertEquals(GitHostClient.Download.Rejected, runBlocking { rig.client.download(file(github), resolved) })
        assertNull(runBlocking { rig.client.download(file(github), resolved) })
        assertEquals(1, fixture.requests.size)
        assertEquals(1, rig.warnings.size)
        assertFalse(rig.warnings.single().contains(githubToken))
    }

    // ---- never printed ------------------------------------------------------------------------------------------------------

    @Test
    fun `a token never reaches a toString, a boot warning or the log line of its own rejection`() = rig { _, rig ->
        val rendered = listOf(
            bothTokens.toString(),
            SourceToken.parse(githubToken).toString(),
            bothTokens.bootWarnings().joinToString("\n"),
            rig.tokens.toString().substringBefore("@"),
        ).joinToString("\n")
        assertFalse(rendered.contains(githubToken) || rendered.contains(gitlabToken), rendered)
        assertEquals(2, bothTokens.bootWarnings().size)
        assertTrue(bothTokens.bootWarnings().all { it.contains("every signed-in user can read") })
        assertTrue(SourceHostsConfig.NONE.bootWarnings().isEmpty())
    }

    // ---- freshness ----------------------------------------------------------------------------------------------------------

    @Test
    fun `an answer is believed for 5 minutes with a token and 30 without, and the audit knows which`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val states = SourceRemoteStates(
            rig.client,
            clock = rig.now::get,
            okTtlMillis = { ttl(rig.tokens, it) },
        )
        val reference = parseSourceReference(github)
        val first = runBlocking { states.check(reference, null, refresh = false) }
        assertEquals(SourceRemoteStatus.OK, first.status)
        assertTrue(first.authenticated && first.calls == 1)

        rig.now.addAndGet(4 * 60_000L)
        assertEquals(0, runBlocking { states.check(reference, null, refresh = false) }.calls, "still believed")
        rig.now.addAndGet(2 * 60_000L)
        val stale = runBlocking { states.check(reference, null, refresh = false) }
        assertEquals(1, stale.calls, "past five minutes the authenticated answer is read again")

        // The same file with no token keeps the 30 minutes.
        val plain = Rig(fixture, SourceHostsConfig.NONE)
        val plainStates = SourceRemoteStates(
            plain.client,
            clock = plain.now::get,
            okTtlMillis = { ttl(plain.tokens, it) },
        )
        val unauthenticated = runBlocking { plainStates.check(reference, null, refresh = false) }
        assertFalse(unauthenticated.authenticated)
        plain.now.addAndGet(20 * 60_000L)
        assertEquals(0, runBlocking { plainStates.check(reference, null, refresh = false) }.calls)
    }
}
