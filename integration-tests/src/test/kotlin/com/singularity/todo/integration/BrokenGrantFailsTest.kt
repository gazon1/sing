package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The grant as it was, and the grant as it is.
 *
 * The file `2026-10-07-sync_schema.sql` granted EXECUTE on
 * `sync_events_since(bigint, integer)` — a signature the file does not
 * create, because the function grew a third, defaulted argument. A grant is
 * resolved by signature, so the statement failed everywhere it was replayed.
 *
 * This is the proof that the repair is a repair: the file as it was is
 * applied to a real database and the database refuses it, and the file as it
 * is applied to the same database and the database accepts it. Both
 * applications are the Supabase CLI's, on the image the project pins.
 *
 * The file as it was is the repository's file with the two grants naming the
 * two-argument signature — the difference between the two versions, and
 * nothing else. Those two statements are read out of the repository's own
 * history, so they are the statements the repository had: the file that
 * fails here is the file that failed there.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
@SupabaseIntegrationTest(applyChain = false)
class BrokenGrantFailsTest {
    @Test
    fun `the grant as it was fails, and the repaired file applies`(environment: SupabaseEnvironment) {
        val failure =
            environment.withWorkDirectoryWithPreviousSyncFile { root ->
                environment.cli.migrationUpAllowingFailure(environment.cliUrl, root)
            }

        assertNotEquals(
            0,
            failure.exitCode,
            "the file as it was applied — the grant named a signature that does not exist, " +
                "and the server accepted it\n$failure",
        )

        // The failure is about the GRANT, and about nothing else. A failure
        // that merely mentions the feed proves nothing: the feed is named by
        // half the file, and a file that fails anywhere else is a file that
        // fails for a reason that has nothing to do with the repair.
        //
        // The statement that failed is the one that names the two-argument
        // signature — the signature the file does not create — and the reason
        // it failed is that no such signature exists.
        assertTrue(
            failure.output.contains("grant execute on function public.sync_events_since"),
            "the failure is not about the grant that named the wrong signature:\n$failure",
        )
        assertTrue(
            failure.output.contains("sync_events_since(bigint, integer)"),
            "the failure does not name the signature the grant named:\n$failure",
        )
        assertTrue(
            failure.output.contains("does not exist"),
            "the failure does not say that the signature does not exist — and a failure for " +
                "any other reason is not the failure this test is about:\n$failure",
        )

        // The file as it was took nothing with it: the CLI applies a file in
        // a transaction, so the database is as it was before the attempt.
        assertEquals(
            0L,
            environment.database.scalarLong(
                "select count(*) from information_schema.tables " +
                    "where table_schema = 'public' and table_name = 'sync_tasks'",
            ),
            "the failed file left its tables behind — the failure was not the file's own rollback",
        )

        environment.withWorkDirectory { root -> environment.cli.migrationUp(environment.cliUrl, root) }

        assertEquals(
            91L,
            environment.database.scalarLong("select count(*) from sync_field_allowlist"),
            "the repaired file did not land the seed",
        )
        // The privilege is asked of the signature the catalog holds: a later
        // migration may replace the feed with another signature, and the
        // question that matters survives the replacement — the role may
        // execute the feed that EXISTS.
        val feed =
            environment.database.scalar(
                """
                select p.proname || '(' || (
                           select string_agg(format_type(a.oid, null), ', ' order by a.ord)
                           from unnest(p.proargtypes) with ordinality as a(oid, ord)
                       ) || ')'
                from pg_proc p
                join pg_namespace n on n.oid = p.pronamespace
                where n.nspname = 'public' and p.proname = 'sync_events_since'
                """.trimIndent(),
            ) ?: error("the feed is not there — the chain did not create it")
        assertEquals(
            "t",
            environment.database.scalar(
                "select has_function_privilege('service_role', '$feed', 'EXECUTE')",
            ),
            "the repaired file did not land the privilege",
        )
    }
}
