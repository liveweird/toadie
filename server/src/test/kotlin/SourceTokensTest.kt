package ch.nokillswit

import ch.nokillswit.authz.BadGatewayException
import ch.nokillswit.infra.fetch.CommitLookup
import ch.nokillswit.infra.fetch.GitHostClient
import ch.nokillswit.infra.fetch.ResolvedSourceFile
import ch.nokillswit.infra.fetch.SourceCallBudgets
import ch.nokillswit.infra.fetch.SourceHostsConfig
import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.SourceRemoteStates
import ch.nokillswit.infra.fetch.SourceRemoteStatus
import ch.nokillswit.infra.fetch.SourceToken
import ch.nokillswit.infra.fetch.SourceTokens
import ch.nokillswit.infra.fetch.parseFetchUrl
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.fetch.resolveFetchTarget
import ch.nokillswit.infra.fetch.tokenBinding
import java.io.IOException
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The source-host tokens at the client level (2.66.0, `.claude/docs/security.md` "Source host tokens"): where a token goes and where
 * it never goes, the fixed GET templates, the fallback after every failed token-bearing read, the per-credential allowance pools, the
 * per-user budgets, the once-per-window log lines, and the shorter freshness of an authenticated answer. Local TLS fixture only (no
 * Docker, never a real provider); every token here is an obviously fake value.
 */
class SourceTokensTest {
    private val githubToken = "fake-github-token-for-tests"
    private val gitlabToken = "fake-gitlab-token-for-tests"
    private val sha = "a".repeat(40)
    private val github = "https://github.com/acme/catalog/blob/main/entities/services.json"
    private val gitlab = "https://gitlab.com/acme/platform/catalog/-/blob/main/entities/services.json"
    private val rawType = "application/vnd.github.raw+json; charset=utf-8"

    private fun file(url: String) = parseSourceReference(url) as SourceReference.RepositoryFile

    private fun gitHubItem() = """[{"sha":"$sha","commit":{"committer":{"date":"2026-12-01T10:15:30Z"}}}]"""

    private fun gitLabItem() = """[{"id":"$sha","committed_date":"2026-12-01T10:15:30.000Z"}]"""

    private fun raw(body: String) = SourceProviderFixture.Reply(body = body, headers = mapOf("Content-Type" to rawType))

    private val bothTokens = SourceHostsConfig(SourceToken.parse(githubToken), SourceToken.parse(gitlabToken))
    private val resolved = ResolvedSourceFile("entities/services.json", sha)

    /** The client, its tokens and the log lines the tokens emitted, over one fixture and one controllable clock. */
    private class Rig(fixture: SourceProviderFixture, config: SourceHostsConfig, val now: AtomicLong = AtomicLong(1_800_000_000_000L)) {
        val warnings = mutableListOf<String>()
        val tokens = SourceTokens(
            config,
            clock = now::get,
            warn = { synchronized(warnings) { warnings += it } },
            factory = { provider, token -> fixture.tokenFetcher(provider, token) },
        )
        val client = GitHostClient(fetcher = { fixture.fetcher(Duration.ofSeconds(5)) }, clock = now::get, tokens = { tokens })
    }

    private fun rig(config: SourceHostsConfig = bothTokens, block: (SourceProviderFixture, Rig) -> Unit) =
        SourceProviderFixture().use { fixture -> block(fixture, Rig(fixture, config)) }

    private fun download(rig: Rig, url: String = github, resolved: ResolvedSourceFile? = null, userId: Long? = 7L) =
        runBlocking { rig.client.download(file(url), resolved, userId) }

    // ---- where the token goes ------------------------------------------------------------------------------------------------

    @Test
    fun `a token rides only the provider's own API origin, as a bearer credential`() = rig { fixture, rig ->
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
        assertTrue(labSeen.host.startsWith("gitlab.com"))
        assertEquals("/api/v4/projects/acme%2Fplatform%2Fcatalog/repository/commits", labSeen.rawPath)
        assertEquals("Bearer $gitlabToken", labSeen.authorization)
        assertNull(labSeen.privateToken)
    }

    @Test
    fun `without a token every call is exactly the unauthenticated one`() = rig(SourceHostsConfig.NONE) { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val outcome = runBlocking { rig.client.latestCommit(file(github)) }
        assertFalse(outcome.authenticated)
        assertNull(fixture.requests.single().authorization)
        assertNull(fixture.requests.single().privateToken)
        assertEquals(GitHostClient.Download.Skipped, download(rig), "no token, no download through the API: the caller's own path")
        assertEquals(1, fixture.requests.size)
        assertFalse(rig.tokens.inUse(SourceProvider.GITHUB))
    }

    @Test
    fun `the binding refuses another port, path shape, query, host, scheme and method before a byte is sent`() = rig { fixture, _ ->
        val token = SourceToken.parse(githubToken)!!
        // A binding left on port 443 refuses the fixture's own port.
        val on443 = fixture.fetcher(Duration.ofSeconds(5), tokenBinding(SourceProvider.GITHUB, token))
        val commits = "https://api.github.com/repos/acme/catalog/commits?sha=main&path=x&per_page=1"
        assertFailsWith<BadGatewayException> { runBlocking { on443.exchange(commits) } }
        val hub = fixture.tokenFetcher(SourceProvider.GITHUB, token)
        val lab = fixture.tokenFetcher(SourceProvider.GITLAB, SourceToken.parse(gitlabToken)!!)
        val refusedByGithub = listOf(
            "https://api.github.com/repos/acme/catalog/issues?sha=main&path=x&per_page=1",
            "https://api.github.com/repos/acme/catalog/commits?sha=main&path=x",
            "https://api.github.com/repos/acme/catalog/commits?sha=main&path=x&per_page=1&extra=1",
            "https://api.github.com/repos/acme/catalog/contents/x?ref=main&extra=1",
            "https://api.github.com/repos/acme/catalog/contents?ref=main",
            "https://api.github.com/repos/acme/catalog/commits/extra?sha=main&path=x&per_page=1",
            "https://api.github.com/repos/acme/catalog/contents/x",
            "https://api.github.com/user",
            "https://raw.githubusercontent.com/acme/catalog/main/x.yaml",
            "https://github.com/acme/catalog/blob/main/x.yaml",
            "https://gitlab.com/api/v4/projects/acme%2Fcatalog/repository/commits?ref_name=main&path=x&per_page=1",
        )
        for (url in refusedByGithub) assertFailsWith<BadGatewayException>(url) { runBlocking { hub.exchange(url) } }
        val refusedByGitlab = listOf(
            "https://gitlab.com/acme/platform/catalog/-/raw/main/x.yaml",
            "https://gitlab.com/api/v4/user",
            "https://gitlab.com/api/v4/projects/acme%2Fcatalog/repository/tree?ref=main",
            "https://gitlab.com/api/v4/projects/acme%2Fcatalog/repository/files/x/raw",
            "https://gitlab.com/api/v4/projects/acme%2Fcatalog/repository/files/x/blame?ref=main",
            "https://api.github.com/repos/acme/catalog/commits?sha=main&path=x&per_page=1",
        )
        for (url in refusedByGitlab) assertFailsWith<BadGatewayException>(url) { runBlocking { lab.exchange(url) } }
        assertTrue(fixture.requests.isEmpty(), "nothing was sent: ${fixture.requests}")

        // The interceptor itself, straight: the wrong method and the wrong scheme never get as far as a connection.
        val direct = OkHttpClient.Builder().also(tokenBinding(SourceProvider.GITHUB, token)).build()
        val post = Request.Builder().url(commits).post("{}".toRequestBody()).build()
        val plainHttp = Request.Builder().url(commits.replace("https:", "http:")).get().build()
        val otherPort = Request.Builder().url(commits.replace("api.github.com", "api.github.com:8443")).get().build()
        for (request in listOf(post, plainHttp,
            otherPort)) assertFailsWith<IOException>(request.url.toString()) { direct.newCall(request).execute() }
    }

    @Test
    fun `a redirect answer is not followed and the token goes nowhere else`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(302, "",
            mapOf("Location" to "https://raw.githubusercontent.com/acme/catalog/main/x")) }
        val failed = assertIs<GitHostClient.Download.Failed>(download(rig, resolved = resolved))
        assertEquals(GitHostClient.STATUS_REDIRECT, failed.status)
        assertEquals(1, fixture.requests.size, "the Location was not requested")
        assertTrue(fixture.requests.single().host.startsWith("api.github.com"))
        fixture.requests.clear()
        assertEquals(CommitLookup.Unavailable, runBlocking { rig.client.latestCommit(file(github)) }.lookup)
        assertEquals(1, fixture.requests.size)
    }

    // ---- the fixed templates -----------------------------------------------------------------------------------------------------

    @Test
    fun `a download reads the one fixed template for the resolved commit and path`() = rig { fixture, rig ->
        fixture.handler = { raw("title: services") }
        val hub = assertIs<GitHostClient.Download.Content>(download(rig, resolved = resolved))
        assertEquals("title: services", hub.fetched.content)
        assertTrue(hub.atRevision)
        val hubSeen = fixture.requests.single()
        assertEquals("/repos/acme/catalog/contents/entities/services.json", hubSeen.rawPath)
        assertEquals("ref=$sha", hubSeen.rawQuery)
        assertEquals("application/vnd.github.raw+json", hubSeen.accept)
        assertEquals("Bearer $githubToken", hubSeen.authorization)

        fixture.requests.clear()
        fixture.handler = { SourceProviderFixture.Reply(body = "title: gitlab") }
        assertIs<GitHostClient.Download.Content>(download(rig, gitlab, resolved))
        val labSeen = fixture.requests.single()
        assertEquals("/api/v4/projects/acme%2Fplatform%2Fcatalog/repository/files/entities%2Fservices.json/raw", labSeen.rawPath)
        assertEquals("ref=$sha", labSeen.rawQuery)
        assertEquals("Bearer $gitlabToken", labSeen.authorization)
    }

    @Test
    fun `an address can only fill the project, ref and path of a template, and a dot segment is refused`() {
        val hostile = SourceReference.RepositoryFile(SourceProvider.GITHUB, "github.com", "own er/re&po", listOf("main"), 1, false)
        for (provider in listOf(SourceProvider.GITHUB, SourceProvider.GITLAB)) {
            val url = GitHostClient.contentApiUrl(hostile.copy(provider = provider), "ref&x=1#frag?/../%2e", "a b/c?d#e&f=g/h%2Fi/ü")
                .toHttpUrl()
            assertEquals("https", url.scheme)
            assertEquals(if (provider == SourceProvider.GITLAB) "gitlab.com" else "api.github.com", url.host)
            assertEquals(listOf("ref"), url.queryParameterNames.toList(), "the one query value is the ref")
            assertEquals("ref&x=1#frag?/../%2e", url.queryParameter("ref"))
            assertNull(url.fragment)
            assertFalse(url.pathSegments.any { it == ".." || it == "." }, url.encodedPath)
            for ((ref, path) in listOf("main" to "a/../b", "main" to "./a", "main" to "a//b", "main" to "..")) {
                val built = hostile.copy(provider = provider)
                assertFailsWith<IllegalArgumentException>("$provider $path") { GitHostClient.contentApiUrl(built, ref, path) }
                assertFailsWith<IllegalArgumentException>("$provider $path") { GitHostClient.contentUrl(built, path, sha) }
            }
            assertFailsWith<IllegalArgumentException> { GitHostClient.contentApiUrl(hostile.copy(provider = provider,
                project = "a/../b"), "main", "x") }
        }
    }

    @Test
    fun `brackets in a built path are percent-encoded in every builder, and pass the production resolver`() = rig { fixture, rig ->
        val bracketed = SourceReference.RepositoryFile(SourceProvider.GITHUB, "github.com", "acme/cat[a]log", listOf("main"), 1, false)
        val publicAddress = listOf(InetAddress.getByName("8.8.8.8"))
        for (provider in listOf(SourceProvider.GITHUB, SourceProvider.GITLAB)) {
            val built = bracketed.copy(provider = provider)
            for (url in listOf(GitHostClient.contentApiUrl(built, "re[f]", "dir[1]/a]b.yaml"), GitHostClient.contentUrl(built,
                "dir[1]/a]b.yaml", sha))) {
                assertFalse('[' in url || ']' in url, url)
                assertTrue("%5B" in url && "%5D" in url, url)
                parseFetchUrl(url)
                resolveFetchTarget(url) { publicAddress }
            }
        }
        // Through a real lookup and a real download: the server's own address is accepted by the guard it goes through.
        fixture.handler = { seen ->
            if (seen.rawPath.endsWith("/commits")) SourceProviderFixture.Reply(body = gitHubItem()) else raw("ok: 1")
        }
        val reference = file("https://github.com/acme/catalog/blob/main/dir%5B1%5D/a.yaml")
        assertIs<CommitLookup.Found>(runBlocking { rig.client.latestCommit(reference) }.lookup)
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(reference, ResolvedSourceFile("dir[1]/a.yaml", sha),
            7L) })
        assertTrue(fixture.requests.all { '[' !in it.rawPath && '[' !in it.rawQuery.orEmpty() }, fixture.requests.toString())
        assertEquals("/repos/acme/catalog/contents/dir%5B1%5D/a.yaml", fixture.requests.last().rawPath)
    }

    @Test
    fun `without a resolved commit each ref and path split is tried in turn, and a pinned commit is its own ref`() = rig { fixture, rig ->
        fixture.handler = { seen -> if (seen.rawQuery == "ref=main") SourceProviderFixture.Reply(404, "{}") else raw("ok: 1") }
        val split = assertIs<GitHostClient.Download.Content>(download(rig))
        assertFalse(split.atRevision, "no commit was resolved: the content is not tied to one")
        assertEquals(listOf("ref=main", "ref=main%2Fentities"), fixture.requests.map { it.rawQuery })
        fixture.requests.clear()
        assertIs<GitHostClient.Download.Content>(download(rig, "https://github.com/acme/catalog/blob/$sha/entities/services.json"))
        assertEquals("ref=$sha", fixture.requests.single().rawQuery)
    }

    @Test
    fun `GitHub bodies are accepted by media type alone, so a directory or a submodule is not a file`() = rig { fixture, rig ->
        val directory = """[{"type":"file","sha":"$sha","path":"entities/a.json","git_url":"https://api.github.com/x"}]"""
        val submodule = """{"type":"submodule","sha":"$sha","path":"entities","submodule_git_url":"https://example.org/x.git"}"""
        for (body in listOf(directory, submodule)) {
            fixture.handler = { SourceProviderFixture.Reply(body = body,
                headers = mapOf("Content-Type" to "application/json; charset=utf-8")) }
            val failed = assertIs<GitHostClient.Download.Failed>(download(rig, resolved = resolved))
            assertEquals(GitHostClient.STATUS_NOT_A_FILE, failed.status)
        }
        // No Content-Type at all is not the raw type either.
        fixture.handler = { SourceProviderFixture.Reply(body = "title: x") }
        assertIs<GitHostClient.Download.Failed>(download(rig, resolved = resolved))
        // A file whose own content looks like anything at all is served: its body is never inspected.
        val entities = """[{"type":"file","sha":"$sha","path":"a","git_url":"x"}]"""
        fixture.handler = { raw(entities) }
        assertEquals(entities, assertIs<GitHostClient.Download.Content>(download(rig, resolved = resolved)).fetched.content)
        fixture.handler = { SourceProviderFixture.Reply(body = "title: gitlab") }
        assertIs<GitHostClient.Download.Content>(download(rig, gitlab, resolved))
    }

    // ---- every failure falls back (the caller runs the plain path), and says why ----------------------------------------------

    @Test
    fun `every failed token-bearing read is a Failed with a fixed label, never an exception`() = rig { fixture, rig ->
        val limited = mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to (rig.now.get() / 1_000 + 600).toString())
        val cases = listOf(
            SourceProviderFixture.Reply(403, "{}") to "HTTP_403",
            SourceProviderFixture.Reply(404, "{}") to "HTTP_404",
            SourceProviderFixture.Reply(429, "{}", mapOf("Retry-After" to "5")) to "HTTP_429",
            SourceProviderFixture.Reply(500, "boom $githubToken") to "HTTP_500",
            SourceProviderFixture.Reply(403, "{}", limited) to "HTTP_403",
            SourceProviderFixture.Reply(302, "", mapOf("Location" to "https://x.example/")) to GitHostClient.STATUS_REDIRECT,
        )
        for ((reply, label) in cases) {
            val fresh = Rig(fixture, bothTokens, rig.now)
            fixture.handler = { reply }
            val failed = assertIs<GitHostClient.Download.Failed>(download(fresh, resolved = resolved), label)
            assertEquals(label, failed.status)
            assertEquals(1, failed.calls)
        }
        // A five-segment branch: four candidates, none holds the file.
        val deep = "https://github.com/acme/catalog/blob/a/b/c/d/e/file.yaml"
        fixture.requests.clear()
        fixture.handler = { SourceProviderFixture.Reply(404, "{}") }
        val missing = assertIs<GitHostClient.Download.Failed>(download(Rig(fixture, bothTokens), deep))
        assertEquals(GitHostClient.MAX_REF_CANDIDATES, missing.calls)
        // A provider that never answers: the per-call bound turns it into a TIMEOUT-class failure, not an exception.
        val slow = SourceTokens(bothTokens, factory = { provider, token -> fixture.tokenFetcher(provider, token, Duration.ofMillis(300)) })
        fixture.handler = { SourceProviderFixture.Reply(body = "x", delayMillis = 1_500) }
        val client = GitHostClient(fetcher = { fixture.fetcher() }, tokens = { slow })
        assertIs<GitHostClient.Download.Failed>(runBlocking { client.download(file(github), resolved, 7L) })
    }

    @Test
    fun `a rejected token falls back to the unauthenticated read, logs once per window, and is tried again after it`() = rig { fixture,
        rig ->
        fixture.handler = { seen ->
            if (seen.authorization != null) SourceProviderFixture.Reply(401, "{}") else SourceProviderFixture.Reply(body = gitHubItem())
        }
        val first = runBlocking { rig.client.latestCommit(file(github)) }
        assertIs<CommitLookup.Found>(first.lookup, "a public file stays readable")
        assertEquals(2, first.calls)
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(1, rig.warnings.size)
        assertTrue(rig.warnings.single().contains("SOURCE_GITHUB_TOKEN") && !rig.warnings.single().contains(githubToken))

        fixture.requests.clear()
        val second = runBlocking { rig.client.latestCommit(file(github)) }
        assertEquals(1, second.calls)
        assertFalse(second.authenticated)
        assertEquals(GitHostClient.Download.Skipped, download(rig))
        assertEquals(1, rig.warnings.size)
        assertTrue(rig.tokens.rejected(SourceProvider.GITHUB) && !rig.tokens.inUse(SourceProvider.GITHUB))

        rig.now.addAndGet(SourceTokens.REJECTED_WINDOW_MILLIS + 1)
        fixture.requests.clear()
        runBlocking { rig.client.latestCommit(file(github)) }
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(2, rig.warnings.size)
    }

    @Test
    fun `a 403 on a lookup is retried without the token, warns once, and does not reject the token`() = rig { fixture, rig ->
        fixture.handler = { seen ->
            if (seen.authorization != null) SourceProviderFixture.Reply(403, "{}") else SourceProviderFixture.Reply(body = gitHubItem())
        }
        val first = runBlocking { rig.client.latestCommit(file(github)) }
        assertIs<CommitLookup.Found>(first.lookup)
        assertEquals(2, first.calls)
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(1, rig.warnings.size)
        assertTrue("SOURCE_GITHUB_TOKEN" in rig.warnings.single() && "scope" in rig.warnings.single() &&
            githubToken !in rig.warnings.single())
        assertFalse(rig.tokens.rejected(SourceProvider.GITHUB), "one repository's 403 must not reject the token for everyone")
        assertTrue(rig.tokens.inUse(SourceProvider.GITHUB))
        // Another file: the token is tried again (not rejected), the warning is spaced.
        fixture.requests.clear()
        runBlocking { rig.client.latestCommit(file("https://github.com/acme/other/blob/main/x.json")) }
        assertEquals(listOf("Bearer $githubToken", null), fixture.requests.map { it.authorization })
        assertEquals(1, rig.warnings.size)
        // A download's 403 falls back the same way, and is spaced too.
        assertEquals("HTTP_403", assertIs<GitHostClient.Download.Failed>(download(rig, resolved = resolved)).status)
        assertEquals(1, rig.warnings.size)
    }

    @Test
    fun `with the checks switched off no token is ever used for a last-commit lookup`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get, checksEnabled = false)
        assertTrue(rig.tokens.inUse(SourceProvider.GITHUB), "a token IS configured")
        val state = runBlocking { states.check(parseSourceReference(github), refresh = true, userId = 7L) }
        assertEquals(SourceRemoteStatus.DISABLED, state.status)
        val lookup = assertNotNull(runBlocking { states.lookupForFetch(github, userId = 7) })
        assertNull(lookup.state)
        assertNull(lookup.contentUrl)
        assertEquals(0, lookup.calls)
        assertTrue(fixture.requests.isEmpty(), "not one request, authenticated or not")
    }

    @Test
    fun `a file only the token could read is FORBIDDEN while the token is rejected, believed only for the window`() =
        rig { fixture, rig ->
            fixture.handler = { seen ->
                if (seen.authorization != null) SourceProviderFixture.Reply(401, "{}") else SourceProviderFixture.Reply(404, "{}")
            }
            val states = SourceRemoteStates(rig.client, clock = rig.now::get)
            val reference = parseSourceReference(github)
            val first = runBlocking { states.check(reference, refresh = false, userId = 7L) }
            assertEquals(SourceRemoteStatus.FORBIDDEN, first.status)
            rig.now.addAndGet(5 * 60_000L)
            fun calls() = runBlocking { states.check(reference, refresh = false, userId = 7L) }.calls
            assertEquals(0, calls(), "believed inside the rejection window")
            rig.now.addAndGet(5 * 60_000L + 1)
            fixture.requests.clear()
            assertTrue(calls() > 0, "past the window the answer is read again")
            assertEquals("Bearer $githubToken", fixture.requests.first().authorization, "and the token is tried once more")
            // A FORBIDDEN that is the provider's own is believed for the full hour.
            val plain = Rig(fixture, SourceHostsConfig.NONE)
            fixture.handler = { SourceProviderFixture.Reply(403, "{}") }
            val plainStates = SourceRemoteStates(plain.client, clock = plain.now::get)
            assertEquals(SourceRemoteStatus.FORBIDDEN, runBlocking { plainStates.check(reference, refresh = false, userId = 7L) }.status)
            plain.now.addAndGet(SourceTokens.REJECTED_WINDOW_MILLIS + 1)
            assertEquals(0, runBlocking { plainStates.check(reference, refresh = false, userId = 7L) }.calls)
        }

    // ---- allowances and budgets ---------------------------------------------------------------------------------------------------

    @Test
    fun `the allowance is kept per credential, so a spent unauthenticated pool never blocks the token and the reverse`() =
        SourceProviderFixture().use { fixture ->
            val now = AtomicLong(1_800_000_000_000L)
            val withToken = SourceTokens(bothTokens, clock = now::get, warn = {}, factory = { p, t -> fixture.tokenFetcher(p, t) })
            var current = SourceTokens.NONE
            val client = GitHostClient(fetcher = { fixture.fetcher() }, clock = now::get, tokens = { current })
            val reset = (now.get() / 1_000 + 900).toString()
            val spent = mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset)

            // The unauthenticated pool is spent.
            fixture.handler = { seen -> if (seen.authorization == null) SourceProviderFixture.Reply(403, "{}",
                spent) else SourceProviderFixture.Reply(body = gitHubItem()) }
            assertIs<CommitLookup.RateLimited>(runBlocking { client.latestCommit(file(github)) }.lookup)
            assertNotNull(client.blockedUntil(SourceProvider.GITHUB, authenticated = false))
            assertNull(client.blockedUntil(SourceProvider.GITHUB, authenticated = true))
            current = withToken
            assertIs<CommitLookup.Found>(runBlocking { client.latestCommit(file(github)) }.lookup, "the token's own pool is untouched")
            assertIs<GitHostClient.Download.Content>(
                run {
                    fixture.handler = { raw("ok: 1") }
                    runBlocking { client.download(file(github), resolved, 7L) }
                },
            )

            // Time passes (the unauthenticated block ends); now the token's pool is spent and the unauthenticated one is not.
            now.addAndGet(1_000_000L)
            fixture.handler = { seen -> if (seen.authorization != null) SourceProviderFixture.Reply(429, "{}",
                mapOf("Retry-After" to "120")) else SourceProviderFixture.Reply(body = gitHubItem()) }
            val other = file("https://github.com/acme/other/blob/main/x.json")
            assertIs<CommitLookup.RateLimited>(runBlocking { client.latestCommit(other) }.lookup)
            assertNotNull(client.blockedUntil(SourceProvider.GITHUB, authenticated = true))
            fixture.requests.clear()
            val next = runBlocking { client.latestCommit(file("https://github.com/acme/third/blob/main/x.json")) }
            assertIs<CommitLookup.Found>(next.lookup)
            assertNull(fixture.requests.single().authorization, "the spent token pool is skipped, the plain one used")
            // A download against a blocked token pool is not attempted at all.
            fixture.requests.clear()
            assertEquals(GitHostClient.Download.Skipped, runBlocking { client.download(file(github), resolved, 7L) })
            assertTrue(fixture.requests.isEmpty())
        }

    @Test
    fun `a user's token budget is charged per call, stops the token at 300 an hour, and spares the plain one`() = rig { fixture, rig ->
        fixture.handler = { raw("ok: 1") }
        val userId = 4_242L
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github), resolved, userId) })
        assertEquals(1, rig.client.budgets.spent(userId, token = true))
        assertEquals(0, rig.client.budgets.spent(userId, token = false))
        rig.client.budgets.spend(userId, token = true, calls = SourceCallBudgets.TOKEN_CALLS_PER_USER - 1)
        fixture.requests.clear()
        assertEquals(GitHostClient.Download.Skipped, runBlocking { rig.client.download(file(github), resolved, userId) })
        assertTrue(fixture.requests.isEmpty(), "a spent token budget means the plain path, with no call")
        // Another user is not affected; a window that ended frees the budget.
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github), resolved, userId + 1) })
        rig.now.addAndGet(SourceCallBudgets.WINDOW_MILLIS + 1)
        assertIs<GitHostClient.Download.Content>(runBlocking { rig.client.download(file(github), resolved, userId) })
        // A lookup whose token budget is spent goes on without the token.
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        fixture.requests.clear()
        val plain = runBlocking { rig.client.latestCommit(file(github), allowed = { token -> !token }) }
        assertFalse(plain.authenticated)
        assertNull(fixture.requests.single().authorization)
    }

    @Test
    fun `a page check is charged to its caller, and past the token budget shows the last state without any call`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get)
        val reference = parseSourceReference(github)
        assertEquals(SourceRemoteStatus.OK, runBlocking { states.check(reference, refresh = false, userId = 7L) }.status)
        assertEquals(1, rig.client.pageBudgets.spent(7L, token = true))
        assertEquals(0, rig.client.budgets.spent(7L, token = true), "browsing never spends what a private fetch needs")
        rig.client.pageBudgets.spend(7L, token = true, calls = SourceCallBudgets.TOKEN_CALLS_PER_USER)
        fixture.requests.clear()
        val fresh = runBlocking { states.check(reference, refresh = true, userId = 7L) }
        assertEquals(SourceRemoteStatus.OK to 0, fresh.status to fresh.calls, "a fresh answer is still shown")
        assertEquals(1, runBlocking { states.check(reference, refresh = true, userId = 8L) }.calls, "its refresh slot was left to others")
        fixture.requests.clear()
        val readAt = rig.now.get()
        rig.now.addAndGet(SourceRemoteStates.OK_TTL_AUTHENTICATED_MILLIS + 1)
        val stale = runBlocking { states.check(reference, refresh = true, userId = 7L) }
        assertEquals(SourceRemoteStatus.UNAVAILABLE to sha, stale.status to stale.revision, "the last good commit, never as current")
        assertEquals(readAt, stale.checkedAt, "with the time it was read")
        val unknown = parseSourceReference("https://github.com/acme/private/blob/main/x.json")
        assertEquals(SourceRemoteStatus.UNAVAILABLE, runBlocking { states.check(unknown, refresh = false, userId = 7L) }.status)
        assertTrue(fixture.requests.isEmpty(), "a spent budget sends nothing")
        // Another user is unaffected, and what they read is theirs to pay for.
        assertEquals(1, runBlocking { states.check(reference, refresh = false, userId = 8L) }.calls)
        assertEquals(2, rig.client.pageBudgets.spent(8L, token = true))
    }

    @Test
    fun `checks asked at once stop at the budget, because each call is charged as it leaves`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem(), delayMillis = 20) }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get)
        val left = 5
        rig.client.pageBudgets.spend(7L, token = true, calls = SourceCallBudgets.TOKEN_CALLS_PER_USER - left)
        val answers = runBlocking(Dispatchers.IO) {
            List(30) { n ->
                val reference = parseSourceReference("https://github.com/acme/repo$n/blob/main/x.json")
                async { states.check(reference, refresh = false, userId = 7L) }
            }.awaitAll()
        }
        // Two lookups run at a time and both may pass the test before either is charged: at most one call over.
        assertTrue(fixture.requests.size in left..left + 1, "${fixture.requests.size} calls")
        assertTrue(fixture.requests.all { it.authorization != null }, "never a tokenless guess")
        assertEquals(30 - fixture.requests.size, answers.count { it.status == SourceRemoteStatus.UNAVAILABLE })
    }

    @Test
    fun `page checks stuck on a slow provider do not hold up a token-bearing download`() = rig { fixture, rig ->
        val release = CountDownLatch(1)
        fixture.handler = { seen ->
            if (seen.authorization == null) release.await(20, TimeUnit.SECONDS)
            SourceProviderFixture.Reply(body = "private", headers = mapOf("Content-Type" to rawType))
        }
        // A client whose lookups carry no token: GitLab has none in this configuration.
        val tokens = SourceTokens(SourceHostsConfig(SourceToken.parse(githubToken), null), clock = rig.now::get, warn = {},
            factory = { provider, token -> fixture.tokenFetcher(provider, token) })
        val client = GitHostClient(fetcher = { fixture.fetcher() }, clock = rig.now::get, tokens = { tokens })
        val states = SourceRemoteStates(client, clock = rig.now::get)
        runBlocking(Dispatchers.IO) {
            val checks = List(6) { n ->
                val reference = parseSourceReference("https://gitlab.com/acme/repo$n/-/blob/main/x.json")
                async { states.check(reference, refresh = false, userId = 7L) }
            }
            while (fixture.requests.count { it.authorization == null } < GitHostClient.MAX_CONCURRENT_CALLS) delay(5)
            try {
                assertIs<GitHostClient.Download.Content>(client.download(file(github), resolved, userId = 8L))
            } finally {
                release.countDown()
                checks.awaitAll()
            }
        }
    }

    @Test
    fun `a file not found without the token that is in use is believed for a minute, not for an hour`() = rig { fixture, rig ->
        fixture.handler = { seen ->
            if (seen.authorization != null) SourceProviderFixture.Reply(body = gitHubItem()) else SourceProviderFixture.Reply(404, "{}")
        }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get)
        rig.client.budgets.spend(7L, token = true, calls = SourceCallBudgets.TOKEN_CALLS_PER_USER)
        val lookup = assertNotNull(runBlocking { states.lookupForFetch(github, userId = 7L, budgetMillis = 5_000L) })
        assertEquals(SourceRemoteStatus.NOT_FOUND, assertNotNull(lookup.state).status)
        assertFalse(lookup.authenticated)
        rig.now.addAndGet(SourceRemoteStates.UNAVAILABLE_TTL_MILLIS + 1)
        val other = runBlocking { states.check(parseSourceReference(github), refresh = false, userId = 8L) }
        assertEquals(SourceRemoteStatus.OK, other.status, "one user's spent budget must not hide a private file from the others")
        assertTrue(other.authenticated)
    }

    @Test
    fun `an answer the plain retry gave is not marked as the token's and keeps the 30 minutes`() = rig { fixture, rig ->
        fixture.handler = { seen ->
            if (seen.authorization != null) SourceProviderFixture.Reply(403, "{}") else SourceProviderFixture.Reply(body = gitHubItem())
        }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get)
        val reference = parseSourceReference(github)
        val first = runBlocking { states.check(reference, refresh = false, userId = 7L) }
        assertEquals(SourceRemoteStatus.OK to 2, first.status to first.calls)
        assertFalse(first.authenticated)
        assertEquals(1, rig.client.pageBudgets.spent(7L, token = true), "only the call that carried the token is charged")
        rig.now.addAndGet(SourceRemoteStates.OK_TTL_AUTHENTICATED_MILLIS + 1)
        assertEquals(0, runBlocking { states.check(reference, refresh = false, userId = 7L) }.calls)
    }

    @Test
    fun `downloads waiting for a permit leave a token alone that was rejected meanwhile`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(401, "{}", delayMillis = 300) }
        val results = runBlocking(Dispatchers.IO) {
            List(8) { n -> async { rig.client.download(file(github), resolved, userId = 100L + n) } }.awaitAll()
        }
        val sent = fixture.requests.size
        assertEquals(1, sent, "only the one call already in flight")
        assertTrue(results.none { it is GitHostClient.Download.Content })
        assertEquals(1, rig.warnings.size)
    }

    // ---- never printed ----------------------------------------------------------------------------------------------------------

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

    // ---- freshness ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `an answer is believed for 5 minutes with a token and 30 without`() = rig { fixture, rig ->
        fixture.handler = { SourceProviderFixture.Reply(body = gitHubItem()) }
        val states = SourceRemoteStates(rig.client, clock = rig.now::get)
        val reference = parseSourceReference(github)
        val first = runBlocking { states.check(reference, refresh = false, userId = 7L) }
        assertEquals(SourceRemoteStatus.OK, first.status)
        assertTrue(first.authenticated && first.calls == 1)
        rig.now.addAndGet(4 * 60_000L)
        assertEquals(0, runBlocking { states.check(reference, refresh = false, userId = 7L) }.calls, "still believed")
        rig.now.addAndGet(2 * 60_000L)
        assertEquals(1, runBlocking { states.check(reference, refresh = false, userId = 7L) }.calls,
            "past five minutes the authenticated answer is read again")

        val plain = Rig(fixture, SourceHostsConfig.NONE)
        val plainStates = SourceRemoteStates(plain.client, clock = plain.now::get)
        assertFalse(runBlocking { plainStates.check(reference, refresh = false, userId = 7L) }.authenticated)
        plain.now.addAndGet(20 * 60_000L)
        assertEquals(0, runBlocking { plainStates.check(reference, refresh = false, userId = 7L) }.calls)
    }
}
