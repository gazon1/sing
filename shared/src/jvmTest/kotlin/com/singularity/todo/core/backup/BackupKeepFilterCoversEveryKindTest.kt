package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The keep filter covers every kind of row the payload carries.
 *
 * ## What is at stake
 *
 * A restore that keeps the rows the account already holds must keep them for
 * **every** kind. The filter used to name the kinds one by one, and a kind that
 * was not on the list was not filtered: the row of that kind travelled and was
 * written over the account's row — the row was taken away, not kept, and the
 * report said the restore had written it.
 *
 * So the filter is checked against the kinds themselves: a payload carries one
 * row of every kind, the account holds every one of them, and the filter must
 * leave nothing travelling and count every kind as kept. A kind added later
 * and not filtered is a row that travels — and this test is what says so.
 */
@Tag("fast")
class BackupKeepFilterCoversEveryKindTest {
    /**
     * The fixture carries a row of every kind.
     *
     * Without this the two tests below would pass for a kind the payload does
     * not carry: a kind with no row has no row to travel, and nothing to keep.
     * The fixture is therefore checked first — it is the premise the other two
     * tests stand on.
     */
    @Test
    fun theFixtureCarriesARowOfEveryKind() {
        val payload = payloadWithOneRowOfEveryKind()

        val missing =
            BackupEntityKind.entries.filter { kind -> payload.rowsOf(kind).isEmpty() }

        assertTrue(
            missing.isEmpty(),
            "the fixture must carry a row of every kind; these carry none: " +
                missing.joinToString { it.name },
        )
    }

    /**
     * A row of a kind the account holds does not travel.
     */
    @Test
    fun aRowOfEveryKindTheAccountHoldsIsLeftAlone() {
        val payload = payloadWithOneRowOfEveryKind()
        val kept = BackupKeptRows()

        val narrowed = withoutExistingRows(payload, accountHoldingEveryRow(payload), kept)

        val problems =
            BackupEntityKind.entries.mapNotNull { kind ->
                val left = narrowed.rowsOf(kind)
                if (left.isEmpty()) null else "${kind.name} still travels ${left.size} row(s) the account holds"
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString(separator = "\n"),
        )
    }

    /**
     * Every kind is counted as kept.
     *
     * The counts are what the report shows, and a kind that is kept but not
     * counted is a kind the person is not told about: the report says the
     * restore wrote the rows, and the account's rows are gone.
     */
    @Test
    fun everyKindIsCountedAsKept() {
        val payload = payloadWithOneRowOfEveryKind()
        val kept = BackupKeptRows()

        withoutExistingRows(payload, accountHoldingEveryRow(payload), kept)

        assertEquals(
            BackupEntityKind.entries.size,
            kept.counts().totalRows,
            "every kind of the payload must be counted as kept — one row each",
        )
    }
}
