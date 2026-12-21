package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the Flyway checksum of every migration file. An APPLIED migration's bytes may never
 * change — comments included: Flyway validates stored checksums against the files at startup
 * (`validateOnMigrate`, the default), so any edit to an already-applied migration makes every
 * existing database refuse to boot with a checksum mismatch. This gate turns that silent
 * production-only failure into a red test: editing a listed file fails here, and the fix is
 * to revert the edit (a comment clarification belongs in `.claude/docs/persistence.md`), never
 * to update the pinned value. Adding a NEW migration adds one line — compute it with the same
 * algorithm below, or read it from `flyway_schema_history` after the first local run.
 */
class MigrationChecksumTest {
    private val pinned = mapOf(
        "V1__init.sql" to 571842097,
        "V2__create_revoked_tokens.sql" to 794001362,
        "V3__seed_admin.sql" to 1989532241,
        "V4__enable_unaccent_extension.sql" to 242547752,
        "V5__create_catalog_files.sql" to 487875292,
        "V6__widen_catalog_kinds.sql" to -2026035615,
        "V7__create_dictionary_entries.sql" to 379244060,
        "V8__seed_namespaces.sql" to 999769823,
        "V9__default_namespace_flag.sql" to 449036386,
        "V10__create_labels.sql" to 1709330181,
        "V11__create_tag_categories.sql" to -360373810,
        "V12__user_disabled_features.sql" to 2085610914,
        "V13__seed_mfa_disabled_flags.sql" to 1277248774,
        "V14__create_entity_types.sql" to -964856709,
        "V15__seed_entity_types.sql" to -1513843197,
        "V16__seed_lifecycles.sql" to -2125418287,
        "V17__create_annotation_keys.sql" to 84831346,
        "V18__add_users_language.sql" to -1958598248,
        "V19__create_graph_layouts.sql" to 2053793675,
        "V20__create_lenses.sql" to -67040045,
        "V21__catalog_file_source.sql" to -1306038796,
        "V22__seed_registries.sql" to 803114340,
        "V23__create_catalog_file_events.sql" to -1889608890,
        "V24__graph_layout_collapsed.sql" to -1606020242,
        "V25__authentication_sessions.sql" to 298109900,
        "V26__password_reset_tokens.sql" to 414198139,
        "V27__create_blueprints.sql" to -1662308320,
        "V28__create_entities.sql" to -463945597,
        "V29__blueprint_hierarchy_relation.sql" to 977291765,
        "V30__create_entity_graph_layouts.sql" to -249979447,
        "V31__system_blueprints.sql" to -127544830,
        "V32__languages_kotlin.sql" to -625232583,
        "V33__seed_hierarchies.sql" to 1660107318,
        "V34__blueprint_hierarchy_relations.sql" to -1251230367,
        "V35__create_entity_queries.sql" to 1945661794,
        "V36__create_integration_clients.sql" to 727059242,
        "V37__entity_source.sql" to -153945127,
        "V38__blueprint_source.sql" to 977124289,
        "V39__ontology_revision.sql" to 246056121,
        "V40__catalog_file_revision.sql" to 1121035069,
        "V41__users_service_accounts.sql" to 1174510165,
        "V42__integration_client_scope_and_service_user.sql" to -1466097659,
        "V43__labels_regulatory_flags.sql" to 1085084521,
        "V44__blueprint_tiers.sql" to 871349196,
        "V45__create_conversion_mappings.sql" to 400090258,
        "V46__create_telemetry.sql" to -291510673,
        "V47__annotation_keys_definition_at_location.sql" to -1547585490,
        "V48__sso_identity.sql" to -1309986979,
        "V49__auth_sessions_id_token.sql" to -429125950,
        "V50__system_types_taxonomy.sql" to -752586780,
        "V51__create_entity_events.sql" to -667490293,
        "V52__create_conformance.sql" to 1931997550,
        "V53__conformance_results.sql" to -99551288,
        "V54__conformance_runner.sql" to -1678851711,
        "V55__conformance_waivers_overrides.sql" to 92298906,
        "V56__conformance_records_closed_index.sql" to -1471604849,
        "V57__conformance_rule_revision_reset.sql" to 78846115,
        "V58__integration_client_check_ids.sql" to 1494776117,
        "V59__integration_client_results_discount.sql" to -2098025026,
        "V60__entity_query_checks.sql" to 1091872580,
        "V61__entities_deleted_identity_index.sql" to -1572727380,
        "V62__conformance_not_applicable.sql" to 45099561,
        "V63__create_entity_sources.sql" to 400352562,
        "V64__create_entity_versions.sql" to -2029361131,
        "V65__entity_review.sql" to 1685134699,
        "V66__entity_relation_targets.sql" to -1818758903,
        "V67__history_retention_indexes.sql" to -1271757799,
        "V68__conformance_records_check_index.sql" to 1711335228,
    )

    @Test
    fun `every migration file matches its applied Flyway checksum`() {
        val dir = Path.of("src/main/resources/db/migration")
        val files = dir.listDirectoryEntries("*.sql").associate { it.name to flywayChecksum(it) }
        assertEquals(
            pinned.keys.sorted(),
            files.keys.sorted(),
            "Migration files and the pinned manifest must list the same set — add the new file's checksum here",
        )
        for ((name, expected) in pinned) {
            assertEquals(
                expected,
                files.getValue(name),
                "$name changed after being applied — revert the edit; existing databases would fail Flyway validation",
            )
        }
    }

    // Flyway's algorithm: CRC32 over each line's UTF-8 bytes (terminators excluded), BOM stripped.
    private fun flywayChecksum(file: Path): Int {
        val crc = CRC32()
        Files.readString(file).removePrefix("﻿").lineSequence().forEach { crc.update(it.toByteArray()) }
        return crc.value.toInt()
    }
}
