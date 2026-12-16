package com.singularity.todo.feature.backup

/**
 * The two ways a restore can treat the rows the account already holds.
 *
 * The choice belongs to the person, and it is asked for in words: an archive
 * restored over an account that was edited since replaces the account's rows,
 * and a person who wants to keep their own rows has to be able to say so.
 *
 * The mode is a pair of answers to two questions - who wins a row both hold,
 * and what happens to a row only one of them holds - and the second question
 * is not a separate choice: a restore that keeps what is there cannot honour
 * a change that says a row is gone, because that row is one of the rows it
 * was asked to leave alone.
 *
 * @property keepExistingRows what the restore tells the importer: false lets
 *   the archive win and applies the removals, true writes only the rows the
 *   account does not have and removes nothing.
 */
enum class RestoreMode(val keepExistingRows: Boolean) {
    /** The archive wins: its rows replace the account's, and its removals are applied. */
    ARCHIVE_WINS(keepExistingRows = false),

    /** The account wins: its rows stay, the archive's missing ones are added, nothing is removed. */
    KEEP_EXISTING(keepExistingRows = true),
    ;

    companion object {
        /** The mode a restore runs in when nobody chose: the archive wins. */
        val DEFAULT = ARCHIVE_WINS

        /** The mode that matches what the importer was told to do. */
        fun of(keepExistingRows: Boolean): RestoreMode = if (keepExistingRows) KEEP_EXISTING else ARCHIVE_WINS
    }
}
