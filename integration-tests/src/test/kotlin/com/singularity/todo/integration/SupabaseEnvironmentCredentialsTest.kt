package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.DockerClientFactory
import java.sql.SQLException
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Tag("slow")
class SupabaseEnvironmentCredentialsTest {
    @Test
    fun `the environment authenticates with unique credentials and closes its database`() {
        val postgres = SupabasePostgres()
        val other = SupabasePostgres()
        assertNotEquals(other.password, postgres.password)
        assertNotEquals(other.jwtSecret, postgres.jwtSecret)

        SupabaseEnvironment.start(emptyList(), addPublicBucketColumn = true, postgres = postgres).use { environment ->
            assertFalse(postgres.jdbcUrl().contains(postgres.password), "JDBC endpoint contains a password")
            assertEquals(SupabasePostgres.USER, environment.database.scalar("select current_user"))
            assertEquals(
                SupabasePostgres.SUPERUSER,
                Database(postgres, SupabasePostgres.SUPERUSER).scalar("select current_user"),
            )
            assertEquals(
                "public",
                environment.database.scalar(
                    "select column_name from information_schema.columns " +
                        "where table_schema = 'storage' and table_name = 'buckets' and column_name = 'public'",
                ),
            )

            SupabaseEnvironment.start(emptyList(), postgres = other).use { second ->
                assertNotEquals(postgres.network.id, other.network.id)
                assertNotEquals(postgres.jdbcUrl(), other.jdbcUrl())
                environment.database.execute("create table public.private_to_first_run(id integer)")
                assertNull(second.database.scalar("select to_regclass('public.private_to_first_run')"))

                val wrong = Database(postgres.jdbcUrl(), SupabasePostgres.USER, other.password)
                val failure = assertFailsWith<SQLException> { wrong.connect().close() }
                assertEquals("28P01", failure.sqlState)
            }
        }

        assertFalse(postgres.isRunning)
        assertFalse(other.isRunning)
    }

    @Test
    fun `a migration failure closes the started database and keeps a safe diagnostic`() {
        val postgres = SupabasePostgres()
        val invalid = Migrations.fileNamed("2026-12-29-sync-document-revisions.sql")
        val failure =
            assertFailsWith<IllegalStateException> {
                // Applying this migration by itself fails in PostgreSQL: it needs the earlier sync schema.
                SupabaseEnvironment.start(listOf(invalid), postgres = postgres).close()
            }

        assertContains(failure.stackTraceToString(), "sync_protocol_policy")
        assertFalse(failure.stackTraceToString().contains(postgres.password))
        assertFalse(failure.stackTraceToString().contains(postgres.jwtSecret))
        assertFalse(postgres.isRunning)
    }

    @Test
    fun `a PostgREST readiness failure cleans up the live environment`() {
        val postgres = SupabasePostgres()
        val auth = SyncService(SyncDatabaseEnvironment.AUTH_IMAGE, 9999, "/health")
        var networkId: String? = null
        val rest =
            SyncService(SyncDatabaseEnvironment.REST_IMAGE, 3000, "/missing-readiness-endpoint")
                .withStartupAttempts(1)
                .withStartupTimeout(Duration.ofSeconds(5))
                .withCreateContainerCmdModifier {
                    assertTrue(postgres.isRunning)
                    assertTrue(auth.isRunning)
                    networkId = auth.network.id
                }

        val failure =
            assertFailsWith<IllegalStateException> {
                SyncDatabaseEnvironment.start(postgres, auth, rest).close()
            }

        assertContains(failure.message.orEmpty(), "Could not start postgrest/postgrest")
        assertFalse(failure.stackTraceToString().contains(postgres.password))
        assertFalse(failure.stackTraceToString().contains(postgres.jwtSecret))
        assertFalse(rest.isRunning)
        assertFalse(auth.isRunning)
        assertFalse(postgres.isRunning)
        val removedId = assertNotNull(networkId)
        assertTrue(
            DockerClientFactory
                .instance()
                .client()
                .listNetworksCmd()
                .withIdFilter(removedId)
                .exec()
                .isEmpty(),
        )
    }

    @Test
    fun `startup failure stays primary when cleanup also fails`() {
        val startup = IllegalStateException("startup failed")
        val cleanup = IllegalArgumentException("cleanup failed")
        val resource = AutoCloseable { throw cleanup }

        val reported = assertFailsWith<IllegalStateException> { resource.closeOnFailure { throw startup } }

        assertSame(startup, reported)
        assertSame(cleanup, reported.suppressed.single())
    }
}
