package ch.nokillswit

import ch.nokillswit.SampleData.asRequest
import ch.nokillswit.blueprints.BlueprintImportRequest
import ch.nokillswit.blueprints.BlueprintImportResponse
import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintResponse
import ch.nokillswit.blueprints.blueprintJson
import ch.nokillswit.blueprints.isSystemIdentifier
import ch.nokillswit.conversion.ConversionMapping
import ch.nokillswit.conversion.ConversionMappingRequest
import ch.nokillswit.dictionaries.DictionaryEntryList
import ch.nokillswit.entities.EntityErrorsReport
import ch.nokillswit.infra.importing.OntologyImportStatus
import ch.nokillswit.labels.LabelList
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Executable documentation for `sample-data/port/commerce-payments/blueprints/` — the
 * fifteen-blueprint baseline
 * ontology the platform catalog is built on (`.claude/docs/ontology.md`, v1.25.2; the sample
 * set since v1.25.3; adopting the v1.26.0 system blueprints and real ownership since v1.26.0).
 * Loads the numbered files through the real API in dependency order (every relation target must
 * already exist) via [SampleData.loadBlueprint] — `_team`/`_user` (`_`-prefixed identifiers) are
 * `PUT` extensions of the rows `V31__system_blueprints.sql` seeds, every other blueprint is a
 * fresh `POST` — pins the `blueprintJson` round trip (for `_team`/`_user` the file IS the full
 * desired definition, base shape included, so byte-for-structure equality still holds), and then
 * pins the four contracts the set makes:
 *
 * 1. **Vocabulary and the Backstage round trip**: the default conversion mapping
 *    (`sample-data/port/commerce-payments/mapping/backstage.json`) is stored through the real
 *    API and must come back with zero blocking findings AND zero drift — the mapping is the
 *    single source of which enum mirrors which registry (type dictionaries, lifecycles, label
 *    values, tag categories), so the test-side tables this contract used to keep are gone.
 * 2. **Hierarchy**: `hierarchyRelations` (v1.32.0, a map — several PARALLEL hierarchies) names
 *    TWO forests: `composition` — the org tree (`_team` → `_team`) and the architecture tree
 *    (domain → system → service/library/api/resource/dataset → workload, cluster → environment,
 *    api_adoption/dataset_adoption → service) — and `deployment` — workload → cluster →
 *    environment, sharing `cluster`'s own `environment` relation with `composition`.
 * 3. **Ownership**: every blueprint but `_team`/`_user`/environment declares `ownership` — Direct
 *    on domain/system/service/library/api/resource/cluster/dataset (no `owned_by` relation: the
 *    team field IS the ownership, v1.26.0), Inherited via `service` on workload and via
 *    `consumer` on api_adoption/dataset_adoption (2.13.0).
 * 4. **System blueprints stay put**: `_team`/`_user` are the seeded rows, not fresh creates.
 *
 * Test cwd is `server/` (the Gradle test task's default working directory), so the fixture
 * files are read via `../sample-data/port/commerce-payments/blueprints`. The identifiers
 * (`_team`, `domain`, …) are
 * plain, but the shared Testcontainers database is fine: this test restores the system
 * blueprints' base shape and removes every non-system identifier in `finally`, and
 * [SampleEntitiesTest] — which loads the same set — cleans up the same way. Both classes of one
 * test JVM run one after the other against that JVM's own container; with parallel forks
 * (`-PtestForks`) the classes in another fork have a container of their own, never this one.
 */
class SampleBlueprintsTest {

    @Test
    fun `the sample set loads in order and speaks the seeded vocabulary`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("bpsample", UserRole.ADMIN)
        val files = SampleData.numberedFiles("blueprints")
        // The `01-team.json`/`02-user.json` FILE names stay unrenamed (their JSON `identifier`
        // became `_team`/`_user`, not the filename) — so the loaded-in-order check compares the
        // decoded identifiers, the thing that actually matters for dependency order.
        val decoded = files.map { it to blueprintJson.decodeFromString<BlueprintRequest>(it.readText()) }
        assertEquals(EXPECTED_ORDER, decoded.map { it.second.identifier })

        val identifiers = decoded.map { it.second.identifier }
        val requests = decoded.associate { it.second.identifier to it.second }
        val hierarchiesBefore = SampleData.snapshotHierarchies()
        try {
            TestHierarchies.ensure(*SampleData.requiredHierarchies)
            // Two passes (phase 5, v1.27.0): a forward-referencing aggregation target (domain ->
            // system, system -> service/workload) only exists once the FULL set has loaded, so
            // the round-trip check below runs against the post-pass-2 response, not per file.
            val responsesByIdentifier = SampleData.loadBlueprints(admin, files)
            decoded.forEach { (file, request) ->
                val reread = responsesByIdentifier.getValue(request.identifier)
                assertEquals(
                    SampleData.canonicalBlueprint(file.readText()),
                    Json.parseToJsonElement(blueprintJson.encodeToString(reread.asRequest())),
                    "${file.name} did not round-trip byte-for-structure through blueprintJson",
                )
            }

            assertHierarchy(requests)
            assertOwnership(requests)
            assertComputedProperties(requests)
            assertDefaultMapping(admin, requests)
        } finally {
            try {
                TestBlueprints.restoreSystemBlueprints()
                // domain <-> system form a reference cycle (domain's aggregation targets system,
                // system's own relation targets domain back) that the plain retry-based remove()
                // below cannot resolve on its own — see SampleData.stripAggregationsForCleanup's KDoc.
                SampleData.stripAggregationsForCleanup(requests)
                TestBlueprints.remove(*identifiers.toTypedArray())
            } finally {
                SampleData.restoreHierarchies(hierarchiesBefore)
            }
        }
    }

    /**
     * 2.5.0 (`entities/EntityErrors.kt`): the Errors report's static checkers (mirror/aggregation/
     * ownership path health, calculation compile verdicts) must never flag the baseline ontology —
     * every one of its computed paths and expressions resolves cleanly at runtime
     * (`SampleEntitiesTest` pins that with real entities). Since 2.10.2 every sample blueprint
     * carries the public raw-GitHub `sourceUrl` of its own file (`SampleData.loadBlueprints`'s
     * default), so a fresh load yields ZERO blueprint rows on the report — rows with no findings
     * are omitted entirely (`EntityErrorsReport`'s own KDoc) — and any row at all is a checker
     * false positive. A second block proves the source-less path still reports: clearing one
     * sample blueprint's `sourceUrl` via an ordinary PUT must surface `SOURCE_MISSING` as its
     * ONLY finding.
     */
    @Test
    fun `the sample ontology yields zero blueprint rows on the report - any row is a checker false positive`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("bpsample-errors", UserRole.ADMIN)
        val files = SampleData.numberedFiles("blueprints")
        val decoded = files.map { it to blueprintJson.decodeFromString<BlueprintRequest>(it.readText()) }
        val identifiers = decoded.map { it.second.identifier }
        val requests = decoded.associate { it.second.identifier to it.second }
        val hierarchiesBefore = SampleData.snapshotHierarchies()
        try {
            TestHierarchies.ensure(*SampleData.requiredHierarchies)
            val responsesByIdentifier = SampleData.loadBlueprints(admin, files)

            val errorsQuery = identifiers.joinToString("&") { "blueprint=$it" }
            val report = admin.get("/api/v1/entities/errors?$errorsQuery").body<EntityErrorsReport>()
            assertTrue(report.blueprints.isEmpty(), "false-positive rows on the sample ontology: ${report.blueprints}")

            // The source-less path still reports: BlueprintResponse.asRequest() carries no
            // sourceUrl, so an ordinary PUT of it CLEARS the stored reference (the envelope's
            // own PUT-is-full-replace rule) without touching anything else about the definition.
            val probeIdentifier = "domain"
            val probe = responsesByIdentifier.getValue(probeIdentifier)
            val clearPut = admin.put("/api/v1/blueprints/${probe.id}") {
                contentType(ContentType.Application.Json)
                setBody(blueprintJson.encodeToString(probe.asRequest()))
            }
            assertEquals(HttpStatusCode.NoContent, clearPut.status, "PUT (clear sourceUrl) $probeIdentifier: ${clearPut.bodyAsText()}")

            val clearedReport = admin.get("/api/v1/entities/errors?blueprint=$probeIdentifier").body<EntityErrorsReport>()
            val clearedRow = clearedReport.blueprints.single { it.identifier == probeIdentifier }
            assertEquals(
                listOf("SOURCE_MISSING"),
                clearedRow.findings.map { it.code },
                "source-less $probeIdentifier: ${clearedRow.findings}",
            )
            // No explicit restore: `finally` below soft-deletes every sample blueprint, `domain`
            // included, so the cleared sourceUrl leaves no lingering shared state.
        } finally {
            try {
                TestBlueprints.restoreSystemBlueprints()
                // domain <-> system form a reference cycle the plain retry-based remove() cannot
                // resolve on its own — the [restoreSystemBlueprints]/`stripAggregationsForCleanup`
                // idiom from the first test in this file.
                SampleData.stripAggregationsForCleanup(requests)
                TestBlueprints.remove(*identifiers.toTypedArray())
            } finally {
                SampleData.restoreHierarchies(hierarchiesBefore)
            }
        }
    }

    /**
     * Phase 6 (v1.28.0): the same fifteen files are also a valid `POST /api/v1/blueprints/import`
     * BATCH, not just a sequential POST/PUT script — `_team`/`_user` already exist (seeded by
     * V31), so with `replaceExisting = true` they answer `UPDATED` and the other thirteen `CREATED`;
     * the planner's own ordering + two-pass deferral (`.claude/docs/port-data-model.md` "Import
     * and export") must resolve the exact same forward-referencing aggregations
     * (`loadBlueprints`'s pass 2, above) without any file-order hint from the caller — the
     * documents are submitted in their on-disk (dependency) order, but nothing about the import
     * endpoint requires that; the planner computes its own order from the definitions.
     */
    @Test
    fun `the sample set also imports as one batch, matching the two-pass load`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("bpimport", UserRole.ADMIN)
        val files = SampleData.numberedFiles("blueprints")
        val decoded = files.map { it to blueprintJson.decodeFromString<BlueprintRequest>(it.readText()) }
        val identifiers = decoded.map { it.second.identifier }
        val documents = files.map { Json.parseToJsonElement(it.readText()).jsonObject }
        val hierarchiesBefore = SampleData.snapshotHierarchies()

        try {
            TestHierarchies.ensure(*SampleData.requiredHierarchies)
            val response = admin.postJson(
                "/api/v1/blueprints/import",
                BlueprintImportRequest(documents = documents, replaceExisting = true),
            ).body<BlueprintImportResponse>()

            assertEquals(files.size, response.results.size)
            decoded.forEachIndexed { index, (_, request) ->
                val row = response.results[index]
                assertEquals(request.identifier, row.identifier, "row $index identifier")
                val expected = if (isSystemIdentifier(request.identifier)) OntologyImportStatus.UPDATED else OntologyImportStatus.CREATED
                assertEquals(expected, row.status, "${request.identifier} import status")
                assertNotNull(row.id, "${request.identifier} must carry a stored id")
            }

            decoded.forEach { (file, request) ->
                val row = response.results.first { it.identifier == request.identifier }
                val reread = admin.get("/api/v1/blueprints/${row.id}").body<BlueprintResponse>()
                assertEquals(
                    SampleData.canonicalBlueprint(file.readText()),
                    Json.parseToJsonElement(blueprintJson.encodeToString(reread.asRequest())),
                    "${file.name} did not round-trip through the import batch",
                )
            }
        } finally {
            try {
                TestBlueprints.restoreSystemBlueprints()
                SampleData.stripAggregationsForCleanup(decoded.associate { it.second.identifier to it.second })
                TestBlueprints.remove(*identifiers.toTypedArray())
            } finally {
                SampleData.restoreHierarchies(hierarchiesBefore)
            }
        }
    }

    /**
     * v1.32.0: `hierarchyRelations` is a MAP, so the baseline ontology now names TWO parallel
     * hierarchies — `composition` (the pre-1.32 single pointer, unchanged: the org tree via
     * `_team` and the architecture tree via domain/system/service/...) and `deployment` (new:
     * workload -> cluster -> environment, `cluster`'s own `environment` relation serving BOTH).
     */
    private fun assertHierarchy(requests: Map<String, BlueprintRequest>) {
        assertEquals(EXPECTED_COMPOSITION, requests.mapValues { it.value.hierarchyRelations?.get("composition") })
        assertEquals(EXPECTED_DEPLOYMENT, requests.mapValues { it.value.hierarchyRelations?.get("deployment") })
        assertHierarchyForest(requests, EXPECTED_COMPOSITION, EXPECTED_PARENT, "composition")
        assertHierarchyForest(requests, EXPECTED_DEPLOYMENT, EXPECTED_DEPLOYMENT_PARENT, "deployment")
    }

    private fun assertHierarchyForest(
        requests: Map<String, BlueprintRequest>,
        expectedRelation: Map<String, String?>,
        expectedParent: Map<String, String>,
        hierarchy: String,
    ) {
        expectedRelation.forEach { (blueprint, relation) ->
            if (relation == null) return@forEach
            val definition = assertNotNull(requests.getValue(blueprint).relations[relation], "$blueprint.$relation ($hierarchy)")
            assertTrue(!definition.many, "$blueprint's $hierarchy hierarchy relation must be single")
            assertEquals(expectedParent.getValue(blueprint), definition.target, "$blueprint's $hierarchy parent blueprint")
        }
    }

    /**
     * v1.26.0: ownership is the entity-level `team` field, not a Backstage `owned_by` relation.
     * Every blueprint but `_team`/`_user`/environment declares `ownership`: Direct for the plain
     * owning blueprints (no `owned_by` relation left over from the pre-v1.26.0 shape), Inherited
     * via `service` for workload and via `consumer` for api_adoption/dataset_adoption (2.13.0,
     * [INHERITED_OWNERSHIP]).
     */
    private fun assertOwnership(requests: Map<String, BlueprintRequest>) {
        DIRECT_OWNERSHIP.forEach { blueprint ->
            val request = requests.getValue(blueprint)
            assertNull(request.relations["owned_by"], "$blueprint must not keep a Backstage owned_by relation")
            assertEquals("Direct", request.ownership?.type, "$blueprint.ownership.type")
        }
        INHERITED_OWNERSHIP.forEach { (blueprint, path) ->
            val request = requests.getValue(blueprint)
            assertNull(request.relations["owned_by"], "$blueprint inherits ownership")
            assertEquals("Inherited", request.ownership?.type, "$blueprint.ownership.type")
            assertEquals(path, request.ownership?.path, "$blueprint.ownership.path")
        }
        listOf("_team", "_user", "environment").forEach {
            assertNull(requests.getValue(it).ownership, "$it must declare no ownership")
        }
    }

    /**
     * Phase 5 (v1.27.0): [COMPUTED_PROPERTIES] pins the exact mirror/calculation/aggregation id
     * set per blueprint — every other blueprint declares none.
     */
    private fun assertComputedProperties(requests: Map<String, BlueprintRequest>) {
        requests.forEach { (blueprint, request) ->
            val actual = request.mirrorProperties.keys + request.calculationProperties.keys + request.aggregationProperties.keys
            assertEquals(
                COMPUTED_PROPERTIES[blueprint].orEmpty(),
                actual,
                "$blueprint's mirror/calculation/aggregation property ids",
            )
        }
    }

    /**
     * The default conversion mapping (`sample-data/port/commerce-payments/mapping/backstage.json`,
     * the conversion work) is the SINGLE source of the Backstage round-trip contract: it names which blueprint
     * property is which label, tag category, annotation, spec field or link, and the validator
     * (`conversion/MappingValidation.kt`) checks that against the CURRENT blueprints and the
     * V22-seeded registries — enum <-> closed label values, the lifecycles dictionary, the tag
     * categories (engine = Database + Events), the per-kind type dictionaries (Component = the
     * service enum + the library constant), every label/annotation/
     * category key and the kinds they apply to. Loading it through the real API therefore
     * asserts BOTH zero blocking findings and zero drift; a registry edit (or a blueprint enum
     * edit) that forgets the other side fails here with the validator's own message. What no
     * mapping can cover — the Port-only `dataset` and `_user.employment_type` — keeps a few
     * explicit assertions below.
     */
    private suspend fun assertDefaultMapping(admin: HttpClient, requests: Map<String, BlueprintRequest>) {
        val file = File("../sample-data/port/commerce-payments/mapping/backstage.json")
        val name = "sample-${java.util.UUID.randomUUID().toString().take(8)}"
        val created = admin.postJson(
            "/api/v1/conversion-mappings",
            ConversionMappingRequest(name = name, document = Json.parseToJsonElement(file.readText())),
        )
        assertEquals(HttpStatusCode.Created, created.status, "POST the default mapping: ${created.bodyAsText()}")
        val mapping = created.body<ConversionMapping>()
        try {
            assertEquals(emptyList(), mapping.findings, "the default mapping must validate with zero blocking findings")
            assertEquals(emptyList(), mapping.drift, "the default mapping must show zero drift against the registries and blueprints")
            // The same verdict is what every read recomputes, and the Errors report stays quiet about it.
            val reread = admin.get("/api/v1/conversion-mappings/${mapping.id}").body<ConversionMapping>()
            assertEquals(emptyList(), reread.findings)
            assertEquals(emptyList(), reread.drift)
            val report = admin.get("/api/v1/entities/errors").body<EntityErrorsReport>()
            assertTrue(
                report.mappings.none { it.id == mapping.id },
                "the Errors report must not flag the default mapping: ${report.mappings}",
            )
        } finally {
            admin.delete("/api/v1/conversion-mappings/${mapping.id}")
        }

        // Port-only facts no mapping can state: `dataset` has no Backstage kind (its lifecycle still speaks
        // the lifecycles dictionary, its regulatory flags are plain booleans) and `_user.employment_type` has
        // no Backstage twin.
        val lifecycles = admin.get("/api/v1/dictionaries/lifecycles").body<DictionaryEntryList>().items.map { it.value }.toSet()
        assertEquals(lifecycles, enumOf(requests, "dataset", "lifecycle"), "dataset.lifecycle")
        listOf("gdpr", "pci_dss", "banking_outsourcing").forEach { property ->
            assertEquals("boolean", requests.getValue("dataset").schema.properties.getValue(property).type, "dataset.$property")
        }
        assertEquals(setOf("employee", "contractor"), enumOf(requests, "_user", "employment_type"))
        // `cluster` has no pair (no Backstage Resource export yet) but still speaks the hosting-model label's closed list.
        val hostingModel = admin.get("/api/v1/labels").body<LabelList>().items.single { it.key == "hosting-model" }
        assertEquals(hostingModel.values.toSet(), enumOf(requests, "cluster", "hosting_model"), "cluster.hosting_model")
        // Tag-mapped arrays hold each tag once: the tagCategory codec requires it and the blueprints declare it.
        listOf("service", "library").forEach { blueprint ->
            listOf("languages", "frameworks").forEach { property ->
                val definition = requests.getValue(blueprint).schema.properties.getValue(property)
                assertEquals("array", definition.type, "$blueprint.$property")
                assertEquals(true, definition.uniqueItems, "$blueprint.$property must be uniqueItems")
            }
        }
    }

    private fun enumOf(requests: Map<String, BlueprintRequest>, blueprint: String, property: String): Set<String> {
        val definition = assertNotNull(requests.getValue(blueprint).schema.properties[property], "$blueprint.$property")
        val enum = definition.enum ?: definition.items?.enum
        return assertNotNull(enum, "$blueprint.$property must be an enum").map { it.content }.toSet()
    }

    private companion object {
        val EXPECTED_ORDER = listOf(
            "_team", "_user", "domain", "product", "system", "environment", "cluster", "resource", "dataset",
            "library", "api", "service", "workload", "api_adoption", "dataset_adoption",
        )

        /** blueprint → its `composition` hierarchyRelations entry (null = roots its own entities). */
        val EXPECTED_COMPOSITION = mapOf(
            "_team" to "parent",
            "_user" to null,
            "domain" to "parent_domain",
            "product" to "parent_product",
            "system" to "domain",
            "environment" to null,
            "cluster" to "environment",
            "resource" to "system",
            "dataset" to "system",
            "library" to "system",
            "api" to "system",
            "service" to "system",
            "workload" to "service",
            "api_adoption" to "consumer",
            "dataset_adoption" to "consumer",
        )

        /** blueprint → the blueprint its `composition` hierarchy relation targets. */
        val EXPECTED_PARENT = mapOf(
            "_team" to "_team",
            "domain" to "domain",
            "product" to "product",
            "system" to "domain",
            "cluster" to "environment",
            "resource" to "system",
            "dataset" to "system",
            "library" to "system",
            "api" to "system",
            "service" to "system",
            "workload" to "service",
            "api_adoption" to "service",
            "dataset_adoption" to "service",
        )

        /**
         * blueprint → its `deployment` hierarchyRelations entry (v1.32.0, the second parallel
         * hierarchy) — every blueprint but `workload`/`cluster` names none.
         */
        val EXPECTED_DEPLOYMENT: Map<String, String?> = EXPECTED_ORDER.associateWith { null } + mapOf(
            "workload" to "cluster",
            "cluster" to "environment",
        )

        /** blueprint → the blueprint its `deployment` hierarchy relation targets. */
        val EXPECTED_DEPLOYMENT_PARENT = mapOf(
            "workload" to "cluster",
            "cluster" to "environment",
        )

        /**
         * v1.26.0: `ownership.type == "Direct"` (the entity-level `team` field), no leftover
         * `owned_by` relation — every plain owning blueprint, `workload`/api_adoption/
         * dataset_adoption excepted (Inherited, [INHERITED_OWNERSHIP]).
         */
        val DIRECT_OWNERSHIP = listOf("domain", "product", "system", "service", "library", "api", "resource", "cluster", "dataset")

        /** blueprint → its Inherited `ownership.path` (v1.26.0 workload; 2.13.0 the two adoptions via `consumer`). */
        val INHERITED_OWNERSHIP = mapOf(
            "workload" to "service",
            "api_adoption" to "consumer",
            "dataset_adoption" to "consumer",
        )

        /**
         * blueprint → its declared mirror/calculation/aggregation property ids (phase 5,
         * v1.27.0, `.claude/docs/ontology.md`) — every blueprint not listed here declares none.
         */
        val COMPUTED_PROPERTIES = mapOf(
            "_team" to setOf("member_count"),
            "domain" to setOf("critical_systems"),
            "product" to setOf("system_count", "critical_systems", "service_count"),
            "system" to setOf("service_count", "cif_services", "cash_flow_services"),
            "resource" to setOf("hypatia_schema"),
            "dataset" to setOf("producer_count", "adoption_count", "covenant_contract", "hypatia_schema"),
            "api" to setOf("adoption_count", "covenant_contract"),
            "service" to setOf("domain_title", "stack", "risk", "hypatia_schema"),
            "workload" to setOf("service_lifecycle", "env_type", "languages"),
            "api_adoption" to setOf("api_lifecycle"),
            "dataset_adoption" to setOf("dataset_lifecycle"),
        )
    }
}
