---
title: Affected-test selection stays custom, measured against module selection and Develocity PTS
status: accepted
date: 2026-12-04
tags: [tooling, testing, ci, gates]
---

# Affected-test selection stays custom

## Context

Issue #3286 asked a question with three candidate answers, and it asked for the
answer to come from repository-specific measurements rather than from another
home-grown selector:

1. keep `scripts/test-impact-map.py` (1028 lines) and simplify it;
2. replace it with **module/task-level selection** — the existing Gradle test
   tasks and tags, without parsing individual Kotlin declarations;
3. adopt **Develocity Predictive Test Selection (PTS)**.

It also demanded that PTS cost, availability and prerequisites be *confirmed,
not assumed*, and that no new dependency, paid service or selector rewrite
appear before the decision record.

The repository's current shape, measured on 2026-12-04 on the development host
(16 vCPU, warm Gradle cache):

| Property | Value |
|---|---|
| Test classes the selector knows | 1032 |
| Production Kotlin files in `shared/src/commonMain` | 1204 |
| Test files under `shared/src` | 774 |
| Selector runtime, full scan of every test class | 0.19 – 0.83 s (≈0.4 s typical) |
| Selector runtime, one change (tree scan + map + population + commands) | 0.02 – 0.82 s |
| `:shared:jvmTest` fast population, whole task | 626 – 628 classes, 5472 tests |
| `:shared:jvmTest` recorded cost in CI (`config/docs/gate-benchmarks.json`, 2026-11-03) | 404 469 ms |
| `:shared:jvmTest` recorded cost, uninstrumented, 16 vCPU (`config/docs/coverage-cost.properties`) | 6 min 44 s |

## Idea

Measure all three against the *same* representative changes, and let the
numbers — not the elegance of a vendor feature — decide. Then say what the
retained script can be *shorter* about.

## Decision

**Keep the custom selector. Do not adopt PTS. Do not replace the selector with
module-level selection.**

- The selector stays as the answer to *which test classes can this change
  break*. Its contract does not change in this decision.
- Module-level selection is **not** a replacement: it answers a different
  question (*which modules' checks have to run*), it is the **conservative
  fallback** the selector is allowed to fall back to, and it stays that way.
- PTS is **not adopted**. It is a commercial capability whose prerequisites this
  repository does not have, and whose eligibility only a human with the
  organisation's Develocity account can confirm.
- The full/nightly suite stays the safety net, unchanged.
- The retained script has removable logic, and it is named — #3371 owns the
  deletions, #3285 owns the source-root consolidation.

## What was measured

### Selection cost

The selector's own runtime is negligible next to a Gradle run: a full scan of
all 1032 test classes takes 0.19–0.83 s, and answering one change takes
0.02–0.82 s. There is no argument here about the selector being *slow*.

### Selection quality, per representative change

`selected` = classes the map claims; `kept-fast` = those the `fast`
population runs; `dropped` = claimed but outside the population; `tasks` =
Gradle commands emitted.

| Change | selected | kept-fast | dropped | tasks | selection time |
|---|---|---|---|---|---|
| `feature/archive/ArchiveViewModel.kt` | 88 | 71 | 17 | 3 | 0.28 s |
| `core/ui/DraftState.kt` | 163 | 133 | 30 | 4 | 0.57 s |
| `core/ids/IdGenerator.kt` | 87 | 71 | 16 | 3 | 0.27 s |
| a changed test file | 33 | 22 | 11 | 3 | 0.17 s |
| a document | 0 | 0 | 0 | 0 | 0.02 s |
| `shared/build.gradle.kts` | 0 | 0 | 0 | 0 | 0.02 s |
| an Android resource | 24 | 15 | 9 | 3 | 0.10 s |

Two of those rows are the interesting ones, and both are *findings*, not
disasters:

- **A document change selects nothing** — correct, and reported as an answer
  (`the change selects no test class`) rather than as an error.
- **`shared/build.gradle.kts` also selects nothing.** The `buildFiles` tree
  covers the root `build.gradle.kts` and `settings.gradle.kts`, not a
  module's own build file. The module-level plan for the same path selects
  **11 tasks including the whole `:shared:jvmTest`**, so the two strategies
  disagree exactly where a build file changed. This is a real false-empty gap
  in the selector, and it is filed in #3371 with the fix, not smoothed over
  here.

### Which rule does the work

Over a random sample of 40 production files in `shared/src/commonMain`:

- the **scope** rule (a change in a scope claims the tests of that scope)
  matches 36 classes on average and is the rule that carries the selection;
- the **mention** rule (a change in a named class claims the tests that
  mention it) adds classes beyond scope and tree-wide gates for **9 of the 40
  files — 47 classes in total**, and those are the cross-scope couplings
  (`MapFileSystem.kt` alone adds 16);
- **4 of the 40 files have no scope-matched test at all**, so for them the
  mention and tree-wide rules are the only thing that selects anything.

So neither rule is decorative: scope carries the weight, mention is the
cross-scope net, tree-wide is what keeps the architecture gates honest.

### Custom selection vs module-level selection, same change

For `core/ui/DraftState.kt` (133 fast classes across 4 filtered tasks) against
the module-level plan for the same path (11 unfiltered tasks, including
`:shared:jvmTest`, `:desktopApp:test`, `:mcp-server:test`,
`:shared:testAndroidHostTest`, `:androidApp:assembleDebug` and four detekt
tasks), measured back to back on the same host:

| Strategy | Tasks | `:shared:jvmTest` classes run | Wall clock |
|---|---|---|---|
| Module-level | 11 (unfiltered) | 626 | **607 s** |
| Custom selector | 4 (filtered) | 53 | **526 s** |

The wall-clock gap is 13%, and the reason is worth stating plainly: **on this
repository the affected lane is dominated by compilation and by the tasks the
selector does not own (detekt, `assembleDebug`), not by test execution.** The
`archTest` task alone took 4 min 42 s of the selector's 526 s, and
`:desktopApp:test` 3 min 7 s.

The honest conclusion is therefore *not* "the selector saves 80 % of the build".
It is:

- the selector runs **53** of the 626 `:shared:jvmTest` classes — the class
  count, not the clock, is where the narrowness shows;
- module-level selection is **not cheaper**, and it is **not more accurate**:
  it runs everything in a module, including the tests of four unrelated
  features;
- module-level selection is *conservative*, and that is the property worth
  keeping — it is what the selector falls back to.

### Develocity PTS

Facts, from the vendor's own documentation (Develocity Predictive Test
Selection User Manual) and the vendor pricing page:

| Fact | Source |
|---|---|
| PTS is an **extension** of Develocity: "may not be enabled for your installation. Please contact your customer representative to enable this extension." | vendor PTS manual, *Prerequisites* |
| Requires **Develocity 2022.2+**, the **PTS extension**, the Develocity Gradle plugin, a Develocity server, and **Build Scans published with task input files**; builds need an access key with the "Use Predictive Test Selection" permission | vendor PTS manual, *Prerequisites* |
| Requires **JUnit Platform**; supports JUnit 3/4, Spock, Kotest, TestNG, jqwik, ArchUnit | vendor PTS manual |
| Compatible with Gradle 5.4+, the `Test` task and subclasses, **including Android unit test tasks — but not most Android device tests** | vendor PTS manual |
| After the extension is enabled, **"recent build data must be processed to construct the prediction model… may take up to 3 days"** | vendor PTS manual, *Prerequisites* |
| PTS is a commercial Develocity capability; the pricing page presents it with a Start free trial call to action, and the rendered page text exposed no per-build or per-committer price for it | gradle.com/pricing |

Against *this* repository:

- **There is no Develocity integration at all.** No `com.gradle.develocity`
  plugin is applied in any build file, no Develocity server URL is configured
  anywhere, and no workflow publishes a Build Scan. The repository produces
  **zero** Build Scan history — nothing for a model to learn from.
- **So PTS has no model to start from**, and the first weeks would be spent
  standing up a server and publishing scans before any prediction exists — and
  the model itself needs up to 3 days of history once the extension is on.
- **The repository's JUnit setup is compatible**: `:shared` runs JUnit
  Platform (Jupiter), with the Vintage engine for the Robolectric
  `androidHostTest` tier. PTS supports JUnit 3/4 classes on the platform.
- **The device tier would not be covered anyway**, which matches the issue's
  own constraint: Android device/instrumentation tests stay as they are.
- **Eligibility and price cannot be confirmed from here.** The vendor states
  the extension is enabled by a customer representative for the installation;
  whether this organisation has a Develocity agreement that includes PTS, and
  at what price, is a fact only a human with the account can state. **This
  decision does not assume it.** Adopting PTS is therefore out of scope until
  someone answers that question — and if the answer is yes, PTS would arrive
  with a Develocity server and a scan-publishing pipeline, which is a much
  larger change than this issue.

**What is confirmed, and what is not.** The issue asks that PTS cost,
availability and prerequisites be *confirmed rather than assumed*. Split
three ways:

| Fact | Status |
|---|---|
| PTS prerequisites (Develocity 2022.2+, the extension, the Gradle plugin, a server, Build Scans with task input files, JUnit Platform, up to 3 days of history to train a model) | **Confirmed** from the vendor manual |
| PTS compatibility with this repository's JUnit setup (Jupiter + Vintage for Robolectric) and its non-coverage of Android device tests | **Confirmed** from the vendor manual and read against this repository's build files |
| PTS cost and eligibility **for this organisation's account** | **Not confirmed — open, human-owned.** The vendor sells the extension through a customer representative; no price for this account is published. Nothing in this repository substitutes for that answer. |

The consequence is deliberate: because the account-side answer is missing, the
decision is *not adopted*, and the missing answer is written down as missing
rather than assumed either way.

## Rationale

- **Measure the same change three ways.** Comparing a selector against a vendor
  feature on the vendor's marketing numbers is how a paid dependency gets
  adopted by accident. The same 133 classes and the same 11 tasks, on the same
  host, at the same time, is a comparison that can be wrong in only one
  direction.
- **Module-level selection is not a cheaper selector, it is a different
  question.** It runs whole modules; it cannot exclude the tests of the four
  features it shares a module with. It is exactly what the repository wants as
  a *fallback*, and exactly what it does not want as a *replacement*.
- **PTS's prerequisites are the decision.** A predictive selector that needs
  build history this repository does not produce is not a faster selector
  today; it is a server, a plugin, a scan pipeline and a licence first, and a
  selector afterwards. The issue's own acceptance criteria demand that
  eligibility be confirmed rather than assumed — so the decision is *not
  adopted*, and the reason is written down where the next person will find it.
- **The safety net is what makes a narrow selection defensible.** The nightly
  and scheduled runs execute the full population, so a false negative in the
  affected lane is a lost signal, not a lost gate. That is the property that
  lets the selector be narrow.
- **Say what is wrong, not only what is right.** The `shared/build.gradle.kts`
  gap is a false empty: the selector claims no test class where the
  module-level plan claims 11 tasks. Naming it, measuring it and filing it
  (#3371) is more useful than a decision record that only lists strengths.

## Consequences

- **The selector stays, and its contract does not change.** The pre-push hook
  and the CI `changes` job keep asking the same question and get the same
  answer.
- **The custom lane remains narrow on purpose.** 53 of 626 classes on
  `:shared:jvmTest` for a representative change, with the full population
  still running on the schedule and on demand.
- **The module-level plan remains the fallback** for anything the selector
  cannot compute — an unresolvable base reference is an error, not an empty
  selection, and the caller then has the coarse plan available.
- **Concrete deletions are named, not promised vaguely** (#3371):
  `READ_TREES` (a constant nothing reads) and `_reads_changed_tree()` (a
  function with no caller) go; the source-root tables move to the canonical
  inventory of #3285; the duplicated tree markers in `TREE_WIDE_MARKERS` and
  `ROOT_MARKERS` are considered for one table.
- **The build-file false empty is filed** (#3371) with the fix and the test
  that must catch it.
- **PTS stays on the table with a condition attached.** If the organisation
  confirms a Develocity agreement that includes PTS, the next step is a
  Develocity server and Build Scan publishing — and only then a PTS
  evaluation, using the vendor's own PTS Simulator against historical
  changes. Until then, nothing about the build changes.
- **The nightly full-suite safety net is untouched** — it was never the thing
  under evaluation, and it stays the answer to "is the change actually good".

## Links

- Issue #3286 — this decision
- Issue #3371 — the deletions and the build-file gap
- Issue #3285 — the canonical source-root inventory
- `scripts/test-impact-map.py` — the retained selector
- `scripts/changed-modules.py` — the module-level plan, and the fallback
- `config/test-populations.properties` — the populations
- `config/docs/gate-benchmarks.json`, `config/docs/coverage-cost.properties` — the recorded costs
- `docs/testing/gate-costs.md` — the cost table
- `docs/decisions/2026-10-22-the-test-cycle-has-a-map.md` — why the map exists
- Vendor PTS manual: https://docs.gradle.com/develocity/legacy/predictive-test-selection/
- Vendor pricing: https://gradle.com/pricing/
