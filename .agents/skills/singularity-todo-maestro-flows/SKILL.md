---
name: singularity-todo-maestro-flows
description: Author and run Maestro UI flows for the Android app. Covers seeding fixtures through the DebugSeedActivity deep-link rather than typing them, why a fixture is seeded rather than typed, selector conventions (TestTags over text), adaptive scrolling (scrollUntilVisible instead of hardcoded swipe), Maestro 2.10 syntax quirks, the edit-build-install-run loop, phone-viewport constraints, diagnosing an element that exists in code but is unreachable on screen, menu navigation patterns, animation timing, and app behaviour facts flows encode. Use when writing, fixing, or debugging Maestro YAML under Maestro/, when asked to "add a UI test", or when a flow fails on device.
---

# Maestro UI Flows

Maestro drives the Android app end-to-end. Flows live in `Maestro/flows/`,
grouped in subdirectories by feature. Helpers live in `Maestro/helpers/`.

There is no flow count here on purpose: the catalogue is
`config/docs/maestro-flows.txt`, held to the tree by
`scripts/check-maestro-flow-catalogue.py`. Read it when a number is needed.

Which flows fail today is not here — a result recorded in this skill would be
stale by the next run. The accepted causes and their owning issues are in
`config/docs/maestro-debt.yaml`, and the reliability work is tracked in
issue #2837.

## Prerequisites: emulator first

Flows need a booted emulator. `ensure-emulator` is the one way to get
one — it prints a ready serial, or starts the AVD and waits for boot. Getting one up
on this host has host-specific traps (GPU dead ends, camera-thread crash,
process-verification gotchas) — delegate to `singularity-todo-emulator-launch`.
Device prep (wake, unlock, IME workaround, install, logcat) is
`singularity-todo-adb-workflow` / `run-maestro`.

**`ensure-emulator` and `run-maestro` have to be on PATH.** Both are console
scripts of this repository's package, installed into the gate tooling venv of
the checkout that installed them (`~/.venvs/singularity-todo-<checkout>/bin`):

```bash
export PATH="$HOME/.venvs/singularity-todo-$(basename "$PWD")/bin:$PATH"
```

`python3 scripts/ci/setup-local-tools.py` creates that venv. `just ui-maestro` and
`just gate-maestro` call `run-maestro` by name, so the same PATH applies to
them.

## Running

```bash
just tm                        # all flows
just tm tags=smoke             # smoke subset
just tm flow=Maestro/flows/tasks
RUN_MAESTRO=1 hk run device   # opt-in, as the last step of the device lane
```

`just tm` forwards to `run-maestro`, which picks or relaunches the
device, installs the APK, runs one flow per Maestro invocation, and fails on any
`FATAL EXCEPTION` in logcat even when Maestro exits 0.

Running flows by hand is a debugging aid, not the normal path:

```bash
maestro test Maestro/flows/smoke/01-launch-today.yaml   # one flow
```

Maestro 2.10 accepts neither a directory nor a glob as the target, and
**`--include-tags` is ignored when a single file is passed** — the runner
therefore filters the file list itself by parsing each flow's `tags:` header.

## The edit–build–install–run loop

Maestro never rebuilds anything. After touching any composable or `TestTags.kt`:

```bash
./gradlew :androidApp:assembleDebug
SERIAL=$(ensure-emulator)
adb -s "$SERIAL" install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
maestro test Maestro/flows/<sub>/<file>.yaml
```

A flow failing on a selector that *should* exist usually means the installed APK
predates the tag — rebuild and reinstall before debugging the selector.

## Selector conventions

**Select by `id:`, never by `text:`.** The registry is
`shared/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt`; the
expanded catalogue of usable ids is `Maestro/TAGS.md`.

```yaml
- tapOn:
    id: tasks_fab              # constant
- tapOn:
    id: task_item_buy_milk     # dynamic: TestTags.taskItem("Buy milk")
```

Dynamic tags run through `TestTags.slug()` — **lowercase**, non-alphanumerics
collapsed to `_`. `SettingsTab.AIProvider` becomes `settings_tab_aiprovider`,
not `settings_tab_AIProvider`. Write the lowercase form in flows.

If a screen has no testTag, **add one** (constant in `TestTags.kt`,
`Modifier.testTag(...)` at the call site, then the rebuild loop above) rather
than falling back to visible text.

`menuItem()` is keyed by the **visible label**, not the destination title, so
`Profile & sync` and `Settings` do not collide.

**Put the tag on a node that survives the merge.** A Material3 `Card` is a
`Surface`, and a Surface **merges its descendants**: a tag below the card
exists in the unmerged semantics tree only, where the accessibility tree — and
therefore Maestro — cannot see it. A card that needs two identifiers (an id
*and* a title) puts the id on the card, which is the merged node and keeps it,
and the title on the item's outer node. The note row is the worked example:
`note_item_<id>` on the card, `note_item_by_title_<slug>` on the swipeable box
around it.

### Before converting a `text:` selector to an `id:`

Three traps, each of which turns a passing flow red:

- **Check the tag actually exists.** More often than not it does — several chrome
  selectors (`search_empty_placeholder`, `project_detail_empty`,
  `calendar_weekday_*`) were declared and wired long before any flow used them.
  Grep `TestTags.kt` before adding one.
- **Check what is on screen at that step.** A title asserted while the editor is
  open is *not* a list row: `task_item_*` is only mounted once the editor
  closes. Five `assertVisible: "Buy milk"` lines sit in this position and must
  stay text. Read the two steps above the one you are changing.
- **Check the copy exists at all.** `backup/01-round-trip` asserted
  `"Backup created successfully"` while the ViewModel emits `"Backup created"` —
  an assertion that could never pass, and nobody noticed because the flow was
  already failing for other reasons.

Text that is *typed* (`inputText:` with an email or password) is data, not a
selector — leave it. So are calendar day numbers (unique within a month) and
the Material3 `contentDescription` regexes: Maestro 2.10 has no `content-desc`
selector to fall back on.

## Seed fixtures, never type them

**Seed, never type.** A seeded fixture gets a title of its own: the seed replaces
the row it names, so the title is the same in every run and the flow asserts on
it (`task_item_<slug>`). A per-run value belongs to a title the flow *types*
itself, not to a seeded one.

The walkthrough — why a fixture is seeded rather than typed, the
`seed.yaml` query keys, the seed replacing the row it names, the run id and the
runner's cleanup wipe — is in the runbook:
[Seed fixtures, never type them](diagnosing-failures.md#seed-fixtures-never-type-them).

## Adaptive scrolling: `scrollUntilVisible` over hardcoded swipe

**Never use fixed swipe coordinates.** The phone AVD viewport is 320×640px
physical (~420dpi), giving ~1680dp vertical. A swipe from y=1600 to y=800 is
already at the edge of the usable area on a short screen, and goes off-screen
entirely on 640px-height phones. It only "worked" on wider 1280×720 AVDs because
y=1600 was 2/3 down the screen there.

Use `scrollUntilVisible` with a direction for anything that might be below the fold:

```yaml
# Always open the hamburger menu first — the sheet is centre-screen.
- tapOn:
    id: nav_menu_button
# Then scroll the item into view.
- scrollUntilVisible:
    element:
      id: menu_settings
    direction: DOWN        # DOWN for items near the bottom of the sheet
    timeout: 10000         # 10 s — phone AVD has 5+ items + section headers + dividers
- tapOn:
    id: menu_settings
```

**Direction convention:**

- `direction: DOWN` — target item is near the bottom of the sheet (most menu items)
- `direction: UP` — target item is at the top; Maestro scrolls from the centre,
  so UP works for items that are above the centre but below the visible top

**Timeout:** always 10 000 ms for menu items. The phone AVD sheet has
5+ items + section header + dividers; 5 000 ms is insufficient under emulator
load.

The old hardcoded swipe pattern is retired:

```yaml
# OLD — do not use. Breaks on phone viewports (y=1600 is out-of-bounds on 640px height).
- swipe:
    start: 105, 1600
    end: 105, 800
```

### Menu navigation patterns

Every flow that opens the nav drawer follows this sequence:

```
tapOn id: nav_menu_button
scrollUntilVisible element.id: <target_item> direction: DOWN timeout: 10000
tapOn id: <target_item>
```

**Items requiring scroll on phone viewport** (below the fold on 320×640):

- `menu_notes`, `menu_statistics`, `menu_ai_chat` — Destinations section, below fold
- `menu_settings`, `menu_profiles`, `menu_quick_search` — Account section, visible
  without scroll on most screens BUT `menu_settings` still uses scrollUntilVisible
  in existing flows for consistency and robustness

**Items that are always visible without scrolling:**

- `menu_archive`, `menu_search` — visible on most phone screens

### `wm size` changes the logical size, not the physical one

`adb shell wm size 720x1600` on the AVD **does not resize the display**. The
physical panel stays 1080×2400; the override changes only the *logical* size the
system reports — and Maestro resolves percentage coordinates (`"50%, 80%"`)
against the logical size. So the override silently moves every percentage
coordinate to a different physical place: a scroll meant to reach the bottom of
the settings rail stops halfway, and a tap lands on the system navigation bar
instead of the row.

Measured on this AVD (2026-10-28): the health drill-down flows were run at
720×1600 to match the phone, and every percentage scroll in them was wrong.

**Do not override `wm size` on the AVD.** If a flow needs a phone-sized
viewport, run it on a phone-sized AVD; if an override is already in place,
`adb shell wm size reset` restores the physical size before the run. A
percentage is the portable form of a coordinate — and it is only portable
while the logical size is the real one (`scripts/check-maestro-screen-geometry.py`
is what keeps the flows on percentages in the first place).

## Maestro 2.10 syntax quirks

Verified against the installed CLI (2.10.0) — these fail at flow-parse or
step time, not at authoring time:

- **`content-desc:` is not a supported selector property** — `Unknown Property:
  content-desc`. Select by `id:` (add a testTag if one is missing) or `text:`.
- **`gone:` does not exist** — use `notVisible:` inside `extendedWaitUntil`.
- **`scrollUntilVisible` scrolls the screen centre.** It works for the
  centre-screen Menu bottom sheet. It cannot reach an element **clipped by a
  sibling layout** — on a phone viewport the `SettingsNavRail` is the leftmost
  80dp and its lower tabs are cut off by the window, so no scroll direction
  brings them into view. Switch to the bottom nav or the menu sheet; there is no
  scroll that fixes a clipped element.
- `index:` disambiguates duplicate `text:` matches (two buttons both reading
  "Удалить" in one dialog). A bare `text:` (no index) is often the right choice —
  an index that no longer resolves fails the step outright.
- **ContentDescription-only elements are unreachable.** Material3 pickers (the
  date picker) put the value in `contentDescription` and leave `text` empty, and
  there is no `content-desc` selector to fall back on. Select those with a regex
  over the same string, e.g. `text: ".* 1, 20[0-9][0-9]"` for the 1st of the
  month on screen — the year wildcard keeps the flow valid past the turn of the year.
- **Pre-filled fields append.** `inputText` does not clear, so a field seeded
  with "Today" becomes "TodayFocus". `eraseText` first.
- **This list is syntax only.** What *the app itself* does — which editor
  autosaves, what the system back key does on each screen, which screens are
  reachable — is not here: it lives in the runbook's
  [app behaviour facts](diagnosing-failures.md#app-behaviour-facts-flows-encode),
  the single home for it. Read that one section before deciding between `back`
  and a top-bar control, and add to it rather than to this list.
- **Day cells in a calendar grid are `text:`-addressable** — the number is
  unique within one month, so a full-string match is unambiguous. The mode
  control is labelled with the current mode ("Day", "4 days", "Week", "Month")
  and opens the switcher; other header controls may be dead.
- **A failing batch run right after the first flow usually means the device died.**
  Check `adb devices` before debugging selectors; the emulator on this host dies
  after a few minutes of use and every later flow then fails in ~10 ms.

## Animation and timing

- **Action → outcome.** After each meaningful action wait for/assert the expected
  user-visible outcome before continuing (`extendedWaitUntil` / `assertVisible` /
  `assertNotVisible`) so a failure names the action/state that did not occur. Before
  tapping a critical control, wait for it to be `visible` (and scrolled into view) — a
  selector present in the tree is not proof it is actionable on screen.
- **No blind waits.** Never use `delay`/sleep. Do not use `waitForAnimationToEnd`
  when a specific observable condition is available — wait for that condition. A fixed
  animation wait (including after rotation) is a last resort only when no stable
  condition can be observed; prefer a bounded `extendedWaitUntil` on the resulting state.
- **Cold start.** Use a bounded `extendedWaitUntil` for the shell (e.g. `nav_tab_today`);
  cold start genuinely needs time (Koin + Room + DataStore migrations + calendar sync).
- **`hideKeyboard` is a commit, not a dismiss.** Never place it before the
  `task_editor_save` tap — the following step fails on a screen that is already
  gone. Use it only when leaving an editor is the intent, and assert on the
  destination. Why it commits is app behaviour, kept in the runbook's
  [app behaviour facts](diagnosing-failures.md#app-behaviour-facts-flows-encode).

## Test data: ASCII only

`inputText` cannot type non-ASCII on Android. Type `Buy milk`, `Project Alpha`,
`Meeting notes` — not Cyrillic. `slug()` preserves non-Latin characters so a tag
stays addressable, but flows should not rely on it. (Russian *assertions* on
copy — "Удалить", "Архивировать" — are fine; only typed input is limited.)

## Helpers

| Helper | What it does |
|---|---|
| `launch-clean.yaml` | `launchApp`, then bounded wait for `nav_tab_today` (30s cold start) |
| `seed-task.yaml` | `launch-clean` + `seed.yaml` with the fixed title "Buy milk"; ends on Inbox and asserts `task_item_buy_milk` |
| `seed.yaml` | Seeds via `todo-debug://seed?QUERY` deep-link (task/note/project/profile); waits for the shell and leaves the app on Today. `WAIT_FOR` (optional) names the entity to wait for — the helper waits for that element before it returns |
| `open-menu-item.yaml` | Opens a menu sheet item by `ITEM_ID` and waits for `DEST_ID` |
| `pick-date.yaml` | Date picker helper using `scripts/date.js` |

A flow failing right after the previous one has usually lost the *device*, not
its selectors — `adb devices` is the check. When running flows by hand, prefer
`run-maestro`: it runs one flow per invocation and relaunches the
emulator when the device dies, so a single crash costs one flow instead of the
suite. See `singularity-todo-emulator-launch`.

Start from `launch-clean`, then `seed.yaml` when the flow needs data. Make new
flows self-seeding rather than inheriting state from an earlier flow. Note that
`launch-clean` does not clear Room, so a fixture written by a previous *manual*
run is still there — the runner wipes the profile before each flow instead —
see [Seed fixtures, never type them](diagnosing-failures.md#seed-fixtures-never-type-them).

### Waiting for what you seeded

A flow waits for the entity it seeded before it asserts on it, and a bare
`assertVisible` is not a wait. Which waits live where:

- **In the helper.** `seed.yaml` waits for the shell and, when the flow names
  the entity in `WAIT_FOR`, for that entity too:

  ```yaml
  - runFlow:
      file: ../../helpers/seed.yaml
      env:
        QUERY: "task=Buy%20milk&due=today"
        WAIT_FOR: "task_item_buy_milk"
  ```

  `WAIT_FOR` is the element id the flow will assert on — an id, not the name
  the entity is called: the helper waits with `visible: {id: …}`. A
  title-named entity is named by the element its title produces
  (`TestTags.slug`), an id-named entity by that id. The element has to be on
  the screen the seed leaves the app on — the agenda's Today tab: a task that
  is due today, and the section it is in. Four things are not: an element that
  is elsewhere (the helper does not navigate), the row of an overdue task (the
  Today tab collapses the overdue section once the profile holds enough
  overdue tasks, and the helper neither expands it nor scrolls — an overdue
  seed is waited for by its section, whose header is rendered either way), a
  row of a seed that wrote several rows (the list is longer than the screen
  and the helper does not scroll), and a section the flow named before the
  seed (it was already there, so the wait for it returns at once and proves
  nothing about the row the seed wrote). The helper's wait does not scroll,
  so it covers an entity that is on that screen — the shell wait alone says
  nothing about the seed, because the app was already up before the link
  arrived. The helper waits in this order: the link, the shell wait, the
  entity wait. The wait after the link is the one that absorbs the arrival; a
  wait before it would be satisfied by the row the seed is about to rewrite.
  The shell wait stands between the link and the entity wait: it lets the app
  come up, and an entity wait above it would be a wait for a row the seed may
  not have written yet. The wait belongs to the seed that asked for it: two
  seeds of one row where only the second names it in `WAIT_FOR` have not
  waited for the second seed — the first seed's row was already on screen.
  The wait covers one entity of that seed: a link that names a profile and a
  task writes two entities — the seeder switches to the profile and writes the
  task — and a wait for the row of the task says nothing about the profile. The
  wait names the entity the flow asserts on: its row, or the section that holds
  it.

- **One link writes one kind.** The seeder takes the first kind the query
  names — task, then note, then project, then the bulk projects — so a link
  that names a task and a note writes the task and nothing else. A `count=`
  the seeder refuses (anything outside `1..10000`) writes no row at all, and a
  link that cleans up, resets or changes the session writes no row either —
  the seeder answers it and returns before it writes anything. Such a seed
  names no entity, and the helper waits for the shell alone.

- **In the flow.** An entity that is elsewhere — a note, a project, a row
  below the fold, a task in another tab — is waited for by the flow after it
  navigates: the container that holds the entity, or the row scrolled into
  view. A seed that writes no entity (`session=anonymous`, `cleanup=`,
  `reset=`) names no entity, and the helper waits for the shell alone.

The five cases, and which side each wait lives on:

- **A single named entity.** One seed, one entity the flow can name: the
  helper waits for it. The flow names it in `WAIT_FOR` and drops its own wait
  for it.
- **A title-named entity.** A task, a note or a project whose title the query
  fixes is named by the element that title produces (`TestTags.slug`). The name
  is the flow's to use; the helper waits for such an element only when the
  seed leaves that entity on the Today tab — a task due today, not a note or a
  project.
- **An anonymous session.** `session=anonymous` writes no entity at all: the
  flow names no entity, and the helper waits for the shell alone.
- **Several rows in one seed.** `count=`, `projects=` write rows the flow
  cannot name one by one: the flow keeps its own wait and says why in a
  comment.
- **An entity that is not on the screen the seed leaves the app on.** A note,
  a project, a profile, a task in another tab: the flow waits for it after it
  navigates, and says why in a comment.

Two rules make such a wait mean something:

- **After the seed.** A wait that precedes the seed says nothing about the
  entity: the row could have been on screen before the seed wrote it. A seed
  that *rewrote* the row needs a wait of its own — the row is the same row,
  but what the flow asserts on is what the last seed wrote.
- **By the name, when the entity was renamed.** A wait for the row cannot
  tell a rename from the row it renamed — the row was already there under the
  old name. The name can.
- **By what the seed changed.** A wait that names what an earlier seed of the
  same flow already brought in returns at once — that element was on screen
  before the seed ran, so it is no evidence of this seed's write. The wait has
  to name what the seed changed: the row it wrote for the first time, the name
  it gave the entity, or the section its row brought in. A seed that writes
  exactly what an earlier seed wrote changes nothing on the screen, so the row
  that is already there is the row the flow asserts on.

And two the gate holds a flow to: a wait under `notVisible`/`absent` waits
for the element to be *gone* and covers nothing, and an assertion by the
entity's name (`assertVisible: {text: "Buy milk"}`) is an assertion on that
entity — the wait that covers it may address the node by the id of the field
it is in *and* by the title it holds.

Two more rules about what a wait covers:

- **One wait covers one entity.** A seed that writes N rows writes N
  entities, one row each. A wait for one of those rows does not cover the
  others — each row is an entity with an assertion of its own, and each needs
  a wait that names it. The container is the one handle that covers a whole
  seed, because the section that holds the rows holds every entity of it.
- **A container covers an entity only while the seed brought the container
  in.** The container rule asks for a section that renders *only* because the
  entity is in it. A section the flow named before the seed was there before
  the seed, and a wait for it returns at once — the row the seed wrote is
  still on its way. A section an earlier seed of the same flow brought in is
  the same case: that seed put a row in the section, so it was on screen
  before this seed ran, and a wait for it is no evidence of this seed's
  write. The gate holds such a flow to the row rule. The state the app was in
  before the flow ran is invisible to the gate, so a flow that waits for a
  section it did not bring in owns that.
- **A seed that outlasts every wait is written in chunks.** Writing a row
  costs the seeder tens of milliseconds — 79 ms on an idle host, and up to
  300 ms on a host that is busy with something else — so a few hundred rows
  take longer than the shell wait (30 s) — the largest budget there is. A seed
  that outlasts the budget cannot be waited for at all. Write it as several
  seeds of its own instead, each with a base title of its own (two seeds with
  the same base title write the same rows twice), each inside the budget; the
  flow then waits for the section that holds the rows once the last chunk is in.
  `agenda/07` seeds its three hundred rows in chunks of twenty-five rows for
  this reason.

The contract itself is written in the header of `helpers/seed.yaml`, and
`Maestro/CONVENTIONS.md` and this skill repeat it. The three copies state it
alike, and a repository test holds them to that.

## The runbook

The runbook sits beside this skill: the seeding walkthrough, the app's behaviour
facts, the probe recipe and the failure tables. Read it when a flow needs data
or misbehaves:

- [Seed fixtures, never type them](diagnosing-failures.md#seed-fixtures-never-type-them) —
  why a fixture is seeded rather than typed, the `seed.yaml` query keys,
  the seed replacing the row it names, the run id and the runner's cleanup wipe,
  and why `launch-clean` does not clear the database.
- [App behaviour facts flows encode](diagnosing-failures.md#app-behaviour-facts-flows-encode) —
  the behaviours a flow author would otherwise guess wrong.
- [Recon before writing a flow — the probe trick](diagnosing-failures.md#recon-before-writing-a-flow--the-probe-trick) —
  the probe flow that dumps the view hierarchy of the screen you are about to drive.
- [Diagnosing a Maestro flow failure](diagnosing-failures.md) — the failure-class
  table from the audited run, the logcat/hierarchy triage steps, when a selector is
  unreachable because the element is laid out off-screen, the retry policy, and the
  CI-vs-local timeout multipliers.

## Flow tags

`smoke` = the fast must-pass subset. Domain tags (`tasks`, `notes`, `settings`,
`archive`, `calendar_sync`, `sync`, `negative`, `lifecycle`, `smoke` — see
`Maestro/TAGS.md`) drive feature-scoped reruns. Add `smoke` when a failure
should be loud. Make every smoke flow earn the tag: it runs on every suite
invocation.

## Do not confuse with `singularity-todo-test-tag-strategy`

That skill is about JUnit 5 `@Tag("slow")` for Gradle test filtering. Maestro's
`tags:` header is unrelated despite the similar name. There is no `slow`/`fast`
split for flows — the split is `smoke` vs domain.

## Adding a flow

1. Subdirectory matching the feature (mirrors `feature/` in shared).
2. **Paths are relative to the flow file, not the repo root.** A flow in
   `Maestro/flows/<sub>/` references a helper as `../../helpers/<name>.yaml`.
   The helpers' own internal `runFlow` calls use a bare filename, because they
   sit next to each other.
3. `runFlow: ../../helpers/launch-clean.yaml`, then `runFlow: ../../helpers/seed.yaml`
   with a `QUERY` env var if the flow needs data. Seed rather than type.
4. Follow the menu navigation pattern: `tapOn id: nav_menu_button` →
   `scrollUntilVisible element.id: <target> direction: DOWN timeout: 10000` →
   `tapOn id: <target>`.
5. Assert on `id:` selectors from `TestTags`; add a constant if one is missing
   (then the rebuild loop).
6. Give a seeded fixture a title of its own: the seed replaces the row it names,
   so the title is stable across runs and the flow asserts on `task_item_<slug>`.
   A per-run value comes from `${RUN_ID}` — minted by `run-maestro` on every
   attempt, declared in `Maestro/config.yaml` — and belongs only in a title the
   flow types into the editor itself. The old `${output.stamp}` form is gone: it
   is a flow's own computed value, so a selector holding it can never resolve.
7. Tag it with `smoke` only if it must always pass; otherwise use a domain tag.
8. `just tm flow=Maestro/flows/<sub>/<file>.yaml`.
9. **State whether the flow ran on a device**, in the header of the flow and
   in the PR description:
   `прогнан на устройстве: да (YYYY-MM-DD)` or `нет (why — emulator busy)`.
   A flow that was only validated syntactically has not met a screen; the
   selector validator proves the ids exist, not that the screen is where the
   flow thinks it is. The header is where the answer belongs: the file
   outlives the pull request. "нет" is an honest and useful answer — "да"
   without a date is not. A flow tagged `smoke` has to have run on a device.
10. On failure, open [`diagnosing-failures.md`](diagnosing-failures.md).

Fuller guidance, including the tag table: `Maestro/README.md`.
