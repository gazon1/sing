package com.singularity.todo.integration

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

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
 * holds after the file has been applied: which signature exists, and who may
 * execute it. Only the catalog can answer that, and only the catalog is
 * asked here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("slow")
class SyncSchemaPrivilegesTest {
    private val fixture = PostgresFixture()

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
    fun `the function has the signature the grant names`() {
        val types =
            fixture.database
                .rows(
                    """
                    select format_type(a.oid, null)
                    from pg_proc p
                    join pg_namespace n on n.oid = p.pronamespace
                    join lateral unnest(p.proargtypes) with ordinality as a(oid, ord) on true
                    where n.nspname = 'public' and p.proname = 'sync_events_since'
                    order by a.ord
                    """.trimIndent(),
                ).map { it.first() }

        assertEquals(
            listOf("bigint", "integer", "text"),
            types,
            "the function's input types are not the ones the grant names",
        )
    }

    @Test
    fun `the two argument overload does not exist`() {
        val count =
            fixture.database.scalarLong(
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
    fun `the roles may execute the function`() {
        // The privilege is asked with the SIGNATURE, not with the name: the
        // server resolves it the way a grant is resolved, and a function of a
        // different signature would make this query an error rather than a
        // false.
        for (role in listOf("authenticated", "service_role")) {
            val holds =
                fixture.database.scalar(
                    "select has_function_privilege('$role', " +
                        "'public.sync_events_since(bigint, integer, text)', 'EXECUTE')",
                )
            assertEquals(
                "t",
                holds,
                "$role cannot execute public.sync_events_since(bigint, integer, text)",
            )
        }
    }

    @Test
    fun `the other entry points are executable by the roles that call them`() {
        val entryPoints =
            mapOf(
                "authenticated" to
                    listOf(
                        "public.sync_batch_apply(jsonb)",
                        "public.sync_events_since(bigint, integer, text)",
                        "public.sync_health()",
                        "public.sync_transfer_ownership(uuid)",
                    ),
                "service_role" to
                    listOf(
                        "public.sync_apply_ops(text, text, text, jsonb, jsonb)",
                        "public.sync_batch_apply(jsonb)",
                        "public.sync_events_since(bigint, integer, text)",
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
                    fixture.database.scalar(
                        "select has_function_privilege('$role', '$function', 'EXECUTE')",
                    )
                assertEquals("t", holds, "$role cannot execute $function")
            }
        }
    }

    @Test
    fun `the allowlist is readable by the client and writable by nobody`() {
        // The allowlist is the one table the client reads directly, and the
        // one table it must not write: a client that could add a field to the
        // allowlist could write any field of any entity.
        assertEquals(
            "t",
            fixture.database.scalar(
                "select has_table_privilege('authenticated', 'public.sync_field_allowlist', 'SELECT')",
            ),
            "the client cannot read the allowlist",
        )
        assertEquals(
            "f",
            fixture.database.scalar(
                "select has_table_privilege('authenticated', 'public.sync_field_allowlist', 'INSERT')",
            ),
            "the client can write the allowlist",
        )
        assertEquals(
            "f",
            fixture.database.scalar(
                "select has_table_privilege('anon', 'public.sync_field_allowlist', 'SELECT')",
            ),
            "an anonymous caller can read the allowlist",
        )
    }
}
