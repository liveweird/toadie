package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.infra.fetch.FetchUrlRequest
import ch.nokillswit.infra.fetch.FetchUrlResponse
import ch.nokillswit.infra.fetch.FetchUrlWithSourceResponse
import ch.nokillswit.infra.fetch.GitHostClient
import ch.nokillswit.infra.fetch.GitHostClientKey
import ch.nokillswit.infra.fetch.SourceHostsConfig
import ch.nokillswit.infra.fetch.SourceToken
import ch.nokillswit.infra.fetch.SourceTokens
import ch.nokillswit.infra.fetch.SourceTokensKey
import ch.nokillswit.infra.fetch.UrlFetcherKey
import ch.nokillswit.infra.fetch.sourceLocationKey
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The three fetch routes with a source-host token (2.66.0, `.claude/docs/security.md` "Source host tokens"): with a token the content
 * comes through the provider's API for the resolved ref and path and the audit says so (provider, project, authenticated — never the
 * address, ref or path); without one it is the unchanged public fetch; and after ANY failed token-bearing read the public file is still
 * importable. The provider is the local TLS fixture, never a real one; the tokens are obviously fake.
 */
class SourceTokenFetchRoutesTest {
    private val token = "fake-github-token-for-routes-test"
    private val gitlabToken = "fake-gitlab-token-for-routes-test"
    private val sha = "3".repeat(40)
    private val rawType = "application/vnd.github.raw+json; charset=utf-8"
    private val githubOnly get() = SourceHostsConfig(SourceToken.parse(token), null)
    private val gitlabOnly get() = SourceHostsConfig(null, SourceToken.parse(gitlabToken))

    private fun marker() = "stk-${UUID.randomUUID().toString().substring(0, 8)}"

    private val commitBody = """[{"sha":"$sha","commit":{"committer":{"date":"2026-12-01T10:15:30Z"}}}]"""

    /** The app, a signed-in ADMIN (and its id), the fixture, the log lines of the tokens, and the shared provider client. */
    private class Env(
        val admin: HttpClient,
        val adminId: Long,
        val fixture: SourceProviderFixture,
        val warnings: MutableList<String>,
        val client: GitHostClient,
        val app: ApplicationTestBuilder,
    )

    private fun withApp(config: SourceHostsConfig, block: suspend Env.() -> Unit) = SourceProviderFixture().use { fixture ->
        val warnings = mutableListOf<String>()
        var shared: GitHostClient? = null
        testApplication {
            configureApp()
            application {
                attributes.put(UrlFetcherKey, fixture.fetcher(Duration.ofSeconds(5)))
                attributes.put(
                    SourceTokensKey,
                    SourceTokens(
                        config,
                        warn = { synchronized(warnings) { warnings += it } },
                        factory = { provider, secret -> fixture.tokenFetcher(provider, secret, Duration.ofMillis(800)) },
                    ),
                )
                shared = attributes[GitHostClientKey]
            }
            startApplication()
            val email = uniqueEmail("stk")
            val id = TestUsers.seed(email = email, password = "pw", role = UserRole.ADMIN)
            Env(authedClient(email, "pw"), id.toLong(), fixture, warnings, checkNotNull(shared), this).block()
        }
    }

    private fun raw(body: String) = SourceProviderFixture.Reply(body = body, headers = mapOf("Content-Type" to rawType))

    /** Token-bearing requests answer [onToken]; the plain ones are a public repository: commits, and [content] everywhere else. */
    private fun serve(fixture: SourceProviderFixture, content: String,
        onToken: (SourceProviderFixture.Seen) -> SourceProviderFixture.Reply) {
        fixture.handler = { seen ->
            when {
                seen.authorization != null -> onToken(seen)
                seen.host.startsWith("api.github.com") &&
                    seen.rawPath.endsWith("/commits") -> SourceProviderFixture.Reply(body = commitBody)
                else -> SourceProviderFixture.Reply(body = content)
            }
        }
    }

    private fun healthyToken(content: String): (SourceProviderFixture.Seen) -> SourceProviderFixture.Reply = { seen ->
        if (seen.rawPath.endsWith("/commits")) SourceProviderFixture.Reply(body = commitBody) else raw(content)
    }

    private fun ch.qos.logback.classic.spi.ILoggingEvent.rendered() = keyValuePairs.joinToString { "${it.key}=${it.value}" }

    private suspend fun HttpClient.fetch(path: String, url: String): HttpResponse = postJson(path, FetchUrlRequest(url))

    private fun plainReply(body: String) = SourceProviderFixture.Reply(body = body)

    private val routes = listOf("/api/v1/files/fetch", "/api/v1/entities/fetch", "/api/v1/blueprints/fetch")

    @Test
    fun `with a token the entity, file and blueprint fetches read through the provider API and say so in the audit`() =
        withApp(githubOnly) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/secret-dir/entity.json"
            fixture.handler = { healthyToken("""{"title":"from the API"}""")(it) }
            withAuditCapture { capture ->
                val entity = admin.fetch("/api/v1/entities/fetch", url)
                assertEquals(HttpStatusCode.OK, entity.status)
                val fetched = entity.body<FetchUrlWithSourceResponse>()
                assertEquals("""{"title":"from the API"}""", fetched.content)
                assertEquals(sha, assertNotNull(fetched.source).revision, "the content is tied to the commit the lookup named")
                assertEquals(
                    listOf("/repos/$project/commits", "/repos/$project/contents/secret-dir/entity.json"),
                    fixture.requests.map { it.rawPath },
                )
                assertEquals("ref=$sha", fixture.requests.last().rawQuery)
                assertTrue(fixture.requests.all { it.host.startsWith("api.github.com") && it.authorization == "Bearer $token" })
                for (path in routes.filterNot { it.contains("entities") }) {
                    val response = admin.fetch(path, url)
                    assertEquals(HttpStatusCode.OK, response.status, path)
                    assertEquals("""{"title":"from the API"}""", response.body<FetchUrlResponse>().content)
                }
                assertTrue(fixture.requests.none { it.host.startsWith("raw.githubusercontent.com") })
                for (event in listOf("entity.fetched", "catalog_file.fetched", "blueprint.fetched")) {
                    val audited = capture.events.single { it.message == event && it.hasKeyValue("project", project) }
                    assertTrue(audited.hasKeyValue("provider", "GITHUB") && audited.hasKeyValue("authenticated", true), audited.rendered())
                    assertFalse(listOf(token, "secret-dir", "entity.json", sha, "main").any { it in audited.rendered() },
                        audited.rendered())
                }
                val checked = capture.events.single { it.message == "entity_source.remote_checked" && it.hasKeyValue("project", project) }
                assertTrue(checked.hasKeyValue("authenticated", true), checked.rendered())
                assertTrue(capture.events.none { it.message == "source.token_download_failed" && it.hasKeyValue("project", project) })
            }
            assertTrue(warnings.isEmpty())
        }

    @Test
    fun `a GitLab token goes to the gitlab dot com API only, and a rejection falls back to the public file`() =
        withApp(gitlabOnly) {
            val project = "${marker()}/proj"
            val url = "https://gitlab.com/$project/-/raw/main/entity.yaml"
            fixture.handler = { SourceProviderFixture.Reply(body = "title: from gitlab") }
            val ok = admin.fetch("/api/v1/files/fetch", url)
            assertEquals("title: from gitlab", ok.body<FetchUrlResponse>().content)
            val seen = fixture.requests.single()
            assertEquals("Bearer $gitlabToken", seen.authorization)
            assertEquals("/api/v4/projects/${project.replace("/", "%2F")}/repository/files/entity.yaml/raw", seen.rawPath)

            // GitLab answers 401 to a bad Bearer token: the public file is still imported, one line is logged.
            fixture.requests.clear()
            fixture.handler = { seen2 ->
                if (seen2.authorization != null) SourceProviderFixture.Reply(401, "{}") else plainReply("title: public")
            }
            val fallback = admin.fetch("/api/v1/files/fetch", url)
            assertEquals(HttpStatusCode.OK, fallback.status)
            assertEquals("title: public", fallback.body<FetchUrlResponse>().content)
            assertEquals(listOf("/api/v4/projects/${project.replace("/", "%2F")}/repository/files/entity.yaml/raw",
                "/$project/-/raw/main/entity.yaml"), fixture.requests.map { it.rawPath })
            assertEquals(1, warnings.size)
            assertTrue("SOURCE_GITLAB_TOKENS" in warnings.single() && gitlabToken !in warnings.single())
        }

    @Test
    fun `without a token the fetch is the public one and the audit says authenticated false`() =
        withApp(SourceHostsConfig.NONE) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/entity.json"
            fixture.handler = { seen ->
                SourceProviderFixture.Reply(body = if (seen.host.startsWith("api.github.com")) commitBody else "public: true")
            }
            withAuditCapture { capture ->
                val response = admin.fetch("/api/v1/entities/fetch", url)
                assertEquals("public: true", response.body<FetchUrlWithSourceResponse>().content)
                assertEquals(listOf("api.github.com", "raw.githubusercontent.com"), fixture.requests.map { it.host.substringBefore(':') })
                assertEquals("/$project/$sha/entity.json", fixture.requests.last().rawPath,
                    "the unchanged read at the commit, on the raw host")
                assertTrue(fixture.requests.all { it.authorization == null && it.privateToken == null })
                val audited = capture.events.single { it.message == "entity.fetched" && it.hasKeyValue("project", project) }
                assertTrue(audited.hasKeyValue("authenticated", false), audited.rendered())
            }
            assertTrue(warnings.isEmpty())
        }

    @Test
    fun `a token the provider rejects on the very first call leaves the public file readable on every route, logs once`() =
        withApp(githubOnly) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/entity.json"
            serve(fixture, "public: true") { SourceProviderFixture.Reply(401, """{"message":"Bad credentials"}""") }
            // The files route is the FIRST caller: no lookup, one rejected API call, then the public address.
            val first = admin.fetch("/api/v1/files/fetch", url)
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals("public: true", first.body<FetchUrlResponse>().content)
            for (path in routes.drop(1)) {
                val response = admin.fetch(path, url)
                assertEquals(HttpStatusCode.OK, response.status, path)
            }
            assertEquals(1, fixture.requests.count { it.authorization != null },
                "one rejected call; the window then leaves the token alone")
            assertEquals(1, warnings.size)
            assertTrue("SOURCE_GITHUB_TOKEN" in warnings.single() && token !in warnings.single(), warnings.single())
        }

    @Test
    fun `a public file stays importable after any failed token-bearing read, and each failure is audited without address or token`() {
        val limited = mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to ((System.currentTimeMillis() / 1_000) + 600).toString())
        val failures = listOf(
            "HTTP_403" to SourceProviderFixture.Reply(403, "{}"),
            "HTTP_404" to SourceProviderFixture.Reply(404, "{}"),
            "HTTP_429" to SourceProviderFixture.Reply(429, "{}", mapOf("Retry-After" to "1")),
            "HTTP_500" to SourceProviderFixture.Reply(500, "boom"),
            "REDIRECT" to SourceProviderFixture.Reply(302, "", mapOf("Location" to "https://x.example/")),
            "TIMEOUT" to SourceProviderFixture.Reply(body = "slow", delayMillis = 2_000),
            "HTTP_403" to SourceProviderFixture.Reply(403, "{}", limited),
        )
        // One application per failure: a rate-limit answer blocks the provider's pool for the life of that client.
        for ((label, failure) in failures) {
            withApp(githubOnly) {
                val project = "${marker()}/repo"
                val url = "https://raw.githubusercontent.com/$project/main/secret-dir/file.yaml"
                withAuditCapture { capture ->
                    // No commit lookup: the token-bearing API read is the first call, so the failure under test is the download's.
                    fixture.handler = { seen ->
                        if (seen.authorization != null) failure else SourceProviderFixture.Reply(body = "public: $label")
                    }
                    val response = admin.fetch("/api/v1/files/fetch", url)
                    assertEquals(HttpStatusCode.OK, response.status, label)
                    assertEquals("public: $label", response.body<FetchUrlResponse>().content, label)
                    assertTrue(fixture.requests.any { it.authorization == null && it.host.startsWith("raw.githubusercontent.com") }, label)
                    val failed = capture.events.filter { it.message == "source.token_download_failed" && it.hasKeyValue("project",
                        project) }
                    assertEquals(1, failed.size, "$label: exactly one audit per request")
                    val event = failed.single()
                    assertTrue(event.hasKeyValue("provider", "GITHUB") && event.hasKeyValue("byUserId", adminId), event.rendered())
                    // The fixture's 800 ms fetcher deadline ends the slow answer before the 10 s download budget does.
                    val status = if (label == "TIMEOUT") "UNAVAILABLE" else label
                    assertTrue(event.hasKeyValue("status", status), event.rendered())
                    assertFalse(listOf(token, "secret-dir", "file.yaml", "main", "raw.githubusercontent").any { it in event.rendered() },
                        event.rendered())
                    assertTrue(capture.events.none { it.message == "catalog_file.fetch_blocked" && it.hasKeyValue("byUserId", adminId) })
                    val fetched = capture.events.single { it.message == "catalog_file.fetched" && it.hasKeyValue("project", project) }
                    assertTrue(fetched.hasKeyValue("authenticated", false), fetched.rendered())
                }
            }
        }
    }

    @Test
    fun `a five-segment branch cannot be resolved by the API, and the public address still serves the file`() =
        withApp(githubOnly) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/a/b/c/d/e/file.yaml"
            serve(fixture, "public: deep") { SourceProviderFixture.Reply(404, "{}") }
            val response = admin.fetch("/api/v1/files/fetch", url)
            assertEquals("public: deep", response.body<FetchUrlResponse>().content)
            assertEquals(GitHostClient.MAX_REF_CANDIDATES, fixture.requests.count { it.authorization != null })
            assertEquals("/$project/a/b/c/d/e/file.yaml", fixture.requests.last().rawPath)
        }

    @Test
    fun `a spent per-user token budget means the public path on all three routes, and nothing is sent with the token`() =
        withApp(githubOnly) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/entity.json"
            client.budgets.spend(adminId, token = true, calls = 300)
            serve(fixture, "public: budget") { healthyToken("with the token")(it) }
            for (path in routes) {
                fixture.requests.clear()
                val response = admin.fetch(path, url)
                assertEquals(HttpStatusCode.OK, response.status, path)
                assertTrue(response.bodyAsText().contains("public: budget"), path)
                assertTrue(fixture.requests.none { it.authorization != null }, "$path: ${fixture.requests}")
            }
        }

    @Test
    fun `a plain USER fetches an entity file through the token as any signed-in user may, and the lookups are charged to that user`() =
        withApp(githubOnly) {
            val email = uniqueEmail("stk-user")
            val userId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER).toLong()
            val user = app.authedClient(email, "pw")
            val project = "${marker()}/repo"
            fixture.handler = { healthyToken("""{"title":"for everyone"}""")(it) }
            val response = user.fetch("/api/v1/entities/fetch", "https://raw.githubusercontent.com/$project/main/entity.json")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("""{"title":"for everyone"}""", response.body<FetchUrlWithSourceResponse>().content)
            assertEquals(2, client.budgets.spent(userId, token = true), "the lookup and the download, both token-bearing")
            assertEquals(0, client.budgets.spent(userId, token = false))
            // The ADMIN-only route stays ADMIN-only: a plain user is refused before any token is used.
            fixture.requests.clear()
            assertEquals(HttpStatusCode.Forbidden, user.fetch("/api/v1/blueprints/fetch",
                "https://raw.githubusercontent.com/$project/main/b.json").status)
            assertTrue(fixture.requests.isEmpty())
        }

    @Test
    fun `a page check reads through the token, says so in the audit, and is charged to the user who asked`() = withApp(githubOnly) {
        val project = "${marker()}/repo"
        val url = "https://raw.githubusercontent.com/$project/main/entity.json"
        val blueprint = marker()
        val definition = BlueprintRequest(identifier = blueprint, title = "T", schema = BlueprintSchema())
        val created = admin.postJson("/api/v1/blueprints", definition)
        assertEquals(HttpStatusCode.Created, created.status)
        val stored = admin.postJson("/api/v1/entities", EntityRequest(blueprint, "one", title = "One", sourceUrl = url))
        assertEquals(HttpStatusCode.Created, stored.status)
        val email = uniqueEmail("stk-page")
        val userId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER).toLong()
        val user = app.authedClient(email, "pw")
        fixture.handler = { healthyToken("unused")(it) }
        withAuditCapture { capture ->
            val response = user.get("/api/v1/entity-sources/${sourceLocationKey(url)}/remote-state")
            assertEquals(HttpStatusCode.OK, response.status)
            assertFalse("authenticated" in response.bodyAsText(), "the answer never says a token was used")
            val event = capture.events.single { it.message == "entity_source.remote_checked" && it.hasKeyValue("project", project) }
            assertTrue(event.hasKeyValue("authenticated", true) && event.hasKeyValue("byUserId", userId), event.rendered())
        }
        assertEquals(1, client.pageBudgets.spent(userId, token = true))
    }

    @Test
    fun `a bracketed path is fetched through the API and through the plain commit read, never as a blocked address`() =
        withApp(githubOnly) {
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/dir%5B1%5D/a%5Bb%5D.json"
            withAuditCapture { capture ->
                fixture.handler = { healthyToken("""{"title":"bracketed"}""")(it) }
                val tokened = admin.fetch("/api/v1/entities/fetch", url)
                assertEquals(HttpStatusCode.OK, tokened.status)
                assertEquals("""{"title":"bracketed"}""", tokened.body<FetchUrlWithSourceResponse>().content)
                // The plain path at the lookup's commit (the token rejected): the address the server built still passes the guard.
                serve(fixture, "plain: bracketed") { SourceProviderFixture.Reply(401, "{}") }
                fixture.requests.clear()
                val plain = admin.fetch("/api/v1/entities/fetch", url)
                assertEquals(HttpStatusCode.OK, plain.status)
                assertEquals("plain: bracketed", plain.body<FetchUrlWithSourceResponse>().content)
                assertTrue(fixture.requests.all { '[' !in it.rawPath && '[' !in it.rawQuery.orEmpty() }, fixture.requests.toString())
                assertTrue(capture.events.none { it.message == "entity.fetch_blocked" && it.hasKeyValue("byUserId", adminId) })
            }
        }

    @Test
    fun `an over-long address is refused with the uniform 400 before any parsing or provider call, on every route and host`() =
        withApp(SourceHostsConfig.NONE) {
            withAuditCapture { capture ->
                for (host in listOf("https://github.com/", "https://gitlab.com/")) {
                    val url = host + "a".repeat(100_000)
                    for (path in routes) {
                        val response = admin.fetch(path, url)
                        assertEquals(HttpStatusCode.BadRequest, response.status, "$host $path")
                        assertFalse(response.bodyAsText().contains("aaaa"), path)
                    }
                }
                assertTrue(fixture.requests.isEmpty())
                for (event in listOf("catalog_file.fetch_blocked", "entity.fetch_blocked", "blueprint.fetch_blocked")) {
                    val audited = capture.events.filter { it.message == event && it.hasKeyValue("byUserId", adminId) }
                    assertEquals(2, audited.size, event)
                    assertTrue(audited.all { "aaaa" !in it.rendered() && it.keyValuePairs.none { pair -> pair.key == "authenticated" } },
                        event)
                }
            }
        }
}
