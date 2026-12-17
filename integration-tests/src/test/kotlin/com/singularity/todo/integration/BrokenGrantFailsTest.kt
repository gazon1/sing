package com.singularity.todo.integration

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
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
 * The file as it was is the repository's file with the grant naming the
 * two-argument signature — the difference between the two versions, and
 * nothing else.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
class BrokenGrantFailsTest {
    private val fixture = PostgresFixture()

    @BeforeAll
    fun startTheDatabase() {
        fixture.start()
    }

    @AfterAll
    fun stopTheDatabase() {
        fixture.close()
    }

    @Test
    fun `the grant as it was fails, and the repaired file applies`() {
        val failure =
            fixture.withWorkDirectoryWithPreviousSyncFile { root ->
                fixture.cli.migrationUpAllowingFailure(fixture.cliUrl, root)
            }

        assertNotEquals(
            0,
            failure.exitCode,
            "the file as it was applied — the grant named a signature that does not exist, " +
                "and the server accepted it\n$failure",
        )
        assertTrue(
            failure.output.contains("sync_events_since"),
            "the failure does not name the grant that failed:\n$failure",
        )

        // The file as it was took nothing with it: the CLI applies a file in
        // a transaction, so the database is as it was before the attempt.
        assertEquals(
            0L,
            fixture.database.scalarLong(
                "select count(*) from information_schema.tables " +
                    "where table_schema = 'public' and table_name = 'sync_tasks'",
            ),
            "the failed file left its tables behind — the failure was not the file's own rollback",
        )

        fixture.withWorkDirectory { root -> fixture.cli.migrationUp(fixture.cliUrl, root) }

        assertEquals(
            90L,
            fixture.database.scalarLong("select count(*) from sync_field_allowlist"),
            "the repaired file did not land the seed",
        )
        assertEquals(
            "t",
            fixture.database.scalar(
                "select has_function_privilege('service_role', " +
                    "'public.sync_events_since(bigint, integer, text)', 'EXECUTE')",
            ),
            "the repaired file did not land the privilege",
        )
    }
}
