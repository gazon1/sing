package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ExtensionContext.Store.CloseableResource
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.time.Duration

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
) : CloseableResource {
    val database: Database get() = postgres.database
    val jwtSecret: String get() = postgres.jwtSecret
    val postgrestUrl: String get() = rest.url

    fun executeSql(script: Path) = postgres.executeSql(script, currentSchema = true)

    override fun close() {
        postgres.use { auth.use { rest.close() } }
    }

    companion object {
        const val AUTH_IMAGE = "supabase/gotrue:v2.186.0"
        const val REST_IMAGE = "postgrest/postgrest:v14.8"
        private const val AUTH_ROLE = "supabase_auth_admin"
        private const val REST_ROLE = "authenticator"

        fun start(
            postgres: SupabasePostgres = SupabasePostgres(),
            auth: SyncService = SyncService(AUTH_IMAGE, 9999, "/health"),
            rest: SyncService = SyncService(REST_IMAGE, 3000, "/"),
        ): SyncDatabaseEnvironment =
            SupabaseEnvironment.start(postgres = postgres).closeOnFailure { platform ->
                platform.configureRole(AUTH_ROLE)
                platform.configureRole(REST_ROLE)
                auth.closeOnFailure {
                    auth.withEnv(
                        mapOf(
                            "GOTRUE_API_HOST" to "0.0.0.0",
                            "GOTRUE_API_PORT" to auth.port.toString(),
                            "API_EXTERNAL_URL" to "http://localhost:${auth.port}",
                            "GOTRUE_SITE_URL" to "http://localhost:${auth.port}",
                            "GOTRUE_DB_DRIVER" to "postgres",
                            "GOTRUE_DB_DATABASE_URL" to platform.serviceUrl(AUTH_ROLE),
                            "GOTRUE_JWT_SECRET" to platform.jwtSecret,
                            "GOTRUE_DISABLE_SIGNUP" to "true",
                        ),
                    )
                    platform.startService(auth, AUTH_ROLE)
                    rest.closeOnFailure {
                        rest.withEnv(
                            mapOf(
                                "PGRST_DB_URI" to platform.serviceUrl(REST_ROLE),
                                "PGRST_DB_SCHEMAS" to "public",
                                "PGRST_DB_ANON_ROLE" to "anon",
                                "PGRST_JWT_SECRET" to platform.jwtSecret,
                            ),
                        )
                        platform.startService(rest, REST_ROLE)
                        SyncDatabaseEnvironment(platform, auth, rest)
                    }
                }
            }
    }
}

internal class SyncService(image: String, val port: Int, healthPath: String) :
    GenericContainer<SyncService>(DockerImageName.parse(image)) {
    init {
        withExposedPorts(port)
        waitingFor(Wait.forHttp(healthPath).forPort(port)).withStartupTimeout(Duration.ofMinutes(3))
    }

    val url: String get() = "http://$host:${getMappedPort(port)}"

    override fun logger(): Logger = NOPLogger.NOP_LOGGER
}
