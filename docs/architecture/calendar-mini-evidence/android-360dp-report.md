# Android: the mini calendar on a 360 dp window

The host verification for #3621. The deterministic regression layer is the
Desktop JVM suite (`MonthGridSelectedContrastTest`, `TimeGridNowLineTest`,
`CalendarContentNarrowTest`); this file records what a real phone does, which
those tests cannot say.

## Device

| | |
|---|---|
| Model | realme RMX3938 |
| Android API | 35 |
| Resolution | 720 × 1600 px |
| Density | 320 dpi (2×) → **360 dp wide** |
| Build | `:androidApp:assembleDebug` of the tip of `3620-2216-1707-2202-2201-3621` — the commit this pull request carries — installed over the previous one |

The window is 720 px wide, so 360 dp is the whole width of the phone. Every
bound below is in device pixels; 96 px is 48 dp at this density.

Every bound in this file was taken from that build, and the Maestro flow was
run against it: the numbers are not from an earlier tree.

## What was measured, and how

The bounds come from `uiautomator dump` of the live app: the app sets
`testTagsAsResourceId`, so the Compose test tags are the resource ids in the
hierarchy and every node can be addressed by name.

**The limitation, stated first:** Maestro cannot assert a bound. It can say
that a node is visible; it cannot say how big it is or where it is. The
required bounds were therefore measured with a hierarchy dump, and the Maestro
flow (`Maestro/flows/calendar/04-mini-calendar.yaml`) carries the part that
Maestro *can* express — the panel opens, its edge dates are reachable, a tap
outside closes it, and picking a date opens that day.

## Default font scale (1.0)

| Node | Bounds (px) | Size (dp) |
|---|---|---|
| `calendar_controls` (the bar) | [101,216][688,312] | — |
| `calendar_mini_scrim` | [0,336][720,1392] | — |
| `calendar_mini_close` | [600,496][696,592] | 48 × 48 |
| `calendar_mini_day_2026_11_30` (first cell) | [24,696][120,792] | 48 × 48 |
| `calendar_mini_day_2027_01_10` (last cell) | [600,1256][696,1352] | 48 × 48 |

All 42 cells of the panel's grid are in the hierarchy, from `2026_11_30` to
`2027_01_10`, every one of them 96 × 96 px, between x = 24 and x = 696. The
last cell's bottom edge is at 1352 px, inside the scrim's 1392 px: nothing is
clipped by the panel and nothing is behind the system navigation bar.

The bar above the grid is at y = 216…312 px and the scrim starts at 336 px, so
the panel does not cover the view-mode control, the today button or the
previous/next arrows.

## 150 % font scale

`settings put system font_scale 1.5`, app restarted.

| Node | Bounds (px) | Size (dp) |
|---|---|---|
| `calendar_controls` (the bar) | [32,216][688,316] | — |
| `calendar_mini_scrim` | [0,340][720,1376] | — |
| `calendar_mini_close` | [600,456][696,552] | 48 × 48 |
| `calendar_mini_day_2026_11_30` (first cell) | [24,680][120,776] | 48 × 48 |
| `calendar_mini_day_2027_01_10` (last cell) | [600,1240][696,1336] | 48 × 48 |

The cells keep their 48 dp targets at 150 %: the text grows inside the cell,
the cell does not shrink. The month title (`December 2026`), the weekday
labels and the day numbers stay legible at 150 %, and the last cell still sits
inside the scrim.

## What was activated

At both font scales:

- the first visible date (`calendar_mini_day_2026_11_30`), a middle date
  (`calendar_mini_day_2026_12_15`) and the last date
  (`calendar_mini_day_2027_01_10`) were tapped; each dismissed the panel and
  opened that day (`calendar_day_cell` present, `calendar_day_2026_12_15`
  present);
- `calendar_mini_close` dismissed the panel;
- a tap on the scrim above the panel dismissed it (42 mini-calendar nodes
  before the tap, 0 after).

The font scale was restored to 1.0 after the run.

## Reproducing

```
./gw :androidApp:assembleDebug
adb -s <serial> install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb -s <serial> shell settings put system font_scale 1.5   # and back to 1.0
adb -s <serial> shell uiautomator dump /sdcard/ui.xml
maestro --device <serial> test Maestro/flows/calendar/04-mini-calendar.yaml
```
