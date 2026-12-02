package ch.nokillswit.infra.validation

/** The verdict of [scanJsonShape] / [JsonShapeScanner.scan]. */
internal sealed interface JsonShapeVerdict {
    /** Within every cap — or not something this scan can make sense of (the real parse answers that). */
    data object Ok : JsonShapeVerdict

    /** The top-level array holds more than the message cap (the MCP batch; every other caller passes no cap). */
    data object TooManyMessages : JsonShapeVerdict

    /** The body holds more JSON values than the cap. */
    data object TooManyValues : JsonShapeVerdict

    /** The body nests deeper than the cap. */
    data object TooDeep : JsonShapeVerdict
}

/**
 * Pure, allocation-free streaming scan over the RAW request bytes, run BEFORE any JSON tree exists. It tracks nesting depth and
 * string state, counts the top-level array's elements, every JSON value (object keys excluded) and the nesting depth, and stops
 * the moment a cap is exceeded. Malformed JSON is not its business: anything it cannot make sense of answers
 * [JsonShapeVerdict.Ok] and the real parse answers the 400. Structural bytes are ASCII and never occur inside a UTF-8 multi-byte
 * sequence, so the scan works on bytes without decoding — which is why callers must refuse any other charset BEFORE scanning
 * (`plugins/JsonShapeLimit.kt`): in UTF-16 a `"` byte can sit inside another character and desync the scan from the decoder.
 *
 * The caps of one body: [maxDepth] nesting levels and [maxValues] values, no cap on the top-level array's element count.
 * Callers: the `/api/v1` bodies (`plugins/JsonShapeLimit.kt`), the conformance results/waivers readers
 * (`integration/ConformanceIntegration.kt`) and, with a batch cap, the MCP pre-read (`integration/McpBodyScan.kt`).
 */
internal fun scanJsonShape(bytes: ByteArray, maxDepth: Int, maxValues: Int): JsonShapeVerdict =
    JsonShapeScanner(maxDepth, maxValues, Int.MAX_VALUE).scan(bytes)

internal class JsonShapeScanner(private val maxDepth: Int, private val maxValues: Int, private val maxMessages: Int) {
    private var depth = 0
    private var values = 0
    private var messages = 0
    private var topIsArray = false
    private var inString = false
    private var escaped = false
    private var inScalar = false
    private var lastWasString = false

    fun scan(bytes: ByteArray): JsonShapeVerdict {
        for (byte in bytes) {
            val verdict = step(byte.toInt().toChar())
            if (verdict != null) return verdict
        }
        return JsonShapeVerdict.Ok
    }

    /** Null = keep scanning; otherwise the final verdict. */
    private fun step(c: Char): JsonShapeVerdict? = if (inString) stepInString(c) else stepOutside(c)

    private fun stepInString(c: Char): JsonShapeVerdict? {
        when {
            escaped -> escaped = false
            c == '\\' -> escaped = true
            c == '"' -> {
                inString = false
                lastWasString = true
            }
        }
        return null
    }

    private fun stepOutside(c: Char): JsonShapeVerdict? = when (c) {
        ' ', '\t', '\n', '\r' -> {
            inScalar = false
            null
        }
        ',' -> separator()
        ':' -> keyEnd()
        ']', '}' -> close()
        '[', '{' -> open(c)
        '"' -> {
            separator()
            inString = true
            startValue()
        }
        else -> if (inScalar) null else {
            separator()
            inScalar = true
            startValue()
        }
    }

    private fun separator(): JsonShapeVerdict? {
        inScalar = false
        lastWasString = false
        return null
    }

    /** A string just closed before this colon was an object key, not a value. */
    private fun keyEnd(): JsonShapeVerdict? {
        if (lastWasString) values--
        return separator()
    }

    /** A stray closer means malformed input: not this scan's verdict. */
    private fun close(): JsonShapeVerdict? {
        separator()
        depth--
        return if (depth < 0) JsonShapeVerdict.Ok else null
    }

    private fun open(c: Char): JsonShapeVerdict? {
        separator()
        if (c == '[' && depth == 0 && values == 0) topIsArray = true
        val verdict = startValue()
        depth++
        return verdict ?: if (depth > maxDepth) JsonShapeVerdict.TooDeep else null
    }

    private fun startValue(): JsonShapeVerdict? {
        values++
        if (topIsArray && depth == 1) messages++
        return when {
            messages > maxMessages -> JsonShapeVerdict.TooManyMessages
            values > maxValues -> JsonShapeVerdict.TooManyValues
            else -> null
        }
    }
}
