@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.settings.ThemeMode
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.calendar.presentation.theme.LocalCalendarPalette
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The selected day of the month grid.
 *
 * The selected cell used to be painted in `palette.surface` on a grid in
 * `palette.background` — two names that resolve to one colour under the
 * shipped Material theme, so the day the user had picked looked exactly like
 * the days they had not.
 *
 * The colours are read out of the rendered pixels, not out of the palette: a
 * test that compared `palette.surface` with `palette.background` would have
 * passed on the code that was broken, because it asserted that two names
 * differ, not that the screen differs.
 *
 * The pixels come from one screenshot of the grid, cut by the bounds the
 * semantics tree reports for each cell. A screenshot of the cell alone does
 * not work here: the cell sits inside a pager, and the desktop renderer hands
 * back a picture of the wrong region — of the grid lines, in fact, which are
 * the very colour the test is trying to disprove.
 */
@Tag("slow")
@Tag("slow:compose")
class MonthGridSelectedContrastTest {
    private val anchor = LocalDate(2026, 10, 1)
    private val selected = LocalDate(2026, 10, 15)
    private val unselected = LocalDate(2026, 10, 16)

    /**
     * The accent the palette handed the grid, as the ARGB the renderer paints.
     *
     * Captured from the composition rather than recomputed here: the test
     * checks that the accent reaches the screen, and the accent of the theme
     * under test is not a constant.
     */
    private var accentArgb: Int = 0

    @Test
    fun `the selected day is painted differently from an unselected one in the light theme`() =
        runIsolatedComposeTest {
            val (selectedColors, unselectedColors) = cellColors(ThemeMode.Light)

            assertNotEquals(
                dominantOf(selectedColors),
                dominantOf(unselectedColors),
                "the selected day is painted in the same colour as an unselected one",
            )
            assertTrue(
                selectedColors.containsKey(accentArgb),
                "the selected day carries no accent at all — the selection is not drawn",
            )
        }

    @Test
    fun `the selected day is painted differently from an unselected one in the dark theme`() =
        runIsolatedComposeTest {
            val (selectedColors, unselectedColors) = cellColors(ThemeMode.Dark)

            assertNotEquals(
                dominantOf(selectedColors),
                dominantOf(unselectedColors),
                "the selected day is painted in the same colour as an unselected one",
            )
            assertTrue(
                selectedColors.containsKey(accentArgb),
                "the selected day carries no accent at all — the selection is not drawn",
            )
        }

    /**
     * The colours painted in the selected cell and in the cell next to it,
     * each mapped to the number of pixels painted in it.
     */
    private suspend fun DesktopComposeUiTest.cellColors(mode: ThemeMode): Pair<Map<Int, Int>, Map<Int, Int>> {
        setContent {
            SingularityTheme(themeMode = mode) {
                ProvideCalendarPalette {
                    accentArgb = LocalCalendarPalette.current.accent.toArgb()
                    MonthGridView(
                        monthAnchor = anchor,
                        today = LocalDate(2026, 10, 20),
                        selectedDate = selected,
                        tasksByDate = persistentMapOf(),
                        onDayClick = {},
                        onTaskClick = {},
                        onMonthPageChanged = {},
                        onEmptyCellLongPress = {},
                        modifier = Modifier.size(420.dp, 600.dp),
                    )
                }
            }
        }
        waitForIdle()

        val gridNode = awaitTag(TestTags.CALENDAR_MONTH_GRID)
        val grid = gridNode.captureToImage()
        val gridOrigin = gridNode.fetchSemanticsNode().boundsInRoot.topLeft
        return colorsOfCell(selected, grid, gridOrigin) to colorsOfCell(unselected, grid, gridOrigin)
    }

    /**
     * The colours painted inside one cell, cut out of the grid's screenshot.
     */
    private fun DesktopComposeUiTest.colorsOfCell(
        date: LocalDate,
        grid: ImageBitmap,
        gridOrigin: Offset,
    ): Map<Int, Int> {
        val bounds = awaitTag(TestTags.calendarDay(date.toString())).fetchSemanticsNode().boundsInRoot
        val pixels = grid.toPixelMap()
        // The picture is of the grid, the bounds are of the root: the cell's
        // place in the picture is its place in the root, less where the grid
        // starts.
        val left = floor(bounds.left - gridOrigin.x).toInt().coerceIn(0, pixels.width)
        val top = floor(bounds.top - gridOrigin.y).toInt().coerceIn(0, pixels.height)
        val right = ceil(bounds.right - gridOrigin.x).toInt().coerceIn(0, pixels.width)
        val bottom = ceil(bounds.bottom - gridOrigin.y).toInt().coerceIn(0, pixels.height)
        check(right > left && bottom > top) {
            "the cell $date is not on the grid — nothing was drawn to compare"
        }
        val counts = mutableMapOf<Int, Int>()
        for (x in left until right) {
            for (y in top until bottom) {
                counts.merge(pixels[x, y].toArgb(), 1, Int::plus)
            }
        }
        return counts
    }

    /**
     * The colour that covers most of the cell — its background.
     *
     * The counts matter: a set of colours would count every colour once, and
     * the "most frequent" one would then be whichever colour the top-left
     * pixel happened to be.
     */
    private fun dominantOf(counts: Map<Int, Int>): Int = counts.maxByOrNull { it.value }!!.key
}
