package ch.nokillswit.conformance

import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.stringPropertyValues
import ch.nokillswit.infra.db.insertRowsIgnoringConflicts
import ch.nokillswit.infra.db.lockingTransaction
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
 * The comparable form of a repository address, or null when the value cannot be matched (blank, longer than [MAX_REPOSITORY_LENGTH]
 * characters as written or once normalised, a URL whose authority cannot be read without guessing, a value carrying a credential, or
 * not printable ASCII). Pure.
 *
 * A value of the form `scheme://authority…` is rebuilt with the scheme and host lowercased, any userinfo (`user:password@`) DROPPED —
 * a credential in an address is never stored or served — and the query and fragment DROPPED too (a token placed there would otherwise be
 * indexed and served by the due-work answer); the path is kept as written. **The normalised value never has an `@` in its authority.**
 * The authority is the text up to the first `/`, `?` or `#`:
 * - an `@` inside it: everything through the LAST `@` is userinfo, and an empty host after it (`https://tok@`) is not matchable;
 * - no `@` inside it but one after it (a userinfo that itself holds `/`, `?` or `#`, as in `https://ci:pa/ss@host/x`, is
 *   indistinguishable from a host followed by a path holding an `@`): the text is kept only when the authority is a plain host with an
 *   optional numeric port, so `https://github.com/@scope/pkg` is matchable and `https://ci:pa/ss@github.com/x` is refused;
 * - an empty host is not matchable (`https:///x`).
 * A non-URL value containing `://` anywhere (`ci:pw@host://x`) is refused too. Any other value (an `ssh`-style `git@host:path`, a bare
 * name) is compared as an opaque trimmed string, EXCEPT that one with a `:` BEFORE its first `@` (`ci:pw@acme`) reads as `user:password@`
 * and is refused, while `git@host:path` (its `@` comes first) stays. Then, on the whole string, a trailing `/` is stripped, then ONE
 * trailing `.git`, then a trailing `/` again, so `https://GitHub.com/acme/app.git/` and `https://github.com/acme/app` are the same
 * repository. The result must be printable ASCII without whitespace or any control character (a NUL reaching PostgreSQL would fail the
 * whole batch) and must not start with `-` (an option-shaped value); an internationalised host must be written in punycode. The SSH and
 * HTTPS forms of one repository are NOT unified (a `BACKLOG.md` item).
 */
internal fun normalizeRepository(raw: String): String? {
    if (raw.length > MAX_REPOSITORY_LENGTH) return null
    val trimmed = raw.trim()
    val shape = URL_SHAPE.matchEntire(trimmed)
    val rebuilt = if (shape != null) rebuildUrl(shape.groupValues[1], shape.groupValues[2]) else opaque(trimmed)
    val cleaned = rebuilt?.trimEnd('/')?.removeSuffix(".git")?.trimEnd('/')
    return cleaned?.takeIf { it.isNotEmpty() && it.length <= MAX_REPOSITORY_LENGTH && it[0] != '-' && it.all { c -> c.code in 0x21..0x7E } }
}

/** A non-URL value: refused with `://` anywhere, or with a `:` before its first `@` (a `user:password@` shape). */
private fun opaque(value: String): String? {
    if ("://" in value) return null
    val at = value.indexOf('@')
    return if (at >= 0 && ':' in value.substring(0, at)) null else value
}

/** `scheme://` + [rest] with userinfo, query and fragment dropped and scheme and host lowercased; null when the authority is unreadable. */
private fun rebuildUrl(scheme: String, rest: String): String? {
    val end = rest.indexOfAny(AUTHORITY_END).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, end)
    val hostPort = when {
        '@' in authority -> authority.substringAfterLast('@')
        '@' in rest -> authority.takeIf { PLAIN_HOST_PORT.matches(it) }
        else -> authority
    }
    val path = rest.substring(end).substringBefore('?').substringBefore('#')
    return hostPort?.takeIf { it.isNotEmpty() }?.let { scheme.lowercase() + "://" + it.lowercase() + path }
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
        stale.chunked(DELETE_CHUNK).forEach { ids -> table.deleteWhere { table.entityId inList ids } }
        table.insertRowsIgnoringConflicts(wanted.filter { (id, repository) -> stored[id] != repository }.entries) { entry ->
            this[table.entityId] = entry.key
            this[table.repository] = entry.value
        }
    }
}
