package com.singularity.todo.integration

import com.singularity.todo.core.process.StandardProcessRunner
import java.nio.file.Path
import java.time.Duration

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
        timeout: Duration = Duration.ofSeconds(READ_TIMEOUT_SECONDS),
        git: String = "git",
    ): String {
        val result = StandardProcessRunner().run(listOf(git, "show", "$commit:$path"), timeout, repository)
        check(result.exitCode == 0) {
            "the repository has no file $path at $commit — `git show` exited with ${result.exitCode}:\n${result.stderr}"
        }
        return result.stdout
    }

    /** How long the read of the history is given. */
    private const val READ_TIMEOUT_SECONDS = 60L
}
