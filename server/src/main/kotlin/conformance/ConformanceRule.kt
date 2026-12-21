package ch.nokillswit.conformance

import ch.nokillswit.entityquery.QueryDiagnostic
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * The `conformance/v1` wire shapes of a rule (`.claude/docs/conformance.md`, the contract fixtures under
 * `server/src/test/resources/conformance-contract/v1/`). Logic-free: every bound lives in
 * `ConformanceRuleValidation.kt`. A member the contract sends as an explicit `null` is a nullable member
 * with no default in a response DTO, and a `null` default in a request DTO so a request may leave it out;
 * where one type is both (the enforcement block) [EncodeDefault] pins the explicit `null` whatever the
 * encoder's own `encodeDefaults` says.
 */

@Serializable
enum class ConformanceMode { AUTOMATED, MANUAL }

/** A rule or override names an entity by `blueprint` + `identifier` only; `repository` belongs to the runner's results. */
@Serializable
data class ConformanceEntityRef(val blueprint: String, val identifier: String)

@Serializable
data class ConformanceScope(val query: String)

@Serializable
data class AutomatedEnforcement(val checkId: String, val freshnessDays: Int)

@Serializable
data class ManualEnforcement(val cadenceDays: Int, val instructions: String)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ConformanceEnforcement(
    val mode: ConformanceMode,
    @EncodeDefault val automated: AutomatedEnforcement? = null,
    @EncodeDefault val manual: ManualEnforcement? = null,
    @EncodeDefault val complyBy: String? = null,
)

/** The contract writes an override's body as `automated? | manual?`: the member that does not apply is absent, never `null`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ConformanceOverride(
    val entity: ConformanceEntityRef,
    val mode: ConformanceMode,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val automated: AutomatedEnforcement? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val manual: ManualEnforcement? = null,
)

/** `PUT /integration/conformance/v1/rules/{key}` — Hammurabi's whole rule document (section 6.4). */
@Serializable
data class ConformanceRulePush(
    val key: String,
    val adrId: Long,
    val revision: Long,
    val name: String,
    val status: String,
    val deleted: Boolean = false,
    val url: String,
    val supersededBy: String? = null,
    val scope: ConformanceScope,
    val enforcement: ConformanceEnforcement,
    val overrides: List<ConformanceOverride> = emptyList(),
)

/** The parts of a rule that are stored as one JSON document (`conformance_rules.document`); every other member has a column. */
@Serializable
data class ConformanceRuleBody(
    val scope: ConformanceScope,
    val enforcement: ConformanceEnforcement,
    val overrides: List<ConformanceOverride>,
)

/** The push answer: the STORED revision (so a refused older push shows what won) and the rule's current scope health. */
@Serializable
data class ConformancePushResponse(
    val key: String,
    val revision: Long,
    val applied: Boolean,
    val scopeHealth: String?,
)

/** `GET /integration/conformance/v1/rules/{key}` — the stored document, always with `deleted`, plus the reconciler's figures. */
@Serializable
data class ConformanceRuleResponse(
    val key: String,
    val adrId: Long,
    val revision: Long,
    val name: String,
    val status: String,
    val deleted: Boolean,
    val url: String,
    val supersededBy: String?,
    val scope: ConformanceScope,
    val enforcement: ConformanceEnforcement,
    val overrides: List<ConformanceOverride>,
    val scopeHealth: String?,
    val lastReconciledAt: Long?,
)

/**
 * `GET /api/v1/conformance/rules/{key}/revision-reset` (V57; the POST answers [ConformanceRevisionResetDone]): the stored
 * [revision] (kept), the waiver set's revision ([waiversRevision]: on the POST the one it CLEARED, on the GET the current one,
 * null = none or reset) and [resetAt], the instant of a reset still waiting for its next push (null = the floor is in force).
 */
@Serializable
data class ConformanceRevisionReset(val key: String, val revision: Long, val waiversRevision: Long?, val resetAt: Long?)

/** Which floor a reset lifts (2.89.0): the rule's own, the waiver set's, or both (the default, and what a body-less POST means). */
@Serializable
enum class ConformanceResetFloor(val liftsRule: Boolean, val liftsWaivers: Boolean) {
    RULE(liftsRule = true, liftsWaivers = false),
    WAIVERS(liftsRule = false, liftsWaivers = true),
    BOTH(liftsRule = true, liftsWaivers = true),
}

/** `POST …/revision-reset`'s optional body (2.89.0). Strict: an unknown member or an unknown [floor] is a `400`. */
@Serializable
data class ConformanceRevisionResetRequest(val floor: ConformanceResetFloor = ConformanceResetFloor.BOTH)

/**
 * The POST's answer: the [ConformanceRevisionReset] state plus the [floor] it lifted. A class of its own (not an optional member of
 * the state) so the GET's JSON has no `floor` key at all: the app's encoder writes defaults and nulls, and the contract says "absent".
 */
@Serializable
data class ConformanceRevisionResetDone(
    val key: String,
    val revision: Long,
    val waiversRevision: Long?,
    val resetAt: Long?,
    val floor: ConformanceResetFloor,
)

internal fun ConformanceRevisionReset.done(floor: ConformanceResetFloor) =
    ConformanceRevisionResetDone(key, revision, waiversRevision, resetAt, floor)

/** What cancelling a reset did: [cancelledResetAt] is the instant of the reset it withdrew, null when none was waiting. */
internal class ConformanceResetCancel(val cancelledResetAt: Long?)

/** `POST /integration/conformance/v1/scope/preview`. */
@Serializable
data class ScopePreviewRequest(val query: String, val sampleSize: Int = DEFAULT_PREVIEW_SAMPLE_SIZE)

@Serializable
data class ScopeBlueprintCount(val blueprint: String, val count: Int)

@Serializable
data class ScopeTeamCount(val team: String?, val count: Int)

@Serializable
data class ScopeSampleEntity(val id: Long, val blueprint: String, val identifier: String, val title: String, val team: String?)

/**
 * `QueryDiagnostic[]` "unchanged" (section 6.3): the entity routes answer it with absent members OMITTED (their own
 * encoder drops nulls), and the OpenAPI schema it is declared by makes `suggestion` a non-nullable string — so the
 * same list here is written without its `null` members rather than with `"suggestion": null`.
 */
internal object QueryDiagnosticsWithoutNulls :
    JsonTransformingSerializer<List<QueryDiagnostic>>(ListSerializer(QueryDiagnostic.serializer())) {
    override fun transformSerialize(element: JsonElement): JsonElement =
        JsonArray(element.jsonArray.map { JsonObject(it.jsonObject.filterValues { value -> value != JsonNull }) })
}

/** Section 6.3's answer: with non-empty [diagnostics] every count is zero and [sample] is empty. */
@Serializable
data class ScopePreviewResponse(
    @Serializable(with = QueryDiagnosticsWithoutNulls::class) val diagnostics: List<QueryDiagnostic>,
    val total: Int,
    val byBlueprint: List<ScopeBlueprintCount>,
    val byTeam: List<ScopeTeamCount>,
    val undetermined: Int,
    val sample: List<ScopeSampleEntity>,
    val evaluatedAt: Long,
)
