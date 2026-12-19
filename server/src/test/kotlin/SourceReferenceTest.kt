package ch.nokillswit

import ch.nokillswit.infra.fetch.SourceProvider
import ch.nokillswit.infra.fetch.SourceReference
import ch.nokillswit.infra.fetch.isSourceLocationKey
import ch.nokillswit.infra.fetch.parseSourceReference
import ch.nokillswit.infra.fetch.sourceLocationKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pure source-address parser (2.63.0): no network, no database. A table of addresses and what each reads as — GitHub
 * `blob`/`raw` and the raw host (with `refs/heads/`), GitLab `/-/blob/` and `/-/raw/` with nested groups, a pinned commit, the
 * pages that are not files, any other host, and every refused spelling.
 */
class SourceReferenceTest {

    private val sha = "0123456789abcdef0123456789abcdef01234567"

    private fun file(raw: String): SourceReference.RepositoryFile =
        assertIs(parseSourceReference(raw), "expected a file for $raw")

    private inline fun <reified T : SourceReference> assertIs(value: SourceReference, message: String): T {
        assertTrue(value is T, "$message, got $value")
        return value
    }

    @Test
    fun `a github blob address is one file with its ref and path`() {
        val ref = file("https://github.com/liveweird/toadie/blob/master/sample-data/port/entities/01.json")
        assertEquals(SourceProvider.GITHUB, ref.provider)
        assertEquals("github.com", ref.host)
        assertEquals("liveweird/toadie", ref.project)
        assertEquals(listOf("master", "sample-data", "port", "entities", "01.json"), ref.segments)
        assertEquals(1, ref.minRefSegments)
        assertFalse(ref.pinnedCommit)
        assertTrue(ref.isFile)
    }

    @Test
    fun `github raw addresses on both hosts are files`() {
        val onRepo = file("https://github.com/o/r/raw/main/a/b.json")
        assertEquals("o/r", onRepo.project)
        assertEquals(listOf("main", "a", "b.json"), onRepo.segments)

        val onRawHost = file("https://raw.githubusercontent.com/o/r/main/a/b.json")
        assertEquals(SourceProvider.GITHUB, onRawHost.provider)
        assertEquals("raw.githubusercontent.com", onRawHost.host)
        assertEquals("o/r", onRawHost.project)
        assertEquals(listOf("main", "a", "b.json"), onRawHost.segments)
    }

    @Test
    fun `refs heads and refs tags span three segments of the ref`() {
        val heads = file("https://raw.githubusercontent.com/o/r/refs/heads/feature/x/dir/f.json")
        assertEquals(3, heads.minRefSegments)
        assertEquals(listOf("refs", "heads", "feature", "x", "dir", "f.json"), heads.segments)

        val tags = file("https://github.com/o/r/blob/refs/tags/v1.2.3/f.json")
        assertEquals(3, tags.minRefSegments)

        // The ref alone, with no path after it, names no file.
        assertEquals(SourceReference.NotAFile(SourceProvider.GITHUB), parseSourceReference("https://github.com/o/r/blob/refs/heads/main"))
        assertEquals(
            SourceReference.NotAFile(SourceProvider.GITHUB),
            parseSourceReference("https://raw.githubusercontent.com/o/r/refs/heads/main"),
        )
    }

    @Test
    fun `a first segment of forty or sixty four hex digits is a pinned commit`() {
        assertTrue(file("https://github.com/o/r/blob/$sha/f.json").pinnedCommit)
        assertTrue(file("https://raw.githubusercontent.com/o/r/${sha.uppercase()}/f.json").pinnedCommit)
        assertTrue(file("https://gitlab.com/g/p/-/raw/${sha + sha.take(24)}/f.json").pinnedCommit)
        assertFalse(file("https://github.com/o/r/blob/${sha.dropLast(1)}/f.json").pinnedCommit)
        assertFalse(file("https://github.com/o/r/blob/main/$sha").pinnedCommit)
    }

    @Test
    fun `github repository tree and other pages are not files`() {
        listOf(
            "https://github.com/liveweird/lettuce",
            "https://github.com/liveweird/lettuce/",
            "https://github.com/o/r/tree/main/dir",
            "https://github.com/o/r/blob/main",
            "https://github.com/o/r/issues/12",
            "https://github.com/o",
            "https://github.com",
            "https://raw.githubusercontent.com/o/r/main",
        ).forEach { raw ->
            assertEquals(SourceReference.NotAFile(SourceProvider.GITHUB), parseSourceReference(raw), raw)
        }
    }

    @Test
    fun `gitlab blob and raw addresses with nested groups are files`() {
        val blob = file("https://gitlab.com/group/sub/deep/project/-/blob/main/dir/catalog.json")
        assertEquals(SourceProvider.GITLAB, blob.provider)
        assertEquals("gitlab.com", blob.host)
        assertEquals("group/sub/deep/project", blob.project)
        assertEquals(listOf("main", "dir", "catalog.json"), blob.segments)

        val raw = file("https://gitlab.com/g/p/-/raw/v1/catalog.json")
        assertEquals("g/p", raw.project)
        assertEquals(listOf("v1", "catalog.json"), raw.segments)
    }

    @Test
    fun `gitlab project tree and other pages are not files`() {
        listOf(
            "https://gitlab.com/g/p",
            "https://gitlab.com/g/p/-/tree/main/dir",
            "https://gitlab.com/g/p/-/blob/main",
            "https://gitlab.com/g/p/-/merge_requests/3",
            "https://gitlab.com/g/p/blob/main/f.json",
            "https://gitlab.com/-/blob/main/f.json",
            "https://gitlab.com/p/-/blob/main/f.json",
        ).forEach { raw ->
            assertEquals(SourceReference.NotAFile(SourceProvider.GITLAB), parseSourceReference(raw), raw)
        }
    }

    @Test
    fun `an address no fetch would accept is not parsed at all`() {
        val file = "https://github.com/acme/repo/blob/main/"
        assertIs<SourceReference.RepositoryFile>(parseSourceReference(file + "a".repeat(2_048 - file.length)), "exactly at the limit")
        assertIs<SourceReference.Other>(parseSourceReference(file + "a".repeat(2_049 - file.length)), "one over")
        assertIs<SourceReference.Other>(parseSourceReference(file + "a/".repeat(5_000_000)), "ten megabytes")
    }

    @Test
    fun `any other host is other and never a file`() {
        listOf(
            "https://example.com/blob/main/f.json",
            "https://gitlab.example.org/g/p/-/blob/main/f.json",
            "https://bitbucket.org/o/r/src/main/f.json",
            "https://github.com.evil.test/o/r/blob/main/f.json",
            "https://gist.github.com/o/abc",
            "http://github.com/o/r/blob/main/f.json",
            "https://github.com:8443/o/r/blob/main/f.json",
            "https://user@github.com/o/r/blob/main/f.json",
            "not a url",
            "",
            // Not a URI at all (a raw backslash, a broken escape): such a value could never have been stored.
            "https://github.com/o/r/blob/main/a\\b.json",
            "https://github.com/o/r/blob/main/a%zzb.json",
            "https://github.com/o/r/blob/main/a%",
        ).forEach { raw ->
            val parsed = parseSourceReference(raw)
            assertEquals(SourceReference.Other, parsed, raw)
            assertEquals(SourceProvider.OTHER, parsed.provider)
            assertFalse(parsed.isFile)
        }
    }

    @Test
    fun `host case is folded, the default port is accepted, query and fragment are ignored`() {
        val ref = file("https://GitHub.com:443/o/r/blob/main/f.json?plain=1#L5")
        assertEquals("github.com", ref.host)
        assertEquals(listOf("main", "f.json"), ref.segments)
    }

    @Test
    fun `percent escapes are decoded into segments`() {
        val ref = file("https://github.com/o/r/blob/main/dir%20x/%C5%BC%C3%B3%C5%82w.json")
        assertEquals(listOf("main", "dir x", "żółw.json"), ref.segments)
    }

    @Test
    fun `refused segments make a github or gitlab address not a file`() {
        listOf(
            "https://github.com/o/r/blob/main/a/../b.json",
            "https://github.com/o/r/blob/main/./b.json",
            "https://github.com/o/r/blob/main//b.json",
            "https://github.com/o/r/blob/main/a%2Fb.json",
            "https://github.com/o/r/blob/main/a%2fb.json",
            "https://github.com/o/r/blob/main/a%5Cb.json",
            "https://github.com/o/r/blob/main/a%00b.json",
            "https://github.com/o/r/blob/main/a%0Ab.json",
            "https://github.com/o/r/blob/main/a%c3b.json",
            "https://github.com/o/r/blob/main/b.json/",
            "https://gitlab.com/g/p/-/blob/main/../b.json",
            "https://gitlab.com/g/p/-/blob/main/a%2Fb.json",
        ).forEach { raw ->
            val provider = if ("gitlab" in raw) SourceProvider.GITLAB else SourceProvider.GITHUB
            assertEquals(SourceReference.NotAFile(provider), parseSourceReference(raw), raw)
        }
    }

    @Test
    fun `the location key is the lowercase hex sha-256 of the utf-8 url, 64 characters`() {
        // The well-known SHA-256 of "abc" pins the algorithm and the hex spelling.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sourceLocationKey("abc"),
        )
        val key = sourceLocationKey("https://example.test/źródło/ż.json?x=1")
        assertEquals(64, key.length)
        assertTrue(isSourceLocationKey(key))
        assertTrue(sourceLocationKey("https://a.test/x") != sourceLocationKey("https://a.test/x/"))
    }

    @Test
    fun `only 64 lowercase hex digits are a key`() {
        val key = sourceLocationKey("https://example.test/a")
        assertTrue(isSourceLocationKey(key))
        assertFalse(isSourceLocationKey(key.uppercase()))
        assertFalse(isSourceLocationKey(key.dropLast(1)))
        assertFalse(isSourceLocationKey(key + "0"))
        assertFalse(isSourceLocationKey(key.dropLast(1) + "g"))
        assertFalse(isSourceLocationKey(""))
    }
}
