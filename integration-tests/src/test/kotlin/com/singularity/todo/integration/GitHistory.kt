package com.singularity.todo.integration

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The repository's own history, read from the working copy.
 *
 * A file that was broken once is a fact about the HISTORY, not a fact about
 * the current tree: the version that failed is the version the repository
 * HAD, and the only place that version still exists is the history. So the
 * suite reads it there — with `git show`, the tool that owns the history —
 * instead of writing a copy of it by hand. A copy written by hand is a file
 * somebody believed the repository used to have, and a belief that drifts
 * from the history is a test that proves the wrong thing.
 *
 * The read is bounded: a history that cannot be read in a minute is a
 * history that is not there, and the read says so instead of waiting for a
 * verdict nobody is waiting for any more.
 */
internal object GitHistory {
    /**
     * The content of a file as it was at a commit.
     *
     * The commit is a full hash and the path is the path of the file in the
     * repository — `git show <commit>:<path>` names the blob of that tree,
     * which is the file as it was, byte for byte.
     *
     * A commit that is not in the checkout is an error and not an empty
     * file: a shallow checkout does not have the past, and a suite that
     * read an empty file would compare nothing and prove nothing.
     */
    fun contentAt(
        commit: String,
        path: String,
        repository: Path,
    ): String {
        val process =
            ProcessBuilder("git", "show", "$commit:$path")
                .directory(repository.toFile())
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        val finished =
            try {
                process.waitFor(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (stopped: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException(
                    "the read of $path at $commit was interrupted — the history of the " +
                        "repository is not something a cancelled test may decide about",
                    stopped,
                )
            }
        if (!finished) {
            process.destroyForcibly()
            error(
                "the read of $path at $commit did not finish within $READ_TIMEOUT_SECONDS s — " +
                    "the history of the repository is not answering",
            )
        }
        val exitCode = process.exitValue()
        if (exitCode != 0) {
            error(
                "the repository has no file $path at $commit — `git show` said:\n$output",
            )
        }
        return output
    }

    /** How long the read of the history is given. */
    private const val READ_TIMEOUT_SECONDS = 60L
}
