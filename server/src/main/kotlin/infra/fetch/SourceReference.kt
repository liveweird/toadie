package ch.nokillswit.infra.fetch

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * What a stored `source_url` points at, read from the address alone (2.63.0, `.claude/docs/port-data-model.md` "Source
 * locations"). PURE: no DNS, no I/O, never an outbound call — the parse is what lets the Source locations page say "not a
 * file" or "not tracked" for an address without touching the network, and what the later remote-state call will consume.
 *
 * Only `github.com`, `raw.githubusercontent.com` and `gitlab.com` (https, the default port) are understood; every other
 * host is [SourceReference.Other]. On those hosts an address is either [SourceReference.RepositoryFile] (a `blob`/`raw`
 * address with at least a ref and one path segment) or [SourceReference.NotAFile] (a repository, a tree, an issue page, a
 * file address missing its path, an address holding a refused segment).
 */
enum class SourceProvider { GITHUB, GITLAB, OTHER }

sealed interface SourceReference {
    val provider: SourceProvider

    /** True only for [RepositoryFile]: the one shape the remote file can be looked up for. */
    val isFile: Boolean get() = false

    /**
     * One file of a GitHub or GitLab repository. A URL does not say where a branch name ends, so [segments] holds every
     * decoded segment after `blob`/`raw` (or after the repository, on the raw host) — the ref first, then the path — and
     * [minRefSegments] how many of them the ref spans at least (3 for `refs/heads/<branch>` and `refs/tags/<tag>`,
     * else 1). [pinnedCommit] is true when the first segment is a 40- or 64-hex commit id.
     */
    data class RepositoryFile(
        override val provider: SourceProvider,
        val host: String,
        val project: String,
        val segments: List<String>,
        val minRefSegments: Int,
        val pinnedCommit: Boolean,
    ) : SourceReference {
        override val isFile: Boolean get() = true
    }

    /** A GitHub or GitLab address that names no single file (a repository, a tree, a refused spelling). */
    data class NotAFile(override val provider: SourceProvider) : SourceReference

    /** Any other host: synced by hand, never tracked. */
    data object Other : SourceReference {
        override val provider: SourceProvider get() = SourceProvider.OTHER
    }
}

private const val GITHUB_HOST = "github.com"
private const val GITHUB_RAW_HOST = "raw.githubusercontent.com"
private const val GITLAB_HOST = "gitlab.com"
private val COMMIT_ID = Regex("^(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})$")

/** `refs/heads/<branch>/…` and `refs/tags/<tag>/…` spell the ref with a fixed prefix of three segments. */
private fun minRefSegmentsOf(segments: List<String>): Int =
    if (segments.size >= 2 && segments[0] == "refs" && (segments[1] == "heads" || segments[1] == "tags")) 3 else 1

/** [raw] read as a [SourceReference]; a value that is not an https URL at all is [SourceReference.Other]. */
fun parseSourceReference(raw: String): SourceReference {
    // Safe for ANY length (2.66.0): an address no fetch would accept is not parsed at all.
    if (raw.length > MAX_FETCH_URL_LENGTH) return SourceReference.Other
    val uri = try {
        URI(raw.trim())
    } catch (_: URISyntaxException) {
        return SourceReference.Other
    }
    val provider = providerOf(uri) ?: return SourceReference.Other
    val rawPath = uri.rawPath.orEmpty()
    val segments = splitPath(rawPath) ?: return SourceReference.NotAFile(provider)
    val host = uri.host.lowercase()
    val file = when (host) {
        GITHUB_HOST -> githubFile(provider, host, segments)
        GITHUB_RAW_HOST -> githubRawFile(provider, host, segments)
        else -> gitlabFile(provider, host, segments)
    }
    return file ?: SourceReference.NotAFile(provider)
}

/** The provider of [uri], only for an https address on a known host with no credentials and no non-default port. */
private fun providerOf(uri: URI): SourceProvider? {
    val host = uri.host?.lowercase()
    val plain = "https".equals(uri.scheme, ignoreCase = true) && uri.userInfo == null && (uri.port == -1 || uri.port == 443)
    return when {
        !plain || host == null -> null
        host == GITHUB_HOST || host == GITHUB_RAW_HOST -> SourceProvider.GITHUB
        host == GITLAB_HOST -> SourceProvider.GITLAB
        else -> null
    }
}

/**
 * The decoded path segments of [rawPath] (leading slash dropped), or null when the path holds a refused segment: an empty one
 * (a doubled or trailing slash), a dot segment, an encoded or literal slash or backslash, a control character, or a
 * percent-escape that is not valid UTF-8.
 */
private fun splitPath(rawPath: String): List<String>? {
    val decoded = rawPath.removePrefix("/").split('/').map { decodeSegment(it) ?: return null }
    return decoded.takeIf { it.none { segment -> segment.isEmpty() || segment == "." || segment == ".." } }
}

private fun decodeSegment(raw: String): String? {
    val bytes = ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        if (raw[index] == '%') {
            val value = raw.substring(index + 1, minOf(index + 3, raw.length)).takeIf { it.length == 2 }?.toIntOrNull(16)
                ?: return null
            bytes.write(value)
            index += 3
        } else {
            val codePoint = raw.codePointAt(index)
            // codePointAt joins a valid pair into one supplementary point; a surrogate left over is a lone one, which UTF-8 cannot carry.
            if (codePoint in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) return null
            bytes.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
            index += Character.charCount(codePoint)
        }
    }
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    } catch (_: CharacterCodingException) {
        return null
    }
    return text.takeIf { value -> value.none { it == '/' || it == '\\' || it.isISOControl() } }
}

private fun file(
    provider: SourceProvider,
    host: String,
    project: String,
    refAndPath: List<String>,
): SourceReference.RepositoryFile? {
    val minRef = minRefSegmentsOf(refAndPath)
    if (refAndPath.size <= minRef) return null
    return SourceReference.RepositoryFile(
        provider = provider,
        host = host,
        project = project,
        segments = refAndPath,
        minRefSegments = minRef,
        pinnedCommit = COMMIT_ID.matches(refAndPath.first()),
    )
}

/** `github.com/<owner>/<repo>/(blob|raw)/<ref…>/<path…>`; the repository, `tree/…`, issues and the rest are not files. */
private fun githubFile(provider: SourceProvider, host: String, segments: List<String>): SourceReference.RepositoryFile? {
    if (segments.size < 5 || segments[2] != "blob" && segments[2] != "raw") return null
    return file(provider, host, "${segments[0]}/${segments[1]}", segments.drop(3))
}

/** `raw.githubusercontent.com/<owner>/<repo>/<ref…>/<path…>`. */
private fun githubRawFile(provider: SourceProvider, host: String, segments: List<String>): SourceReference.RepositoryFile? {
    if (segments.size < 4) return null
    return file(provider, host, "${segments[0]}/${segments[1]}", segments.drop(2))
}

/** `gitlab.com/<group…>/<project>/-/(blob|raw)/<ref…>/<path…>`: the `-` marker ends the (possibly nested) project path. */
private fun gitlabFile(provider: SourceProvider, host: String, segments: List<String>): SourceReference.RepositoryFile? {
    val marker = segments.indexOf("-")
    if (marker < 2 || segments.getOrNull(marker + 1).let { it != "blob" && it != "raw" }) return null
    return file(provider, host, segments.take(marker).joinToString("/"), segments.drop(marker + 2))
}

/**
 * The location key of a stored source URL: the lowercase hex SHA-256 of its UTF-8 bytes, 64 characters. It is what travels
 * in a path or a query string in the URL's place (a source URL may carry credentials, and query strings reach trace spans).
 * The database computes the same value — `encode(sha256(convert_to(source_url, 'UTF8')), 'hex')` — so a key can be matched
 * in SQL without storing it (`entities/EntitySource.kt`); `EntitySourceListTest` pins the two together on a non-ASCII URL.
 */
fun sourceLocationKey(sourceUrl: String): String =
    MessageDigest.getInstance("SHA-256").digest(sourceUrl.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** A key's shape (the OpenAPI `pattern`): exactly 64 lowercase hex digits. */
fun isSourceLocationKey(value: String): Boolean = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
