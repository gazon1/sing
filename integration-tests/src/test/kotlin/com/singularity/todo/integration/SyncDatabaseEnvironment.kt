package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals

internal const val SYNC_SCHEMA_RESOURCE = "shared-sync-database-schema"

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Tag("sync-database")
@ExtendWith(SyncDatabaseExtension::class)
annotation class SyncDatabaseTest

/** One live environment per Gradle Test worker. The root store closes it after every test has finished. */
class SyncDatabaseExtension : ParameterResolver {
    override fun supportsParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): Boolean = parameterContext.parameter.type == SyncDatabaseEnvironment::class.java

    override fun resolveParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): Any =
        extensionContext.root.getStore(namespace).getOrComputeIfAbsent(SyncDatabaseEnvironment::class.java) {
            SyncDatabaseEnvironment.start()
        }

    private companion object {
        val namespace: ExtensionContext.Namespace = ExtensionContext.Namespace.create(SyncDatabaseExtension::class.java)
    }
}

internal class SyncDatabaseEnvironment private constructor(
    private val postgres: SupabaseEnvironment,
    private val auth: SyncService,
    private val rest: SyncService,
) : AutoCloseable {
    val database: Database get() = postgres.database
    val jwtSecret: String get() = postgres.jwtSecret
    val postgrestUrl: String get() = rest.url

    fun executeSql(script: Path) {
        val extensions = "select extname from pg_extension order by extname"
        val installed = database.rows(extensions).map { it.single() }
        postgres.executeSql(script, currentSchema = true)
        assertEquals(
            installed,
            database.rows(extensions).map {
                it.single()
            },
            "${script.fileName} changed installed extensions",
        )
    }

    override fun close() {
        postgres.use { auth.use { rest.close() } }
    }

    companion object {
        fun start(): SyncDatabaseEnvironment =
            SupabaseEnvironment.start().closeOnFailure { postgres ->
                val authPort = 9999
                SyncService("supabase/gotrue:v2.186.0", authPort, "/health")
                    .apply {
                        withEnv(
                            mapOf(
                                "GOTRUE_API_HOST" to "0.0.0.0",
                                "GOTRUE_API_PORT" to authPort.toString(),
                                "API_EXTERNAL_URL" to "http://localhost:$authPort",
                                "GOTRUE_SITE_URL" to "http://localhost:$authPort",
                                "GOTRUE_DB_DRIVER" to "postgres",
                                "GOTRUE_DB_DATABASE_URL" to postgres.serviceUrl("supabase_auth_admin"),
                                "GOTRUE_JWT_SECRET" to postgres.jwtSecret,
                                "GOTRUE_DISABLE_SIGNUP" to "true",
                            ),
                        )
                    }.closeOnFailure { auth ->
                        postgres.startService(auth, "supabase_auth_admin")
                        SyncService("postgrest/postgrest:v14.8", 3000, "/")
                            .apply {
                                withEnv(
                                    mapOf(
                                        "PGRST_DB_URI" to postgres.serviceUrl("authenticator"),
                                        "PGRST_DB_SCHEMAS" to "public",
                                        "PGRST_DB_ANON_ROLE" to "anon",
                                        "PGRST_JWT_SECRET" to postgres.jwtSecret,
                                    ),
                                )
                            }.closeOnFailure { rest ->
                                postgres.startService(rest, "authenticator")
                                SyncDatabaseEnvironment(postgres, auth, rest)
                            }
                    }
            }
    }
}

internal class SyncService(image: String, private val port: Int, healthPath: String) :
    GenericContainer<SyncService>(DockerImageName.parse(image)) {
    init {
        withExposedPorts(port)
        waitingFor(Wait.forHttp(healthPath).forPort(port)).withStartupTimeout(Duration.ofMinutes(3))
    }

    val url: String get() = "http://$host:${getMappedPort(port)}"

    override fun logger(): Logger = NOPLogger.NOP_LOGGER
}
