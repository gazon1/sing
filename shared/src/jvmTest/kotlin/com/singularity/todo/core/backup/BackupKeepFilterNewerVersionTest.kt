package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The filter lets the newer version of a row travel — and keeps the account's.
 *
 * ## What is at stake
 *
 * A restore is a chain: the base goes in first, and the changes behind it go
 * in after it. A change carries the rows that changed, as whole rows — so the
 * change behind a base that carried a task carries that task again, in the
 * version the change says.
 *
 * The filter used to drop the second version: the row the base wrote was
 * "written in this restore", and a row written in this restore does not
 * travel. So the base's version won, and the change was lost — the account
 * ended up with the state before the change, and the restore said it had
 * applied the whole chain.
 *
 * That is only wrong for a writer that cannot write the row again. A writer
 * that replaces the row it finds takes the second version, and the second
 * version is the one the change carries. The kinds whose writer replaces the
 * row it finds are in the table of `BackupRowWriter`.
 *
 * The other half is the account's own row: a row the account held at restore
 * start is left alone, and the change's version of it does not travel either.
 */
@Tag("fast")
class BackupKeepFilterNewerVersionTest {
    /**
     * The change behind the base carries the same rows again — and they travel.
     *
     * The account holds none of them, so the rows are the restore's to write,
     * and the chain is applied in order: the change's version is the one that
     * ends up in the database.
     */
    @Test
    fun `a row the base wrote travels again in the change`() {
        val payload = payloadWithOneRowOfEveryKind()
        val kept = BackupKeptRows()
        val account = anAccountThatHoldsNothing()

        // The base writes the rows.
        withoutExistingRows(payload, account, kept)
        // The change behind it carries the same rows again.
        val narrowed = withoutExistingRows(payload, account, kept)

        val dropped =
            BackupEntityKind.entries.filter { kind -> narrowed.rowsOf(kind).isEmpty() }

        assertTrue(
            dropped.isEmpty(),
            "a row the chain wrote may travel again — the change's version of it is " +
                "the one the chain ends with; these kinds lost it: " +
                dropped.joinToString { it.name },
        )
    }

    /**
     * A row the account holds does not travel again.
     *
     * The account's row is the account's: the restore was asked to leave it
     * alone, and the change's version of it is not the archive's to put there.
     */
    @Test
    fun `a row the account holds does not travel in the change`() {
        val payload = payloadWithOneRowOfEveryKind()
        val kept = BackupKeptRows()
        val account = accountHoldingEveryRow(payload)

        withoutExistingRows(payload, account, kept)
        val narrowed = withoutExistingRows(payload, account, kept)

        val travelled =
            BackupEntityKind.entries.filter { kind -> narrowed.rowsOf(kind).isNotEmpty() }

        assertTrue(
            travelled.isEmpty(),
            "a row the account holds stays the account's — these kinds travelled anyway: " +
                travelled.joinToString { it.name },
        )
    }
}

/** The account that holds nothing at all. */
private fun anAccountThatHoldsNothing(): BackupExistingRows =
    BackupExistingRows(
        ids = emptyMap(),
        taskSeries = emptyMap(),
        chatPlaces = emptySet(),
    )
