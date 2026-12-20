package ch.nokillswit.entities

import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.blueprintJson
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

private const val MAX_PAGE_RAW_BYTES = 1024L * 1024
private const val MAX_PAGE_DECODED_BYTES = 8L * 1024 * 1024

/** Bounds eager Port definition/page decoding before a GraphQL root can retain the result.
 * The GraphQL request budget separately accounts for values retained across multiple roots. */
class OntologyReadBudget internal constructor(private val rawLimit: Long, private val decodedLimit: Long) {
    constructor() : this(MAX_PAGE_RAW_BYTES, MAX_PAGE_DECODED_BYTES)

    private var rawBytes = 0L
    private var decodedBytes = 0L

    /** The fresh budget [forAttempt] made from this one most recently: what a read actually charged (tests compare two paths by it). */
    internal var lastAttempt: OntologyReadBudget? = null
        private set

    /** What was charged so far: the raw definition bytes and the decoded estimate. */
    internal val charged: Pair<Long, Long> get() = rawBytes to decodedBytes

    internal fun nextAttempt(): OntologyReadBudget = OntologyReadBudget(rawLimit, decodedLimit).also { lastAttempt = it }

    fun parse(raw: String): JsonElement {
        rawBytes += raw.toByteArray(Charsets.UTF_8).size
        if (rawBytes > rawLimit) refuse()
        val element = blueprintJson.parseToJsonElement(raw)
        retain(element)
        return element
    }

    /**
     * Refuses at once when the stored definitions' [octets] alone exceed the raw limit (2.83.0): the shared read checks this in its
     * first short snapshot, so such a request is refused before it waits for, or builds, a shared workspace — as the unshared decode
     * refuses before it reads a row.
     */
    internal fun requireRawWithin(octets: Long) {
        if (octets > rawLimit) refuse()
    }

    /** What [parse] would have charged for a definition the shared workspace already decoded and measured (2.83.0), in [parse]'s order. */
    internal fun charge(cost: DefinitionCost) {
        rawBytes += cost.rawBytes
        if (rawBytes > rawLimit) refuse()
        charge(cost.decodedBytes)
    }

    fun retain(element: JsonElement) {
        charge(estimatedHeapBytes(element))
    }

    fun retainFindings(findings: List<EntityFinding>) {
        charge(estimatedFindingsBytes(findings))
    }

    private fun charge(bytes: Long) {
        decodedBytes += bytes
        if (decodedBytes > decodedLimit) refuse()
    }

    private fun refuse(): Nothing = throw BadRequestException("Ontology read exceeds the document budget; reduce pageSize or document size")
}

/** One stored definition's [OntologyReadBudget.parse] charges: its UTF-8 length and the estimated heap of its decoded tree. */
internal data class DefinitionCost(val rawBytes: Long, val decodedBytes: Long)

/** A blueprint definition decoded from ONE parse, with the [DefinitionCost] [OntologyReadBudget.parse] would have charged for it. */
internal fun measuredDefinition(raw: String): Pair<BlueprintDefinition, DefinitionCost> {
    val element = blueprintJson.parseToJsonElement(raw)
    val cost = DefinitionCost(raw.toByteArray(Charsets.UTF_8).size.toLong(), estimatedHeapBytes(element))
    return blueprintJson.decodeFromJsonElement<BlueprintDefinition>(element) to cost
}

/**
 * The estimated heap of one findings list (`64 + 160 + 2 x chars` per finding) — [OntologyReadBudget.retainFindings]'s figure, shared
 * with the REST Errors response estimate (`errorsBody`), which charges the same shape for the rows it built.
 */
internal fun estimatedFindingsBytes(findings: List<EntityFinding>): Long =
    64L + findings.sumOf { 160L + 2L * (it.code.length + it.field.length + it.message.length) }

/**
 * The budget one ATTEMPT of a waiting read starts from (2.48.0): a retried read ([ch.nokillswit.infra.concurrency.withWaitingReservation])
 * re-reads everything, so it must not inherit the counts its refused attempt charged — a fresh budget when the caller bounds the read, none
 * when it does not.
 */
internal fun OntologyReadBudget?.forAttempt(): OntologyReadBudget? = this?.nextAttempt()

/** Keep ordinary REST reads unchanged; integration callers opt into a cumulative document cap. */
internal inline fun <reified T> decodeForRead(raw: String, budget: OntologyReadBudget?): T =
    if (budget == null) blueprintJson.decodeFromString<T>(raw)
    else blueprintJson.decodeFromJsonElement<T>(budget.parse(raw))
