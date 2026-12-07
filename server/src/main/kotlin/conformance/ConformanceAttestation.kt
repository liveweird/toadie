package ch.nokillswit.conformance

import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/**
 * The manual attestation's wire shapes and bounds (`.claude/docs/conformance.md` "The attestation write", contract section
 * 6.10 in `conformance-contract/v1/CONTRACT.md`).
 * Logic-free DTOs; [sanitizeAttestation] is run by the route AND the service, so a direct caller stays guarded (the feature template).
 */

/** The attestable verdicts: an attestation is a person's PASS or FAIL, never an `ERROR` or a `NOT_APPLICABLE` (a runner's; A-CR-1). */
private val ATTESTABLE_VERDICTS: Set<String> = setOf(ConformanceVerdict.PASS.name, ConformanceVerdict.FAIL.name)

private const val MAX_NOTE_LENGTH = 2000
private const val MAX_EVIDENCE_URL_LENGTH = 2000
private val EVIDENCE_URL_SCHEMES = setOf("https")

/**
 * The characters that can reorder or break how a text reads: the Unicode `Bidi_Control` set (U+061C, U+200E, U+200F, U+202A-U+202E,
 * U+2066-U+2069) and the line and paragraph separators (U+2028, U+2029, which `Char.isISOControl` does not catch).
 */
private val BIDI_CONTROLS: Set<Char> =
    setOf('\u061C', '\u200E', '\u200F', '\u2028', '\u2029') + ('\u202A'..'\u202E').toSet() + ('\u2066'..'\u2069').toSet()

/**
 * The evidence-link rule an attestation and a runner's result share: an absolute ASCII `https` URL of at most 2000 characters without
 * credentials, stored and shown and never fetched (`.claude/docs/security.md` "Stored evidence URLs"); anything else is a `400`.
 */
internal fun requireEvidenceUrl(url: String) =
    requireWebUrl(url, "evidenceUrl", EVIDENCE_URL_SCHEMES, MAX_EVIDENCE_URL_LENGTH, shownSchemes = "https", asciiOnly = true)

/** Whether [text] holds a bidirectional control or a line or paragraph separator ([BIDI_CONTROLS]): it can reorder how the text reads. */
internal fun hasBidiControl(text: String): Boolean = text.any { it in BIDI_CONTROLS }

/**
 * `POST /api/v1/entities/{id}/conformance/{key}/attestations`. The verdict is a string (not the internal enum) so a body naming
 * anything but `PASS` or `FAIL` — `ERROR` included — is the validator's clean `400`, like any other bound. An unknown member is a `400`
 * from the deserializer. `checkedAt` and the reporter are never accepted from the client.
 */
@Serializable
data class AttestationRequest(val verdict: String, val note: String, val evidenceUrl: String? = null)

/**
 * One attestation as stored and as listed (newest first): the reporter is the attesting user's display name AT attest time.
 * `recordClosedAt` is the instant the record the attestation belongs to closed (the entity left the rule's scope), null while that
 * record is open and on the write's answer; `entityDeleted` is true when the record belongs to a SOFT-DELETED entity of the same
 * identity (the history follows the identity), false on the write's answer.
 */
@Serializable
data class ConformanceAttestation(
    val id: Long,
    val verdict: String,
    val checkedAt: Long,
    val note: String,
    val evidenceUrl: String?,
    val reporter: String,
    val recordClosedAt: Long?,
    val entityDeleted: Boolean,
)

/**
 * Returns [request] with its free text trimmed; throws a `400` for the first bound it breaks: the verdict is `PASS` or `FAIL`; the note
 * is required, 1-2000 characters after the trim, plain multi-line text (no control characters but line breaks and tabs, no bidirectional
 * controls); the evidence URL, when present, is an absolute ASCII `https` URL of at most 2000 characters without credentials (a blank
 * one is a `400`, not "absent").
 */
internal fun sanitizeAttestation(request: AttestationRequest): AttestationRequest {
    if (request.verdict !in ATTESTABLE_VERDICTS) throw BadRequestException("verdict must be PASS or FAIL")
    val note = sanitizeMultiLine(request.note, "note")
    if (hasBidiControl(note)) throw BadRequestException("note must not contain bidirectional control characters")
    if (note.length !in 1..MAX_NOTE_LENGTH) throw BadRequestException("note must be 1-$MAX_NOTE_LENGTH characters")
    val evidenceUrl = request.evidenceUrl?.let { sanitizeSingleLine(it, "evidenceUrl") }
    evidenceUrl?.let(::requireEvidenceUrl)
    return request.copy(note = note, evidenceUrl = evidenceUrl)
}
