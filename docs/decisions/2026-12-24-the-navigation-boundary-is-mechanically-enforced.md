---
title: "The navigation boundary is mechanically enforced: two sanctioned paths, and the stack is not a screen's business"
date: 2026-12-24
status: accepted
tags: [navigation, nav3, architecture, compose]
---

# Context

Sing has two navigation levels, and they are deliberately different:

- **intra-feature** — a screen inside a nested graph navigates within that graph
  through its own typed navigator (`LocalTasksNavigator`, `LocalProjectsNavigator`,
  `LocalNotesNavigator`, `LocalAgendaNavigator`, …);
- **cross-feature** — a screen that needs another feature's destination uses the
  app-level callback, `LocalAppNavigator`.

That is a good, deliberately small API. The problem was that the boundary was a
convention: nothing stopped a feature screen from importing `Nav3State`, holding a
`NavBackStack` and pushing onto it. The import would look like any other import,
the code would compile, and the screen would quietly own a piece of navigation that
the graph owns — the stack would not be the graph's stack, the Back behaviour would
diverge, and the mistake would surface as a bug rather than as a failed build.

The audit that started this found the convention already held in the tree: no
feature presentation file outside the navigation packages named the Navigation 3
runtime, `Nav3State`, `NavBackStack` or the app's `Navigator`. The one file that
did — the auth feature's deep-link matcher — was navigation infrastructure filed
outside the navigation package, and it moved into
`feature/auth/presentation/nav/`, where the other two features' deep links already
live.

# Idea

Make the boundary a gate instead of a convention, and let the gate tell the
infrastructure from the UI.

# Decision

**A feature screen does not name the Navigation 3 runtime or the app's
stack-mutating navigation infrastructure. It navigates through its feature's typed
navigator, or through `LocalAppNavigator` for a cross-feature destination.**

- **Forbidden in feature UI** (everything under `feature/<feature>/**` outside the
  navigation packages): any type of `androidx.navigation3`, and the app's own
  `Nav3State`, `LocalNav3State`, `Navigator`, `AppNavStacks`, `Nav3SavedState`
  and `rememberAppNavBackStack`.
- **Allowed — navigation infrastructure**: `feature/nav/**` (the route keys, the
  state, the policy, the entry contributors) and
  `feature/<feature>/presentation/nav/**` (the graph, the typed navigator it
  provides, the feature's deep-link matcher). The app shell owns the outer display
  and is outside the rule by construction.
- **Still allowed in feature UI**: the app's own route types (`AppDestination`,
  `TasksRoute`, `NotesRoute`, …) and the app-level callback
  (`LocalAppNavigator`, `NavCallbacks`). Cross-feature navigation is a supported
  use case, not a violation.
- The gate is an architecture test over the production sources — the project's
  existing architecture-test infrastructure (Konsist for the `commonMain` roots,
  the Kotlin compiler's own parser for the syntax tree), not a new static-analysis
  framework and not a repository-wide string scan. It reads *uses*, not imports: a
  name written in full (`androidx.navigation3.runtime.NavBackStack`) and an aliased
  import are uses too, and a comment or a string that names a type is not. A star
  import does not hide a use either: the gate reads the names the file uses out of
  the package the star names and refuses the forbidden symbol among them — the star
  import itself is not the offence, so the sanctioned symbols it brings
  (`LocalAppNavigator`) stay allowed. A declaration of the same name shadows the
  import only where the declaration is visible: a class declared inside a function
  hides the import inside that function and nowhere else, so a declaration cannot
  be used as a hiding place for a use elsewhere in the file. It carries a control: a
  deliberately wrong source (a feature screen that holds a `NavBackStack` and
  reaches for `Nav3State`) has to be refused, and the sanctioned paths have to stay
  allowed.

# Rationale

- The boundary is only worth having if it is enforced. A convention that only
  reviewers remember is a convention that decays the first time it is inconvenient.
- A screen author should not have to know how Navigation 3 stores a stack. The
  typed navigator is the whole API a screen needs; the stack is the graph's
  business, and the graph is the one thing that may hold one.
- The exemption for the navigation packages is not a loophole for screens: a graph
  *is* navigation infrastructure. A rule that prohibited it would prohibit the
  architecture instead of protecting it.
- The gate had to be able to fail. The control sources exist because a rule that
  cannot fire reports green exactly like a rule that is satisfied — the failure
  mode every architecture gate in this repository is written against.

# Consequences

- A feature screen that wants to navigate within its own graph calls
  `tasksNavigator.openDetail(taskId)`; a screen that wants another feature's
  destination calls the app-level callback. Both keep working, and both are
  covered by the existing behaviour tests.
- A feature that adds a deep-link matcher files it under
  `presentation/nav/`, like `AgendaDeepLink` and `TaskDeepLink` already are.
- The `Navigator` class stays the app-level implementation behind
  `LocalAppNavigator`; it is no longer reachable from a feature screen, so the
  policy it applies cannot be bypassed by a screen that skips the callback.
- The rule covers the common sources of every production module *and* the platform
  production roots (`:shared`'s `jvmMain`, `androidMain` and `jvmAndroidMain`, and
  `:desktopApp`'s `main`) — the platform roots hold feature code too, so a screen
  that lives there is feature UI like any other. The app shell is outside the rule
  by construction, not by exemption.

# Links

- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/NavigationBoundaryTest.kt` —
  the gate and its controls.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/LocalAppNavigator.kt` —
  the app-level callback every screen may use.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/NavigationPolicy.kt` —
  the policy the app-level navigator applies.
- `.agents/skills/singularity-todo-nav3-nested-graphs/SKILL.md` — the two
  sanctioned paths, in the skill that documents the nested-graph pattern.
- `docs/navigation.md` — the map of every destination and who opens it.
- `docs/decisions/2026-10-04-navigation-policy.md` — the policy itself.
