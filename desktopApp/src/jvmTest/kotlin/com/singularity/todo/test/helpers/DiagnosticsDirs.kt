package com.singularity.todo.test.helpers

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

/**
 * The owner of one invocation's directories under `build/diagnostics/`.
 *
 * ```
 * build/diagnostics/
 *   <TestClassSimpleName>/
 *     <invocationId>/        # one per harness invocation — one test method
 *       attempt-1/          # the failure bundle of the first attempt
 *       attempt-2/          # the retry
 *     baseline/              # the last known good screen — class-scoped
 * ```
 *
 * The attempt directory used to be keyed by the class and the attempt number
 * alone, so two methods of one class shared `attempt-1/` — and the bundle
 * *deleted* that directory before it wrote its own artifacts, so the second
 * method destroyed the first method's diagnostics. The invocation id is what
 * separates them: it is drawn once per harness invocation, so the retries of
 * one invocation share a directory and the next invocation never does.
 *
 * Nothing here deletes anything. The path of an attempt belongs to that
 * attempt alone, so there is nothing of another attempt to clean up.
 */
class DiagnosticsDirs(
    /** The simple name of the test class — the directory under `build/diagnostics/`. */
    val testClassSimpleName: String,
    /** A fresh id per invocation; the retries of one invocation share it. */
    val invocationId: String = UUID.randomUUID().toString(),
    /** The root of the diagnostics tree. */
    val root: File = File("build/diagnostics"),
    /**
     * The writing of the owner marker.
     *
     * The seam exists for the interrupt: the marker is written through a file
     * channel, and a channel opened on an interrupted thread reports the
     * interrupt instead of doing the work — but not every JVM raises it, so
     * the path has to be testable without one.
     */
    internal val writeOwnerMarker: (Path) -> Unit = { path -> Files.writeString(path, invocationId) },
    /**
     * The reading of the owner marker.
     *
     * The seam exists for the interrupt: the marker is read through a file
     * channel, and a channel on an interrupted thread reports the interrupt
     * instead of the answer — but not every JVM raises it, so the path has to
     * be testable without one.
     */
    internal val readOwnerMarker: (Path) -> String = { path -> Files.readString(path) },
) {
    /** The directory of the test class — the parent of the invocation directories. */
    val classDir: File = root.resolve(testClassSimpleName)

    /**
     * The directory of [attempt] of this invocation.
     *
     * The path is unique to this (invocation, attempt) pair, so the only
     * directory that can ever be here is this attempt's own. It is *not*
     * created here: [prepareAttemptDir] creates it, inside the guarded
     * collection of the bundle, so a filesystem error there is reported
     * instead of replacing the failure the bundle exists to explain.
     */
    fun attemptDir(attempt: Int): File = classDir.resolve(invocationId).resolve("attempt-$attempt")

    /** The class-scoped baseline — the last known good screen of this class. */
    val baselineDir: File get() = classDir.resolve("baseline")

    /**
     * Prepares the directory of [attempt] for exclusive use.
     *
     * The directory belongs to one attempt, and the preparation says so:
     *
     * - the **first** creation is atomic — [Files.createDirectory] either
     *   creates the directory or fails, so two owners cannot both believe
     *   they made it;
     * - a **repeat** access by this invocation finds its own owner marker and
     *   is accepted: the post-body diagnostics and the bundle write into the
     *   same directory, and the second one must not be a surprise for the
     *   first;
     * - a directory that exists and is **not** this invocation's is refused:
     *   somebody else's artifacts are not this attempt's to write into, and
     *   nothing here deletes what is found.
     *
     * The claim itself is not optional: without the marker the directory
     * cannot be told apart from a foreign one later, so a marker that could
     * not be written means the directory was not prepared — the failure is
     * reported, not swallowed.
     *
     * An **interrupt** keeps its type on the way out: the marker is read
     * through a file channel, and a channel on an interrupted thread reports
     * the interrupt instead of the answer. Wrapped in a plain `IOException`,
     * it would be an ordinary filesystem error to the caller — and the
     * interrupt flag would stay set.
     *
     * @throws IOException when the directory cannot be created, or when it
     *   exists and belongs to another invocation, or when the owner marker
     *   cannot be written.
     */
    fun prepareAttemptDir(attempt: Int): File {
        val dir = attemptDir(attempt)
        val path = dir.toPath()
        // The parents are shared — the class directory and the invocation
        // directory — so only the attempt directory itself is exclusive.
        Files.createDirectories(path.parent)
        try {
            Files.createDirectory(path)
        } catch (e: FileAlreadyExistsException) {
            val owner = readOwner(path)
            if (owner != invocationId) {
                throw IOException(
                    "the attempt directory $dir belongs to another invocation " +
                        "(owner: ${owner ?: "unknown"})",
                    e,
                )
            }
            return dir
        }
        // The first creation: the directory is claimed for this invocation.
        //
        // The claim is what makes the directory ours, so a claim that failed
        // is a failed preparation: the directory stays empty and unclaimed,
        // and the next access of it is refused as a foreign one.
        claimOwner(path, dir)
        return dir
    }

    /**
     * Writes the owner marker into the attempt directory [path].
     *
     * The marker is what makes the directory ours, so a marker that could not
     * be written means the directory was not prepared: the failure is
     * reported, not swallowed.
     *
     * An **interrupt** keeps its type: the caller classifies the failure of
     * the preparation, and an interrupt wrapped in a plain `IOException` would
     * be an ordinary filesystem error to the caller — and the interrupt flag
     * would stay set.
     */
    private fun claimOwner(
        path: Path,
        dir: File,
    ) {
        try {
            writeOwnerMarker(path.resolve(OWNER_MARKER))
        } catch (e: IOException) {
            if (FailureClassification.isInterrupt(e)) {
                throw e
            }
            throw IOException(
                "the attempt directory $dir could not be claimed: the owner marker could not be written",
                e,
            )
        }
    }

    /**
     * The owner recorded in the directory, or null when it records none.
     *
     * Only an **absent** marker is an answer: the directory records no owner,
     * and that is what a directory of another invocation looks like. Every
     * other failure keeps its type — an interrupt that arrived while the
     * marker was read is an interrupt of the thread, and a plain null would
     * turn it into "a directory of somebody else"; an ordinary read error
     * would hide a directory that cannot be read at all.
     */
    private fun readOwner(path: Path): String? =
        try {
            readOwnerMarker(path.resolve(OWNER_MARKER))
        } catch (_: NoSuchFileException) {
            null
        }

    private companion object {
        /**
         * The file that records who owns an attempt directory.
         *
         * The name starts with a dot so that it stays out of the way of the
         * artifacts a human reads in the bundle directory.
         */
        const val OWNER_MARKER = ".attempt-owner"
    }
}
