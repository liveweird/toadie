package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.blueprints.AggregationCalculationSpec
import ch.nokillswit.blueprints.AggregationPropertyDefinition
import ch.nokillswit.blueprints.BlueprintDefinition
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.MirrorPropertyDefinition
import ch.nokillswit.blueprints.PropertyDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.entities.EntityDocument
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityImportRequest
import ch.nokillswit.entities.EntityImportResponse
import ch.nokillswit.entities.EntityResponse
import ch.nokillswit.entities.EntityService
import ch.nokillswit.entities.NarrowAbandon
import ch.nokillswit.entities.NarrowReadLimits
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.users.UserRole
import io.ktor.client.call.body
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * What the narrowed list/read RESERVES (`.claude/docs/security.md` "A page or single read fetches only the rows its answer consults"):
 * the cost follows the page, never the blueprints it touches. Every figure here is the read ledger's own: [ReadLedger.peak] is the most
 * bytes any moment of the read held, so "the peak does not grow" and "this capacity admits it, one byte less refuses it" are exact.
 * Fixtures are planted verbatim (`TestBlueprints.plant`/`TestEntities.plant`) under a per-test tag.
 */
class EntityNarrowReadBudgetTest {

    private val page20 = PageRequest(1, 20, listOf(SortField("id", false)))
    private val itemsSerializer = ListSerializer(EntityResponse.serializer())

    private fun relation(target: String, many: Boolean = false) = RelationDefinition("R", target = target, required = false, many = many)

    private fun json(definition: BlueprintDefinition) = blueprintJson.encodeToString(BlueprintDefinition.serializer(), definition)

    private fun document(properties: Map<String, String> = emptyMap(), relations: Map<String, String> = emptyMap()) =
        blueprintJson.encodeToString(
            EntityDocument(
                buildJsonObject { properties.forEach { (k, v) -> put(k, v) } },
                buildJsonObject { relations.forEach { (k, v) -> put(k, v) } },
            ),
        )

    private suspend fun EntityService.pageOf(blueprint: String) = list(EntityFilter(blueprint, null), page20)

    private fun planted(blueprint: String, identifier: String, document: String = document()) =
        TestEntities.Planted(blueprint, identifier, document)

    private fun tag() = "nb${UUID.randomUUID().toString().substring(0, 8)}"

    /** The ONE fixture of most cases: [pages] `host` rows each naming one of the `target` rows through `ref` and mirroring its `p`. */
    private class Net(val tag: String, val creator: UInt) {
        val target = "${tag}t"
        val host = "${tag}h"
        val plain = "${tag}f"
        val other = "${tag}o"
        val hostIdentifiers = (1..20).map { "h$it" }
        val blueprintIdentifiers get() = listOf(target, host, plain, other)
    }

    private fun Net.definitions() = mapOf(
        target to json(BlueprintDefinition(schema = BlueprintSchema(properties = mapOf("p" to PropertyDefinition(type = "string"))))),
        host to json(
            BlueprintDefinition(
                relations = mapOf("ref" to relation(target)),
                mirrorProperties = mapOf("tp" to MirrorPropertyDefinition("TP", "ref.p")),
            ),
        ),
        plain to json(BlueprintDefinition(relations = mapOf("ref" to relation(target)))),
        other to json(BlueprintDefinition(schema = BlueprintSchema(properties = mapOf("p" to PropertyDefinition(type = "string"))))),
    )

    private fun Net.hostRows() = hostIdentifiers.mapIndexed { i, id ->
        TestEntities.Planted(host, id, document(relations = mapOf("ref" to "t${i % 5}")))
    }

    private fun Net.targetRows(from: Int, to: Int, filler: Int = 0) =
        (from..to).map { planted(target, "t$it", document(properties = mapOf("p" to "value-$it" + "x".repeat(filler)))) }

    private suspend fun Net.plantAll() {
        TestBlueprints.plant(definitions(), creator)
        val unrelated = (1..30).map { planted(other, "o$it", document(mapOf("p" to "x".repeat(2000)))) }
        TestEntities.plant(hostRows() + targetRows(0, 49) + unrelated, creator)
    }

    private suspend fun Net.cleanUp(extra: List<String> = emptyList()) {
        val identifiers = hostIdentifiers + (0..120).map { "t$it" } + (1..30).map { "o$it" } + (1..30).map { "f$it" } + extra
        TestEntities.removeInBulk(*identifiers.toTypedArray())
        TestBlueprints.removeInBulk(*blueprintIdentifiers.toTypedArray())
    }

    private suspend fun peakOf(blueprint: String, narrow: Boolean, capacity: Long = 64L * 1024 * 1024): Long {
        val ledger = ReadLedger(capacity)
        TestEntities.tunedService(readLedger = ledger, narrowReads = narrow).list(EntityFilter(blueprint, null), page20)
        return ledger.peak
    }

    @Test
    fun `a page with no content demand reserves nothing and answers on a one-byte ledger`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-free"), "pw"))
        try {
            net.plantAll()
            TestEntities.plant((1..6).map { planted(net.plain, "f$it", document(relations = mapOf("ref" to "t$it"))) }, net.creator)
            val ledger = ReadLedger(capacity = 1)
            val service = TestEntities.tunedService(readLedger = ledger)
            // The `other` blueprint is reference-free; `plain` names targets by existence only (the findings) — neither reads a row.
            assertEquals(20, service.list(EntityFilter(net.other, null), page20).items.size)
            val plain = service.list(EntityFilter(net.plain, null), page20)
            assertEquals(6, plain.items.size)
            assertTrue(plain.items.all { it.findings.isEmpty() }, "every named target exists")
            assertEquals(0L, ledger.peak, "nothing was admitted")
            assertEquals(0L, service.narrowReads.totalAbandons)
            // The same page on the 2.59.0 read loads (and reserves) every row of the target blueprint, so one byte is not enough.
            assertFailsWith<BadRequestException> {
                TestEntities.tunedService(readLedger = ReadLedger(capacity = 1), narrowReads = false).pageOf(net.plain)
            }
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `the peak of a page does not grow when unreferenced rows are added to its target blueprint`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-peak"), "pw"))
        try {
            net.plantAll()
            val before = peakOf(net.host, narrow = true)
            val wholeBefore = peakOf(net.host, narrow = false)
            assertTrue(before > 0, "the mirror reads its landed rows")
            assertTrue(before < wholeBefore, "narrow $before < whole $wholeBefore")
            TestEntities.plant(net.targetRows(50, 120, filler = 5000), net.creator)
            assertEquals(before, peakOf(net.host, narrow = true), "unreferenced rows add nothing to the narrowed read")
            assertTrue(peakOf(net.host, narrow = false) > wholeBefore, "the 2.59.0 read grows with the target blueprint")
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `the exact peak admits the read and one byte less is the caller's own 400 with nothing left in flight`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-exact"), "pw"))
        try {
            net.plantAll()
            val peak = peakOf(net.host, narrow = true)
            val fits = ReadLedger(peak)
            assertEquals(20, TestEntities.tunedService(readLedger = fits).list(EntityFilter(net.host, null), page20).items.size)
            assertEquals(0L, fits.inFlightBytes)
            val tooSmall = ReadLedger(peak - 1)
            assertFailsWith<BadRequestException> { TestEntities.tunedService(readLedger = tooSmall).pageOf(net.host) }
            assertEquals(0L, tooSmall.inFlightBytes, "a refused read holds nothing")
            val single = TestEntities.service.list(EntityFilter(net.host, null), page20).items.first().id
            val readPeak = ReadLedger(64L * 1024 * 1024).also { TestEntities.tunedService(readLedger = it).read(single) }.peak
            assertTrue(readPeak in 1..peak, "a single read reserves no more than the page ($readPeak <= $peak)")
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `a sibling holding all but one byte refuses the read with a 429 and the read answers once it lets go`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-sibling"), "pw"))
        try {
            net.plantAll()
            val peak = peakOf(net.host, narrow = true)
            val ledger = ReadLedger(peak + 1024)
            val service = TestEntities.tunedService(readLedger = ledger)
            val sibling = ledger.open().apply { reserve(ledger.inFlightBytes + peak + 1024 - 1) }
            assertFailsWith<TooManyRequestsException> { service.list(EntityFilter(net.host, null), page20) }
            sibling.close()
            assertEquals(20, service.list(EntityFilter(net.host, null), page20).items.size)
            assertEquals(0L, ledger.inFlightBytes)
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `an aggregation page's peak follows the rows naming its entities, not the source blueprint`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-agg"), "pw"))
        val owner = "${net.tag}a"
        val source = "${net.tag}s"
        try {
            TestBlueprints.plant(
                mapOf(
                    owner to json(
                        BlueprintDefinition(
                            aggregationProperties = mapOf(
                                "n" to AggregationPropertyDefinition("N", source, AggregationCalculationSpec("entities", "count")),
                            ),
                        ),
                    ),
                    source to json(BlueprintDefinition(relations = mapOf("owner" to relation(owner)))),
                ) + net.definitions(),
                net.creator,
            )
            TestEntities.plant(
                (1..10).map { TestEntities.Planted(owner, "a$it") } +
                    (1..10).map { TestEntities.Planted(source, "s$it", document(relations = mapOf("owner" to "a${it % 10 + 1}"))) } +
                    net.targetRows(0, 49),
                net.creator,
            )
            val before = peakOf(owner, narrow = true)
            assertTrue(before > 0, "the aggregation loads the rows that point at the page")
            TestEntities.plant(net.targetRows(50, 100, filler = 4000), net.creator)
            assertEquals(before, peakOf(owner, narrow = true), "an unrelated blueprint's rows are not read")
            val elsewhere = document(relations = mapOf("owner" to "elsewhere"))
            TestEntities.plant((41..80).map { planted(source, "s$it", elsewhere) }, net.creator)
            assertEquals(before, peakOf(owner, narrow = true), "nor the source rows that name no entity of the page (2.82.0)")
            TestEntities.plant((11..40).map { planted(source, "s$it", document(relations = mapOf("owner" to "a1"))) }, net.creator)
            assertTrue(peakOf(owner, narrow = true) > before, "the rows naming one of them are")
            val counts = TestEntities.service.list(EntityFilter(owner, null), page20).items.map { it.properties["n"] }
            val wholeCounts = TestEntities.tunedService(narrowReads = false).pageOf(owner).items.map { it.properties["n"] }
            assertEquals(counts, wholeCounts)
        } finally {
            net.cleanUp(extra = (1..80).map { "s$it" } + (1..10).map { "a$it" })
            TestBlueprints.removeInBulk(owner, source)
        }
    }

    @Test
    fun `an inbound aggregation fan-out over the lookup cap falls back with the same answer and no double booking`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-fan"), "pw"))
        val owner = "${net.tag}a"
        val source = "${net.tag}s"
        try {
            TestBlueprints.plant(
                mapOf(
                    owner to json(
                        BlueprintDefinition(
                            aggregationProperties = mapOf(
                                "n" to AggregationPropertyDefinition("N", source, AggregationCalculationSpec("entities", "count")),
                            ),
                        ),
                    ),
                    source to json(BlueprintDefinition(relations = mapOf("owner" to relation(owner)))),
                ),
                net.creator,
            )
            TestEntities.plant(
                (1..10).map { TestEntities.Planted(owner, "a$it") } +
                    (1..60).map { planted(source, "s$it", document(relations = mapOf("owner" to "a${it % 10 + 1}"))) },
                net.creator,
            )
            val wholeLedger = ReadLedger(64L * 1024 * 1024)
            val expected = blueprintJson.encodeToString(
                itemsSerializer,
                TestEntities.tunedService(readLedger = wholeLedger, narrowReads = false).pageOf(owner).items,
            )
            // Ten owners, each asking its inbound candidates: 10 questions + 60 candidates are 70 lookups once loaded. A cap of 40
            // refuses the discovery; the default cap does not.
            val ledger = ReadLedger(64L * 1024 * 1024)
            val capped = TestEntities.tunedService(readLedger = ledger, narrowLimits = NarrowReadLimits(maxLookups = 40))
            assertEquals(expected, blueprintJson.encodeToString(itemsSerializer, capped.pageOf(owner).items))
            assertEquals(1L, capped.narrowReads.abandons(NarrowAbandon.LOOKUPS), "the wide fan-out is counted once")
            assertEquals(1L, capped.narrowReads.totalAbandons)
            assertEquals(0L, ledger.inFlightBytes, "nothing left booked")
            assertTrue(ledger.peak <= wholeLedger.peak, "the abandoned attempt's room was released before the whole path's")
            val roomy = TestEntities.tunedService(readLedger = ReadLedger(64L * 1024 * 1024))
            assertEquals(expected, blueprintJson.encodeToString(itemsSerializer, roomy.pageOf(owner).items))
            assertEquals(0L, roomy.narrowReads.totalAbandons, "under the default cap the same page is discovered narrowed")
        } finally {
            net.cleanUp(extra = (1..60).map { "s$it" } + (1..10).map { "a$it" })
            TestBlueprints.removeInBulk(owner, source)
        }
    }

    @Test
    fun `each cap abandons to the whole path, answers what it answers, and never books twice`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-caps"), "pw"))
        try {
            net.plantAll()
            val wholeLedger = ReadLedger(64L * 1024 * 1024)
            val expected = blueprintJson.encodeToString(
                itemsSerializer,
                TestEntities.tunedService(readLedger = wholeLedger, narrowReads = false).list(EntityFilter(net.host, null), page20).items,
            )
            val cases = mapOf(
                NarrowAbandon.IDENTITIES to NarrowReadLimits(maxIdentities = 1),
                NarrowAbandon.IDENTIFIER_CHARS to NarrowReadLimits(maxIdentifierChars = 1),
                NarrowAbandon.ROUNDS to NarrowReadLimits(maxRounds = 1),
                NarrowAbandon.LOOKUPS to NarrowReadLimits(maxLookups = 1),
            )
            cases.forEach { (reason, limits) ->
                val ledger = ReadLedger(64L * 1024 * 1024)
                val service: EntityService = TestEntities.tunedService(readLedger = ledger, narrowLimits = limits)
                val actual = blueprintJson.encodeToString(itemsSerializer, service.list(EntityFilter(net.host, null), page20).items)
                assertEquals(expected, actual, "$reason: the fallback answers exactly the whole path's response")
                assertEquals(1L, service.narrowReads.abandons(reason), "$reason counted once")
                assertEquals(1L, service.narrowReads.totalAbandons, "$reason is the only reason")
                assertEquals(0L, ledger.inFlightBytes, "$reason: nothing left booked")
                assertTrue(ledger.peak <= wholeLedger.peak, "$reason: the abandoned attempt's room was released before the whole path's")
            }
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `a single read reserves what its answer consults, as a page does`() = testApplication {
        usePostgresTestcontainer()
        val net = Net(tag(), TestUsers.seed(uniqueEmail("nb-read"), "pw"))
        try {
            net.plantAll()
            val id = TestEntities.service.list(EntityFilter(net.host, null), page20).items.first().id
            val narrowLedger = ReadLedger(64L * 1024 * 1024)
            val wholeLedger = ReadLedger(64L * 1024 * 1024)
            val narrowRead = TestEntities.tunedService(readLedger = narrowLedger).read(id)
            val wholeRead = TestEntities.tunedService(readLedger = wholeLedger, narrowReads = false).read(id)
            assertEquals(wholeRead?.let { blueprintJson.encodeToString(EntityResponse.serializer(), it) },
                narrowRead?.let { blueprintJson.encodeToString(EntityResponse.serializer(), it) })
            assertTrue(narrowLedger.peak in 1 until wholeLedger.peak, "narrow ${narrowLedger.peak} < whole ${wholeLedger.peak}")
        } finally {
            net.cleanUp()
        }
    }

    @Test
    fun `a service page of twenty on the sample ontology reserves a fraction of what it did`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("nb-sample", UserRole.ADMIN)
        val bpFiles = SampleData.numberedFiles("blueprints")
        val requests = bpFiles.map { blueprintJson.decodeFromString<BlueprintRequest>(it.readText()) }
        val documents = SampleData.numberedFiles("entities")
            .flatMap { Json.parseToJsonElement(it.readText()).jsonArray.map { d -> d.jsonObject } }
        val identifiers = mutableListOf<String>()
        val hierarchiesBefore = SampleData.snapshotHierarchies()
        try {
            TestHierarchies.ensure(*SampleData.requiredHierarchies)
            SampleData.loadBlueprints(admin, bpFiles)
            val imported = admin.postJson("/api/v1/entities/import", EntityImportRequest(documents = documents))
                .body<EntityImportResponse>()
            imported.results.forEach { row -> row.identifier?.let { identifiers += it } }
            val whole = peakOf("service", narrow = false)
            val narrow = peakOf("service", narrow = true)
            println("LEDGER PEAK service page of 20 on the sample ontology: 2.59.0 whole path = $whole bytes, narrowed = $narrow bytes")
            assertTrue(narrow < whole / 2, "narrowed $narrow vs whole $whole")
        } finally {
            try {
                TestEntities.removeInBulk(*identifiers.toTypedArray())
                TestBlueprints.restoreSystemBlueprints()
                TestBlueprints.removeInBulk(*requests.map { it.identifier }.toTypedArray())
            } finally {
                SampleData.restoreHierarchies(hierarchiesBefore)
            }
        }
    }

}
