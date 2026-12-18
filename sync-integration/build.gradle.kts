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
 * ## Why the suite does NOT run in CI
 *
 * Because it needs a PostgreSQL with this repository's sync schema applied, and
 * a suite that needs a database the CI job does not have would either fail
 * there or — worse — be skipped there and read as a pass. So the suite is a
 * task of its own, it is NOT wired into `check`, and it FAILS when the DSN is
 * missing instead of skipping: a run that cannot reach the database has
 * proved nothing, and a silent green is the one thing this suite must not be.
 *
 *     ./gw :sync-integration:integrationTest \
 *         -Psync.postgres.dsn=jdbc:postgresql://localhost:5432/postgres
 *
 * The class therefore carries no CI tag: `fast` and `slow` both name a CI
 * population, and this suite is in neither one. The class says so in its own
 * documentation, and the gap - a suite that proves the Protobuf wire against
 * a real PostgreSQL and is run by hand - is written down in
 * `specs/018-protobuf-sync-transport/spec.md`.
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
    testImplementation(project(":sync-ingress"))
    testImplementation(project(":sync-proto"))

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    // The harness that drives the ingress's routes without a socket.
    testImplementation(libs.ktor.server.test.host)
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
    // The DSN comes from the command line, so that the database a run
    // touches is named by the person who started it and not by a file
    // somebody forgot to delete.
    systemProperty(
        "sync.postgres.dsn",
        providers.gradleProperty("sync.postgres.dsn").getOrElse(""),
    )
}
