package ch.nokillswit

import ch.nokillswit.infra.fetch.SourceHostsConfig
import ch.nokillswit.infra.fetch.SourceHostsConfigException
import ch.nokillswit.infra.fetch.SourceProvider
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `sourceHosts.*` configuration (2.66.0): what the app accepts before it agrees to start, that a refusal names the key and never
 * the value, and the two pins that keep a token inside its one file. Rule: `.claude/docs/security.md` "Source host tokens". Fake
 * values only.
 */
class SourceHostsConfigTest {
    private fun config(vararg entries: Pair<String, String>) = SourceHostsConfig.fromConfig(MapApplicationConfig(*entries))

    private fun refused(vararg entries: Pair<String, String>): String =
        assertFailsWith<SourceHostsConfigException> { config(*entries) }.message.orEmpty()

    @Test
    fun `nothing configured, or blank values, is no token and no warning`() {
        for (empty in listOf(config(), config("sourceHosts.github.token" to "", "sourceHosts.gitlab.tokens" to "  "))) {
            assertNull(empty.github)
            assertNull(empty.gitlab)
            assertEquals(emptyList(), empty.bootWarnings())
            assertNull(empty.tokenOf(SourceProvider.GITHUB))
        }
    }

    @Test
    fun `a GitHub token and a gitlab dot com entry are read, trimmed, and warned about in plain words`() {
        val read = config("sourceHosts.github.token" to "  fake-gh-token  ",
            "sourceHosts.gitlab.tokens" to " GitLab.com = fake-gl=token== ")
        assertNotNull(read.tokenOf(SourceProvider.GITHUB))
        assertNotNull(read.tokenOf(SourceProvider.GITLAB))
        assertNull(read.tokenOf(SourceProvider.OTHER))
        val warnings = read.bootWarnings()
        assertEquals(2, warnings.size)
        assertTrue(warnings.all { "every signed-in user can read, through Toadie, any file this token can read" in it },
            warnings.toString())
        assertTrue("SOURCE_GITHUB_TOKEN" in warnings[0] && "SOURCE_GITLAB_TOKENS" in warnings[1])
        val rendered = listOf(read.toString(), warnings.joinToString()).joinToString()
        assertFalse(listOf("fake-gh-token", "fake-gl=token").any { it in rendered }, rendered)
    }

    @Test
    fun `a malformed value refuses to start and the message names the key and never the value`() {
        val spaced = "fake token with spaces"
        val control = "fake\u0007token"
        val long = "x".repeat(513)
        for (bad in listOf(spaced, control, long)) {
            val message = refused("sourceHosts.github.token" to bad)
            assertTrue("sourceHosts.github.token (SOURCE_GITHUB_TOKEN)" in message, message)
            assertFalse(listOf("fake", "xxxx").any { it in message }, message)
        }
        for (bad in listOf("fake-token-without-host", "gitlab.com=", "=fake-token", "gitlab.com=${"x".repeat(513)}", "gitlab.com=a b")) {
            val message = refused("sourceHosts.gitlab.tokens" to bad)
            assertTrue("sourceHosts.gitlab.tokens (SOURCE_GITLAB_TOKENS)" in message, message)
            assertFalse("fake-token" in message || "xxxx" in message, message)
        }
    }

    @Test
    fun `quotes and a pasted github dot com prefix are refused, naming only the key`() {
        for (bad in listOf("\"fake-token\"", "'fake-token'", "fake-\"token", "github.com=fake-token", "GitHub.com=fake-token")) {
            val message = refused("sourceHosts.github.token" to bad)
            assertTrue("sourceHosts.github.token (SOURCE_GITHUB_TOKEN)" in message, message)
            assertFalse("fake" in message, message)
        }
        for (bad in listOf("gitlab.com=\"fake-token\"", "gitlab.com='fake-token'")) {
            val message = refused("sourceHosts.gitlab.tokens" to bad)
            assertTrue("sourceHosts.gitlab.tokens (SOURCE_GITLAB_TOKENS)" in message, message)
            assertFalse("fake" in message, message)
        }
    }

    @Test
    fun `a malformed value refuses a real application boot and names only the key`() = testApplication {
        configureApp("sourceHosts.github.token" to "github.com=fake-token-never-printed")
        assertStartupFails("sourceHosts.github.token") { startApplication() }
    }

    @Test
    fun `the checks switch defaults to on, reads true and false in any letter case, and treats blank as unset`() {
        assertTrue(config().checksEnabled)
        assertTrue(config("sourceHosts.checksEnabled" to "").checksEnabled)
        assertTrue(config("sourceHosts.checksEnabled" to "  ").checksEnabled)
        for (on in listOf("true", "TRUE", " True ")) assertTrue(config("sourceHosts.checksEnabled" to on).checksEnabled, on)
        for (off in listOf("false", "FALSE", " False ")) assertFalse(config("sourceHosts.checksEnabled" to off).checksEnabled, off)
        // Off with no token is its own state: never the shared NONE, which means "checks on".
        assertTrue(SourceHostsConfig.NONE.checksEnabled)
        assertNull(config("sourceHosts.checksEnabled" to "false").github)
        // Off beside a token: both facts are kept (the switch wins at the lookup, not at configuration).
        val both = config("sourceHosts.checksEnabled" to "false", "sourceHosts.github.token" to "fake-gh-token")
        assertFalse(both.checksEnabled)
        assertNotNull(both.github)
        assertFalse("fake-gh-token" in both.toString(), both.toString())
    }

    @Test
    fun `a malformed checks switch refuses to start and names only the key`() {
        for (bad in listOf("yes", "1", "0", "off", "tru e", "nope-fake-value")) {
            val message = refused("sourceHosts.checksEnabled" to bad)
            assertTrue("sourceHosts.checksEnabled (SOURCE_CHECKS_ENABLED)" in message, message)
            assertFalse(bad in message.replace("sourceHosts.checksEnabled (SOURCE_CHECKS_ENABLED)", ""), message)
        }
    }

    @Test
    fun `a malformed checks switch refuses a real application boot`() = testApplication {
        configureApp("sourceHosts.checksEnabled" to "sometimes")
        assertStartupFails("sourceHosts.checksEnabled") { startApplication() }
    }

    @Test
    fun `only gitlab dot com may be named, and only once`() {
        for (bad in listOf("gitlab.example.com=fake-token", "evil.com=fake-token", "gitlab.com=fake-a,gitlab.com=fake-b",
            "gitlab.com=fake-a,x.com=fake-b")) {
            val message = refused("sourceHosts.gitlab.tokens" to bad)
            assertTrue("SOURCE_GITLAB_TOKENS" in message, message)
            assertFalse("fake" in message || "evil" in message || "example" in message, message)
        }
    }

    @Test
    fun `the token value is read only inside SourceTokens, the one file that binds it to an origin`() {
        val root = Path.of("src/main/kotlin")
        val sites = Files.walk(root).use { stream ->
            stream.filter { it.name.endsWith(".kt") }
                .filter { path -> path.readText().lineSequence().filterNot(::isComment).any { "reveal()" in it } }
                .map { root.relativize(it).invariantSeparatorsPathString }
                .toList()
        }
        // The definition lives in SourceHostsConfig.kt; the single use is the bound interceptor in SourceTokens.kt.
        assertEquals(listOf("infra/fetch/SourceHostsConfig.kt", "infra/fetch/SourceTokens.kt"), sites.sorted())
        val uses = Path.of("src/main/kotlin/infra/fetch/SourceTokens.kt").readText().lineSequence().filterNot(::isComment)
            .count { "reveal()" in it }
        assertEquals(1, uses, "the one Authorization header of the one bound interceptor")
    }

    @Test
    fun `a UrlFetcher with a customised client is built only for a token, in SourceTokens`() {
        val root = Path.of("src/main/kotlin")
        // Anywhere in the argument list, over line breaks too: the whole file is searched, not one line at a time.
        val construction = Regex("""\bUrlFetcher\s*\((?:[^()]|\([^()]*\))*\bcustomizeClient\s*=""")
        val sites = Files.walk(root).use { stream ->
            stream.filter { it.name.endsWith(".kt") }
                .filter { path -> construction.containsMatchIn(path.readText().lineSequence().filterNot(::isComment).joinToString("\n")) }
                .map { root.relativize(it).invariantSeparatorsPathString }
                .toList()
        }
        assertEquals(listOf("infra/fetch/SourceTokens.kt"), sites)
    }

    private fun isComment(line: String): Boolean = line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }
}
