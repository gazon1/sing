import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * `:sync-integration` — the PostgreSQL proof for the Protobuf transport (#3757).
 *
 * ## What this module is
 *
 * The one place where the two transports are measured against a REAL database:
 * the same patches, the same events, the same cursor, the same idempotency
 * cache and the same owner isolation — once over JSON and once over Protobuf.
 * Everything else in the tree proves the transports agree with each other; only
 * this module proves they agree with the database that will serve them.
 *
 * CI and local runs can provision one disposable Supabase environment with
 * `bash scripts/test-sync-database.sh`. Each Gradle task also accepts the
 * endpoints of a running test environment and fails when required inputs are absent.
 *
 * ## What it depends on
 *
 * The very same modules the transport uses: `:shared` for the protocol model
 * and the shared payload builders, `:sync-ingress` for the ingress the
 * Protobuf wire goes through, and `:sync-proto` for the contract. A test that
 * drove a COPY of the ingress would prove that the copy works.
 */
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.detekt)
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

dependencies {
    // The protocol model and the shared payload builders (`:shared`), the
    // ingress the Protobuf wire goes through (`:sync-ingress`) and the
    // contract itself (`:sync-proto`).
    testImplementation(project(":shared"))
    testImplementation(project(":core-database"))
    testImplementation(project(":sync-ingress"))
    testImplementation(project(":sync-proto"))
    testImplementation(libs.sync.contract)
    testImplementation(libs.sync.engine)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    // The harness that drives the ingress's routes without a socket.
    testImplementation(libs.ktor.server.test.host)
    // The HTTP client the authorization suite speaks to the real PostgREST
    // with. The suite asks the server itself, so it needs a client that
    // really opens a socket - the harness above answers without one.
    testImplementation(libs.ktor.client.cio)
    // The JDBC driver. The database is reached through it, and the driver is
    // the ONLY thing that talks to Postgres here — the sync functions are
    // called with the arguments the transports built, nothing else.
    testImplementation(libs.postgresql)

    detektPlugins(project(":detekt-rules"))
}

detekt {
    // The minimal configuration, not the application's: this module is a
    // measurement harness, not application code.
    config.setFrom(rootProject.file("config/detekt/detekt-minimal.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/test/kotlin")
}

// The module's suite needs a database, so it does not belong to `check`: the
// task below runs it, and only when somebody asks for it by name.
tasks.named<Test>("test") {
    enabled = false
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "The PostgreSQL proof for the Protobuf transport (needs a DSN)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass.
    failOnNoDiscoveredTests = true
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Requires live database evidence for every invocation") { true }
    testLogging { events("passed", "failed", "skipped") }
    // The authorization suite needs a PostgREST as well, and it is run by its
    // own task below: a suite that needs more of the world than the task
    // provides would fail here for a reason that has nothing to do with the
    // SQL it is about.
    filter {
        excludeTestsMatching("com.singularity.todo.sync.integration.PostgrestAuthorizationIntegrationTest")
    }
    // The DSN comes from the command line, so that the database a run
    // touches is named by the person who started it and not by a file
    // somebody forgot to delete.
    systemProperty(
        "sync.postgres.dsn",
        providers
            .environmentVariable(
                "SYNC_TEST_POSTGRES_DSN",
            ).orElse(providers.gradleProperty("sync.postgres.dsn"))
            .getOrElse(""),
    )
}

/*
 * The authorization proof (#3756), and it needs the whole server: a
 * PostgREST that verifies the caller's token, and a PostgreSQL behind it.
 *
 * It is a task of its own because its prerequisites are its own: the task
 * below names the PostgREST and the secret it verifies with, and the suite
 * FAILS when they are missing instead of skipping. A suite that quietly did
 * not run is a suite that proved nothing, and that is the one thing this
 * module must not do.
 *
 *     ./gw :sync-integration:postgrestIntegrationTest \
 *         -Psync.postgres.dsn=jdbc:postgresql://host:5432/postgres \
 *         -Psync.postgrest.url=http://127.0.0.1:3000 \
 *         -Psync.postgrest.jwt.secret=<the secret PostgREST verifies with>
 */
tasks.register<Test>("postgrestIntegrationTest") {
    group = "verification"
    description = "The authorization proof for the Protobuf transport (needs a DSN and a PostgREST)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    failOnNoDiscoveredTests = true
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Requires live database evidence for every invocation") { true }
    testLogging { events("passed", "failed", "skipped") }
    filter {
        includeTestsMatching("com.singularity.todo.sync.integration.PostgrestAuthorizationIntegrationTest")
    }
    systemProperty(
        "sync.postgres.dsn",
        providers
            .environmentVariable(
                "SYNC_TEST_POSTGRES_DSN",
            ).orElse(providers.gradleProperty("sync.postgres.dsn"))
            .getOrElse(""),
    )
    systemProperty(
        "sync.postgrest.url",
        providers
            .environmentVariable(
                "SYNC_TEST_POSTGREST_URL",
            ).orElse(providers.gradleProperty("sync.postgrest.url"))
            .getOrElse(""),
    )
    systemProperty(
        "sync.postgrest.jwt.secret",
        providers
            .environmentVariable(
                "SYNC_TEST_POSTGREST_JWT_SECRET",
            ).orElse(providers.gradleProperty("sync.postgrest.jwt.secret"))
            .getOrElse(""),
    )
}
