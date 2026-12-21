---
title: The detekt gate runs with type resolution
date: 2026-12-12
status: accepted
tags: [detekt, tooling, gates, build]
---

## Context

The detekt plugin (2.0.0-alpha.6) registers, for every Kotlin compilation of a module, a
task that runs the analysis **with that compilation's classpath** — `:shared:detektMainJvm`,
`:shared:detektTestJvm`, `:shared:detektMainAndroid`, `:androidApp:detektDebug`, and so on.
The rules that need a resolved symbol — everything marked `dev.detekt.api.RequiresAnalysisApi`
in detekt 2 — is SKIPPED without one.

The task this repository gated on, `:module:detekt`, is the plugin's **plain aggregate**: one
task over the module's source list, with no classpath at all. So the analysis rules never ran
here. `UnusedPrivateFunction`, `UseOrEmpty`, `NoNameShadowing`, `LongParameterList`,
`ElseCaseInsteadOfExhaustiveWhen` and the rest of that family were dead code in the gate: the
detekt verdict was the light analysis and nothing else.

The plugin also registers light per-source-set tasks (`detektMainSourceSet`, …). They carry a
classpath either, and they are not what the gate runs.

Issue **#2449** owns this migration. It names ADR `2026-11-04-detekt-runs-without-type-resolution`
as the entry that documents the gap; **no such file exists in this tree** (`docs/decisions/`
holds nothing with that name), so this entry records the state that entry was meant to record
and supersedes it by content. Nothing is amended here, because there is nothing to amend.

## Idea

Run the analysis rules against each compilation's own classpath, inside the gate entry every
script in this repository already calls, and keep the light run as the fast, narrow loop.

Two things make that more than a task-list edit:

* the typed run and the light run **do not report the same findings**, so they cannot share a
  baseline — the typed run reports everything the light one reports, plus the findings of the
  rules the light one skips;
* a compilation whose source set is analysed by **no** typed task is a hole, and a silent hole
  is exactly the defect this change exists to remove.

## Decision

### 1. The typed tasks are wired into `:module:detekt`, from the module that owns them

`build.gradle.kts` finds, for every module with the detekt plugin, the plugin's
type-resolution tasks — the `Detekt` tasks that are neither the plain aggregate nor the
per-source-set light ones — and makes `:module:detekt` run them as its finalizers.

The gate entry every script uses (`hk.pkl`, `.github/workflows/ci.yml`, `check.sh`, the
pre-push hook, `just detekt`) is `:module:detekt`. The analysis is wired into **that** task and
not into a new task nobody calls: a gate that lives in a task the reader does not know about is
a gate that does not run.

**The wiring is project-local.** It runs in the module that owns the tasks:
`plugins.withId("dev.detekt")` fires when the plugin is applied, and `afterEvaluate` fires when
the module's build script has said everything it has to say. Nothing walks the projects of the
build and changes the tasks of another project.

**There is no lifecycle listener.** `gradle.projectsEvaluated` is not supported by the
configuration cache, and this repository runs with `org.gradle.configuration-cache=true` and
`org.gradle.configuration-cache.problems=fail` — a build that registers one cannot store its
configuration cache entry. The wiring is a callback of the module that owns the tasks, which is
what the configuration cache supports. Measured: `./gw help --configuration-cache` stores an
entry and the next run reuses it; `./gw :shared:detekt --configuration-cache` stores one and the
next run reuses it.

**Nothing in the state of a task holds a `Project`.** The baseline path and the source filter
of a task are computed by objects that hold paths, names and flags, and by nothing else: a
lambda written inside the wiring block would close over that block, and over the `Project` it
lives in, and a `Project` in the state of a task is not serializable. That is why the routing is
done by small classes (`DetektBaselineRouter`, `CreateBaselineRouter`, `NotGeneratedSource`)
and not by lambdas.

### 1a. The typed tasks are FINALIZERS of `:module:detekt`, not its dependencies

Gradle does not run a task whose dependency failed. `--continue` does not change that — it keeps
the **independent** tasks going, and a task that depends on a failed one is not independent of it.
With a plain `dependsOn`, a finding in `detektMainJvm` would skip `detekt` itself, and the module
would lose two things at once: the light verdict, and the corrections `--auto-correct` makes. A
finding nobody could correct anyway would cost the correction of the finding that could be
corrected — and the correction is the whole point of the correction step.

A **finalizer** runs when the finalized task is done, failed or not. So the light analysis always
runs, the typed analysis always runs, and the gate is the verdict of both. Measured with a planted
`runCatching` in a suspend function: `:shared:detekt` runs and reports, `:shared:detektMainJvm`
runs afterwards and fails the build, and the build fails.

### 1b. The auto-correct is a Gradle property, not a command-line option

`--auto-correct` is a **task** option: it reaches the task it is written next to and no other
task. The typed tasks are other tasks, so the command line cannot reach them. The property
`detekt.autoCorrect=true` reaches the detekt extension of the module, and the extension is the
convention of **every** detekt task of that module — the aggregate and the typed ones alike.

The property reaches the per-compilation tasks as well, and the command line cannot: the typed
tasks are other tasks, and the correction of a typed finding is a correction like any other.

The CI correction runs one Gradle invocation per module — the shape ADR
`2026-10-17-detekt-auto-correct-works-use-it` measured and requires, because a command-line
option reaches only the **last** matching task of an invocation, so one invocation over many
modules corrects every module but the last and nobody notices. Measured with an init script that
prints the property of every detekt task: without the property every task reads
`autoCorrect=false`; with `-Pdetekt.autoCorrect=true` the aggregate and both typed tasks of
`core-base` read `autoCorrect=true`.

### 2. Generated sources are excluded from the typed run

The plugin gives a compilation task the source directories of its source sets, and those include
the directories KSP and the Compose resource generator write into `build/`. The plain task never
saw them — its source list is `src/` — and they are not code a developer wrote. The typed tasks
filter their source down to what is outside the module's build directory.

### 3. One workflow: per-compilation outputs, one merged baseline, a check in the gate

`config/detekt/baseline-<module>-typed.xml` holds the typed findings of that module. It is a file
of its own, and it is ratcheted by the same shrink-only check as the light baseline
(`scripts/check-baseline-ratchet.py` watches `config/detekt/baseline-*.xml`).

One file per module, not per compilation: a baseline entry is a rule and a signature, not a
compilation, so the union of the compilations' findings is exactly what one file has to hold.

The workflow is one, and Gradle owns its sequence:

| Task | What it does |
|---|---|
| `:module:cleanDetektBaselineOutputs` | removes the outputs of the create-baseline tasks, before they run |
| `:module:detektBaseline<Compilation>` | the plugin's own task: runs the analysis of one compilation with `--create-baseline` |
| `:module:mergeDetektTypedBaselines` | runs those tasks and merges what they wrote into the module's typed baseline |
| `:module:checkDetektTypedBaselines` | runs the same tasks and COMPARES the result with the committed baseline |
| `detektTypedBaselines` (root) | the merge, over every module |
| `checkDetektTypedBaselines` (root) | the check, over every module |

**No committed baseline is ever written by a task.** The per-task outputs are redirected into
`<module>/build/detekt-baselines/<module>/typed/<task>.xml` — one file per task, because two
compilations of the same name (the JVM `main` and the Android `main`) would otherwise write to
the same file and each replace the other's findings. The LIGHT create-baseline tasks are
redirected the same way, into `.../light/`: a baseline task that writes into `config/detekt/`
overwrites a committed baseline, and a baseline nobody reads is not worth the risk.

**The outputs are removed before every run, and that is a task of its own.** The merge reads the
files the create-baseline tasks wrote, and "no file" is how it learns that a task found nothing
— so a file that is LEFT OVER from an earlier run is read as the result of this one. A
compilation whose sources are gone has no findings any more, and its finding would keep
suppressing itself in the committed baseline; the check would accept the stale result as fresh.

So `:module:cleanDetektBaselineOutputs` removes the directories the create-baseline tasks write
into, and the create-baseline tasks DEPEND on it. The removal cannot live in the action of the
create-baseline task itself: the source of such a task is `@SkipWhenEmpty`, a task whose source
is empty does not run its action, and the removal would not happen either. The dependency makes
the removal happen first, whatever the task itself does.

Gradle cleans up stale outputs of a task it re-runs, and a task with an empty source and a
previous output is re-run for that reason — but the build does not lean on it. Whether the task
is skipped, re-run or up to date is Gradle's business; what the merge reads is the output of
the run that just happened, and the file of the run before it is not there to be read.

**The list of modules is the build's, not the script's.** `scripts/gen-detekt-typed-baselines.py`
takes `--module <name>` and has no list of modules of its own: a module the build declares is in
the workflow from the build, and a module the build does not declare is not in it. A generator
that carried its own list would be a second source of truth, and the module it forgot would be
the module nobody checks.

**The check is in the gate.** The `detekt` job of `.github/workflows/ci.yml` runs the root
`checkDetektTypedBaselines` after the analysis it judges. The root task reaches every module
the build declares, so CI names one task and the list of modules stays in the build — CI does
not carry a list of modules of its own either. A finding the committed baseline does not cover is
a finding the analysis reports and the build fails on.

**The check asks for COVERAGE, not for equality** — and that is a separate decision, made after
the equality turned out to be unattainable: see
`2026-12-13-the-typed-baseline-check-asks-for-coverage.md`.

The entries are copied **verbatim**, trailing spaces included. Detekt matches a baseline entry
against the finding's signature as it stands, and the signature of a KDoc finding carries the
space that follows the text — a stripped entry does not match, and the finding the baseline was
written for comes back as a new one.

**The hand-written suppressions are not the generator's.** The `ManuallySuppressedIssues` section
of a baseline is written by hand: it carries the comment that says WHY each entry is there, and a
comment is not data a generator can rebuild. The generator owns the findings and keeps that
section as it is, byte for byte — a generator that replaces it would silently drop a suppression,
and a dropped suppression is a finding that comes back with no explanation. The check renders the
file the way the merge writes it, so a hand-written section is not read as a finding of a run.

### 4. A compilation no typed task analyses fails the build BY NAME

The wiring reads the Kotlin model of the module (`KotlinAndroidExtension` for the Android
application, `KotlinMultiplatformExtension` and `KotlinSingleTargetExtension` for the KMP and
single-target modules) and lists the compilations of every JVM and Android target. Every one of
them must have a type-resolution task and the create-baseline sibling of that task; a
compilation that has neither makes the build fail with the compilation named.

The check is per COMPILATION: every compilation of every target the plugin analyses must have a
type-resolution task and its create-baseline sibling, and a compilation that has neither makes
the build fail with the compilation named.

The model is checked against the tasks in the OTHER direction too: a task the model says analyses
a compilation and that carries no classpath, and a task the model says analyses nothing and that
carries one, are both build errors, by name. The classpath is read lazily — the classpath of a
task cannot be resolved while the build is being configured, Gradle refuses that — so the check
happens when the task's own inputs are read.

A **target the plugin does not analyse with a classpath is a build error too.** The repository has
no iOS and no JS, and a target that appeared without a typed task would leave its source sets
outside the gate without a word — the same silent hole this wiring exists to remove. The gate
covers the JVM and the Android JVM targets; a new platform needs a decision, not a skip.

The **common** target of a multiplatform module is not such a target: it holds no source of its
own — `commonMain` belongs to the platform compilations, and that is where it is analysed — and
the plugin registers no task for it. Only the platform targets are asked about.

The list is read from the build rather than written by hand, because a hand-written list is
exactly the thing that goes stale: a new compilation would be added to the build and to no list,
and the gate would keep saying it covers everything.

### 4a. The names of the typed tasks come from ONE adapter, and the version it mirrors is pinned

The plugin registers two tasks per compilation — the analysis task and the create-baseline
sibling — and it names them by its own convention: the compilation, and the target it belongs
to, with the first letter capitalised (`detektMainJvm`, `detektBaselineMainJvm`). The plugin
hands that convention to nobody: there is no API that says "the task of this compilation is
called that". So the convention is written down **once**, in `DetektTaskNaming`, and nowhere
else. A second copy of it is a second thing to keep in sync with the plugin, and the second copy
is the one that goes stale.

**The version the adapter was written against is pinned.** The convention is not a promise the
plugin makes, it is what the plugin happens to do in the version this build uses. A plugin that
renamed its tasks would leave the adapter pointing at tasks that do not exist, and the build
would fail with a message about a MISSING TASK — a message about the wrong thing, pointing at
the wrong file. So the version is declared in the adapter and the build refuses to run with a
different one until the adapter has been looked at again: the message names the version that is
in use, the version the adapter was written for, and what has to be checked when they differ.

The adapter is the only place that knows the spelling; the discovery itself is the model of the
build. The Kotlin model says which compilations a module has, the adapter says what the task of
a compilation is called, and the two are compared **both ways**: a compilation with no task is a
build error, and a detekt task that is neither the plain aggregate, nor the task of a source set,
nor the task of a compilation the model names is a build error too — a task the gate does not know
about analyses sources nobody judges.

**The shapes are held by fixtures.** The names depend on the shape of the module: a JVM module
names its tasks after the compilation, a multiplatform one after the compilation AND the target,
an Android application after the variant. This build has all three, so a convention that changed
breaks here — and the fixtures make it a check rather than an accident:
`scripts/detekt-typed-fixtures/` holds a module of each shape behind a flag
(`-PdetektTypedFixtures=true`), and `scripts/tests/test_detekt_typed_fixtures.py` says that every
compilation of every shape has its task, that the coverage of every shape passes, that a task
which reads less than its compilation is caught by name, and that a target the plugin analyses no
task for is refused by name instead of skipped in silence.

### 4b. The coverage compares the SOURCE ROOTS, and the comparison is the work of a task

A task that EXISTS does not prove that it analyses the sources of its compilation. In a
multiplatform module the source sets belong to several compilations at once (`commonMain` to the
production compilation of every target, `commonTest` to the test compilation of every target), so
a task can exist and still read less than the compilation it belongs to.

So the coverage compares the two lists: the source roots the **Kotlin model** names for the
compilation, and the sources the **detekt task** reads. The generated directories are excluded on
both sides — they are not code a developer wrote, and the plain run never saw them. A source root
the analysis does not read is a hole in the gate, and the failure names the root.

**The comparison is a task, not a line of the build script.** The sources of a root are the FILES
under it, so the comparison needs the file system — and a build script must not walk the file
system while it is configured: a traversal during configuration is slow, and it makes the
configuration cache depend on files that are the input of nothing. So each compilation has a task
of its own (`detektTypedSourceCoverage<Compilation>`), with its inputs declared, and the root task
`detektTypedCoverage` runs all of them. The roots of an Android compilation are not in the Kotlin
model at all — an Android module has no Kotlin source sets, its sources belong to the variant —
so they are read from the variant, which is where the plugin reads them from too.

An empty compilation is allowed: a compilation that compiles nothing is not a hole, and the
`dev` compilations of `:shared` and `:desktopApp` are exactly that. What is NOT allowed is a root
the analysis skips, and the failure says which root it is.

**The evidence is a task anybody can run.** `detektTypedCoverage` (root) checks the coverage of
every compilation and prints it:

```
Module | Compilation | Task | Classpath | Baseline | Source roots
:shared | main / jvm | detektMainJvm | typed | baseline-shared-typed.xml | shared/src/commonMain/kotlin, shared/src/jvmMain/kotlin
```

One row per compilation of every module that has the detekt plugin. The `Classpath` column says
whether the task carries a compilation classpath (`typed`) or not (`light`); the `Baseline`
column says which file the findings of that task are judged against; the `Source roots` column
says which directories the analysis of that compilation reads.

The check itself is the wiring: a compilation with no typed task fails the build by name, and a
compilation whose sources the analysis does not read fails the build by name too. The table is
the evidence of that check, not a substitute for it.

### 5. A NEW baseline is a bootstrap that is written down

The ratchet is shrink-only: a baseline may lose findings, never gain them. That is the rule for
the baselines that exist — and it says nothing about a baseline that APPEARS. A new baseline was
accepted as it was, whatever its size, so the next new module could add hundreds of findings in
one file without the ratchet saying a word.

So a new baseline has to be **registered**: `config/detekt/baseline-bootstrap.json` names it,
the number of findings it starts from, and why it starts there. A baseline that is not named
there is refused, and a baseline that grew past the number it was registered with is refused too
— the shrink-only rule applies to it from the moment it exists. The thirteen typed baselines this
change introduces are registered there, with their measured sizes and the reason each of them
exists.

The rule is about NEW baselines only: the existing ones keep the rule they had, and the check
does not change for them.

## Measurement

The typed run was measured before it became the default, per rule, module and compilation. The
baseline files are the measurement: `scripts/gen-detekt-typed-baselines.py` writes them, and the
per-compilation files they are merged from are what the create-baseline tasks produced.

| Module | Compilation / variant | Findings | Rules |
|---|---|---|---|
| `shared` | `MainJvm` / `MainAndroid` | 750 | 44 |
| `shared` | `TestJvm` | 268 | 34 |
| `shared` | `HostTestAndroid` | 107 | 23 |
| `shared` | `DeviceTestAndroid` | 105 | 23 |
| `androidApp` | `Debug` | 17 | 5 |
| `androidApp` | `DebugAndroidTest` | 11 | 6 |
| `androidApp` | `DebugUnitTest` | 3 | 3 |
| `androidApp` | `Release` | 2 | 2 |
| `core-database` | `MainJvm` / `MainAndroid` | 16 | 7 |
| `core-domain` | `MainJvm` / `MainAndroid` | 4 | 2 |
| `desktopApp` | `Test` | 13 | 5 |
| `detekt-rules` | `Main` / `Test` | 17 / 2 | 6 / 2 |
| `import-cli` | `Main` | 3 | 1 |
| `mcp-server` | `Test` | 1 | 1 |
| `mvi` | `TestJvm` | 4 | 4 |
| `mvi-consumer` | `HostTestAndroid` / `TestJvm` | 1 / 3 | 1 / 1 |
| `adr-cli`, `adr-core`, `core-base` | every compilation | 0 | 0 |

The delta against the light baseline is the point of the change: `:shared` goes from **157**
baselined findings to **1050**, and the new ones are almost entirely the rules that need a
resolved symbol.

| Rule | Findings |
|---|---|
| `UnusedPrivateFunction` | 355 |
| `UseOrEmpty` | 191 |
| `LongParameterList` | 157 |
| `UseCheckOrError` | 137 |
| `UnusedPrivateProperty` | 129 |
| `ElseCaseInsteadOfExhaustiveWhen` | 117 |
| `UnusedVariable` | 102 |
| `NoNameShadowing` | 99 |
| `LongMethod` | 77 |
| `UnnecessarySafeCall` | 60 |
| `InjectDispatcher` | 59 |
| `Deprecation` | 48 |
| `UnnecessaryFilter` | 48 |
| `CastNullableToNonNullableType` | 47 |
| `EndOfSentenceFormat` | 46 |

The rest of the rules follow, from 42 down to 1 finding each (the full list is the union of the
baseline files, one entry per rule).

**These are baselined, not fixed.** Fixing 893 findings is a different piece of work, and a
baseline that was created by a mass edit of the tree would be worse than useless: it would
carry no reason and it would make the shrink-only ratchet meaningless. They are baselined with
their reasons here, the ratchet holds them, and they are paid down one rule at a time.

## What is NOT resolved

The typed run of `:shared` reports **322 compiler errors** during analysis (317 for the Android
compilation). Detekt prints the count and says the accuracy of the reporting is affected. With
`detekt { debug = true }` the messages are these:

| Count | Message |
|---|---|
| 150 | `unresolved reference 'serializer'` — the `kotlinx.serialization` serializers the KSP plugin generates |
| 22 | `unresolved reference '<name>'` — the Poko plugin's generated accessors (`viewId`, `payload`, `name`, …) |
| 68 | `expect and corresponding actual are declared in the same module` — the KMP `expect`/`actual` declarations of the module |
| 43 | `cannot infer type for type parameter 'R'` — a consequence of the unresolved references above |
| 34 | `has no corresponding expected declaration` |

Two causes, both of them the analysis session rather than the code: the **generated** code is not
on the classpath the session resolves against (the generated serializers and accessors are
written by a compiler plugin into `build/generated/`, and the session reads the compilation's
output, not the plugin's output), and a **multiplatform** module analysed with `-Xmulti-platform`
tells the session that the `expect` declaration and its `actual` live in the same module, which
the session reports as an error.

### Per compilation

The errors are counted per compilation, because a compilation with a clean session has no
accuracy caveat at all. Measured with `detekt { debug = true }` on 2026-12-12:

| Compilation | Analysis API | Compiler errors | What the errors cost the gate |
|---|---|---|---|
| `shared` MainJvm | detekt 2 Analysis API (`KaSession`) | **322** | the findings that need a symbol the generated code provides are not reported |
| `shared` MainAndroid | detekt 2 Analysis API (`KaSession`) | **317** | the same, plus the KMP `expect`/`actual` pair of the module |
| `shared` TestJvm | detekt 2 Analysis API (`KaSession`) | 0 | — |
| `shared` HostTestAndroid | detekt 2 Analysis API (`KaSession`) | 0 | — |
| `shared` DeviceTestAndroid | detekt 2 Analysis API (`KaSession`) | 0 | — |
| `androidApp` Debug / DebugAndroidTest / DebugUnitTest / Release | detekt 2 Analysis API (`KaSession`) | 0 | — |
| `desktopApp` Main / Test / Dev | detekt 2 Analysis API (`KaSession`) | 0 | — |
| `core-database`, `core-domain`, `core-base`, `mvi`, `mvi-consumer`, `adr-core`, `adr-cli`, `import-cli`, `mcp-server`, `detekt-rules` | detekt 2 Analysis API (`KaSession`) | 0 | — |

The last row is the modules whose analysis runs in a plain JVM session: they generate no code
that the session cannot see, so the session is clean. The KMP module is the one that pays: it
generates serializers and accessors, and it declares `expect` in the module that holds the
`actual`.

### The rules whose coverage is incomplete, and why

The rules do NOT all lose the same findings. What a finding needs is a symbol, and the errors
say which symbols are missing:

| Missing symbol | How many | The rules that can lose a finding to it |
|---|---|---|
| the `serializer` of a `@Serializable` class | 150 | the rules that report on a member of such a class: `UnusedPrivateProperty`, `UnusedPrivateFunction`, `UnusedVariable`, `LongParameterList`, `UseOrEmpty` — a finding that resolves the member's TYPE cannot resolve it, and is not reported |
| the accessor of a `@Poko` class | 22 | the same, for the `@Poko` classes |
| the `actual` of the module's own `expect` declarations | 68 | the rules that report on an `expect` declaration — the session reads the declaration as an error, not as code |
| the type parameter of a call whose argument type is unknown | 43 | a consequence of the three rows above: `cannot infer type for type parameter 'R'` is the unresolved reference, one step on |
| the `expect` declaration of a generated resource accessor | 34 | the same, for the Compose resource collectors |

The rules that do NOT need a resolved symbol — the light rules, the formatting rules, the ones
that read the tree — are not affected at all: they run in every compilation, with or without
the errors. The typed rules run in every compilation too; what the errors cost is the ACCURACY
of a subset of their findings, not their presence.

What that means in practice: the analysis rules still run, and they report the findings listed
above, but a finding that depends on a symbol only the generated code provides is not reported.
The measurement is therefore a **lower bound**, not a complete census. That is stated here
rather than left for the reader to discover from a log line.

The source sets the gate does **not** cover are recorded rather than skipped silently:

* `androidApp/src/pro` — the pro sources join the `main` source set only under
  `-PwithPro=true`, so the typed run analyses them only in that build. In the default build they
  are not compiled at all, and the light run still lints them (the module's source list names
  them unconditionally). The analysis rules therefore do not judge the pro sources in a default
  build — and the pro flavour is not built in a default build either.
* `androidApp/src/debug` — **is** covered: the module's source list names it for the light run,
  and the `Debug` variant's compilation carries it for the typed run. Its findings are in the
  typed baseline (`MapGetWithNotNullAssertionOperator`, `UseOrEmpty` and others in
  `DebugSeedActivity.kt`).
* `detektChanged` — the fast loop behind `just lint-changed` — still runs the **light** analysis
  on the changed files. It is a scoped task over a file list, and the plugin gives it no
  classpath; the module gate is where the analysis runs. A finding only the analysis rules can
  see is therefore minutes late rather than immediate, which is the price of a fast loop.
* The rules that are switched off in `config/detekt/detekt.yml` stay off. The typed run does
  not switch a rule on; it runs the rules the config already declares.

## `NoRunCatchingInSuspend` and the Detekt 2 Analysis API

Issue #2449 asks for the Detekt 2 Analysis API to be evaluated for the custom rule, and for
the K1 `BindingContext` path to stay closed (detekt 2 removed it).

**What detekt 2 ships.** `dev.detekt.api.RequiresAnalysisApi` marks the rules that need a
resolved symbol; `org.jetbrains.kotlin.analysis.api.analyze { }` and `KaResolver.resolveToCall` /
`resolveSymbol` ship in `detekt-kotlin-analysis-api(-standalone)`, and detekt's own rules use the
`KaSession`. `detekt-test-utils` has a `KotlinAnalysisApiEngine` for the test harness.

**What it would give the rule.** `NoRunCatchingInSuspend` decides three things by name:
whether a lambda's owner takes a `suspend` lambda, whether it is an inline lambda, and whether
the `runCatching` it found is `kotlin.runCatching` at all. Resolution answers all three
exactly: `Flow.map`'s transform **is** a suspending lambda while `Sequence.map`'s is not, a
custom `forEach` in another file is not the stdlib's inline `forEach`, and a receiver-qualified
member with an allowlisted name is only the stdlib function if it resolves to it.

**Why the migration is deferred, not rejected.** The rule is a PSI rule over a module whose
typed analysis session reports **322 compiler errors** — the `expect`/`actual` declarations and
the generated serializers described above. A resolution-based rule inherits the accuracy of that
session: it would report *fewer* findings than the PSI rule on the same tree, and the difference
would not be visible. The measured result would look like a rule that got quieter, when what
happened is that the session could not see the symbols.

So the decision is: **the PSI rule stays**, and it stays testable without a classpath
(`detekt-rules/src/test/.../NoRunCatchingInSuspendTest.kt` covers `Flow.map` vs `Sequence.map`,
the stdlib inline calls, custom same-name extensions and members, suspend boundaries and ordinary
and deferred callbacks). The migration to the Analysis API is **deferred until the session this
repository analyses with is clean enough for its silence to mean something** — that is, until the
compiler errors above are gone. When it happens, it is one rule at a time, with the corpus above
as the contract.

## Consequences

* The detekt gate now executes the analysis rules. The verdict it produces is the typed one for
  the typed tasks, and the light one for the plain aggregate — both, and the light one is no
  longer the whole verdict.
* The gate is roughly twice as expensive as it was: the light aggregate still runs, and the
  typed tasks run beside it. The CI detekt job's timeout is raised from 25 to 40 minutes to
  cover it, because a job that overruns its cap is a job that is stuck, not one that is busy —
  and a timeout that kills the analysis half-way through is a timeout that reports a verdict
  nobody asked for.
* 893 new findings are baselined with the reasons above. They are debt with a name, and the
  shrink-only ratchet holds them: the typed baseline may shrink, never grow.
* The typed baseline of a module is written by a script, not by hand. `scripts/check-baseline-ratchet.py`
  watches it like any other baseline, and `checkDetektTypedBaselines` fails when the committed
  file does not cover what the create-baseline tasks found.
* The check of that baseline is part of the gate: the `detekt` job of `.github/workflows/ci.yml`
  runs it for every module the build declares, in the same job that judges detekt. The check is
  a second run of the analysis — the price of a baseline that is known to describe the tree
  rather than a baseline that is hoped to.
* The build does not walk the file system while it is configured: the coverage of the source sets
  is checked against the Kotlin model, and the tasks are found by name. A traversal during
  configuration is slow, and it makes the configuration cache depend on files that are the input
  of nothing. The comparison of the source roots — the one check that needs the files under a
  root — is the work of a task, with its inputs declared.
* The names of the typed tasks are the plugin's convention, and the convention is pinned to the
  version it was read from: a new detekt version makes the build say so, by name, before the
  wiring points at tasks that do not exist. The fixtures of the three module shapes hold that
  convention in place.
* A new baseline has to be registered in `config/detekt/baseline-bootstrap.json`, with the
  number of findings it starts from and the reason it starts there. A baseline that appears
  without that is refused, and one that grows past its registered size is refused too.
* The outputs of the create-baseline tasks are removed before every run of the workflow, by a
  task the create-baseline tasks depend on. A file left over from an earlier run is not the
  result of this one, and the merge does not read it: a finding of a compilation that has no
  sources any more stops suppressing itself the moment the sources are gone.
* The wiring is compatible with the configuration cache, and that is a property of the build,
  not of a flag: no lifecycle listener, no `Project` in the state of a task, no traversal of the
  file system during configuration.
* The measurement is a lower bound. The 322 compiler errors of the `:shared` session are the
  known reason, and they are recorded here rather than left in a log.

## Links

* #2449 — the issue this implements
* #3032 — the custom rule that consumes the analysis, and the one whose evaluation is recorded
  above
* `2026-10-05-two-psi-blind-spots-and-androidapp-detekt` — the ADR that recorded the light-analysis
  gap and the `src/debug` backlog entry
* `2026-10-05-positive-tests-for-every-detekt-rule` — the corpus the PSI rule is held to
* `2026-09-26-detekt-baseline-established` — the baseline and the ratchet
* `2026-11-02-ktlint-cli-replaces-the-detekt-formatting-layer` — why detekt owns the semantics
  and ktlint the layout
* `docs/architecture/quality.md` — what the gate runs, and where its findings land
