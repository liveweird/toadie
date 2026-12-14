package ch.nokillswit.conformance

import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.stringPropertyValues
import ch.nokillswit.infra.db.insertRowsIgnoringConflicts
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.quantizedForInList
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * The repository index (`.claude/docs/conformance.md` "The repository index", V54): a runner that cannot name an entity by
 * `(blueprint, identifier)` names it by the address of its repository, and the index is what that address is resolved against. One row
 * per active entity whose blueprint declares the configured string property (`conformance.repositoryProperty`): the entity id and the
 * NORMALISED address ([normalizeRepository]).
 */

/** The longest repository address the index holds (the width of `conformance_repositories.repository`). A longer value is not matchable. */
internal const val MAX_REPOSITORY_LENGTH = 500

/** Ids per `IN (...)` list of a delete: well under the bind-parameter limit whatever the workspace size. */
private const val DELETE_CHUNK = 1000

private val URL_SHAPE = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://(.*)$", RegexOption.DOT_MATCHES_ALL)

/** The characters that end a URL's authority. */
private val AUTHORITY_END = charArrayOf('/', '?', '#')

/** A host (a name, an IPv4 or a bracketed IPv6 address) with an optional numeric port: what an authority may be when it has no userinfo. */
private val PLAIN_HOST_PORT = Regex("^(?:[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+])(?::[0-9]{1,5})?$")

/**
 * The scp-like form `[user@]host:path` (git's rule: no `/` before the first `:`): an optional userinfo, a host of the [PLAIN_HOST_PORT]
 * name class or a bracketed IPv6 address, and everything after the first `:` as the path (`host:2222/x` is the path `2222/x`, not a port).
 */
private val SCP_FORM = Regex("^(?:[^/:\\[\\]]*@)?([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+]):(.*)$", RegexOption.DOT_MATCHES_ALL)

/**
 * The comparable form of a repository address, or null when the value cannot be matched (blank, longer than [MAX_REPOSITORY_LENGTH]
 * characters as written or once normalised, a URL whose authority cannot be read without guessing, a value carrying a credential, or
 * not printable ASCII). Pure. **One repository, one address (2.45.0): the canonical form is `https://host/path`**, with the scheme and host
 * lowercased, no trailing `/` and no `.git`, and the forms a repository is cloned by fold to it.
 *
 * The first form that applies wins:
 * 1. `scheme://authority…`: rebuilt with the scheme and host lowercased, any userinfo (`user:password@`) DROPPED — a credential in an
 *    address is never stored or served — and the query and fragment DROPPED too (a token placed there would otherwise be indexed and
 *    served by the due-work answer); the path is kept as written. **The normalised value never has an `@` in its authority.** `http`
 *    becomes `https` (a port is kept); `ssh://[user@]host[:port]/path` becomes `https://host/path` (the user and a numeric port are
 *    dropped; a non-numeric "port", as in `ssh://git@host:acme/app`, is the scp path `acme/app`); any other scheme is kept. The
 *    authority is the text up to the first `/`, `?` or `#`:
 *    - an `@` inside it: everything through the LAST `@` is userinfo, and an empty host after it (`https://tok@`) is not matchable;
 *    - no `@` inside it but one after it (a userinfo that itself holds `/`, `?` or `#`, as in `https://ci:pa/ss@host/x`, is
 *      indistinguishable from a host followed by a path holding an `@`): the text is kept only when the authority is a plain host with an
 *      optional numeric port, so `https://github.com/@scope/pkg` is matchable and `https://ci:pa/ss@github.com/x` is refused;
 *    - an empty host is not matchable (`https:///x`).
 * 2. Otherwise a value containing `://` anywhere (`ci:pw@host://x`), or with a `:` BEFORE its first `@` (`ci:pw@acme` reads as
 *    `user:password@`), is refused.
 * 3. Otherwise the scp form `[user@]host:path` ([SCP_FORM]; the leading `/`s of the path stripped, a path left empty is not an scp
 *    form) is rewritten to `https://host/path` and rebuilt like a URL, so a `?` or `#` in it is cut too.
 * 4. Any other value (a bare name) is compared as an opaque trimmed string.
 *
 * Then, on the whole string, a trailing `/` and a trailing `.git` are stripped REPEATEDLY until neither is left ([stripTail]: a fixed
 * point, so a normalised value normalises to itself, even for `x.git.git` or `x.git/.git`), so
 * `https://GitHub.com/acme/app.git/`, `git@github.com:acme/app.git` and `ssh://git@github.com:22/acme/app` are the same repository. The
 * result must be printable ASCII without whitespace or any control character (a NUL reaching PostgreSQL would fail the whole batch) and
 * must not start with `-` (an option-shaped value); an internationalised host must be written in punycode. A rewritten scp form is
 * eight characters longer than it was written (`https://` less a user), so a value within eight characters of the 500 limit can become
 * unmatchable. Rows indexed before 2.45.0 under the old forms are rewritten by the first reconcile cycle after the upgrade (a runner
 * naming a repository by its `ssh` address meets the old row until then).
 */
internal fun normalizeRepository(raw: String): String? {
    if (raw.length > MAX_REPOSITORY_LENGTH) return null
    val trimmed = raw.trim()
    val shape = URL_SHAPE.matchEntire(trimmed)
    val rebuilt = if (shape != null) rebuildUrl(shape.groupValues[1], shape.groupValues[2]) else nonUrl(trimmed)
    val cleaned = rebuilt?.let(::stripTail)
    return cleaned?.takeIf { it.isNotEmpty() && it.length <= MAX_REPOSITORY_LENGTH && it[0] != '-' && it.all { c -> c.code in 0x21..0x7E } }
}

/** Strips a trailing `/` and a trailing `.git` until neither is left, so [normalizeRepository] is idempotent. */
private fun stripTail(value: String): String {
    var current = value
    while (true) {
        val next = current.trimEnd('/').removeSuffix(".git")
        if (next == current) return current
        current = next
    }
}

/** A value that is not `scheme://…`: refused ([hasCredentialShape]), the scp form rewritten to its `https` URL, anything else opaque. */
private fun nonUrl(value: String): String? {
    if (hasCredentialShape(value)) return null
    val scp = SCP_FORM.matchEntire(value) ?: return value
    val path = scp.groupValues[2].trimStart('/')
    return if (path.isEmpty()) value else rebuildUrl("https", scp.groupValues[1] + "/" + path)
}

/** `://` anywhere, or a `:` before the first `@` (a `user:password@` shape). */
private fun hasCredentialShape(value: String): Boolean {
    if ("://" in value) return true
    val at = value.indexOf('@')
    return at >= 0 && ':' in value.substring(0, at)
}

/**
 * `scheme://` + [rest] with userinfo, query and fragment dropped and scheme and host lowercased (`http` read as `https`, `ssh` as
 * `https` without its port); null when the authority is unreadable.
 */
private fun rebuildUrl(scheme: String, rest: String): String? {
    val end = rest.indexOfAny(AUTHORITY_END).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, end)
    val hostPort = when {
        '@' in authority -> authority.substringAfterLast('@')
        '@' in rest -> authority.takeIf { PLAIN_HOST_PORT.matches(it) }
        else -> authority
    }
    val path = rest.substring(end).substringBefore('?').substringBefore('#')
    val lowerScheme = scheme.lowercase()
    if (hostPort.isNullOrEmpty()) return null
    if (lowerScheme != SSH_SCHEME) return (if (lowerScheme == "http") "https" else lowerScheme) + "://" + hostPort.lowercase() + path
    // An ssh URL's ":port" is never part of the https address: a numeric one is dropped, any other text is the scp path
    // (ssh://git@host:acme/app).
    val (host, port) = splitPort(hostPort)
    if (host.isEmpty()) return null
    val scpPath = if (port.isNullOrEmpty() || port.all { it in '0'..'9' }) "" else "/$port"
    return "https://" + host.lowercase() + scpPath + path
}

private const val SSH_SCHEME = "ssh"

/** [hostPort] as its host (a bracketed IPv6 address kept whole) and the text after the `:` that follows it, or null when there is none. */
private fun splitPort(hostPort: String): Pair<String, String?> {
    val close = if (hostPort.startsWith('[')) hostPort.indexOf(']') else -1
    val colon = if (close >= 0) close + 1 else hostPort.indexOf(':')
    val separated = colon in 0 until hostPort.length && hostPort[colon] == ':'
    return if (separated) hostPort.substring(0, colon) to hostPort.substring(colon + 1) else hostPort to null
}

/**
 * Brings `conformance_repositories` equal to the entities' [propertyId] values as of now. The projection
 * is read first, in its own transaction ([stringPropertyValues]), then ONE `lockingTransaction(LOCK_CONFORMANCE_RULES)` reads the stored
 * rows, deletes those whose entity is gone or whose address changed and inserts the new and changed ones; a value that cannot be matched
 * ([normalizeRepository] is null) is simply not indexed. Never a second transaction inside the write. A failure propagates: the
 * reconciler logs it, still reconciles the rules and ends the cycle FAILED, so it is retried.
 */
internal suspend fun refreshRepositoryIndex(database: R2dbcDatabase, entities: EntityService, propertyId: String) {
    val wanted: Map<UInt, String> = entities.stringPropertyValues(propertyId, MAX_REPOSITORY_LENGTH)
        .mapNotNull { (id, raw) -> normalizeRepository(raw)?.let { id to it } }
        .toMap()
    lockingTransaction(database, LOCK_CONFORMANCE_RULES) {
        val table = ConformanceService.Repositories
        val stored = table.selectAll().map { it[table.entityId].value to it[table.repository] }.toList().toMap()
        val stale = stored.filter { (id, repository) -> wanted[id] != repository }.keys
        stale.chunked(DELETE_CHUNK).forEach { ids -> table.deleteWhere { table.entityId inList ids.quantizedForInList(DELETE_CHUNK) } }
        table.insertRowsIgnoringConflicts(wanted.filter { (id, repository) -> stored[id] != repository }.entries) { entry ->
            this[table.entityId] = entry.key
            this[table.repository] = entry.value
        }
    }
}
