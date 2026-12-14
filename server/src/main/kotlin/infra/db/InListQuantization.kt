package ch.nokillswit.infra.db

/**
 * [this] as a list whose size is one of a handful of buckets: its LAST element repeated until the size is the next power of two (1, 2,
 * 4, 8, ...), but never past [cap] (a list the caller already chunked at [cap] keeps that size as its top bucket, so a full chunk is
 * never padded). An empty collection stays empty (the caller's own guard decides what an empty list means).
 *
 * Why it exists: an `IN (?, ?, ...)` statement's SQL text grows with the number of values, and r2dbc-postgresql keeps every distinct text
 * as a named server-side prepared statement for the life of the pooled connection (bounded by `postgres.preparedStatementCacheQueries`,
 * `.claude/docs/persistence.md` "Prepared statements"). A caller whose list size follows the request would mint one statement per size;
 * padding turns "any size from 1 to N" into at most `log2(N) + 1` texts. It is the `IN`-list counterpart of
 * [chunkSizes] (multi-row inserts) and of `foldIdentities` (one JSON parameter, one text).
 *
 * Semantics are unchanged: `x IN (a, b, b, b)` matches exactly what `x IN (a, b)` does (and `(x, y) IN ((a, b), (a, b))` the same for a
 * row value), so the padding is a repeat of a value the list already holds, never a sentinel that could collide with a real value. Use
 * it ONLY for a membership test (`IN`, `= ANY`): in a position where a repeated value would be counted, it would be wrong.
 */
internal fun <T> Collection<T>.quantizedForInList(cap: Int = Int.MAX_VALUE): List<T> {
    val values = this as? List<T> ?: toList()
    if (values.isEmpty() || values.size >= cap) return values
    val bucket = minOf(Integer.highestOneBit(values.size - 1).shl(1).coerceAtLeast(1), cap)
    if (bucket == values.size) return values
    val padded = ArrayList<T>(bucket)
    padded.addAll(values)
    val last = values.last()
    repeat(bucket - values.size) { padded.add(last) }
    return padded
}
