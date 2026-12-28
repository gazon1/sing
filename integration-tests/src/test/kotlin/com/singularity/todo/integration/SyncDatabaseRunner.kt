package com.singularity.todo.integration

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.util.UUID

// The database image includes the legacy auth schema. The deployed GoTrue
// migrations install the auth.uid() that reads modern PostgREST JWT claims.
private class SupabaseAuth(network: Network, databasePassword: String, jwtSecret: String) :
    GenericContainer<SupabaseAuth>(DockerImageName.parse("supabase/gotrue:v2.186.0")) {
    init {
        withNetwork(network)
        withEnv("GOTRUE_API_HOST", "0.0.0.0")
        withEnv("GOTRUE_API_PORT", PORT.toString())
        withEnv("API_EXTERNAL_URL", "http://localhost:$PORT")
        withEnv("GOTRUE_SITE_URL", "http://localhost:$PORT")
        withEnv("GOTRUE_DB_DRIVER", "postgres")
        withEnv(
            "GOTRUE_DB_DATABASE_URL",
            "postgresql://supabase_auth_admin:$databasePassword@sync-db:5432/postgres",
        )
        withEnv("GOTRUE_JWT_SECRET", jwtSecret)
        withEnv("GOTRUE_DISABLE_SIGNUP", "true")
        withExposedPorts(PORT)
        waitingFor(Wait.forHttp("/health").forPort(PORT)).withStartupTimeout(Duration.ofMinutes(3))
    }

    private companion object {
        const val PORT = 9999
    }
}

private class Postgrest(network: Network, databasePassword: String, jwtSecret: String) :
    GenericContainer<Postgrest>(DockerImageName.parse("postgrest/postgrest:v14.8")) {
    init {
        withNetwork(network)
        withEnv("PGRST_DB_URI", "postgresql://authenticator:$databasePassword@sync-db:5432/postgres")
        withEnv("PGRST_DB_SCHEMAS", "public")
        withEnv("PGRST_DB_ANON_ROLE", "anon")
        withEnv("PGRST_JWT_SECRET", jwtSecret)
        withExposedPorts(PORT)
        waitingFor(Wait.forHttp("/").forPort(PORT)).withStartupTimeout(Duration.ofMinutes(3))
    }

    val url: String get() = "http://$host:${getMappedPort(PORT)}"

    private companion object {
        const val PORT = 3000
    }
}

/** The SQL and wire suites share one migrated database and a real JWT verifier. */
fun main() {
    Network.newNetwork().use { network ->
        SupabaseEnvironment().use { environment ->
            val jwtSecret = UUID.randomUUID().toString() + UUID.randomUUID()
            val postgres =
                SupabasePostgres(password = UUID.randomUUID().toString(), jwtSecret = jwtSecret)
                    .withNetwork(network)
                    .withNetworkAliases("sync-db")
            environment.container = postgres
            environment.start()
            environment.applyChain()
            val applied = environment.appliedMigrationVersions()
            check(applied == Migrations.versions) {
                "Expected migration chain ${Migrations.versions}, applied $applied"
            }
            val platform = Database(postgres, SupabasePostgres.SUPERUSER)
            for (role in listOf("authenticator", "supabase_auth_admin")) {
                platform.execute("alter role $role password '${postgres.password}'")
            }
            SupabaseAuth(network, postgres.password, jwtSecret).use { auth ->
                auth.start()
                syncSqlScripts().forEach { script ->
                    println("Running ${script.fileName}")
                    runSyncSqlScript(environment, script)
                    println("Passed ${script.fileName}")
                }
                Postgrest(network, postgres.password, jwtSecret).use { rest ->
                    rest.start()
                    runTransportTests(postgres, rest, jwtSecret)
                }
            }
        }
    }
}

private fun runTransportTests(
    postgres: SupabasePostgres,
    rest: Postgrest,
    jwtSecret: String,
) {
    val dsn = "${postgres.jdbcUrl()}&user=${SupabasePostgres.USER}&password=${postgres.password}"
    val command =
        listOf(
            "./gw",
            "--no-parallel",
            ":sync-integration:integrationTest",
            ":sync-integration:postgrestIntegrationTest",
            "-Pcoverage.enabled=false",
        )
    val result =
        LinuxProcessGroup(mergeError = true).run(
            command,
            Duration.ofMinutes(25),
            workingDirectory = Migrations.repositoryRoot,
            environment =
                mapOf(
                    "SYNC_TEST_POSTGRES_DSN" to dsn,
                    "SYNC_TEST_POSTGREST_URL" to rest.url,
                    "SYNC_TEST_POSTGREST_JWT_SECRET" to jwtSecret,
                ),
            stdin = null,
        )
    print(result.stdout.replace(postgres.password, "[redacted]").replace(jwtSecret, "[redacted]"))
    check(result.exitCode == 0) { "PostgreSQL/PostgREST transport tests exited with ${result.exitCode}" }
}
