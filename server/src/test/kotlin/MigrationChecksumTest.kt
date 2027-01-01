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
        "V1__init.sql" to -1680977979,
        "V2__auth.sql" to 1208501831,
        "V3__seed_admin.sql" to -1967275867,
        "V4__enable_unaccent_extension.sql" to 371123057,
        "V5__create_integration_clients.sql" to -1010308927,
        "V6__create_catalog.sql" to -1561328666,
        "V7__seed_classifications.sql" to 1020078569,
        "V8__create_saved_queries.sql" to -1223879602,
        "V9__add_allowed_values.sql" to 641845450,
        "V10__add_import_schedule.sql" to -1723618988,
        "V11__create_suggestions.sql" to -1758765345,
        "V12__add_trusted_scope.sql" to -636077591,
        "V13__add_import_times.sql" to 1308546807,
        "V14__add_password_to_unverified.sql" to 1321853892,
        "V15__add_trusted_certificates.sql" to 1706967680,
        "V16__create_owners.sql" to -1650044296,
        "V17__create_toadie_references.sql" to 1623459179,
        "V18__add_redis_scan_limits.sql" to -1068048541,
        "V19__create_telemetry.sql" to 2017763243,
        "V20__add_certificate_expiry_noticed.sql" to -1273894211,
        "V21__add_search_indexes.sql" to -1780529640,
        "V22__add_suggestion_mail.sql" to -1585968745,
        "V23__add_owner_suggestions.sql" to -1252052126,
        "V24__add_lineage_exemptions.sql" to -1548109930,
        "V25__add_key_reach.sql" to -2040175366,
        "V26__add_lineage_exemption_source_index.sql" to 161347797,
        "V27__create_toadie_copy.sql" to 1203421357,
        "V28__create_toadie_connection.sql" to -1024599770,
        "V29__add_toadie_usage_relations.sql" to -422061959,
        "V30__add_owner_toadie_team.sql" to -1805953313,
        "V31__add_asset_owner_keeps.sql" to 1201488879,
        "V32__add_reference_suggestions.sql" to -265214719,
        "V33__keep_suggested_reference_entity.sql" to -1672021228,
            "V34__add_toadie_ids_era.sql" to 258916730,
        "V35__create_mail_settings.sql" to -1817151686,
        "V36__create_app_switches.sql" to 1133791062,
        "V37__create_sso_settings.sql" to -744976612,
        "V38__delete_decisions_without_source.sql" to -862023404,
        "V39__create_saved_filters.sql" to 1358894806,
        "V40__create_graph_positions.sql" to -1949416040,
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
