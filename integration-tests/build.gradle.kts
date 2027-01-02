import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.kotlin.dsl.KotlinClosure2
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.detekt)
}

/*
 * `:integration-tests` — the migrations, applied to a real PostgreSQL.
 *
 * The module exists because the questions this repository asks about its own
 * SQL are PostgreSQL's questions:
 *
 *   * does the whole chain apply, in order, without a statement failing?
 *   * does `public.sync_events_since(bigint, integer, text)` EXIST, and do
 *     `authenticated` and `service_role` hold EXECUTE on it?
 *   * is `sync_field_allowlist` seeded?
 *   * is the `backups` bucket private, and are its four policies attached to
 *     the roles and the commands the app needs?
 *
 * Every one of those has an answer that only the server can give. A parser
 * can read what the file SAYS; only PostgreSQL can say what the file DID.
 *
 * The tool that applies the migrations is the Supabase CLI — the same tool
 * that applies them everywhere else — and the database it applies them to is
 * the Supabase PostgreSQL image the project pins
 * (`supabase/postgres:15.8.1.085`), started by Testcontainers.
 *
 * There is no second migration runner here, and no SQL parser: the CLI reads
 * the repository's own migration files and applies them.
 *
 * ADR: docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md
 */

kotlin {
    // 21, like every other module of this build (ADR
    // 2026-12-17-the-build-needs-one-jdk-not-a-portal-plugin).
    jvmToolchain(21)
}

dependencies {
    testImplementation(project(":core-base"))
    testImplementation(libs.zt.exec)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    // Testcontainers — the container that runs the migrations.
    testImplementation(libs.testcontainers)
    // The PostgreSQL JDBC driver — the connection that reads the result.
    testImplementation(libs.postgresql.jdbc)

    testImplementation(project(":shared"))
    testImplementation(project(":core-database"))
    testImplementation(project(":sync-ingress"))
    testImplementation(project(":sync-proto"))
    testImplementation(libs.sync.contract)
    testImplementation(libs.sync.engine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.cio)
}

// ── The heap of this module's test JVM ─────────────────────────────────────
//
// Read from the one record that holds every module's (ADR
// 2026-10-22-gradle-memory-budget.md); `scripts/check-memory-budget.py` is
// what keeps the two in step. This module's suite starts containers and runs
// SQL against them; it declares no heap of its own and takes the default, and
// it is listed in the record so that "this module has no budget" is a
// question with an answer.
val memoryBudget =
    Properties().apply {
        rootProject.file("config/docs/gradle-memory-budget.properties").inputStream().use { load(it) }
    }
val testTaskHeap =
    memoryBudget.getProperty("test.heap.module.integration-tests")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no " +
                "test.heap.module.integration-tests — the heap of this module's test " +
                "tasks has to be recorded somewhere.",
        )

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass: a suite that
    // nobody runs is the "works but is never called" defect one layer down.
    failOnNoDiscoveredTests = true
    maxHeapSize = testTaskHeap
    jvmArgs(
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=build/test-heap-dumps",
    )

    // The migrations are inputs of the run, and Gradle cannot see them: they
    // live outside this module. Without the declaration the task would report
    // UP-TO-DATE after a migration changed, and the verdict would be a stale
    // one — a green gate describing a file it never re-read.
    inputs
        .dir(rootProject.file("infra/supabase/migrations"))
        .withPropertyName("supabase.migrations")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    systemProperty(
        "supabase.migrations.dir",
        rootProject.file("infra/supabase/migrations").absolutePath,
    )

    // NO population filter. Every other module of this build translates
    // `-Ptest.tags` into a JUnit tag filter, and a `slow` class is excluded
    // from the fast lane. This module does not: a migration check that the
    // pull-request lane skips is a check that does not run, and the questions
    // these tests answer are not a question about speed. The class carries the
    // `slow` tag because that is what it costs — a container, and a migration
    // chain — and the tag is documentation here, not a filter.
}

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("sync-database") }
}

tasks.register<Test>("syncDatabaseTest") {
    group = "verification"
    description = "Verifies sync SQL, JDBC and PostgREST against one disposable Supabase environment."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("sync-database") }
    // SQL, JDBC and PostgREST share the schema. Some scenarios change grants or
    // constraints through independent connections. Concurrency inside a test is intentional.
    systemProperty("junit.jupiter.execution.parallel.enabled", false)
    inputs.dir(rootProject.file("infra/supabase/tests")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("docs/sync-server-integration-test.sql")).withPathSensitivity(PathSensitivity.RELATIVE)
    // Keep the verification action reachable when a file filter removes every candidate.
    inputs
        .file(layout.projectDirectory.file("build.gradle.kts"))
        .withPropertyName("liveSuiteDefinition")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .skipWhenEmpty()
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Requires a running database for every invocation") { true }
    reports.junitXml.required.set(true)
    val junitResults = reports.junitXml.outputLocation
    testLogging { events("passed", "failed", "skipped") }
    doFirst {
        val suite = this as Test
        val selection = suite.filter
        val platform = suite.options as? JUnitPlatformOptions
        // The pinned Gradle filter exposes command-line and configured patterns together.
        check(selection is DefaultTestFilter && !selection.hasPatterns()) {
            "Run syncDatabaseTest without --tests or configured test filters."
        }
        check(suite.candidateClassFiles.files == suite.testClassesDirs.asFileTree.files) {
            "Run syncDatabaseTest without test class file filters."
        }
        check(
            platform != null && platform.includeTags == setOf("sync-database") && platform.excludeTags.isEmpty() &&
                platform.includeEngines.isEmpty() && platform.excludeEngines.isEmpty() && !suite.dryRun.get(),
        ) { "syncDatabaseTest requires its complete JUnit selection and a real test run." }
    }
    afterSuite(
        KotlinClosure2<TestDescriptor, TestResult, Unit>({ suite, result ->
            if (suite.parent == null && result.resultType != TestResult.ResultType.FAILURE) {
                check(result.skippedTestCount == 0L) {
                    "The sync database suite skipped ${result.skippedTestCount} tests."
                }
            }
        }),
    )
    doLast {
        val reportsDirectory = junitResults.get().asFile
        val requiredSuites =
            listOf(
                "integration.SyncSqlRegressionTest",
                "sync.integration.PostgresSyncTransportIntegrationTest",
                "sync.integration.PostgrestAuthorizationIntegrationTest",
            )
        val missing = requiredSuites.filterNot { reportsDirectory.resolve("TEST-com.singularity.todo.$it.xml").isFile }
        check(missing.isEmpty()) { "Missing sync database suite results: ${missing.joinToString()}" }
    }
}

detekt {
    // The minimal configuration, not the application's: the custom rule sets
    // are application policies (every ViewModel has a crash reporter, no Koin
    // in a test), and this module holds no application code. The style and
    // correctness rules still apply.
    config.setFrom(rootProject.file("config/detekt/detekt-minimal.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/test/kotlin")
}

// ── The Supabase CLI ──────────────────────────────────────────────────────
//
// What the CLI is, where it lands, how it is unpacked, how the artifact is
// recorded, and how the unpacking is proved to be bounded — the whole
// subsystem — lives in its own script, applied here. This file says how the
// MODULE is configured; the other one says how the loader of the CLI works.
apply(from = "gradle/supabase-cli.gradle.kts")
