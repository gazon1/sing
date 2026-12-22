package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The clean install: every migration, applied in order, to an empty database.
 *
 * This is the question the whole chain has to answer — "does a fresh project
 * come up?" — and it is asked of the real thing. The Supabase CLI applies the
 * repository's own files, in the order the CLI applies them, and the
 * assertions read the catalog of the database that resulted.
 *
 * The failure this catches is the one that costs a deployment: a statement
 * that fails on a fresh database. It is invisible to a text scan, because the
 * text is fine — the text is always fine. It is invisible to a unit test,
 * because there is no database in a unit test.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
@SupabaseIntegrationTest
class CleanInstallTest {
    @Test
    fun `every migration in the repository was applied`(environment: SupabaseEnvironment) {
        val applied =
            environment.database
                .rows(
                    "select version from supabase_migrations.schema_migrations order by version",
                ).map { it.first() }

        // The WHOLE list, in order — not the number of rows and not the
        // first migration. A count is a comparison with the files the suite
        // kept, so a suite that dropped a migration agrees with itself; and
        // the first migration says nothing about the last one. The list of
        // versions the CLI was given is the list the history table has to
        // hold, file by file.
        assertEquals(
            Migrations.versions,
            applied,
            "the history table holds $applied — the chain did not apply the migrations " +
                "of the repository, in the order they are applied in",
        )
    }

    @Test
    fun `the sync schema is in place`(environment: SupabaseEnvironment) {
        val tables =
            environment.database
                .rows(
                    """
                    select table_name from information_schema.tables
                    where table_schema = 'public'
                    order by table_name
                    """.trimIndent(),
                ).map { it.first() }

        val expected =
            listOf(
                "google_calendar_grants",
                "sync_applied_patches",
                "sync_devices",
                "sync_events",
                "sync_field_allowlist",
                "sync_legacy_clients",
                "sync_notes",
                "sync_profiles",
                "sync_projects",
                "sync_tag_groups",
                "sync_tags",
                "sync_tasks",
                "sync_time_entries",
            )
        assertEquals(expected, tables, "the schema of a fresh project is not the schema of the repository")
    }

    @Test
    fun `the sync functions exist`(environment: SupabaseEnvironment) {
        val functions =
            environment.database
                .rows(
                    """
                    select p.proname, pg_get_function_identity_arguments(p.oid)
                    from pg_proc p
                    join pg_namespace n on n.oid = p.pronamespace
                    where n.nspname = 'public' and p.proname like 'sync\_%'
                    order by p.proname
                    """.trimIndent(),
                ).map { it.first() to it[1] }

        val names = functions.map { it.first }.toSet()
        val expected =
            setOf(
                "sync_apply_ops",
                "sync_batch_apply",
                "sync_current_capabilities",
                "sync_delete_device",
                "sync_device_active_window",
                "sync_events_since",
                "sync_health",
                "sync_hlc_newer",
                "sync_insert_row",
                "sync_legacy_capabilities",
                "sync_list_devices",
                "sync_owner_lock_key",
                "sync_profile_snapshot",
                // The compatibility policy: the server's own statement of which
                // protocol versions it accepts. It is not an entry point — it is
                // revoked from `public`, `anon` and `authenticated` — but it is a
                // function in the schema, and this list is what the database holds.
                "sync_protocol_policy",
                "sync_read_row",
                "sync_register_device",
                "sync_row_exists",
                "sync_table_for",
                "sync_to_millis",
                "sync_transfer_ownership",
                "sync_writable_op_count",
            )
        assertEquals(expected, names, "the functions of a fresh project are not the functions of the repository")
    }

    @Test
    fun `the field allowlist is seeded`(environment: SupabaseEnvironment) {
        val rows = environment.database.scalarLong("select count(*) from sync_field_allowlist")
        assertEquals(
            91L,
            rows,
            "the field allowlist holds $rows rows — the seed in the migration did not run, or ran twice",
        )

        val entityTypes =
            environment.database
                .rows(
                    "select distinct entity_type from sync_field_allowlist order by entity_type",
                ).map { it.first() }
        assertEquals(
            listOf("note", "profile", "project", "tag", "tag_group", "task", "time_entry"),
            entityTypes,
            "the allowlist does not cover the entity types the client writes",
        )
    }

    @Test
    fun `the backup bucket and its policies are in place`(environment: SupabaseEnvironment) {
        val bucket =
            environment.database.scalar(
                "select name from storage.buckets where id = 'backups'",
            )
        assertEquals("backups", bucket, "the backup bucket is missing")

        assertEquals(
            4,
            storagePolicies(environment).size,
            "the backup bucket needs a policy for each command the app uses on it",
        )
    }

    /**
     * The header's fingerprints, against the catalog.
     *
     * The migration file carries a fingerprint block: the md5 of every
     * function's body, and the signature each body belongs to. It is the one
     * description of the schema a reader has, and a description that has
     * drifted is worse than none — so the block is checked against the
     * database the migrations produce.
     *
     * The check used to be impossible: the md5 of `pg_proc.prosrc` needs a live
     * catalog to read. There is a live catalog here.
     */
    @Test
    fun `the fingerprints describe the functions the database holds`(environment: SupabaseEnvironment) {
        val claimed = claimedFingerprints()
        val live =
            environment.database
                .rows(
                    """
                    select p.proname,
                           md5(p.prosrc),
                           p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')'
                    from pg_proc p
                    join pg_namespace n on n.oid = p.pronamespace
                    where n.nspname = 'public' and p.proname like 'sync\_%'
                    order by p.proname
                    """.trimIndent(),
                ).associate { it.first()!! to Triple(it[1]!!, it[2]!!, it[0]!!) }

        assertEquals(
            live.keys.sorted(),
            claimed.keys.sorted(),
            "the fingerprint block and the database disagree about which functions exist — " +
                "the block names ${claimed.keys - live.keys}, the database holds ${live.keys - claimed.keys}",
        )

        claimed.forEach { (name, fingerprint) ->
            val (md5, descriptor, _) = live.getValue(name)
            assertEquals(
                fingerprint.md5,
                md5,
                "the body of $name is not the body the fingerprint claims — " +
                    "the file that installs it changed and the fingerprint did not " +
                    "(the claim is in ${fingerprint.file})",
            )
            assertEquals(
                fingerprint.descriptor,
                descriptor,
                "the fingerprint describes $name with a signature it does not have " +
                    "(the claim is in ${fingerprint.file})",
            )
        }
    }

    /**
     * The fingerprint blocks of the migrations, as the files claim them.
     *
     * EVERY migration that carries a block is read, in the order the files
     * are applied. A file's block describes the bodies that file installs,
     * and a LATER file may replace a body — so the last block that claims a
     * function is the one that has to agree with the catalog: the body in
     * the catalog is the body of the file that installed it last.
     *
     * The block of the sync migration alone would not be the answer: the
     * migrations that came after it replaced half of its functions, and a
     * check that read only the first block would compare the catalog with a
     * history that no longer holds.
     */
    private fun claimedFingerprints(): Map<String, Fingerprint> {
        val claimed = mutableMapOf<String, Fingerprint>()
        Migrations.files.forEach { file ->
            FINGERPRINT_LINE.findAll(Migrations.contentOf(file)).forEach { match ->
                val md5 = match.groupValues[1]
                val descriptor = match.groupValues[2]
                claimed[descriptor.substringBefore('(')] =
                    Fingerprint(md5, descriptor, file.fileName.toString())
            }
        }
        assertTrue(
            claimed.isNotEmpty(),
            "no migration carries a fingerprint block — the headers are gone",
        )
        return claimed
    }

    /** One line of a fingerprint block, and the file that claims it. */
    private data class Fingerprint(val md5: String, val descriptor: String, val file: String)

    /** The policies on `storage.objects`, as (name, command, roles). */
    private fun storagePolicies(environment: SupabaseEnvironment): List<Triple<String, String, String>> =
        environment.database
            .rows(
                """
                select policyname, cmd, roles::text
                from pg_policies
                where schemaname = 'storage' and tablename = 'objects'
                order by policyname
                """.trimIndent(),
            ).map { Triple(it.first()!!, it[1]!!, it[2]!!) }

    private companion object {
        /** A line of the fingerprint block: the md5, and the signature. */
        val FINGERPRINT_LINE = Regex("""^--\s+([0-9a-f]{32})\s+(\w+\(.*\))$""", RegexOption.MULTILINE)
    }
}
