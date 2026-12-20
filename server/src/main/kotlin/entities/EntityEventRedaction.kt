package ch.nokillswit.entities

import kotlinx.serialization.Serializable

/** `GET …/events/{eventId}/redact`: what else of this entity's history records values for the same fields. */
@Serializable
data class EntityEventRedactionCheckResponse(
    /** The entity's OTHER entries that still hold a value for a field this entry names. */
    val relatedEvents: Int,
)

/** `POST …/events/{eventId}/redact`. */
@Serializable
data class EntityEventRedactionRequest(
    /** Also blank the entity's other entries that hold a value for a field this entry names. */
    val includeRelated: Boolean = false,
)

@Serializable
data class EntityEventRedactionResponse(
    /** The entries this call blanked; 0 when none of them held a value any more. */
    val redactedEvents: Int,
)

/** What a redaction did: the ids it blanked and the one moment every one of them carries. */
internal data class EntityEventRedaction(val eventIds: List<UInt>, val redactedAt: Long)

/** The event param (epoch millis) that marks an entry whose values an administrator removed. */
internal const val PARAM_REDACTED_AT = "redactedAt"

/**
 * The params a redaction KEEPS: names of fields, ids, counts and markers, none of which can hold a value someone typed. An ALLOWLIST on
 * purpose: a param added later is removed until someone decides here that it is harmless. Deliberately absent: every
 * `<path>.from`/`.to`/`.added`/`.removed` companion and a cascade's `causeFrom`/`causeTo` (identifiers are typed text too).
 */
private val KEPT_PARAMS = setOf(
    "blueprint", "origin", "bulkId", PARAM_RESTORED_VERSION, "cascaded", "causeEntityId", "causeBlueprint", "changed", "more",
    PARAM_REDACTED_AT,
)

private val VALUE_SUFFIXES = listOf(".from", ".to", ".added", ".removed")

/** Whether an entry still holds anything a redaction would remove. */
internal fun holdsValues(params: Map<String, String>): Boolean = params.keys.any { it !in KEPT_PARAMS }

/** The entry without its values, marked; the fact that its fields changed stays. */
internal fun redactParams(params: Map<String, String>, redactedAt: Long): Map<String, String> =
    params.filterKeys { it in KEPT_PARAMS } + (PARAM_REDACTED_AT to redactedAt.toString())

/** The field paths an entry names, whether or not it (still) holds their values. */
internal fun changedPathsOf(params: Map<String, String>): List<String> = params["changed"]?.split(",").orEmpty()

/** Whether an entry holds a value for one of [paths]. */
internal fun holdsValueFor(params: Map<String, String>, paths: Collection<String>): Boolean =
    paths.any { path -> VALUE_SUFFIXES.any { (path + it) in params } }
