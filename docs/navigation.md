# Navigation map (Nav3 multi-back-stack)

Inventory of every navigation key: **where it lives (container), what opens it, and what its
inner start route is**.

Source of truth: the entry **contributors** in `feature/nav/entries/` — one file per
feature, in common code. `AndroidNavEntries.kt` (androidMain) and `JvmNavEntries.kt`
(jvmMain) are *assemblers*: they collect the contributors, supply the platform's context
menu, and hold the platform's own bits (the hoisted stacks on Desktop, the tasks graph
entry). Together they declare 22 `entry<>` blocks — the same 22 on both platforms;
`AppEntryParityTest` holds that.

The seven nested graphs (tasks, projects, notes, calendar, search, settings, agenda) are
**one common implementation each**: `feature/<name>/presentation/nav/<Name>NavGraph.kt` in
commonMain. The platform difference is one seam — `rememberAppNavBackStack` (saved-state
on Android, in-memory on Desktop) — plus the agenda's context menu host, which is a gesture and
therefore a platform's business. The back press is **not** a seam: the navigation answers it
on both platforms (#3299).

Architecture rationale: ADR `2026-10-04-navigation-policy.md`, ADR
`2026-10-21-nav3-1-2-0-upgrade.md`, ADR `2026-10-21-deep-link-registry.md` + skill
`singularity-todo-nav3-nested-graphs`.

## Containers

| Container | Holds | Created by |
|---|---|---|
| **Top-level destination** (15 back stacks) | app-level keys | `rememberNav3State()`: `DestinationKind.tabs` (4) + `DestinationKind.menuEntries` (11) |
| **Pushed app-level sub-route** | app-level keys on top of the current top-level stack | `Navigator.open` (policy: `Push` / `ExitAndOpen`) |
| **Inner feature route** | `TasksRoute` / `NotesRoute` / `ProjectsRoute` / `CalendarRoute` / `AgendaStartRoute` / `Settings` / `Search` | feature navigator (`backStack.add`) inside its graph |

All app-level keys are leaves of the single sealed root `AppNavKey` (see
`AppNavKey.kt`); inner routes are also `AppNavKey` leaves (they must round-trip the
polymorphic saved-state module) but are never valid app-level open targets.

## Two sanctioned navigation paths

A screen navigates one of exactly two ways, and both are supported.

| Path | How | What it is for |
|---|---|---|
| **Intra-feature** | the feature's typed navigator — `LocalTasksNavigator.current.openDetail(taskId)`, `LocalProjectsNavigator`, `LocalNotesNavigator`, `LocalAgendaNavigator`, … | moving inside the feature's own nested graph |
| **Cross-feature** | the app-level callback — `LocalAppNavigator.current.navigate(AppDestination.…)` | opening another feature's destination |

A screen does not hold a `NavBackStack`, push onto it, or read `Nav3State`: the
stack belongs to the graph, and the graph's stack is what Back, the policy and the
entry lifecycle are written against.

This is a gate, not a convention —
`shared/src/jvmTest/kotlin/com/singularity/todo/arch/NavigationBoundaryTest.kt`
refuses any *use* of the `androidx.navigation3` runtime — an import, an aliased
import, or a name written in full — and the app's `Nav3State`,
`LocalNav3State` and `Navigator`, in a feature file outside the navigation
packages. The rule reads the syntax tree, so a comment or a string that names a
type is not a use of it. The navigation packages are exempt, because a graph *is*
navigation infrastructure:

- `feature/nav/**` — the route keys, the state, the policy, the entry contributors;
- `feature/<feature>/presentation/nav/**` — the graph, its typed navigator and the
  feature's deep-link matcher (`AuthDeepLink`, `AgendaDeepLink`,
  `TaskDeepLink`);
- the app shell (`App.kt`, `shell/**`, the platform shells) — it owns the outer
  display.

ADR `2026-12-24-the-navigation-boundary-is-mechanically-enforced.md`.

## Top-level destinations (own back stack)

| Key | Inner content | Opened from (sources) |
|---|---|---|
| `AgendaGraph(Inbox / Today / Upcoming)` | `AgendaNavGraph(start = …)` | bottom bar tabs (3 instances), desktop drawer/menu, back-at-root returns to previous |
| `Pomodoro` | `PomodoroScreen` | menu sheet / desktop menu |
| `Calendar` | `CalendarNavGraph(Month(today))` | bottom bar tab, desktop drawer — `Pomodoro` is in the menu instead |
| `Statistics` | `StatisticsScreen` | menu sheet / desktop menu |
| `Recaps` | `RecapsScreen` | menu sheet / desktop menu |
| `Notes` | `NotesNavGraph(List)` | menu sheet / desktop menu |
| `AiChat` | `ChatScreen` | menu sheet / desktop menu |
| `Search` | `SearchNavGraph` | menu sheet, Ctrl+F, top-bar search icon — deliberately not a tab, so the bar's fifth slot stays free for a place-shaped destination (decision `2026-11-04-the-fifth-tab-slot-stays-empty.md`) |
| `Archive` | `ArchiveScreen` | menu sheet / desktop menu |
| `ProfileSwitcher` | `ProfileSwitcherScreen` | menu sheet, `SettingsNavigator.openProfiles()` |
| `Settings` | `SettingsNavGraph` | menu sheet, Ctrl+, |
| `AiUsage` | `AiUsageScreen` | settings → AI usage row |

Tab reselect emits `Nav3State.reselectEvents`; reselect never mutates a stack
(REQ-NAV-006).

## Pushed app-level sub-routes (enter the current top-level stack)

| Key | Inner start | Opened from (sources) | Notes |
|---|---|---|---|
| `TasksGraph(start, initialDueDate?)` | `TasksNavGraph(start.toTasksRoute(initialDueDate))` | FAB "add task" (`FabActionResolver`), `AgendaNavigator.openTask`, `ProjectsNavigator.openTask`, `SearchNavigator.openTask`, `NotesNavigator.openTask` (wikilink), task deep link `singularity://task/{id}` | the deep link names the tab too — see *Deep links* below |
| `TasksByProject(projectId)` | *(no `entry<>` declared)* | **no production opener — unwired surface** (see `ProjectDetailUi` "see all") | candidate for follow-up issue |
| `ProjectDetail(projectId)` | `ProjectsNavGraph(Detail)` | `TasksNavigator.openProject`, `SearchNavigator.openProject` | allow-list previously permitted from Tasks/Agenda contexts only |
| `ProjectEditor(projectId?)` | `ProjectsNavGraph(Editor)` | the project list's `+` action, project detail edit | |
| `ProjectsGraph(start)` | `ProjectsNavGraph(start.toProjectsRoute())` | the menu's "All projects" entry, the menu's project tree | the tree opens a project through `ProjectsOpener`, not through a destination — a project id is not a destination |
| `NotesGraph(start)` | `NotesNavGraph(start.toNotesRoute())` | `TasksNavigator.openNote*`, `SearchNavigator.openNote`, task→linked-note | previously **swallowed** by the Tasks allow-list (REQ-NAV-002) |
| `CalendarGraph(start)` | `CalendarNavGraph` | *(no production opener — there is no calendar deep link)* | |
| `AgendaGraph(start ≠ tab starts)` | `AgendaNavGraph(start)` | `ProjectsNavigator.openAgendaForProject`, `SearchNavigator.openTag`, saved-view deep link `deeplinkViewId` | tab instances are top-level; `Project`/`Tag`/saved-view starts are pushed |

**Deprecated app-level members with no `entry<>`** (removed in B4 after live-ref grep):
`AppDestination.Inbox / Today / Upcoming`, `AppDestination.TaskDetail`,
`AppDestination.TaskDetailCreate`, `TasksStartRoute.Inbox / Upcoming`.
No mapping is left for them: `toTasksRoute` maps `Create` and `Detail`, and
nothing maps a member that is gone.

**Structurally invalid app-level targets** (REQ-NAV-003 — policy rejects with a
descriptive error): bare nested start routes — `TasksStartRoute.*`,
`ProjectsStartRoute.*`, `NotesStartRoute.*`, `CalendarStartRoute.*`,
`AgendaStartRoute.*` — and inner routes (`TasksRoute`, `NotesRoute`, `ProjectsRoute`,
`CalendarRoute`, lone `Settings`/`Search`) addressed without their graph wrapper.

## Deep links

A link resolves to **two** keys — a tab and a screen — and opens the screen on
that tab, with that tab's stack rebuilt as exactly `[tab, screen]`. "Back" from
a linked screen therefore returns to the tab's own screen, not to whatever the
app was showing before.

The grammar of each link is declared by the feature that owns it, and one
registry answers "what does this URI open?" from an explicit ordered list.

| Link | Owner | Tab | Screen |
|---|---|---|---|
| `singularity://task/{taskId}` | tasks — `TaskLinkSpec` | `AgendaGraph(Today)` | `TasksGraph(Detail(taskId))` |
| `singularity://view/{viewId}` | agenda — `AgendaLinkSpec` | `AgendaGraph(Today)` | `AgendaGraph(SavedAgendaResults(viewId))` |
| `singularity://verify?email=&token=` | auth — `AuthLinkSpec` | `AgendaGraph(Today)` | `MagicLinkConfirm(email, token)` |

- The registry: `feature/nav/deeplink/` — `DeepLinkTarget`, `AppDeepLink`,
  `DeepLinkRegistry`, `deepLinkModule()`.
- The matchers: `TaskDeepLink`, `AgendaDeepLink`, `AuthDeepLink` — each in its
  feature's `presentation/nav/` (a deep link is navigation infrastructure), each
  beside its spec.
- The producer (calendar sync) and the matcher (the tasks feature) read the same
  `TaskLinkSpec`, so the format of the task link has one home.
- An unknown link is a quiet no-op: the app stays on its start tab.
- ADR `2026-10-21-deep-link-registry.md`.

## Cross-feature emitters (the `onExitGraph(dest)` producers)

| Emitter | Emits (non-null) | Previously allowed by the entry allow-list? |
|---|---|---|
| `TasksNavigator` | `ProjectDetail`, `NotesGraph(Preview)`, `NotesGraph(EditorForTask)` | ProjectDetail ✔ / **NotesGraph ✘ swallowed** |
| `ProjectsNavigator` | `AgendaGraph(Project)`, `TasksGraph(Detail)` | **✘ swallowed from ProjectsGraph/Editor contexts** (only `ProjectDetail` entry allowed them) |
| `AgendaNavigator` | `TasksGraph(Detail)`, project/detail targets | TasksGraph ✔, ProjectDetail ✔ |
| `CalendarNavigator` | tasks / project targets | TasksGraph ✔ / **ProjectDetail ✘ swallowed** |
| `SearchNavigator` | tasks / notes / project / `AgendaGraph(Tag)` | search bypassed the allow-list (connected `navCallbacks` directly) ✔ |
| `NotesNavigator` | `TasksGraph(Create())` — **bug: task id dropped** | ✔ but opens the wrong screen (B1 fixes to `Detail(taskId)`) |
| `SettingsNavigator` | `ProfileSwitcher` | settings bypassed the allow-list ✔ |

`null` from any emitter = "exit the graph" → `Navigator.close()` (was `goBack()`).

After B1 every entry's `onExitGraph` is the uniform
`{ dest -> if (dest == null) nav.close() else nav.navigate(dest) }`; `navigate`
delegates to `Navigator.open`, which resolves via `NavigationPolicy`.

## Platform differences

| Aspect | Android | Desktop JVM |
|---|---|---|
| Stack persistence | `rememberNavBackStack(navSavedStateConfig(), key)` (process death) | `rememberInMemoryNavBackStack(key)` (ADR `2026-09-16`) |
| Where the difference lives | the seam `rememberAppNavBackStack` | the same seam, other side |
| System back gesture | the platform's predictive back — the navigation's own handler (ADR `2026-11-28`) | the navigation's own handler — there is no system gesture |
| Predictive back preview | the app's own preview on every supported level (API 34, 35, 36) — measured, see "Back handling per screen" | no gesture, so no preview: the seam is a no-op |
| ViewModel store per entry | `rememberAppEntryDecorators` | the same — both platforms scope the store per entry |
| Top-level graph stacks | each graph owns its own | hoisted into the shell's composition (ADR `2026-10-01-desktop-nav-followup`, Bug 3) |
| `TasksGraph` inner stack | graph dispatch by stack top (ADR `2026-10-03-nav3-backstack-top-vs-start-dispatch`) | seeded `rememberInMemoryNavBackStack` with the requested route — the seed *is* the screen |
| Agenda context menu | a bottom sheet, opened by a long press | a popup, opened by a right click |
| Shell chrome | bottom bar + menu bottom sheet | drawer + window menu bar |
| Deep link | `singularity://task/{id}`, `singularity://view/{id}`, `singularity://verify?…` → the deep-link registry | `singularity://…` via `--deeplink=<uri>`, resolved by the same registry |

### Who owns the back press

Every back handler in the app — the shell's `NavDisplay`, a nested graph's `NavDisplay`,
a screen's `ImeAwareBackHandler` — registers into **one** dispatcher: the activity's
`NavigationEventDispatcher` (`androidx.navigationevent`). All of them are in its
`PRIORITY_DEFAULT` group, and inside a group the dispatcher picks the handler composed *last* —
so the precedence among them is **screen → graph → shell**: the screen decides what back means,
the navigation layers get the press only when the screen does not want it. A handler registered
in the overlay group would outrank all of them; none is today.

The inventory, the scenarios where two handlers are active at once, and the comparison with
Essenty's dispatcher model: ADR
`2026-11-28-back-handling-belongs-to-the-platform-dispatcher.md`. There is no app-level Back
dispatcher, by decision.

### Where a nested graph is registered

The nested graphs are **common** — one implementation each. A new screen is
registered in the contributor of its own feature:

| Feature | Contributor |
|---|---|
| tasks | the `TasksGraph` entry in the platform assembler (platform-specific — see below) |
| projects | `feature/nav/entries/ProjectsEntries.kt` |
| notes | `feature/nav/entries/NotesEntries.kt` |
| calendar | `feature/nav/entries/CalendarEntries.kt` |
| search | `feature/nav/entries/SearchEntries.kt` |
| settings | `feature/nav/entries/SettingsEntries.kt` |
| agenda | `feature/nav/entries/AgendaEntries.kt` |
| the app's own screens | `feature/nav/entries/AppEntries.kt` |

A new screen inside a nested graph goes into that graph's `entryProvider` in
`feature/<name>/presentation/nav/<Name>NavGraph.kt` — **one** file, not two.

The tasks graph entry is the one exception: it stays in the platform assemblers,
because the desktop seeds the graph's stack itself — with the route the outer
graph asked for, so that the right frame renders immediately instead of a
placeholder under the screen the person asked for.

## Back handling per screen

The app declares the platform's predictive-back policy app-wide
(`android:enableOnBackInvokedCallback="true"` — an explicit statement of
intent; the platform's own default is enabled as well, and the attribute is
the opt-*out* control), but the *screens* decide who answers a back press. A
screen that registers a handler of its own shadows the navigation's, and the
navigation's handler is the one that shows the platform's preview — so such a
screen stays non-predictive.

The rule is one line long. **A screen whose back press is only the navigation's
pop registers no handler at all** — the navigation previews the pop and lets it
follow the finger. **A screen whose back press asks something keeps its
handler**: a dirty draft opens a "discard changes?" dialog, and a question has
no preview to draw — the preview of a question would be a dialog that cannot be
answered with a finger. The editors below are in the second group, and
each says so in the code next to its handler (#3301).

| Screen | Answers the back press with | Predictive? |
|---|---|---|
| Task detail (`TaskDetailContent`) | the navigation's pop; the draft flush rides along in the entry's disposal | **yes** |
| Search (`SearchScreen`) | the navigation's pop — the screen registers no handler of its own | **yes** (#3301) |
| Task create editor (`TaskCreateScreen`) | `guardedBack()` — asks before discarding | no — it asks a question |
| Note editor (`NoteEditorScreen`) | `onBack()` — the closing write happens before the pop | no (the screen answers the press itself) |
| Project editor (`ProjectEditorScreen`) | `guardedBack()` — asks before discarding | no — it asks a question |
| Saved agenda — the editing screen (`SavedAgendaScreen`) | `onBack()` — asks before discarding | no — it asks a question |
| Saved agenda — the results screen (`SavedAgendaScreen`) | the navigation's pop — that branch registers no handler of its own | **yes** |
| The nested graphs of projects, calendar, notes, settings, search, agenda | the navigation's own pop — the graph registers no handler of its own (#3299) | **yes** |

The IME exception is universal: with the keyboard up, a back press closes the
keyboard and leaves the screen alone (`ImeAwareBackHandler` /
`ImeAwareNavigationBackHandler`, ADR `2026-10-28`).

The draft the task detail flushes on the way out is written by
`TaskDraftWriter` — an application-lifetime scope of its own, not the
screen's. The pop destroys the screen the draft belonged to, so a write on the
screen's own scope would be cancelled by the very pop that asked for it. Every
write of that draft rides the writer's scope — the debounced write of an
ordinary edit too, because the pop that flushes the draft is one of the callers of
the write. The debounce's *timer* stays on the screen's scope and is cancelled with
it. A write that lands after its screen is gone reports to nobody.

The flush is triggered by the entry's own disposal (`DisposableEffect(coordinator)`
→ `onDispose`), so it fires on a pop, on a forward navigation, on leaving the
graph and on a completed predictive gesture — and on nothing else, a cancelled
gesture disposes nothing (#3298). The writes of one task are serialised by a
per-task mutex inside the writer, so a delayed flush cannot land after a newer
edit of the same task and overwrite it; two different tasks never block each
other.

The note editor closes the same way (#2724). It has no "discard" question to ask:
the editor *is* the note — it autosaves into it — so leaving it writes what is on
screen rather than dropping it. The write happens **before** the pop, not on a scope
that outlives it: the editor stays open while the write is decided, so a failed write
is something the user sees (with the text still on screen) and can retry with the next
back press. The question used to sit in front of the back press, and it asked about
text that was about to be written anyway.

On a task in a series the flush writes both fields as two series writes, and both
are issued inside one critical section of the writer's queue.
`UpdateTaskSeriesUseCase` serialises its read-modify-write
with a `Mutex`, so the second write reads what the first one wrote and neither
edit is lost (`FlushKeepsBothFieldsTest`).

ADR `2026-11-28` — the back swipe is the navigation's pop. The follow-up issue
[#3301](https://github.com/gazon1/sing/issues/3301) covered the remaining
screens and has been carried out: the search screen's pop previews, and the
editors keep their handlers because they answer the press themselves — three of
them ask a question, and the note editor writes the draft before it leaves
(#2724).

### What was measured, and where

The preview is a picture, not a state: while the finger is down, the screen is
drawn differently, and the share of the screen's own band that changed is what
the proof measures (`BackGestureDriver`; the measurements are logged under the
tag `BackGestureProof`). A preview that does not run leaves the band at 0.0%;
the threshold is 5%.

| Screen that previews its pop | API 34 | API 35 | API 36 |
|---|---|---|---|
| Search (`SearchScreen`) — #3301 | 96.8% | 55.4% | 37.6% |
| Task detail (`TaskDetailContent`) | 12.5% | 21.0% | 11.8% |
| The root of a nested graph (projects, calendar, notes, settings, search, agenda) | 7.2% | 12.3% | 12.3% |

Every completed gesture delivered its pop **once** on every level: it left the
screen it was on and landed on the screen under it. A second pop would have
gone from the root of the app and closed it — the tests assert the shell's
title after the gesture, and the app was still there. The editors are not
in the table: three of them ask a question, and a question has no preview
(#3301); the note editor writes the draft and leaves (#2724).

The runs: a realme RMX3938 (Android 15, API 35) — hardware; an AOSP emulator
(Android 14, API 34) and a `google_apis_playstore` emulator (Android 16,
API 36) — **not** hardware. The classes are `SearchPredictiveBackTest` (the one
this issue adds), `PredictiveBackTest` (the task detail),
`NestedGraphRootBackTest`, `PrimaryTabRootBackTest`, `EditorBackGuardTest` and
`SearchBackTest` — 34 cases, all green. `SearchBackTest` needs a keyboard that
the API 34 image does not have, so it ran on API 35 and API 36 only.

## Baseline (B0, 2026-10-04, before policy change)

`Nav3StateReselectTest` (7), `Nav3SavedStateTest` (6), `NavSavedStateConfigTest` (4),
`NavKeyRegistrationTest` (4), `DestinationKindTest` (8), `NavigationLabelsTest` (2),
desktop `NavigationFlowTest` (3), `PlatformParityTest` (1),
`OpenTaskFromAgendaFlowTest` (3) — **all green**.
