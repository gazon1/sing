import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Properties
import java.util.concurrent.TimeUnit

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

// ── The unpacking of the archive ───────────────────────────────────────
//
// The archive is unpacked by `tar`, and the unpack is a COMMAND: it runs as
// long as it likes, it writes on two streams, and it can leave a process behind
// that holds those streams open. The first version of this task read the
// streams to the end and waited for the process AFTERWARDS — an order with two
// ways to hang forever, and a wait that had no deadline to interrupt it.
//
// The unpack has a deadline of its own now, its output goes to a FILE (a file
// cannot block the writer, so the build never waits for a reader), and the
// process is KILLED when the deadline passes. A build that waits for a `tar`
// that will not finish says nothing about the artifact.
//
// The unpack happens in a staging directory, and only a VERIFIED binary moves
// into place: a failed unpack leaves no file behind that the next run could
// take for the artifact it asked for.
//
// The stamp is written LAST — after the unpack succeeded and after the binary
// it names has been verified — because the stamp is the record that says the
// artifact on the disk is the one this build asked for.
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

        // The two limits of the unpacking are read by the action of the task,
        // so they are copies of values and not the values themselves: a closure
        // that reads a value of the script captures the script, and the
        // configuration cache cannot serialise a script.
        val unpackTimeout: Duration = Duration.ofMinutes(5)
        val unpackKillGrace: Duration = Duration.ofSeconds(10)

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
            CliArchive.install(
                archive = archiveFile,
                target = target,
                stamp = stampFile,
                stampContent = expectedStamp,
                timeout = unpackTimeout,
                killGrace = unpackKillGrace,
            )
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

// ── The unpacking of the CLI archive ───────────────────────────────────────
//
// The object below is the whole of the unpacking: the command that does it,
// and the place the result ends up in. It lives here and not in a module of
// the product, because a build script cannot depend on the product's own
// modules for the sake of a build step — and the build script is where the
// unpacking happens.
object CliArchive {
    /**
     * Unpacks an archive into a directory, with a deadline and without a pipe.
     *
     * The command writes its output to a FILE. A file cannot block the process
     * that writes to it, so the build learns what happened by reading a file and
     * not by reading a stream that a process nobody waits for could hold open.
     * The wait has a deadline, and a command that does not end in time is killed
     * and waited for — briefly — before the failure is reported.
     *
     * The output of the command is returned, so that a failure can name what the
     * command said. A failure that says only "exit code 2" is a failure nobody
     * can act on.
     */
    fun unpack(
        archive: File,
        destination: File,
        timeout: Duration,
        killGrace: Duration,
        command: List<String> = listOf("tar"),
    ): String {
        val transcript = Files.createTempFile(destination.parentFile.toPath(), "unpack-", ".log").toFile()
        try {
            val process =
                ProcessBuilder(command + listOf("-xzf", archive.absolutePath, "-C", destination.absolutePath))
                    .redirectErrorStream(true)
                    .redirectOutput(transcript)
                    .start()
            val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            val output = runCatching { transcript.readText() }.getOrDefault("")
            if (!finished) {
                // The command is killed, not merely abandoned: a `tar` that is
                // still running when the build gives up on it is a `tar` that
                // writes into the build directory while the next build reads it.
                process.destroyForcibly()
                process.waitFor(killGrace.toMillis(), TimeUnit.MILLISECONDS)
                throw GradleException(
                    "unpacking $archive did not finish within ${timeout.toMillis()} ms — " +
                        "the command was killed:\n$output",
                )
            }
            val exit = process.exitValue()
            if (exit != 0) {
                throw GradleException("unpacking $archive failed with exit code $exit:\n$output")
            }
            return output
        } finally {
            runCatching { transcript.delete() }
        }
    }

    /**
     * Unpacks the CLI archive into the place the build expects it, and records
     * the artifact only when the result is the artifact.
     *
     * The unpack happens in a staging directory: the binary is moved into place
     * only after it has been found there and verified, so a failed unpack leaves
     * nothing behind that the next run could take for the artifact it asked for.
     * The stamp is written last, because the stamp is the record that says the
     * artifact on the disk is the one this build asked for.
     */
    fun install(
        archive: File,
        target: File,
        stamp: File,
        stampContent: String,
        timeout: Duration,
        killGrace: Duration,
        command: List<String> = listOf("tar"),
    ): String {
        val staging = Files.createTempDirectory(target.parentFile.toPath(), "unpack-").toFile()
        var thrown: Throwable? = null
        try {
            val output = unpack(archive, staging, timeout, killGrace, command)
            val unpacked = File(staging, target.name)
            if (!unpacked.isFile) {
                throw GradleException("the archive did not contain a `${target.name}` binary — $output")
            }
            unpacked.setExecutable(true)
            Files.move(unpacked.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            stamp.writeText(stampContent)
            return output
        } catch (failure: Throwable) {
            thrown = failure
            // The artifact that is on the disk cannot be trusted after a
            // failed install: it is either a leftover of an earlier run or a
            // piece of this one. Either way it is not the artifact the stamp
            // would name.
            runCatching { Files.deleteIfExists(target.toPath()) }.onFailure(failure::addSuppressed)
            throw failure
        } finally {
            val cleanup = runCatching { staging.deleteRecursively() }.exceptionOrNull()
            val pending = thrown
            when {
                pending != null && cleanup != null -> pending.addSuppressed(cleanup)
                pending == null && cleanup != null -> throw cleanup
            }
        }
    }
}

// ── The behaviour of the unpacking ─────────────────────────────────────────
//
// The unpacking is a command, and a command can hang, fail, and leave a file
// behind. All three are checked here, against commands that are controlled:
// the fixtures are shell scripts that do exactly what the check needs them to
// do, in a directory of their own, and they never touch the network.
//
// The check is a task of this build and not a test of the suite because the
// code it exercises lives in this build script: a test in the test JVM cannot
// call it, and a check that cannot call the code it checks checks nothing.
val verifySupabaseCliUnpacking =
    tasks.register("verifySupabaseCliUnpacking") {
        group = "verification"
        description =
            "Checks that the unpacking of the Supabase CLI archive is bounded and leaves no artifact behind."

        doLast {
            val workspace = Files.createTempDirectory("supabase-cli-unpacking-").toFile()
            var thrown: Throwable? = null
            try {
                val archive = File(workspace, "supabase_linux_amd64.tar.gz")
                archive.writeText("a fixture: the command under test never reads the archive\n")

                /** A command that does exactly what the check needs it to do. */
                fun fixture(
                    name: String,
                    body: String,
                ): File {
                    val pidFile = File(workspace, "$name.pid")
                    val file = File(workspace, name)
                    file.writeText(
                        """
                        #!/bin/sh
                        destination=""
                        while [ ${'$'}# -gt 0 ]; do
                          case "${'$'}1" in
                            -C) destination="${'$'}2"; shift 2 ;;
                            *) shift ;;
                          esac
                        done
                        echo ${'$'}${'$'} > '${pidFile.absolutePath}'
                        $body
                        """.trimIndent() + "\n",
                    )
                    check(file.setExecutable(true)) { "the fixture $name is not executable" }
                    return file
                }

                /** The PID the fixture wrote, if it wrote one. */
                fun pidOf(fixture: File): Long? =
                    runCatching { File(workspace, "${fixture.name}.pid").readText().trim().toLong() }.getOrNull()

                /** Whether the process with this number is still running. */
                fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

                /** The install of the archive, and the failure it produced. */
                fun install(
                    name: String,
                    command: File,
                    timeout: Duration = Duration.ofSeconds(2),
                ): Pair<Throwable?, Duration> {
                    val directory = File(workspace, "$name-install")
                    directory.mkdirs()
                    val target = File(directory, "supabase")
                    val stamp = File(workspace, "$name.stamp")
                    val started = System.nanoTime()
                    val failure =
                        runCatching {
                            CliArchive.install(
                                archive = archive,
                                target = target,
                                stamp = stamp,
                                stampContent = "$name\n",
                                timeout = timeout,
                                killGrace = Duration.ofSeconds(5),
                                command = listOf(command.absolutePath),
                            )
                        }.exceptionOrNull()
                    return failure to Duration.ofNanos(System.nanoTime() - started)
                }

                // 1. The command that does not finish. The install has to give
                //    up on it, and it has to give up on it QUICKLY: a build
                //    that waits for a `tar` that will not finish says nothing
                //    about the artifact.
                // The command that does not finish. `exec` replaces the shell
                // with the process that hangs, so the PID the fixture recorded
                // IS the process the deadline has to kill: a command that
                // hangs BEHIND a shell would leave the shell's child behind
                // when the shell is killed, and the check would be looking at
                // the wrong process.
                val hanging = fixture("hanging-tar", "exec tail -f /dev/null")
                val (hangingFailure, hangingElapsed) = install("hanging", hanging)
                check(hangingFailure != null) {
                    "the unpacking of a command that never finishes returned as if it had succeeded"
                }
                check(hangingElapsed < Duration.ofSeconds(8)) {
                    "the unpacking waited ${hangingElapsed.toMillis()} ms for a command that never " +
                        "finishes — the deadline does not bound the wait"
                }
                check(!File(workspace, "hanging-install/supabase").exists()) {
                    "the unpacking of a command that never finishes left the binary behind"
                }
                check(!File(workspace, "hanging.stamp").exists()) {
                    "the unpacking of a command that never finishes wrote the stamp"
                }
                val hangingPid = pidOf(hanging)
                check(hangingPid == null || !isAlive(hangingPid)) {
                    "the command the deadline passed on is still running — the deadline stopped the " +
                        "waiting, not the process"
                }

                // 2. The command that fails. The failure has to say what the
                //    command said: a failure that says only "exit code 2" is a
                //    failure nobody can act on.
                val failing = fixture("failing-tar", "echo 'tar: unexpected EOF in archive' >&2\nexit 2")
                val (failingFailure, _) = install("failing", failing)
                check(
                    failingFailure != null,
                ) { "the unpacking of a command that fails returned as if it had succeeded" }
                check(failingFailure!!.message.orEmpty().contains("unexpected EOF in archive")) {
                    "the failure does not say what the command said: ${failingFailure.message}"
                }
                check(!File(workspace, "failing-install/supabase").exists()) {
                    "the unpacking of a command that fails left the binary behind"
                }
                check(!File(workspace, "failing.stamp").exists()) {
                    "the unpacking of a command that fails wrote the stamp"
                }

                // 3. The command that leaves a PART of the binary behind and
                //    then fails. The piece it left is not the artifact: a
                //    later run that found it could take it for the artifact it
                //    asked for.
                val partial =
                    fixture(
                        "partial-tar",
                        "printf '#!/bin/sh\\n' > \"${'$'}destination/supabase\"\n" +
                            "chmod +x \"${'$'}destination/supabase\"\n" +
                            "echo 'tar: write error' >&2\nexit 2",
                    )
                val (partialFailure, _) = install("partial", partial)
                check(
                    partialFailure != null,
                ) { "the unpacking of a command that fails returned as if it had succeeded" }
                check(!File(workspace, "partial-install/supabase").exists()) {
                    "the unpacking of a command that fails left a PART of the binary behind — a later " +
                        "run could take it for the artifact it asked for"
                }
                check(!File(workspace, "partial.stamp").exists()) {
                    "the unpacking of a command that fails wrote the stamp"
                }

                // 4. The archive without the binary in it. The install has to
                //    refuse it, and it has to leave nothing behind.
                val empty = fixture("empty-tar", "exit 0")
                val (emptyFailure, _) = install("empty", empty)
                check(
                    emptyFailure != null,
                ) { "the unpacking of an archive without a binary returned as if it had succeeded" }
                check(emptyFailure!!.message.orEmpty().contains("did not contain")) {
                    "the failure does not say that the archive held no binary: ${emptyFailure.message}"
                }
                check(!File(workspace, "empty-install/supabase").exists()) {
                    "the unpacking of an archive without a binary left the binary behind"
                }
                check(!File(workspace, "empty.stamp").exists()) {
                    "the unpacking of an archive without a binary wrote the stamp"
                }

                // 5. The archive with the binary in it. The install has to put
                //    the binary where the build expects it, make it
                //    executable, and record it.
                val good =
                    fixture(
                        "good-tar",
                        "printf '#!/bin/sh\\necho supabase\\n' > \"${'$'}destination/supabase\"\n" +
                            "chmod +x \"${'$'}destination/supabase\"\nexit 0",
                    )
                val (goodFailure, _) = install("good", good)
                check(goodFailure == null) { "the unpacking of a good archive failed: $goodFailure" }
                val installed = File(workspace, "good-install/supabase")
                check(installed.isFile) { "the binary is not where the build expects it: ${installed.absolutePath}" }
                check(installed.canExecute()) { "the binary at ${installed.absolutePath} cannot be executed" }
                check(File(workspace, "good.stamp").readText() == "good\n") {
                    "the stamp does not record the artifact that was installed"
                }
            } catch (failure: Throwable) {
                thrown = failure
                throw failure
            } finally {
                val cleanup = runCatching { workspace.deleteRecursively() }.exceptionOrNull()
                val pending = thrown
                when {
                    pending != null && cleanup != null -> pending.addSuppressed(cleanup)
                    pending == null && cleanup != null -> throw cleanup
                }
            }
        }
    }

// The unpacking is part of what the suite needs to run, so the check of the
// unpacking runs with the suite: a check that only runs when somebody
// remembers it is a check that does not run.
tasks.withType<Test>().configureEach {
    dependsOn(verifySupabaseCliUnpacking)
}
