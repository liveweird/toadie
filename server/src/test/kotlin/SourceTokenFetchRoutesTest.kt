package ch.nokillswit

import ch.nokillswit.infra.fetch.FetchUrlRequest
import ch.nokillswit.infra.fetch.FetchUrlResponse
import ch.nokillswit.infra.fetch.FetchUrlWithSourceResponse
import ch.nokillswit.infra.fetch.SourceHostsConfig
import ch.nokillswit.infra.fetch.SourceToken
import ch.nokillswit.infra.fetch.SourceTokens
import ch.nokillswit.infra.fetch.SourceTokensKey
import ch.nokillswit.infra.fetch.UrlFetcherKey
import ch.nokillswit.infra.fetch.tokenBinding
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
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
 * The three fetch routes with a source-host token (2.66.0, `.claude/docs/security.md` "Source host tokens"): with a token the
 * content comes through the provider's API for the resolved ref and path and the audit says so (provider, project, authenticated —
 * never the address, ref or path); without one, or with one the provider rejects, it is the unchanged public fetch. The provider is
 * the local TLS fixture, never a real one; the tokens are obviously fake.
 */
class SourceTokenFetchRoutesTest {
    private val token = "fake-github-token-for-routes-test"
    private val gitlabToken = "fake-gitlab-token-for-routes-test"
    private val sha = "3".repeat(40)

    private fun marker() = "stk-${UUID.randomUUID().toString().substring(0, 8)}"

    private val commitBody = """[{"sha":"$sha","commit":{"committer":{"date":"2026-12-01T10:15:30Z"}}}]"""

    private fun withApp(
        config: SourceHostsConfig,
        block: suspend ApplicationTestBuilder.(HttpClient, SourceProviderFixture, MutableList<String>) -> Unit,
    ) = SourceProviderFixture().use { fixture ->
        val warnings = mutableListOf<String>()
        testApplication {
            configureApp()
            application {
                attributes.put(UrlFetcherKey, fixture.fetcher(Duration.ofSeconds(5)))
                attributes.put(
                    SourceTokensKey,
                    SourceTokens(
                        config,
                        warn = { synchronized(warnings) { warnings += it } },
                        factory = { provider, secret -> fixture.fetcher(Duration.ofSeconds(5), tokenBinding(provider, secret)) },
                    ),
                )
            }
            startApplication()
            block(seededClient("stk", UserRole.ADMIN), fixture, warnings)
        }
    }

    private val githubOnly get() = SourceHostsConfig(SourceToken.parse(token), null)

    private fun authenticatedFixture(fixture: SourceProviderFixture, content: String) {
        fixture.handler = { seen ->
            when {
                seen.host.startsWith("api.github.com") &&
                    seen.rawPath.endsWith("/commits") -> SourceProviderFixture.Reply(body = commitBody)
                seen.host.startsWith("api.github.com") && "/contents/" in seen.rawPath -> SourceProviderFixture.Reply(body = content)
                seen.host.startsWith("gitlab.com") && seen.rawPath.endsWith("/raw") -> SourceProviderFixture.Reply(body = content)
                else -> SourceProviderFixture.Reply(404, "{}")
            }
        }
    }

    private fun ch.qos.logback.classic.spi.ILoggingEvent.rendered() = keyValuePairs.joinToString { "${it.key}=${it.value}" }

    @Test
    fun `with a token the entity, file and blueprint fetches read through the provider API and say so in the audit`() =
        withApp(githubOnly) { client, fixture, warnings ->
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/secret-dir/entity.json"
            authenticatedFixture(fixture, content = """{"title":"from the API"}""")
            withAuditCapture { capture ->
                val entity = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, entity.status)
                val fetched = entity.body<FetchUrlWithSourceResponse>()
                assertEquals("""{"title":"from the API"}""", fetched.content)
                assertEquals(sha, assertNotNull(fetched.source).revision, "the content is tied to the commit the lookup named")
                // The commit lookup, then the content AT that commit — both on the API origin, both carrying the token, none on the raw
                // host.
                assertEquals(listOf("/repos/$project/commits", "/repos/$project/contents/secret-dir/entity.json"),
                    fixture.requests.map { it.rawPath })
                assertEquals("ref=$sha", fixture.requests.last().rawQuery)
                assertTrue(fixture.requests.all { it.host.startsWith("api.github.com") && it.authorization == "Bearer $token" })

                val file = client.postJson("/api/v1/files/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, file.status)
                assertEquals("""{"title":"from the API"}""", file.body<FetchUrlResponse>().content)
                val blueprint = client.postJson("/api/v1/blueprints/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, blueprint.status)
                assertEquals("""{"title":"from the API"}""", blueprint.body<FetchUrlResponse>().content)
                // Files and blueprints have no lookup: the splits are tried, the first one holds the file (ref `main`).
                assertTrue(fixture.requests.drop(2).all { it.rawPath == "/repos/$project/contents/secret-dir/entity.json" &&
                    it.rawQuery == "ref=main" })
                assertTrue(fixture.requests.none { it.host.startsWith("raw.githubusercontent.com") })

                for (event in listOf("entity.fetched", "catalog_file.fetched", "blueprint.fetched")) {
                    val audited = capture.events.single { it.message == event && it.hasKeyValue("project", project) }
                    assertTrue(audited.hasKeyValue("provider", "GITHUB") && audited.hasKeyValue("authenticated", true), audited.rendered())
                    assertFalse(listOf(token, "secret-dir", "entity.json", sha, "main").any { it in audited.rendered() },
                        audited.rendered())
                }
                val checked = capture.events.single { it.message == "entity_source.remote_checked" && it.hasKeyValue("project", project) }
                assertTrue(checked.hasKeyValue("authenticated", true), checked.rendered())
            }
            assertFalse(listOf(entityBody(client, url), "").any { token in it })
            assertTrue(warnings.isEmpty())
        }

    private suspend fun entityBody(client: HttpClient, url: String) = client.postJson("/api/v1/entities/fetch",
        FetchUrlRequest(url)).bodyAsText()

    @Test
    fun `a GitLab token goes to the gitlab dot com API only, in its own header`() =
        withApp(SourceHostsConfig(null, SourceToken.parse(gitlabToken))) { client, fixture, _ ->
            val project = "${marker()}/proj"
            val url = "https://gitlab.com/$project/-/raw/main/entity.yaml"
            authenticatedFixture(fixture, content = "title: from gitlab")
            withAuditCapture { capture ->
                val response = client.postJson("/api/v1/files/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("title: from gitlab", response.body<FetchUrlResponse>().content)
                val seen = fixture.requests.single()
                assertTrue(seen.host.startsWith("gitlab.com"))
                assertEquals(gitlabToken, seen.privateToken)
                assertEquals(null, seen.authorization)
                assertEquals("/api/v4/projects/${project.replace("/", "%2F")}/repository/files/entity.yaml/raw", seen.rawPath)
                val audited = capture.events.single { it.message == "catalog_file.fetched" && it.hasKeyValue("project", project) }
                assertTrue(audited.hasKeyValue("provider", "GITLAB") && audited.hasKeyValue("authenticated", true), audited.rendered())
            }
        }

    @Test
    fun `without a token the fetch is the public one and the audit says authenticated false`() =
        withApp(SourceHostsConfig.NONE) { client, fixture, warnings ->
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/entity.json"
            fixture.handler = { seen ->
                val body = if (seen.host.startsWith("api.github.com")) commitBody else "public: true"
                SourceProviderFixture.Reply(body = body)
            }
            withAuditCapture { capture ->
                val response = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url))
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
    fun `a token the provider rejects leaves public files readable, logs once and makes no further authenticated call`() =
        withApp(githubOnly) { client, fixture, warnings ->
            val project = "${marker()}/repo"
            val url = "https://raw.githubusercontent.com/$project/main/entity.json"
            fixture.handler = { seen ->
                when {
                    seen.authorization != null -> SourceProviderFixture.Reply(401, """{"message":"Bad credentials"}""")
                    seen.host.startsWith("api.github.com") -> SourceProviderFixture.Reply(body = commitBody)
                    else -> SourceProviderFixture.Reply(body = "public: true")
                }
            }
            withAuditCapture { capture ->
                val first = client.postJson("/api/v1/entities/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, first.status)
                assertEquals("public: true", first.body<FetchUrlWithSourceResponse>().content)
                val second = client.postJson("/api/v1/files/fetch", FetchUrlRequest(url))
                assertEquals(HttpStatusCode.OK, second.status)
                assertEquals("public: true", second.body<FetchUrlResponse>().content)
                assertEquals(1, fixture.requests.count { it.authorization != null },
                    "one rejected call; the window then leaves the token alone")
                assertEquals(1, warnings.size)
                assertTrue("SOURCE_GITHUB_TOKEN" in warnings.single() && token !in warnings.single(), warnings.single())
                val audited = capture.events.filter { it.message == "entity.fetched" && it.hasKeyValue("project", project) }
                assertEquals(listOf(true), audited.map { it.hasKeyValue("authenticated", false) })
            }
        }
}
