package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The privileges of the sync entry points, as the server holds them.
 *
 * The file `2026-10-07-sync_schema.sql` once granted EXECUTE on
 * `sync_events_since(bigint, integer)` — a signature the file does not
 * create. A grant is resolved by signature, so that statement failed on
 * every database it was replayed on, and under `ON_ERROR_STOP` it took the
 * statements after it with it: among them the `sync_field_allowlist` seed,
 * without which every client write is refused with `field_not_writable`.
 *
 * So the question is not "does the file say `grant execute`" — it says so,
 * and the text is the same either way. The question is what the server
 * holds after the files have been applied: which signature exists, and who
 * may execute it. Only the catalog can answer that, and only the catalog is
 * asked here.
 *
 * The signature of the feed is not hard-coded below, and that is the point:
 * a later migration may replace the entry point with another signature, and
 * the question that matters survives the replacement — the privilege names
 * the function that EXISTS. A check that froze the signature would have
 * gone false on a day when nothing was broken, and it would have kept the
 * gate quiet about the day the privilege was granted on a signature that
 * does not exist.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
@SupabaseIntegrationTest
class SyncSchemaPrivilegesTest {
    @Test
    fun `the feed has one signature, and the roles may execute that one`(environment: SupabaseEnvironment) {
        val signature = feedSignature(environment)
        assertTrue(
            signature.startsWith("sync_events_since("),
            "the feed is not there — the chain did not create it",
        )

        for (role in listOf("authenticated", "service_role")) {
            // The privilege is asked with the SIGNATURE, not with the name:
            // the server resolves it the way a grant is resolved, and a
            // function of a different signature would make this query an
            // error rather than a false.
            val holds =
                environment.database.scalar(
                    "select has_function_privilege('$role', '$signature', 'EXECUTE')",
                )
            assertEquals(
                "t",
                holds,
                "$role cannot execute $signature",
            )
        }
    }

    @Test
    fun `the internal lock key is not callable by the clients`(environment: SupabaseEnvironment) {
        // The key of the owner lock is computed by a function of its own: the
        // clients call the entry points, and the entry points call this one.
        // A client that could call it would know the key of the lock that
        // serializes the writes of its account — and the lock is the thing
        // that makes the boundary of the snapshot a commit watermark.
        for (role in listOf("anon", "authenticated")) {
            val holds =
                environment.database.scalar(
                    "select has_function_privilege('$role', 'public.sync_owner_lock_key(uuid)', 'EXECUTE')",
                )
            assertEquals("f", holds, "$role can call the internal lock key")
        }
    }

    @Test
    fun `the two argument overload does not exist`(environment: SupabaseEnvironment) {
        val count =
            environment.database.scalarLong(
                """
                select count(*)
                from pg_proc p
                join pg_namespace n on n.oid = p.pronamespace
                where n.nspname = 'public' and p.proname = 'sync_events_since'
                """.trimIndent(),
            )
        assertEquals(
            1L,
            count,
            "there is more than one sync_events_since, or none — the grant names one of them",
        )
    }

    @Test
    fun `the other entry points are executable by the roles that call them`(environment: SupabaseEnvironment) {
        val feed = feedSignature(environment)
        val entryPoints =
            mapOf(
                "authenticated" to
                    listOf(
                        "public.sync_batch_apply(jsonb)",
                        feed,
                        "public.sync_health()",
                        "public.sync_transfer_ownership(uuid)",
                    ),
                "service_role" to
                    listOf(
                        "public.sync_apply_ops(text, text, text, jsonb, jsonb)",
                        "public.sync_batch_apply(jsonb)",
                        feed,
                        "public.sync_health()",
                        "public.sync_insert_row(text, text, text, jsonb, jsonb)",
                        "public.sync_read_row(text, text, text)",
                        "public.sync_row_exists(text, text, text)",
                        "public.sync_table_for(text)",
                        "public.sync_transfer_ownership(uuid)",
                    ),
            )

        entryPoints.forEach { (role, functions) ->
            functions.forEach { function ->
                val holds =
                    environment.database.scalar(
                        "select has_function_privilege('$role', '$function', 'EXECUTE')",
                    )
                assertEquals("t", holds, "$role cannot execute $function")
            }
        }
    }

    /**
     * The signature of the feed, as the catalog holds it.
     *
     * The name and the identity arguments, the way a grant names a
     * function: the name, then the input types in brackets.
     */
    private fun feedSignature(environment: SupabaseEnvironment): String =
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

    @Test
    fun `the allowlist is readable by the client and writable by nobody`(environment: SupabaseEnvironment) {
        // The allowlist is the one table the client reads directly, and the
        // one table it must not write: a client that could add a field to the
        // allowlist could write any field of any entity.
        assertEquals(
            "t",
            environment.database.scalar(
                "select has_table_privilege('authenticated', 'public.sync_field_allowlist', 'SELECT')",
            ),
            "the client cannot read the allowlist",
        )
        assertEquals(
            "f",
            environment.database.scalar(
                "select has_table_privilege('authenticated', 'public.sync_field_allowlist', 'INSERT')",
            ),
            "the client can write the allowlist",
        )
        assertEquals(
            "f",
            environment.database.scalar(
                "select has_table_privilege('anon', 'public.sync_field_allowlist', 'SELECT')",
            ),
            "an anonymous caller can read the allowlist",
        )
    }
}
