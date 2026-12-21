package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The backup bucket, on a Storage schema that HAS the `public` column.
 *
 * `2026-10-24-backup_storage_bucket.sql` names `storage.buckets.public` —
 * a column the image this repository pins does not have, so the file failed
 * there and took the four policies below it with it. The file therefore has
 * two branches, and the branch that decides whether an EXISTING bucket stays
 * public is the one that only runs where the column exists.
 *
 * So the column is added to the pinned image (see [SupabaseEnvironment]) and the
 * branch is exercised for real: a missing bucket, an existing public bucket,
 * an existing private bucket.
 *
 * The four policies are also asked what they DO, and not only what they say:
 * the isolation of the archives of two accounts is the point of those
 * policies, and a policy that names `auth.uid()` without restricting the
 * folder of the caller isolates nothing. That part is at the bottom of this
 * file.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
@SupabaseIntegrationTest(addPublicBucketColumn = true)
class StorageBucketTest {
    @Test
    fun `a missing bucket is created private`(environment: SupabaseEnvironment) {
        assertEquals(
            "f",
            environment.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket the migration created is not private",
        )
    }

    @Test
    fun `an existing public bucket becomes private`(environment: SupabaseEnvironment) {
        environment.database.execute("update storage.buckets set public = true where id = 'backups'")
        assertEquals(
            "t",
            environment.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket could not be made public — the test is not testing what it says it is",
        )

        environment.reapply(BUCKET_MIGRATION)

        assertEquals(
            "f",
            environment.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the migration left an existing public bucket public — every account's archives " +
                "would be served to anyone who guessed a path",
        )
    }

    @Test
    fun `an existing private bucket stays private`(environment: SupabaseEnvironment) {
        assertEquals(
            "f",
            environment.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the bucket is not private before the migration is applied again",
        )

        environment.reapply(BUCKET_MIGRATION)

        assertEquals(
            "f",
            environment.database.scalar("select public from storage.buckets where id = 'backups'"),
            "the migration made a private bucket public",
        )
    }

    @Test
    fun `the four policies are attached to the role and the command the app uses`(environment: SupabaseEnvironment) {
        val policies =
            environment.database
                .rows(
                    """
                    select policyname, cmd, roles::text
                    from pg_policies
                    where schemaname = 'storage' and tablename = 'objects'
                    order by policyname
                    """.trimIndent(),
                ).map { it.first()!! to Policy(it[1]!!, it[2]!!) }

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
        }

        // What the four policies RESTRICT is not asked of their text: a policy
        // that says `bucket_id = 'backups' and auth.uid() is not null` names
        // the bucket and the caller and isolates nothing. The checks at the
        // bottom of this file ask the server what the policies do.
    }

    /*
     * The isolation of the objects of one account from the objects of another.
     *
     * The policies of the bucket are the boundary between the archives of two
     * accounts, and the question they have to answer is NOT "what does the
     * policy say". A policy that says `bucket_id = 'backups' and auth.uid() is
     * not null` says everything the catalog can show and isolates nothing: it
     * lets every signed-in account reach every other account's archive. The
     * text of a policy is not evidence about the behaviour it produces.
     *
     * So the checks below ask the server, as the role the policies are
     * attached to, with the identity of a signed-in user — and they look at
     * the RESULT of the operation, not at the text of the policy. Every check
     * runs in a transaction that is rolled back, so the objects of a check are
     * the objects of that check and the check after it sees the database as it
     * was.
     */

    @Test
    fun `a signed-in account reads its own object and not the object of another account`(
        environment: SupabaseEnvironment,
    ) {
        val accounts = Accounts("read")
        environment.database.inRolledBackTransaction { connection ->
            connection.putObjects(accounts.firstObject, accounts.secondObject)
            connection.assumeSignedInUser(accounts.first)

            assertEquals(
                listOf(accounts.firstObject),
                connection.visibleObjects(),
                "the account sees an object that belongs to another account",
            )
            assertEquals(
                0L,
                connection.countOf(
                    "select count(*) from storage.objects where name = '${accounts.secondObject}'",
                ),
                "the object of another account is readable",
            )

            // The other side of the same boundary: the account whose object
            // it is sees it, and nothing else.
            connection.assumeSignedInUser(accounts.second)
            assertEquals(
                listOf(accounts.secondObject),
                connection.visibleObjects(),
                "the account does not see its own object, or sees another one as well",
            )
        }
    }

    @Test
    fun `a signed-in account may not create an object in the folder of another account`(
        environment: SupabaseEnvironment,
    ) {
        val accounts = Accounts("insert")

        // The folder of the account itself: allowed.
        environment.database.inRolledBackTransaction { connection ->
            connection.assumeSignedInUser(accounts.first)
            assertEquals(
                1,
                connection.updateCount(
                    "insert into storage.objects (bucket_id, name) " +
                        "values ('backups', '${accounts.first}/own.zip')",
                ),
                "the account may not create an object in its own folder",
            )
        }

        // The folder of another account: refused. The refusal is an error,
        // and a transaction that failed cannot be asked anything else — so
        // the two cases live in two transactions.
        environment.database.inRolledBackTransaction { connection ->
            connection.assumeSignedInUser(accounts.first)
            val failure =
                runCatching {
                    connection.updateCount(
                        "insert into storage.objects (bucket_id, name) " +
                            "values ('backups', '${accounts.second}/theirs.zip')",
                    )
                }.exceptionOrNull()
            val refusal = assertNotNull(failure, "the account created an object in the folder of another account")
            assertTrue(
                refusal.message.orEmpty().contains("row-level security"),
                "the refusal does not name the policy that refused it: ${refusal.message}",
            )
        }
    }

    @Test
    fun `a signed-in account may not change the object of another account`(environment: SupabaseEnvironment) {
        val accounts = Accounts("update")
        environment.database.inRolledBackTransaction { connection ->
            connection.putObjects(accounts.firstObject, accounts.secondObject)
            connection.assumeSignedInUser(accounts.first)

            assertEquals(
                0,
                connection.updateCount(
                    "update storage.objects set name = '${accounts.first}/taken.zip' " +
                        "where name = '${accounts.secondObject}'",
                ),
                "the account changed the object of another account",
            )
            assertEquals(
                1,
                connection.updateCount(
                    "update storage.objects set metadata = '{\"renamed\": true}'::jsonb " +
                        "where name = '${accounts.firstObject}'",
                ),
                "the account may not change its own object",
            )
        }

        // Moving its own object into the folder of another account: the
        // object that is written is checked as well, so the move is refused.
        environment.database.inRolledBackTransaction { connection ->
            connection.putObjects(accounts.firstObject)
            connection.assumeSignedInUser(accounts.first)
            val failure =
                runCatching {
                    connection.updateCount(
                        "update storage.objects set name = '${accounts.second}/moved.zip' " +
                            "where name = '${accounts.firstObject}'",
                    )
                }.exceptionOrNull()
            assertNotNull(failure, "the account moved its own object into the folder of another account")
        }
    }

    @Test
    fun `a signed-in account may not remove the object of another account`(environment: SupabaseEnvironment) {
        val accounts = Accounts("delete")
        environment.database.inRolledBackTransaction { connection ->
            connection.putObjects(accounts.firstObject, accounts.secondObject)
            connection.assumeSignedInUser(accounts.first)

            assertEquals(
                0,
                connection.updateCount(
                    "delete from storage.objects where name = '${accounts.secondObject}'",
                ),
                "the account removed the object of another account",
            )
            assertEquals(
                1,
                connection.updateCount(
                    "delete from storage.objects where name = '${accounts.firstObject}'",
                ),
                "the account may not remove its own object",
            )
        }
    }

    @Test
    fun `the policies of the backup bucket give no access to another bucket`(environment: SupabaseEnvironment) {
        val accounts = Accounts("bucket")
        environment.database.inRolledBackTransaction { connection ->
            connection.updateCount("insert into storage.buckets (id, name) values ('other', 'other')")
            connection.putObjects(accounts.firstObject)
            connection.assumeSignedInUser(accounts.first)

            assertEquals(
                0L,
                connection.countOf("select count(*) from storage.objects where bucket_id = 'other'"),
                "the account sees the objects of another bucket",
            )
            val failure =
                runCatching {
                    connection.updateCount(
                        "insert into storage.objects (bucket_id, name) " +
                            "values ('other', '${accounts.first}/elsewhere.zip')",
                    )
                }.exceptionOrNull()
            assertNotNull(failure, "the account created an object in another bucket")
        }
    }

    @Test
    fun `the checks of the isolation leave nothing behind`(environment: SupabaseEnvironment) {
        val accounts = Accounts("rollback")

        environment.database.inRolledBackTransaction { connection ->
            connection.putObjects(accounts.firstObject, accounts.secondObject)
            connection.assumeSignedInUser(accounts.first)
            assertEquals(
                listOf(accounts.firstObject),
                connection.visibleObjects(),
                "the account sees an object that belongs to another account",
            )
        }
        assertEquals(
            "0",
            environment.database.scalar("select count(*) from storage.objects"),
            "the objects of a check that passed are still in the database",
        )

        // The same for a check that failed: the failure is what the check
        // reports, and the objects it made are not part of that report.
        runCatching {
            environment.database.inRolledBackTransaction { connection ->
                connection.putObjects(accounts.firstObject)
                error("this check failed on purpose")
            }
        }
        assertEquals(
            "0",
            environment.database.scalar("select count(*) from storage.objects"),
            "the objects of a check that failed are still in the database",
        )
    }

    @Test
    fun `the isolation of the accounts is the same when the check runs again`(environment: SupabaseEnvironment) {
        val accounts = Accounts("repeat")
        repeat(2) { round ->
            environment.database.inRolledBackTransaction { connection ->
                connection.putObjects(accounts.firstObject, accounts.secondObject)
                connection.assumeSignedInUser(accounts.first)
                assertEquals(
                    listOf(accounts.firstObject),
                    connection.visibleObjects(),
                    "the account sees an object that belongs to another account in round $round",
                )
            }
        }
    }

    @Test
    fun `the check of the isolation notices a policy that does not isolate the accounts`(
        environment: SupabaseEnvironment,
    ) {
        val accounts = Accounts("weakened")
        environment.database.inRolledBackTransaction { connection ->
            // The policy of the bucket, weakened the way a mistake weakens it:
            // the account is signed in, and the object is in the bucket — and
            // nothing says the object is the account's own. The policy is
            // dropped and re-created inside the transaction, so the rollback
            // puts the real one back.
            connection.updateCount(
                "drop policy \"backups: signed-in users may read\" on storage.objects",
            )
            connection.updateCount(
                "create policy \"backups: signed-in users may read\" on storage.objects " +
                    "for select to authenticated " +
                    "using (bucket_id = 'backups' and auth.uid() is not null)",
            )
            connection.putObjects(accounts.firstObject, accounts.secondObject)

            val failure =
                runCatching { connection.assertTheAccountsAreIsolated(accounts) }.exceptionOrNull()
            assertNotNull(
                failure,
                "the weakened policy did not let the account see the object of another account — " +
                    "a check that cannot see the difference is not a check",
            )
        }
    }

    /**
     * The isolation of the two accounts, as the server enforces it.
     *
     * The helper fails when the account sees the object of the other account:
     * that is the leak the checks are about. The checks expect it NOT to
     * happen, and the check that weakens a policy on purpose expects it to
     * happen.
     */
    private fun Connection.assertTheAccountsAreIsolated(accounts: Accounts) {
        assumeSignedInUser(accounts.first)
        val visible = visibleObjects()
        assertFalse(
            visible.contains(accounts.secondObject),
            "the account sees the object of another account: $visible",
        )
    }

    /** The objects of the check, put there by the owner of the table. */
    private fun Connection.putObjects(vararg names: String) {
        names.forEach { name ->
            updateCount("insert into storage.objects (bucket_id, name) values ('backups', '$name')")
        }
    }

    /** The names of the objects the caller can see. */
    private fun Connection.visibleObjects(): List<String> =
        firstValue("select string_agg(name, ',' order by name) from storage.objects")
            ?.split(",")
            ?.filter { it.isNotBlank() }
            .orEmpty()

    /**
     * Two accounts, and the objects that belong to them.
     *
     * The ids are derived from the name of the check, so two checks never
     * share the objects of one another — and the transaction takes them back
     * in any case.
     */
    private class Accounts(scenario: String) {
        val first: String = UUID.nameUUIDFromBytes("$scenario:first".toByteArray()).toString()
        val second: String = UUID.nameUUIDFromBytes("$scenario:second".toByteArray()).toString()
        val firstObject: String = "$first/archive.zip"
        val secondObject: String = "$second/archive.zip"
    }

    /** A policy, as the catalog holds it. */
    private data class Policy(val command: String, val roles: String)

    private companion object {
        const val BUCKET_MIGRATION = "2026-10-24-backup_storage_bucket.sql"
    }
}
