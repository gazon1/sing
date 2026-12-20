---
title: "The static gate inventory keeps only checks that protect a concrete invariant"
date: 2026-12-03
status: accepted
tags: ["ci", "gates", "tooling"]
issue: "#3350"
---

# The static gate inventory keeps only checks that protect a concrete invariant

## Context

Issue #3350 found 89 `GateSpec` entries in `scripts/src/sgate/commands/_registry.py`.
The inventory mixed four different kinds of thing:

- product, build, data and release invariants (Room schema, migrations, coverage
  floors, Maestro contracts, Supabase schema, provenance and licence boundaries);
- focused checks for real scripts and for workflow syntax;
- governance and meta checks, whose only failure mode was “two prose documents
  disagree” — registry agreement, generated registries, published cost
  freshness, recorded CI jobs, catalogue inventories, issue and review
  inventories;
- expensive or environment-sensitive checks, above all `declared dependencies are
  used`, which resolves Gradle configurations from the static job.

Treating all of them as equally mandatory PR gates made the CI surface hard to
read and expensive to keep. The question was never “is this gate useful” but
“what breaks in the build, the product, the data, the test suite or the release
if this check is gone”.

## Idea

A check stays when its failure means something concrete broke. A check that only
keeps two prose documents in sync goes: the disagreement it reports is a review
comment, not a defect. A check whose failure means a promised test or promised
check does not exist also stays — the promise is the invariant.

Two things follow from that rule, and both were applied without exception:

- **A wrapper gate is not a gate.** Two gates (`ci workflow shape is declared`,
  `detekt governance is consistent`) declared three real members each. The
  wrappers are gone; the six members survive as individual gates with the
  wrapper’s exact commands.
- **A second copy of an invariant is not enforcement.** Where a Kotlin test, a
  detekt rule or a Gradle build already owns the property, the custom check is
  gone and the owner stays. The tag catalogue became a JVM golden test; the
  platform-ports table became an index over `PlatformSeamGuardTest`.

Nothing was replaced by a new framework. The 89 gates became 62, and every one
of the 62 answers “what breaks without it”.

## Decision

The disposition of every one of the 89 original gates, by exact display name:

| # | Gate | Disposition | Why |
|---|---|---|---|
| 1 | `version catalog has no literals` | **KEEP** | Every dependency version is declared once, in the version catalog. |
| 2 | `gate scripts' own unit tests` | **MOVE** | ci.yml — the Gate scripts' own unit tests step of the Gate tooling job. |
| 3 | `the edge functions' own tests` | **KEEP** | The Supabase edge functions have their own tests, and they run. |
| 4 | `build-output readers precede the invocations that rewrite them` | **KEEP** | A reader never runs on output that a writer has already replaced. |
| 5 | `the memory budget is one record` | **KEEP** | One memory budget record, not several that disagree. |
| 6 | `the build toolchain matrix is declared` | **KEEP** | The toolchain the build declares is the toolchain it runs. |
| 7 | `gradle invocations keep one test population` | **KEEP** | A Gradle invocation does not mix test populations. |
| 8 | `published measurements match the record` | **DELETE** | It keeps two prose artifacts in sync — a published measurement and its record. Neither is a build, product, data, test or release invariant. |
| 9 | `the recorded CI jobs are still jobs` | **DELETE** | It mirrors the shape of a workflow file. A renamed job is a diff to read, not an invariant to enforce. |
| 10 | `waiver references resolve` | **DELETE** | It polices the governance of waivers, not a concrete property of the tree. |
| 11 | `test-task external inputs declared` | **KEEP** | Every external input of a test task is declared, so its cache key is complete. |
| 12 | `declared dependencies are used` | **MOVE** | ci.yml — the Dependency usage job, step Declared dependencies are used (schedule and workflow_dispatch). |
| 13 | `room schema integrity` | **KEEP** | The Room schema and its exported snapshots are consistent — the data-integrity invariant. |
| 14 | `tag entity constructions include nameNormalized` | **KEEP** | Every tag entity construction sets the normalized name. |
| 15 | `migration index names follow convention` | **DELETE** | The `index_` prefix is a style, not an invariant: Room's exported schema and the migration round-trip tests own the schema, and neither reads the index name. |
| 16 | `the toolbox surface is declared once` | **DELETE** | The toolbox surface is declared in code; ToolSurfaceWiringTest already owns that it is declared once. |
| 17 | `workflow env context resolves` | **KEEP** | Every env reference in a workflow resolves. |
| 18 | `maestro flow catalogue is current` | **KEEP** | The Maestro flow catalogue matches the flows on disk. |
| 19 | `maestro flows are qualified for blocking scopes` | **KEEP** | A flow is qualified before it is allowed to block. |
| 20 | `ui wait budgets are consistent` | **KEEP** | The UI wait budgets agree with each other and with the flows. |
| 21 | `git hooks path is per-worktree` | **DELETE** | It checks a configuration value, not an invariant of the tree. |
| 22 | `the cheat sheet stays a cheat sheet` | **DELETE** | It keeps a cheat sheet a cheat sheet — prose about prose. |
| 23 | `a git command that reads a tree controls its environment` | **KEEP** | A git read runs with an environment it controls, so its answer is the same everywhere. |
| 24 | `the checkout can work` | **KEEP** | The checkout is in a state where the build can run. |
| 25 | `hook gates are declared once` | **DELETE** | It governs how hooks are declared, not what the build or the product guarantees. |
| 26 | `unwired surfaces` | **MOVE** | Manual — scripts/find-unwired-surfaces.py, run by the person who changes the wiring. |
| 27 | `settings read by a feature` | **KEEP** | A setting is read through the feature that owns it. |
| 28 | `coverage task list` | **KEEP** | The coverage task list names every module it has to cover. |
| 29 | `coverage floor declaration` | **KEEP** | The coverage floors are declared, so a missing floor is a missing declaration. |
| 30 | `coverage timeout` | **KEEP** | The coverage run has a timeout that fits its budget. |
| 31 | `the coverage contract holds` | **KEEP** | The coverage contract — task list, floors and timeout — holds together. |
| 32 | `selectable text coverage` | **KEEP** | The screens that promise selectable text have it. |
| 33 | `issue registry covers every change` | **DELETE** | It is an inventory of a governance process, not a property of the code. |
| 34 | `AGENTS.md pointers resolve` | **DELETE** | A pointer in prose is a review question; check-doc-dead-refs already owns real file paths. |
| 35 | `review verdicts cover every change` | **DELETE** | It inventories a governance process; the Agent review job owns the review itself. |
| 36 | `the tag catalogue matches the tags` | **REPLACE** | The catalogue was the only copy of the tag list; a JVM golden test owns it now — shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/TestTagsCatalogJvmTest.kt. |
| 37 | `detekt rules config is current` | **KEEP** | The detekt configuration matches the rules the project declares. |
| 38 | `detekt rule inventory is current` | **KEEP** | Every detekt rule has a positive control, so a rule nobody tests cannot silently never fire. |
| 39 | `detekt rule registry` | **KEEP** | The rules are registered where the build finds them. |
| 40 | `detekt baseline ratchet` | **KEEP** | The detekt baseline does not grow. |
| 41 | `lint rules are declared decisions` | **KEEP** | A rule that reports findings must be a rule somebody chose: a detekt rule absent from detekt.yml runs on a default nobody picked. |
| 42 | `file-level suppressions explain themselves` | **KEEP** | A file-level suppression says what it is hiding, or the whole file stops being checked. |
| 43 | `quality page states the enforced thresholds` | **DELETE** | The page repeats thresholds that the gates owning them already enforce. |
| 44 | `scenario specs valid` | **DELETE** | The traceability validate step survives as a just recipe; the gate was a second entry point to the same command. |
| 45 | `coverage matrix current` | **DELETE** | The coverage --check survives as a just recipe; the gate was a second entry point to the same command. |
| 46 | `coverage holes did not grow` | **KEEP** | The coverage holes did not grow. |
| 47 | `supabase schema is self-consistent` | **KEEP** | The Supabase schema is consistent with itself. |
| 48 | `sync allowlist seed matches contract` | **KEEP** | The generated allowlist matches the sync contract it came from. |
| 49 | `workflow steps keep their exit status` | **KEEP** | A workflow step does not swallow the failure it saw. |
| 50 | `releases describe themselves` | **KEEP** | A release says what it is. |
| 51 | `maestro selectors valid` | **KEEP** | The Maestro selectors match the UI they address. |
| 52 | `maestro keyboard commands have something to hide` | **KEEP** | A keyboard command hides something. |
| 53 | `maestro flows do not name a pixel` | **KEEP** | The flows do not assert on pixel coordinates. |
| 54 | `maestro seeded titles are stable` | **KEEP** | The seeded fixture titles are stable, so a flow does not chase a moving target. |
| 55 | `a pull request carries the review of an agent` | **MOVE** | ci.yml — the Agent review job, step The review the agent left on the pull request. |
| 56 | `maestro results are within the floor` | **MOVE** | e2e.yml — the `Maestro results gate` step of the `maestro-results` job, after the shards. |
| 57 | `profile reset inventory is true` | **KEEP** | The profile reset reaches what the ADR says it reaches. |
| 58 | `the text-field transformation table is true` | **DELETE** | The Kotlin tests own it — TextFieldShapeConventionTest and TextFieldRewriteContractTest assert the shapes the table describes. |
| 59 | `the platform reference ports are true` | **DELETE** | PlatformSeamGuardTest and platform-seams.tsv own it — the reference is now an index over the check, not a second copy. |
| 60 | `doc dead refs` | **KEEP** | The documentation points at files that exist. |
| 61 | `documentation concepts are valid` | **DELETE** | The documentation tooling stays; only the gate is deleted. |
| 62 | `doc links` | **KEEP** | The documentation links resolve. |
| 63 | `navigation doc matches the code` | **DELETE** | The navigation document repeats the code it describes. |
| 64 | `DI fixture matches the definitions` | **KEEP** | The DI fixture matches the definitions. |
| 65 | `GitHub workflows are valid` | **KEEP** | The workflow files are valid — actionlint owns the syntax. |
| 66 | `YAML is structurally valid` | **KEEP** | The YAML parses. |
| 67 | `gate registries agree` | **DELETE** | One registry is the source; the shell file is generated from it. |
| 68 | `gate registry is current` | **DELETE** | The shell registry is generated — sgate render-static-gates --write writes it. |
| 69 | `the shell registry is current` | **DELETE** | The shell registry is generated, so its agreement with the source is a property of the generator, not a check to run. |
| 70 | `the published gate costs are current` | **DELETE** | The page is rendered from the baseline; its freshness is a re-render, not a gate. |
| 71 | `ci workflow shape is declared` | **DELETE** | A wrapper around three real members. The three members survive as individual gates. |
| 72 | `detekt governance is consistent` | **DELETE** | A wrapper around three real members. The three members survive as individual gates. |
| 73 | `pro licence boundary` | **KEEP** | The pro licence boundary holds in the release path. |
| 74 | `provenance` | **KEEP** | The release artifacts carry their provenance. |
| 75 | `adr references are valid` | **KEEP** | The ADR references resolve. |
| 76 | `flaky tests are acknowledged` | **MOVE** | ci.yml — the Late flake pass (advisory) step of the tests job. |
| 77 | `rebase compiles` | **MOVE** | ci.yml — the Post-rebase DI compile step of the tests job. |
| 78 | `test runs` | **MOVE** | ci.yml — the Executed test counts step of the tests job. |
| 79 | `instrumented test floor` | **MOVE** | android-device-tests.yml — the Check the instrumented suite's floor step. |
| 80 | `script conventions` | **DELETE** | A style rule for scripts, with no invariant behind it. |
| 81 | `the tool catalogue is current` | **DELETE** | A catalogue of tools — a list of what exists, kept in step with itself. |
| 82 | `the skills catalogue is current` | **DELETE** | A catalogue of skills — a list of what exists, kept in step with itself. |
| 83 | `compose stability contract` | **KEEP** | The Compose stability contract resolves to real types. |
| 84 | `the mobile build carries no external-agent code` | **KEEP** | The mobile build ships no external agent code. |
| 85 | `a specification and the tree agree` | **KEEP** | The specification and the tree say the same thing. |
| 86 | `hideKeyboard follows an input` | **DELETE** | The YAML-aware, stateful `maestro keyboard commands have something to hide` (#52) already owns the rule: it counts `eraseText` as well as `inputText` and rejects a second hide. Two answers to one question is a defect. |
| 87 | `maestro smoke suite matches the doc` | **MOVE** | It is a Maestro suite and shard-plan invariant: it runs when its inputs change and in the Maestro workflow, not in the generic static lane. |
| 88 | `touch targets meet minimum` | **KEEP** | The touch targets meet the minimum. |
| 89 | `the test profiles agree with the repository` | **KEEP** | The test profiles agree with what the repository runs. |

Summary: **50 KEEP, 10 MOVE, 28 DELETE, 1 REPLACE**.

### Amendment (2026-12-04)

The current-tree audit of parent issue #3354 re-read the tree and corrected two
dispositions above: #15 is deleted (#3366) and #87 moves to the Maestro
workflow (#3368). The summary counts follow. The audit is recorded in the ADRs
those issues add; this table stays the inventory.

### Amendment (2026-12-13)

Row 86 is deleted (#3365): the duplicate, line-oriented keyboard validator is
gone, and the YAML-aware one (#52) owns the rule alone. The summary counts
follow. The audit is recorded in the ADR that issue adds.

### The retention rule

- **KEEP** — the failure means a concrete build, product, data-integrity,
  test-integrity, security or release invariant broke, or that a promised test
  or check does not exist.
- **DELETE** — the failure means two prose documents, a generated registry or a
  catalogue disagree.
- **MOVE** — the check is real but does not belong in the fast static PR lane:
  it needs artifacts that only exist later, or it costs minutes of runner time
  for an answer that does not change between two commits.
- **REPLACE** — a maintained tool or an existing test already owns the
  invariant; the custom check is redundant.

### Every moved check names its owner and its trigger

| Gate | Owner | Trigger |
|---|---|---|
| gate scripts' own unit tests | ci.yml — the `Gate scripts' own unit tests` step of the `Gate tooling` job | every CI run of that job |
| declared dependencies are used | ci.yml — the `Dependency usage` job, step `Declared dependencies are used` | schedule and `workflow_dispatch` |
| unwired surfaces | `scripts/find-unwired-surfaces.py` | manual — the person who changes the wiring |
| a pull request carries the review of an agent | ci.yml — the `Agent review` job, step `The review the agent left on the pull request` | every pull request, and its comments |
| maestro results are within the floor | e2e.yml — the `Maestro results gate` step of the `maestro-results` job | after the Maestro shards |
| flaky tests are acknowledged | ci.yml — the `Late flake pass (advisory)` step of the `tests` job | after the JUnit XML exists |
| rebase compiles | ci.yml — the `Post-rebase DI compile` step of the `tests` job | after the Gradle invocation it compiles |
| test runs | ci.yml — the `Executed test counts` step of the `tests` job | after Gradle writes the XML |
| instrumented test floor | android-device-tests.yml — the `Check the instrumented suite's floor` step | the emulator job |
| maestro smoke suite matches the doc | e2e.yml — the `smoke-suite` job, and the scoped step of the `static` lane in ci.yml | the Maestro corpus changed, or the nightly/manual Maestro run |

No moved check became unreachable: the placement table keeps every one of them
with its pointer, and the reachability check that enforces it stays.

### What this change does not do

- **#3350 and #3351 are separate workstreams.** #3350 is the classification and
  the deletions and moves. #3351 retires `sgate run-all` and the placement
  manifest itself. This change does not touch either: `sgate run-all` still
  runs the suite, and the manifest still names where every gate lives. The
  overlap is deliberate and stated — this change leaves the manifest smaller
  for #3351 to retire.
- **#3349 (controls), #3352 (gate-tooling job), #3353 (dependency scanning)**
  are untouched and out of scope.
- **#3286 and #3288** are untouched: no test-impact selection and no
  test-population routing changed.
- Application behaviour did not change, and no database migration safety was
  weakened.

## Rationale

The retained set is explainable by one question, and the answer is the same
shape for all 50: *what breaks*. Room schema integrity breaks the data.
Maestro selector validity breaks the tests. Provenance and the licence
boundary break the release. The detekt rule inventory breaks the promise that
a rule fires — a rule with no positive control is indistinguishable from a
rule that cannot fire.

The deleted set answers a different question, and the answer is the same for
all 28: *who reads this?* Nobody. A gate that reports “the shell registry and
the source registry disagree” reports a disagreement that the generator
creates and `sgate render-static-gates --write` resolves; a gate that reports
“the tool catalogue does not list a tool” reports a stale list that
nobody acts on. Keeping them costs a gate slot and a place in the CI log that
a reader has to learn to ignore.

Two of the deletions are worth naming because the invariant they policed is
real and moved to where it can be enforced:

- **the tag catalogue matches the tags** became
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/TestTagsCatalogJvmTest.kt`.
  A test that fails when a tag is added is stronger than a script that fails
  when a catalogue is stale.
- **check-skill-drift.py** carried two real checks inside it — the ADR CLI to
  MCP tool mapping and the documented kill-switch flag keys. Both are now
  `AdrCliMcpMappingTest` and `DocumentedFlagKeyTest` in
  `scripts/tests/test_render_adr_tools_section.py`.

The moved checks are moved for two different reasons, and the distinction
matters for the future. Some are moved because they need an artifact that does
not exist yet in the static lane — `test runs`, `rebase compiles` and
`flaky tests are acknowledged` all read JUnit XML that Gradle has not written
at that point. The others are moved because they are expensive and their answer
does not change between two commits: `declared dependencies are used` spends
minutes of runner time resolving Gradle configurations, and
`unwired surfaces` reads every Kotlin file in the tree.

## Consequences

- The static PR lane runs 49 gates instead of 89. `sgate run-all` runs 62.
- Every remaining gate is blocking. The advisory class went away with the
  governance gates — a check that cannot block is a note, and there were no
  notes left worth keeping.
- `scripts/ci/static-gates.sh` and `docs/scripts/gate-registry.md` are
  generated artifacts; they are regenerated in the same commit as the registry
  change.
- **Risk, stated.** The dedicated freshness gate `the shell registry is
  current` is gone, but its question still has an owner:
  `scripts/tests/test_gate_manifest.py` asserts that every registered gate
  has a placement and that the generated region of
  `scripts/ci/static-gates.sh` is what the manifest renders, and the Gate
  tooling job runs that suite whenever the gate corpus changes. What was lost
  is the check as a *gate*, not the check. The second registry itself — and
  what #3351 retires — is untouched.
- **Risk, stated.** `sgate gate-costs` remains a tool while its freshness gate
  is gone, so `docs/testing/gate-costs.md` can drift from
  `config/docs/gate-benchmarks.json` until the next render.
- **Superseded in part (PR #3674).** The `doc dead refs` gate (row 60) and
  its script `scripts/check-doc-dead-refs.py` were removed: the scan produced
  a baseline that had to be curated by hand, and a curation that needs a
  human is not a gate. The row is kept as the historical record of what this
  ADR decided at the time; the gate itself no longer exists and nothing in CI
  checks documentation references any more.

## Links

- #3350 — this issue.
- #3351 — retires `sgate run-all` and the placement manifest; the second half
  of the umbrella.
- #3349 — the destructive control harness.
- `scripts/src/sgate/commands/_registry.py` — the registry.
- `scripts/src/sgate/gate_manifest.py` — the placement table.
- `docs/scripts/gate-registry.md` — the generated registry.
