---
title: 'The mini calendar is a side panel on a wide window and a sheet on a narrow one'
date: 2026-12-15
status: accepted
tags: ['calendar', 'compose', 'layout', 'touch-targets']
issue: '#1707, #2202, #2216'
---

# The mini calendar is a side panel on a wide window and a sheet on a narrow one

## Context

The mini calendar was one fixed thing: a 340 dp wide panel that slid in from
the right edge and sat beside the calendar grid. It had no idea how wide the
window was.

On a phone — 360 dp — that left the calendar a 20 dp sliver and pushed the
panel itself past the right edge of the screen. The days the user could reach
were the days that happened to fall inside the visible part of a grid that was
cut off, and the edge cells were the ones nobody could tap.

The cells themselves were too small to hit: the grid used an aspect ratio, so
the cell size fell with the panel width, and the close control was a 20 dp
icon with no larger target around it.

The selection bar — the one that appears while days are being picked — was a
sibling of the grid inside a row, so on a narrow window it sat beside the
calendar rather than under it, covering a column of the days the user was
picking in.

## Idea

The panel should be sized by what it holds, and where it stands should follow
from the room the window has. Seven columns of a finger-sized target need
about 360 dp; where there is that much room, the panel stands beside the
calendar. Where there is not, it covers the calendar and leaves the bar above
it reachable.

## Decision

- `MiniCalendarPanel` no longer sets a width. It fills the width it is given,
  and the caller decides what that is.
- Beside the calendar the caller gives the panel `MINI_PANEL_WIDTH` = seven
  `TouchTarget.MinSize` columns plus the panel's padding — 360 dp. As the
  overlay sheet the caller gives it the width of the window. Its date cells
  are `heightIn(min = TouchTarget.MinSize)`, so a date is a 48 dp target in
  every layout, and the close control is a 48 dp box around a 20 dp glyph.
- A window narrower than seven full-size columns does not get smaller dates:
  the matrix (the weekday labels and the date grid together) is at least
  `7 * TouchTarget.MinSize` wide and scrolls sideways inside the panel. The
  weekday labels live in the same scrolling column as the dates, so a label
  always stands over the date it names. At 320 dp the panel's inner width is
  296 dp, seven 48 dp columns need 336 dp, and the difference is scrolled
  rather than squeezed out of the targets. At 360 dp the matrix fits and
  nothing scrolls.
- The seven columns divide the width of the matrix. The matrix is the panel's
  inner width, but never less than `7 * TouchTarget.MinSize`. Beside the
  calendar that is 336 dp of seven 48 dp columns; as a sheet on a wider window
  the columns stretch and the grid fills the sheet; on a window whose inner
  width is under 336 dp the matrix keeps its 336 dp and scrolls. No column is
  ever narrower than one full-size target, and the grid never leaves dead
  space inside the panel.
- `CalendarContent` reads its width with `BoxWithConstraints`. At
  `SIDE_PANEL_MIN_WIDTH` (768 dp) and above, the panel is an inline column of
  the window, beside the calendar. Below it, the panel is an overlay anchored
  to the bottom of the grid's box, over a 40 % scrim; tapping the scrim
  dismisses the panel.
- The selection bar moved under the grid, into the calendar's own column, so
  it never covers a column of days.
- The panel is hidden while days are being picked, in both layouts. Two grids
  whose taps mean different things — "open this day" and "pick this day" —
  is a trap the user walks into without being told.
- The panel takes the height its caller gives it, and the height is a budget
  the dates pay for out of. Six weeks of dates, the weekday labels and the
  header want about 450 dp; a window with less than that - a phone in
  landscape, a split screen - cannot show all of it at once. The panel keeps
  its header, its close control and its weekday labels where they are, and
  the six weeks scroll up and down inside the space that is left. The header
  and the close control sit outside the scrolling area, so the control that
  closes the panel is never the thing that scrolled away. The sideways scroll
  of the matrix is untouched: width and height are separate budgets, and a
  narrow panel still scrolls sideways inside a short one.

## Rationale

The 340 dp was a number chosen for one screen and applied to all of them. A
panel whose width is derived from the size of its own contents cannot be too
narrow for those contents, and cannot be wider than the window that holds it
when the window is narrow — because in the narrow layout the panel is given
the window's width and the cells are given the rest of it.

The two layouts exist because the two jobs are different. Beside the
calendar, the panel is a column the user refers to while looking at the grid.
Over the calendar, the panel is a temporary sheet that has to be dismissed
before the grid can be used again — which is why the scrim and the outside tap
are there: they say "this is a layer", and they say how to get rid of it.

The selection bar belongs under the grid in both layouts for the same reason:
the grid is what the user is picking in, and a bar over it hides the days that
the pick is about.

## Consequences

- On a 360 dp window the panel no longer covers the calendar, and every date
  in it is a 48 dp target that fits inside the window.
- The close control is reachable with a thumb on a phone, and every date cell
  is reachable in the bottom row, which is where the cut-off cells used to be.
- The overlay is a layer over the calendar, so the mini calendar's own close
  control is not the only way out of it: a tap outside dismisses it.
- The mini panel's tags (`CALENDAR_MINI_CLOSE`, `CALENDAR_MINI_SCRIM`,
  `calendarMiniDay`) exist so a layout test can measure the targets instead of
  asserting on a screenshot.
- The panel's width is now the caller's decision, so a caller that gives it
  more room than 360 dp gets a grid with wider cells; nothing assumes 340 dp
  any more. The cells stretch with it, and the grid still fills the panel.
  The panel that stands beside the calendar is still 360 dp wide, so the
  columns there are the 48 dp ones.
- On a 320 dp window the last column starts off-screen and is reached by
  scrolling the matrix; the first and the last date are both reachable, and
  no two dates overlap. A date that cannot be seen is still a date that can
  be hit — the panel scrolls, the targets do not shrink.
- On a window shorter than the six weeks the last week used to be drawn past
  the bottom edge of the panel, where no finger could reach it: the panel was
  limited in height, but nothing inside it could move. Now the weeks scroll,
  the last week is reachable in a short window, and the close control stays
  on screen.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MiniCalendarPanel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/screen/CalendarContent.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/screen/CalendarContentNarrowTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/screen/MiniCalendarTouchTargetTest.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt`
- `Maestro/TAGS.md`
