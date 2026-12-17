package com.singularity.todo.integration

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

/**
 * The upgrade: a project that is already deployed, and the repaired files
 * applied on top of it.
 *
 * A clean install is not enough. It says the chain applies to a database that
 * holds nothing; it says nothing about a database that holds a user's tasks,
 * a bucket somebody created public, and a history table that says the chain
 * has already been applied.
 *
 * So this is the state this test starts from — a project that deployed the
 * chain before the repairs:
 *
 *   * the schema the chain creates, with the data the user has in it;
 *   * a `backups` bucket that is PUBLIC — a project whose bucket was created
 *     public, which is the case the repaired bucket file exists to fix;
 *   * the history table, which says every migration has been applied.
 *
 * And then the repaired files are applied again, with the CLI, the way the
 * project's own recipe applies migrations (it applies every file on every
 * deploy — `docs/architecture/local-stack.md`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
class UpgradeTest {
    private val fixture = PostgresFixture(addPublicBucketColumn = true)

    @BeforeAll
    fun installTheChain() {
        fixture.start()
        fixture.withWorkDirectory { root -> fixture.cli.reset(fixture.cliUrl, root) }
    }

    @AfterAll
    fun stopTheDatabase() {
        fixture.close()
    }

    @Test
    fun `an existing project is upgraded without losing anything`() {
        // The data the project holds.
        fixture.database.execute(
            "insert into sync_tasks (id, owner_id, profile_id, doc) values " +
                "('task-of-the-user', '00000000-0000-0000-0000-000000000001', 'default', " +
                "'{\"title\":\"the task of the user\"}'::jsonb)",
        )

        // A bucket that was public before the repair.
        fixture.database.execute("update storage.buckets set public = true where id = 'backups'")

        // The repaired files, applied again.
        fixture.reapply(Migrations.SYNC_SCHEMA)
        fixture.reapply(Migrations.BUCKET)

        assertEquals(
            "the task of the user",
            fixture.database.scalar("select doc->>'title' from sync_tasks where id = 'task-of-the-user'"),
            "the upgrade lost the data the project held",
        )
        assertEquals(
            "f",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the upgrade left a public bucket public",
        )
        assertEquals(
            90L,
            fixture.database.scalarLong("select count(*) from sync_field_allowlist"),
            "the upgrade disturbed the allowlist",
        )
        assertEquals(
            4L,
            fixture.database.scalarLong(
                "select count(*) from pg_policies " +
                    "where schemaname = 'storage' and tablename = 'objects'",
            ),
            "the upgrade left the bucket without its four policies",
        )
        assertEquals(
            "t",
            fixture.database.scalar(
                "select has_function_privilege('authenticated', " +
                    "'public.sync_events_since(bigint, integer, text)', 'EXECUTE')",
            ),
            "the upgrade left the client without the feed",
        )
        assertEquals(
            "t",
            fixture.database.scalar(
                "select has_function_privilege('service_role', " +
                    "'public.sync_events_since(bigint, integer, text)', 'EXECUTE')",
            ),
            "the upgrade left the service role without the feed",
        )
    }
}
