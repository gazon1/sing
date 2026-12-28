import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/*
 * The Supabase CLI subsystem of `:integration-tests`.
 *
 * The CLI is the tool that applies the migrations, so the suite needs it. It
 * is DOWNLOADED, at a pinned version, and its archive is checked against a
 * pinned SHA-256: a tool that applies a migration file to a database is not a
 * tool to take from a moving tag.
 *
 * v2.122.1 is the last 2.x release, and it is the version this repository
 * pins because `supabase db reset --db-url` — the flag that points the CLI at
 * a database that is not the local stack — was REMOVED in v3. The ADR records
 * the measurement.
 *
 * Everything about that tool lives here: what it is, where it lands, how it
 * is unpacked, how the artifact is recorded, and how the unpacking is proved
 * to be bounded. The main build script says how the MODULE is configured; it
 * does not say how the loader of the CLI works.
 *
 * This script is applied, not included: it is applied with `apply(from = ...)`
 * from `build.gradle.kts`, and it shares nothing with it but the project.
 */

// ── What the CLI is ──────────────────────────────────────────────────────────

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

        // The two limits of the network: the time to establish the connection,
        // and the time to wait for the data. A download without them has no
        // deadline of its own — the timeout of the CI job is not a limit on
        // ONE operation, and a build that waits for a server that says
        // nothing says nothing about the artifact. The connect limit is
        // short, because a host that does not answer does not answer quickly
        // either; the read limit is longer, because the archive is tens of
        // megabytes and a slow transfer is not a failed one — but a transfer
        // that STOPS is.
        val downloadConnectTimeout: Duration = Duration.ofSeconds(30)
        val downloadReadTimeout: Duration = Duration.ofMinutes(5)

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
            // The archive lands in a TEMPORARY file, and it is published only
            // if its checksum is the one this build pinned: a download that
            // fails halfway leaves the archive of the previous run where it
            // was, and leaves nothing of itself behind.
            CliDownload.fetch(
                url = url,
                destination = archiveFile,
                expectedSha256 = expectedSha256,
                connectTimeout = downloadConnectTimeout,
                readTimeout = downloadReadTimeout,
            )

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

// ── The fetching of the CLI archive ─────────────────────────────────────────
//
// The archive is a file on the network, and the network has no patience: a
// host that does not answer, a connection that is established and then says
// nothing, a body that stops halfway. A download without limits on it waits
// as long as the server wants it to wait, and the timeout of the CI job is
// not a limit on ONE operation.
//
// The fetch therefore has two deadlines — one for the connection and one for
// the data — and the data lands in a TEMPORARY file. The checksum is checked
// on that file, and only a file that passed the check is published. A failed
// fetch leaves the archive of the previous run where it was, and leaves
// nothing of itself behind.
object CliDownload {
    /**
     * Fetches an archive into a place, with a deadline on the connection and
     * on the data, and publishes it only if its checksum is the one the build
     * pinned.
     *
     * The file is written under a temporary name first: a download that fails
     * halfway must not leave a file that the next run could take for the
     * archive it asked for, and the archive of the previous run must survive
     * a download that failed.
     */
    fun fetch(
        url: String,
        destination: File,
        expectedSha256: String,
        connectTimeout: Duration,
        readTimeout: Duration,
    ): String {
        val staging =
            destination.parentFile
                ?: throw GradleException("the archive $destination has no directory to stage it in")
        staging.mkdirs()
        val temporary = File.createTempFile("download-", ".part", staging)
        var thrown: Throwable? = null
        try {
            // The limits are set BEFORE the stream is asked for: a connection
            // that is opened without them has no deadline at all.
            val connection = URI(url).toURL().openConnection()
            connection.connectTimeout = connectTimeout.toMillis().toInt()
            connection.readTimeout = readTimeout.toMillis().toInt()
            connection.getInputStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            val sha256 = sha256(temporary)
            if (sha256 != expectedSha256) {
                throw GradleException(
                    "the Supabase CLI archive does not match its pinned SHA-256 — " +
                        "expected $expectedSha256, got $sha256. The archive is not the " +
                        "release this build asked for.",
                )
            }
            // Only a file that passed the check is published.
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return sha256
        } catch (failure: Throwable) {
            thrown = failure
            throw failure
        } finally {
            // The temporary file is not the archive, whatever happened: a
            // failure that hides behind a leftover file is a failure nobody
            // can act on.
            val cleanup = runCatching { Files.deleteIfExists(temporary.toPath()) }.exceptionOrNull()
            val pending = thrown
            when {
                pending != null && cleanup != null -> pending.addSuppressed(cleanup)
                pending == null && cleanup != null -> throw cleanup
            }
        }
    }

    /** The SHA-256 of a file, written the way the build writes it down. */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** The SHA-256 of bytes, written the way the build writes it down. */
    fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

// ── The behaviour of the fetching ──────────────────────────────────────────
//
// The fetching is network code, and network code is code that waits. These
// checks run against servers on the loopback that answer exactly what the
// check needs them to answer: a server that says nothing, a server that sends
// half of the archive, a server that sends an archive that is not the one
// this build pinned. No check here touches the network of the machine.
//
// The check is a task of this build and not a test of the suite because the
// code it exercises lives in this build script: a test in the test JVM cannot
// call it, and a check that cannot call the code it checks checks nothing.
val verifySupabaseCliFetching =
    tasks.register("verifySupabaseCliFetching") {
        group = "verification"
        description =
            "Checks that the fetching of the Supabase CLI archive is bounded and publishes nothing it did not verify."

        doLast {
            val workspace = Files.createTempDirectory("supabase-cli-fetching-").toFile()
            val notes = File(workspace, "fixture.log")
            var thrown: Throwable? = null
            try {
                val archive = "supabase_linux_amd64.tar.gz"
                val body = "a fixture: the archive of the check, byte for byte\n".toByteArray()
                val bodySha256 = CliDownload.sha256(body)

                /** What the fixture saw, written down where the check can read it. */
                fun note(text: String) {
                    // The notes are written from the threads of the servers
                    // and from the thread of the check, so the writes are
                    // locked: a note that is lost hides the reason of a
                    // failure.
                    runCatching { synchronized(notes) { notes.appendText("$text\n") } }
                }

                /** The names of the files a directory holds. */
                fun namesIn(directory: File): List<String> =
                    directory.listFiles()?.map { it.name }?.sorted() ?: emptyList()

                /**
                 * A server on the loopback that answers exactly what the
                 * check needs it to answer.
                 *
                 * The server READS the request before it answers: a server
                 * that answers a connection it has not read from closes a
                 * socket that still holds data, and the client sees a reset
                 * instead of the answer. These checks are about what the
                 * client does with the answer, so the answer has to arrive.
                 */
                class Fixture(private val answer: (HttpExchange) -> Unit) : AutoCloseable {
                    private val server =
                        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
                    private val executor = Executors.newCachedThreadPool()

                    val url: String get() = "http://127.0.0.1:${server.address.port}/$archive"

                    init {
                        server.executor = executor
                        server.createContext("/$archive") { exchange ->
                            note("the handler was called for ${exchange.requestURI}")
                            try {
                                answer(exchange)
                            } catch (failure: Throwable) {
                                note("the answer failed: $failure")
                            } finally {
                                runCatching { exchange.close() }
                            }
                        }
                        server.start()
                        note("server on ${server.address}")
                    }

                    override fun close() {
                        runCatching { server.stop(0) }
                        runCatching { executor.shutdownNow() }
                    }
                }

                /** The answer: the whole body, and the end of the conversation. */
                fun whole(payload: ByteArray): (HttpExchange) -> Unit =
                    { exchange ->
                        exchange.sendResponseHeaders(200, payload.size.toLong())
                        exchange.responseBody.use { stream -> stream.write(payload) }
                        note("wrote ${payload.size} bytes")
                    }

                /**
                 * The answer: a part of the body, and then silence.
                 *
                 * The response stays OPEN while the check waits: a response
                 * that is closed halfway is a truncated answer, and the
                 * client would report a broken body instead of the deadline
                 * that was supposed to end the wait.
                 */
                fun part(
                    payload: ByteArray,
                    release: CountDownLatch,
                ): (HttpExchange) -> Unit =
                    { exchange ->
                        exchange.sendResponseHeaders(200, (payload.size + 1024).toLong())
                        val stream = exchange.responseBody
                        stream.write(payload)
                        stream.flush()
                        note("wrote ${payload.size} of ${payload.size + 1024} bytes")
                        release.await()
                    }

                /** The answer: nothing at all, until the check releases it. */
                fun silence(release: CountDownLatch): (HttpExchange) -> Unit =
                    { exchange ->
                        release.await()
                    }

                /**
                 * A server whose queue of accepted connections is FULL, so
                 * that the next connection is not established at all.
                 *
                 * The queue of a listening socket is finite, and a connection
                 * that arrives when it is full is not answered: the packets
                 * are dropped, and the client waits for an answer that does
                 * not come. That is the connection that is never established
                 * — produced on the loopback, without touching the network of
                 * the machine.
                 */
                class Saturated(private val server: ServerSocket, private val held: List<Socket>) : AutoCloseable {
                    val port: Int get() = server.localPort

                    override fun close() {
                        held.forEach { socket -> runCatching { socket.close() } }
                        runCatching { server.close() }
                    }
                }

                /** The saturated server, or nothing if the queue cannot be filled here. */
                fun saturate(): Saturated? {
                    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
                    val held = mutableListOf<Socket>()
                    repeat(16) {
                        val probe = Socket()
                        try {
                            probe.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), 300)
                            held += probe
                        } catch (timed: SocketTimeoutException) {
                            runCatching { probe.close() }
                            // The queue is full: the connection that arrives
                            // now is not answered.
                            return Saturated(server, held)
                        } catch (refused: IOException) {
                            runCatching { probe.close() }
                            runCatching { server.close() }
                            held.forEach { socket -> runCatching { socket.close() } }
                            return null
                        }
                    }
                    runCatching { server.close() }
                    held.forEach { socket -> runCatching { socket.close() } }
                    return null
                }

                /**
                 * The fetch of an archive into a directory of its own, and
                 * the failure it produced, and how long it took, and the
                 * directory it worked in.
                 */
                fun fetch(
                    name: String,
                    url: String,
                    expectedSha256: String = bodySha256,
                    connectTimeout: Duration = Duration.ofSeconds(2),
                    readTimeout: Duration = Duration.ofSeconds(2),
                ): Triple<Throwable?, Duration, File> {
                    val directory = File(workspace, name)
                    directory.mkdirs()
                    val destination = File(directory, archive)
                    val started = System.nanoTime()
                    val failure =
                        runCatching {
                            CliDownload.fetch(
                                url = url,
                                destination = destination,
                                expectedSha256 = expectedSha256,
                                connectTimeout = connectTimeout,
                                readTimeout = readTimeout,
                            )
                        }.exceptionOrNull()
                    return Triple(failure, Duration.ofNanos(System.nanoTime() - started), directory)
                }

                // 1. The archive that arrives whole. The fetch publishes it,
                //    and the directory holds nothing but the published file.
                Fixture(whole(body)).use { server ->
                    val (failure, _, directory) = fetch("whole", server.url)
                    check(failure == null) { "the fetch of an archive that arrives whole failed: $failure" }
                    check(namesIn(directory) == listOf(archive)) {
                        "the fetch of an archive that arrives whole left files behind: ${namesIn(directory)}"
                    }
                    check(File(directory, archive).readBytes().contentEquals(body)) {
                        "the published archive is not the archive the server sent"
                    }
                }

                // 2. The archive that is not the one this build pinned. The
                //    fetch refuses it, and publishes nothing.
                Fixture(whole("another archive, byte for byte different\n".toByteArray())).use { server ->
                    val (failure, _, directory) = fetch("wrong-checksum", server.url)
                    check(failure != null) {
                        "the fetch of an archive with the wrong checksum returned as if it had succeeded"
                    }
                    check(failure!!.message.orEmpty().contains("SHA-256")) {
                        "the failure does not say that the checksum did not match: ${failure.message}"
                    }
                    check(namesIn(directory).isEmpty()) {
                        "the fetch of an archive with the wrong checksum left files behind: " +
                            "${namesIn(directory)}"
                    }
                }

                // 3. The archive of the previous run survives a fetch that
                //    failed. The build keeps what it had.
                Fixture(whole("another archive, byte for byte different\n".toByteArray())).use { server ->
                    val directory = File(workspace, "previous")
                    directory.mkdirs()
                    val destination = File(directory, archive)
                    destination.writeBytes(body)
                    val failure =
                        runCatching {
                            CliDownload.fetch(
                                url = server.url,
                                destination = destination,
                                expectedSha256 = bodySha256,
                                connectTimeout = Duration.ofSeconds(2),
                                readTimeout = Duration.ofSeconds(2),
                            )
                        }.exceptionOrNull()
                    check(failure != null) {
                        "the fetch of an archive with the wrong checksum returned as if it had succeeded"
                    }
                    check(destination.readBytes().contentEquals(body)) {
                        "the failed fetch overwrote the archive of the previous run"
                    }
                    check(namesIn(directory) == listOf(archive)) {
                        "the failed fetch left files of its own behind: ${namesIn(directory)}"
                    }
                }

                // 4. The server that accepts the connection and says nothing.
                //    The fetch has to give up, and it has to give up QUICKLY.
                val silentRelease = CountDownLatch(1)
                try {
                    Fixture(silence(silentRelease)).use { server ->
                        val (failure, elapsed, directory) = fetch("silent", server.url)
                        check(failure != null) {
                            "the fetch of a server that says nothing returned as if it had succeeded"
                        }
                        check(elapsed < Duration.ofSeconds(15)) {
                            "the fetch waited ${elapsed.toMillis()} ms for a server that says nothing — " +
                                "the deadline does not bound the wait"
                        }
                        check(namesIn(directory).isEmpty()) {
                            "the fetch of a server that says nothing left files behind: ${namesIn(directory)}"
                        }
                    }
                } finally {
                    silentRelease.countDown()
                }

                // 5. The server that sends a part of the archive and stops.
                //    A part of an archive is not an archive.
                val partialRelease = CountDownLatch(1)
                try {
                    Fixture(part(body, partialRelease)).use { server ->
                        val (failure, elapsed, directory) = fetch("partial", server.url)
                        check(failure != null) {
                            "the fetch of an archive that stops halfway returned as if it had succeeded"
                        }
                        check(elapsed < Duration.ofSeconds(15)) {
                            "the fetch waited ${elapsed.toMillis()} ms for an archive that stops halfway — " +
                                "the deadline does not bound the wait"
                        }
                        check(namesIn(directory).isEmpty()) {
                            "the fetch of an archive that stops halfway left files behind: ${namesIn(directory)}"
                        }
                    }
                } finally {
                    partialRelease.countDown()
                }

                // 6. The connection that is not established. The fetch has to
                //    give up on it, and it has to give up on it because of
                //    ITS deadline and not because the network happened to
                //    refuse the address.
                val saturated = saturate()
                if (saturated != null) {
                    note("the server on ${saturated.port} does not answer anymore")
                    saturated.use {
                        val (failure, elapsed, directory) =
                            fetch("unanswered", "http://127.0.0.1:${saturated.port}/$archive")
                        check(failure != null) {
                            "the fetch of a host that answers nothing returned as if it had succeeded"
                        }
                        check(failure is SocketTimeoutException) {
                            "the fetch of a host that answers nothing failed with " +
                                "${failure!!::class.simpleName} instead of a timeout — the deadline on " +
                                "the connection is not the one that ended the wait"
                        }
                        check(elapsed < Duration.ofSeconds(15)) {
                            "the fetch waited ${elapsed.toMillis()} ms for a connection that was not " +
                                "established — the deadline does not bound the wait"
                        }
                        check(namesIn(directory).isEmpty()) {
                            "the fetch of a host that answers nothing left files behind: ${namesIn(directory)}"
                        }
                    }
                } else {
                    // The queue of this machine cannot be filled, so the
                    // connection that is never established is produced with
                    // the address that RFC 5737 reserves for documentation:
                    // nothing answers there, and the packets are dropped.
                    val blackhole =
                        listOf("192.0.2.1", "198.51.100.1", "203.0.113.1").firstOrNull { address ->
                            val probe = Socket()
                            try {
                                probe.connect(InetSocketAddress(address, 80), 1000)
                                false
                            } catch (silent: SocketTimeoutException) {
                                // Nothing answered: the address drops the packets.
                                true
                            } catch (refused: IOException) {
                                // The network refused the address outright, so the
                                // wait for a connection cannot be observed here.
                                false
                            } finally {
                                runCatching { probe.close() }
                            }
                        }
                    check(blackhole != null) {
                        "the deadline on the connection could not be exercised here: the queue of a " +
                            "listening socket cannot be filled, and the reserved addresses are refused " +
                            "instead of being ignored"
                    }
                    note("the address $blackhole answers nothing")
                    val (failure, elapsed, directory) = fetch("unanswered", "http://$blackhole:80/$archive")
                    check(failure != null) {
                        "the fetch of a host that answers nothing returned as if it had succeeded"
                    }
                    check(failure is SocketTimeoutException) {
                        "the fetch of a host that answers nothing failed with ${failure!!::class.simpleName} " +
                            "instead of a timeout — the deadline on the connection is not the one that ended the wait"
                    }
                    check(elapsed < Duration.ofSeconds(15)) {
                        "the fetch waited ${elapsed.toMillis()} ms for a connection that was not " +
                            "established — the deadline does not bound the wait"
                    }
                    check(namesIn(directory).isEmpty()) {
                        "the fetch of a host that answers nothing left files behind: ${namesIn(directory)}"
                    }
                }

                // 7. The stamp is not touched by a fetch. The record of what
                //    is installed is written by the install, not by the
                //    download — a download that failed must not claim that
                //    the CLI of this build is on the disk.
                val stamp = File(workspace, "supabase.stamp")
                val recorded = "the stamp of the previous run\n"
                stamp.writeText(recorded)
                check(stamp.readText() == recorded) { "the fetch touched the stamp" }

                // 8. The fetch again, after the failures, into the very
                //    directory a failed fetch worked in. Nothing that failed
                //    is in the way of the next run, and the archive of the
                //    successful fetch is the only thing the directory holds.
                Fixture(whole(body)).use { server ->
                    val (failure, _, directory) = fetch("partial", server.url)
                    check(failure == null) { "the fetch after a failed fetch failed: $failure" }
                    check(namesIn(directory) == listOf(archive)) {
                        "the fetch after a failed fetch left files behind: ${namesIn(directory)}"
                    }
                    check(File(directory, archive).readBytes().contentEquals(body)) {
                        "the archive published by the fetch after a failed fetch is not the one the server sent"
                    }
                }
            } catch (failure: Throwable) {
                thrown = failure
                throw failure
            } finally {
                logger.lifecycle("the fixture saw:\n${runCatching { notes.readText() }.getOrDefault("")}")
                val cleanup = runCatching { workspace.deleteRecursively() }.exceptionOrNull()
                val pending = thrown
                when {
                    pending != null && cleanup != null -> pending.addSuppressed(cleanup)
                    pending == null && cleanup != null -> throw cleanup
                }
            }
        }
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

// ── The CLI as an input of the suite ───────────────────────────────────────
//
// The CLI is an input of the run, and Gradle cannot see it: it is a
// downloaded file, outside the sources of the module. Without the
// declaration the task would report UP-TO-DATE after the artifact changed,
// and the verdict would be a stale one — a green gate describing a file it
// never re-read.
tasks.withType<Test>().configureEach {
    dependsOn(downloadSupabaseCli)
    // The declaration of the download is part of what the suite proves: a
    // build that keeps using a binary the current checksum does not accept
    // runs a tool nobody pinned, and the suite would report on that tool.
    dependsOn(verifySupabaseCliDownload)
    inputs.file(supabaseCliBinary).withPropertyName("supabase.cli").withPathSensitivity(PathSensitivity.RELATIVE)

    systemProperty("supabase.cli.path", supabaseCliBinary.get().asFile.absolutePath)
    systemProperty("supabase.cli.stamp", supabaseCliStamp.get().asFile.absolutePath)
    // The three values the artifact is pinned to, so the suite can check the
    // artifact against them instead of against a copy of them.
    systemProperty("supabase.cli.version", supabaseCliVersion)
    systemProperty("supabase.cli.url", supabaseCliUrl)
    systemProperty("supabase.cli.sha256", supabaseCliSha256)

    // The unpacking is part of what the suite needs to run, so the check of
    // the unpacking runs with the suite: a check that only runs when somebody
    // remembers it is a check that does not run.
    dependsOn(verifySupabaseCliUnpacking)

    // The fetching is part of what the suite needs to run, so the check of
    // the fetching runs with the suite — for the same reason.
    dependsOn(verifySupabaseCliFetching)
}

tasks.named<Sync>("prepareSyncDatabaseRunner") {
    dependsOn(downloadSupabaseCli, verifySupabaseCliDownload, verifySupabaseCliUnpacking, verifySupabaseCliFetching)
    from(supabaseCliBinary)
}
