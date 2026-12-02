package ch.nokillswit.integration

import ch.nokillswit.infra.validation.JsonShapeScanner
import ch.nokillswit.infra.validation.JsonShapeVerdict

/**
 * Upper bound on the JSON values (every scalar, object and array; object keys excluded) one MCP
 * request body may hold (2.15.2). A parsed `JsonElement` costs ~70 B per value, so the cap bounds one
 * request's tree to ~7 MiB (x4 admission permits) while staying far above a legitimate 200-document
 * `import_entities` call. Without it a 4 MiB `[0,0,0,...]` builds a ~154 MiB tree before any size check.
 */
internal const val MCP_MAX_JSON_VALUES = 100_000

/**
 * Upper bound on JSON nesting depth in one MCP request body (2.15.2). kotlinx parses deep documents
 * without overflowing (heap-based past 200 levels), but the recursive encoders downstream of a tool call
 * (`encodeToString` on a stored document) would — 512 is far beyond any Port document and cheap to hold.
 * (The `/api/v1` bodies allow 128, `API_MAX_JSON_DEPTH`: the same document stored through `import_entities` may nest deeper
 * than REST accepts, up to this bound.)
 */
internal const val MCP_MAX_JSON_DEPTH = 512

/**
 * The MCP pre-read's scan ([JsonShapeScanner] with the MCP caps), run BEFORE the SDK transport is built: nesting depth, value
 * count and the top-level batch's element count ([MCP_MAX_BATCH_SIZE]), stopping the moment any cap is exceeded.
 */
internal fun scanMcpBody(bytes: ByteArray): JsonShapeVerdict =
    JsonShapeScanner(MCP_MAX_JSON_DEPTH, MCP_MAX_JSON_VALUES, MCP_MAX_BATCH_SIZE).scan(bytes)
