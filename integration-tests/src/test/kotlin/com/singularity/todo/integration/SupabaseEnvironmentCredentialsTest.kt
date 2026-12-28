package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@Tag("slow")
class SupabaseEnvironmentCredentialsTest {
    @Test
    fun `the environment authenticates with the container password outside the JDBC URL`() {
        val postgres = SupabasePostgres(password = UUID.randomUUID().toString())
        SupabaseEnvironment(addPublicBucketColumn = true).use { environment ->
            environment.container = postgres
            environment.start()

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
        }
        assertFalse(postgres.isAlive())
    }

    @Test
    fun `a rejected password closes the container and preserves the authentication failure`() {
        val postgres = SupabasePostgres(password = UUID.randomUUID().toString())
        val wrongCredentials =
            object : PostgresContainer by postgres {
                override val password = "incorrect-fixture-password"
            }

        val failure =
            assertFailsWith<SQLException> {
                SupabaseEnvironment().use { environment ->
                    environment.container = wrongCredentials
                    environment.start()
                }
            }

        assertEquals("28P01", failure.sqlState)
        assertFalse(postgres.isAlive())
    }

    @Test
    fun `a migration failure closes the container and retains the CLI diagnostic`() {
        val postgres = SupabasePostgres(password = UUID.randomUUID().toString())

        val failure =
            assertFailsWith<IllegalStateException> {
                SupabaseEnvironment().use { environment ->
                    environment.container = postgres
                    environment.start()
                    environment.withWorkDirectoryWithPreviousSyncFile { root ->
                        environment.cli.migrationUp(environment.cliUrl, root)
                    }
                }
            }

        assertContains(failure.message.orEmpty(), "grant execute on function public.sync_events_since")
        assertFalse(
            failure.message.orEmpty().contains(postgres.password),
            "migration failure contains the database password",
        )
        assertFalse(postgres.isAlive())
    }
}
