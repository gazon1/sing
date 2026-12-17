package com.singularity.todo.integration

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

/**
 * The backup bucket, on a Storage schema that HAS the `public` column.
 *
 * `2026-10-24-backup_storage_bucket.sql` names `storage.buckets.public` —
 * a column the image this repository pins does not have, so the file failed
 * there and took the four policies below it with it. The file therefore has
 * two branches, and the branch that decides whether an EXISTING bucket stays
 * public is the one that only runs where the column exists.
 *
 * So the column is added to the pinned image (see [PostgresFixture]) and the
 * branch is exercised for real: a missing bucket, an existing public bucket,
 * an existing private bucket.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
class StorageBucketTest {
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
    fun `a missing bucket is created private`() {
        assertEquals(
            "f",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket the migration created is not private",
        )
    }

    @Test
    fun `an existing public bucket becomes private`() {
        fixture.database.execute("update storage.buckets set public = true where id = 'backups'")
        assertEquals(
            "t",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket could not be made public — the test is not testing what it says it is",
        )

        fixture.reapply(BUCKET_MIGRATION)

        assertEquals(
            "f",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the migration left an existing public bucket public — every account's archives " +
                "would be served to anyone who guessed a path",
        )
    }

    @Test
    fun `an existing private bucket stays private`() {
        assertEquals(
            "f",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket is not private before the migration is applied again",
        )

        fixture.reapply(BUCKET_MIGRATION)

        assertEquals(
            "f",
            fixture.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the migration made a private bucket public",
        )
    }

    @Test
    fun `the four policies are attached to the role and the command the app uses`() {
        val policies =
            fixture.database
                .rows(
                    """
                    select policyname, cmd, roles::text, coalesce(qual, ''), coalesce(with_check, '')
                    from pg_policies
                    where schemaname = 'storage' and tablename = 'objects'
                    order by policyname
                    """.trimIndent(),
                ).map { it.first()!! to Policy(it[1]!!, it[2]!!, it[3]!!, it[4]!!) }

        assertEquals(
            listOf(
                "backups: signed-in users may delete",
                "backups: signed-in users may read",
                "backups: signed-in users may replace",
                "backups: signed-in users may write",
            ),
            policies.map { it.first },
            "the policies of the backup bucket are not the four the app needs",
        )

        val expected =
            mapOf(
                "backups: signed-in users may read" to "SELECT",
                "backups: signed-in users may write" to "INSERT",
                "backups: signed-in users may replace" to "UPDATE",
                "backups: signed-in users may delete" to "DELETE",
            )
        policies.forEach { (name, policy) ->
            assertEquals(expected[name], policy.command, "the policy $name has the wrong command")
            assertEquals("{authenticated}", policy.roles, "the policy $name is attached to the wrong role")
            // The condition is the same for every command: the object has to
            // live in the backups bucket, and under the caller's own folder.
            val condition = policy.condition + policy.check
            assertEquals(
                true,
                condition.contains("bucket_id = 'backups'"),
                "the policy $name does not restrict the bucket",
            )
            assertEquals(
                true,
                condition.contains("auth.uid()"),
                "the policy $name does not restrict the owner's folder",
            )
        }
    }

    /** A policy, as the catalog holds it. */
    private data class Policy(val command: String, val roles: String, val condition: String, val check: String)

    private companion object {
        const val BUCKET_MIGRATION = "2026-10-24-backup_storage_bucket.sql"
    }
}
