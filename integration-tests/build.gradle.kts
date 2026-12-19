import java.net.URI
import java.security.MessageDigest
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

// ── The Supabase CLI ──────────────────────────────────────────────────────
//
// The CLI is the tool that applies the migrations, so the test needs it. It
// is DOWNLOADED, at a pinned version, and its archive is checked against a
// pinned SHA-256: a tool that applies a migration file to a database is not a
// tool to take from a moving tag.
//
// v2.122.1 is the last 2.x release, and it is the version this repository
// pins because `supabase db reset --db-url` — the flag that points the CLI at
// a database that is not the local stack — was REMOVED in v3. The ADR records
// the measurement.
val supabaseCliVersion = "2.122.1"
val supabaseCliSha256 = "3e54b98e5ead7be0a3b0753526833d4cc9a55304e4d57da0d72f1efc342738ea"
val supabaseCliArchive =
    "supabase_linux_amd64.tar.gz"
val supabaseCliUrl =
    "https://github.com/supabase/cli/releases/download/v$supabaseCliVersion/$supabaseCliArchive"

val supabaseCliDir = layout.buildDirectory.dir("supabase-cli")
val supabaseCliBinary = supabaseCliDir.map { it.file("supabase") }

// The record of WHAT was downloaded. The binary alone does not say which
// version it is: a binary left over from another version looks exactly like
// the one this build asks for, and the task's own "already downloaded" check
// would accept it. The stamp names the three values that decide the artifact,
// so a change of any of them is a change of the stamp, and a change of the
// stamp is a change of the task's result.
val supabaseCliStamp = supabaseCliDir.map { it.file("supabase.stamp") }

// The stamp of the artifact this build asks for: the three values, one per
// line. A plain value, so the closures below capture data and not the
// script — the configuration cache can serialise a string and not a script.
val supabaseCliStampContent = "$supabaseCliVersion\n$supabaseCliUrl\n$supabaseCliSha256\n"

val downloadSupabaseCli =
    tasks.register("downloadSupabaseCli") {
        group = "build setup"
        description = "Downloads the pinned Supabase CLI and verifies its SHA-256."

        val archive = layout.buildDirectory.file("supabase-cli/$supabaseCliArchive")
        val binary = supabaseCliBinary
        val stamp = supabaseCliStamp
        val url = supabaseCliUrl
        val expectedSha256 = supabaseCliSha256
        val version = supabaseCliVersion
        // A local copy: a closure that reads a value of the script captures
        // the script, and the configuration cache cannot serialise a script.
        val expectedStamp = supabaseCliStampContent

        // The three values that decide WHAT is downloaded are INPUTS of the
        // task. Without them the task's up-to-date check cannot see a change
        // of version, of address or of checksum: the binary is an output, and
        // an output that is already on the disk makes the task up to date
        // whatever the build now asks for. A build that raised the checksum
        // would keep using the binary the old checksum accepted, and the gate
        // would run a tool nobody pinned.
        inputs.property("supabase.cli.version", version)
        inputs.property("supabase.cli.url", url)
        inputs.property("supabase.cli.sha256", expectedSha256)

        outputs.file(binary)
        outputs.file(stamp)
        // The download is the slow part, and a build that ran it once should
        // not pay for it again.
        outputs.cacheIf { true }

        doLast {
            val target = binary.get().asFile
            val stampFile = stamp.get().asFile
            if (target.isFile && target.canExecute()) {
                // The binary alone does not say which version it is. The
                // stamp does, and a stamp that does not match the values this
                // build declares means the binary is not the one this build
                // asked for — so it is downloaded again.
                val recorded = if (stampFile.isFile) stampFile.readText() else ""
                if (recorded == expectedStamp) {
                    logger.lifecycle("supabase CLI $version is already at ${target.absolutePath}")
                    return@doLast
                }
            }

            val archiveFile = archive.get().asFile
            archiveFile.parentFile.mkdirs()
            logger.lifecycle("downloading the Supabase CLI $version from $url")
            URI(url).toURL().openStream().use { input ->
                archiveFile.outputStream().use { output -> input.copyTo(output) }
            }

            val digest = MessageDigest.getInstance("SHA-256")
            archiveFile.inputStream().use { stream ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }

            if (sha256 != expectedSha256) {
                throw GradleException(
                    "the Supabase CLI archive does not match its pinned SHA-256 — " +
                        "expected $expectedSha256, got $sha256. The archive is not the " +
                        "release this build asked for.",
                )
            }

            target.parentFile.mkdirs()
            val extract =
                ProcessBuilder("tar", "-xzf", archiveFile.absolutePath, "-C", target.parentFile.absolutePath)
                    .redirectErrorStream(true)
                    .start()
            val output = extract.inputStream.bufferedReader().readText()
            if (extract.waitFor() != 0) {
                throw GradleException("extracting the Supabase CLI failed: $output")
            }
            if (!target.isFile) {
                throw GradleException(
                    "the Supabase CLI archive did not contain a `supabase` binary — $output",
                )
            }
            target.setExecutable(true)
            stampFile.writeText(expectedStamp)
            logger.lifecycle("supabase CLI $version is at ${target.absolutePath}")
        }
    }

// The declaration itself, checked against the task object and not against
// the text of this file: a gate that reads the file reads what somebody wrote,
// and a gate that reads the task reads what Gradle will act on.
val verifySupabaseCliDownload =
    tasks.register("verifySupabaseCliDownload") {
        group = "verification"
        description = "Checks that the Supabase CLI download task declares what it downloads."

        // Read at configuration time: the task object is not available to a
        // `doLast` under the configuration cache, and the values it carries
        // are data, so the check itself stays cache-safe.
        val declared = downloadSupabaseCli.get().inputs.properties
        val version = supabaseCliVersion
        val url = supabaseCliUrl
        val expectedSha256 = supabaseCliSha256

        doLast {
            val expected =
                mapOf(
                    "supabase.cli.version" to version,
                    "supabase.cli.url" to url,
                    "supabase.cli.sha256" to expectedSha256,
                )
            expected.forEach { (key, value) ->
                check(declared[key] == value) {
                    "the Supabase CLI download task does not declare '$key' as an input — a " +
                        "change of the version, of the address or of the checksum would leave " +
                        "the task up to date, and the build would keep using the binary the " +
                        "old values named."
                }
            }
        }
    }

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

    // The CLI and the migrations are inputs of the run, and Gradle cannot see
    // either of them: the CLI is a downloaded file and the migrations live
    // outside this module. Without the declarations the task would report
    // UP-TO-DATE after a migration changed, and the verdict would be a stale
    // one — a green gate describing a file it never re-read.
    dependsOn(downloadSupabaseCli)
    // The declaration of the download is part of what the suite proves: a
    // build that keeps using a binary the current checksum does not accept
    // runs a tool nobody pinned, and the suite would report on that tool.
    dependsOn(verifySupabaseCliDownload)
    inputs.file(supabaseCliBinary).withPropertyName("supabase.cli").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(rootProject.file("infra/supabase/migrations"))
        .withPropertyName("supabase.migrations")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    systemProperty("supabase.cli.path", supabaseCliBinary.get().asFile.absolutePath)
    systemProperty("supabase.cli.stamp", supabaseCliStamp.get().asFile.absolutePath)
    // The three values the artifact is pinned to, so the suite can check the
    // artifact against them instead of against a copy of them.
    systemProperty("supabase.cli.version", supabaseCliVersion)
    systemProperty("supabase.cli.url", supabaseCliUrl)
    systemProperty("supabase.cli.sha256", supabaseCliSha256)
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
