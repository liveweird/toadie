package ch.nokillswit.audit

import ch.nokillswit.infra.validation.isBidiControlOrSeparator
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import org.slf4j.MarkerFactory

/**
 * Security audit trail. Events are structured SLF4J logs on a dedicated logger with the [AUDIT]
 * marker — they flow through the Logback OpenTelemetryAppender (logback.xml) into the OTel logs
 * pipeline like everything else, so redirecting them to a collector/SIEM is env-only
 * (OTEL_LOGS_EXPORTER=otlp). The marker + event name + key/values survive as OTel attributes.
 *
 * Convention: `audit("<area>.<event>", "key" to value, …)`. Never log secrets (passwords,
 * tokens); emails and ids are fine — this is an internal operational trail. A SHARED emitter that
 * serves several features (e.g. `infra/fetch/UrlFetch.kt`'s `fetchForCaller`) takes its event
 * names as [AuditEvent] literals from each caller — `AuditEvent("<area>.<event>")` — so the name
 * still appears verbatim in the calling feature's source and `AuditCatalogTest`'s doc/code parity
 * sweep (which recognises both spellings) keeps seeing it; never build an event name by string
 * interpolation.
 *
 * Every value passes through [neutralized] on its way out: some come from a caller who is not signed in (the
 * email of a failed login), and the console exporter prints them as they are, so a line break in one
 * would start a new line in the trail.
 */
private val logger = LoggerFactory.getLogger("ch.nokillswit.audit")

val AUDIT: Marker = MarkerFactory.getMarker("AUDIT")

/** An audit event name handed to a shared emitter — a literal at the call site, see the convention above. */
@JvmInline
value class AuditEvent(val name: String)

fun audit(event: AuditEvent, vararg fields: Pair<String, Any?>) = audit(event.name, *fields)

fun audit(event: String, vararg fields: Pair<String, Any?>) {
    var builder = logger.atInfo().addMarker(AUDIT).setMessage(event)
    for ((k, v) in fields) builder = builder.addKeyValue(k, neutralized(v))
    builder.log()
}

/**
 * [value] with every character that can break a line, reorder how it reads or end its own quotes written as its
 * `\uXXXX` escape (the backslash too, so an escape never reads like typed text). A value without one is returned as
 * it is, so numbers, booleans and ordinary texts keep their type and content.
 */
internal fun neutralized(value: Any?): Any? = when (value) {
    null, is Number, is Boolean -> value
    is Collection<*> -> value.map(::neutralized)
    else -> {
        val text = value.toString()
        if (text.none(Char::isUnsafeInLog)) value else text.map { if (it.isUnsafeInLog()) it.escaped() else it.toString() }.joinToString("")
    }
}

private fun Char.escaped(): String = "\\u%04x".format(code)

// The console exporter prints `key="value"` and escapes nothing: a quote would let a value forge the next field.
private fun Char.isUnsafeInLog(): Boolean = this == '"' || this == '\\' || isISOControl() || isBidiControlOrSeparator()
