---
title: The collector is checked against source set fixtures, and the roles of custom compilations are written down
status: accepted
date: 2026-12-06
tags: [tooling, testing, ci, gates]
doesNotSupersede: 2026-12-05-the-selector-reads-its-source-roots-from-one-inventory
---

# The collector is checked against source set fixtures

## Context

The review of #3381 (item 6) asked for tests that protect against the
return of the major blockers, and it asked for them by name: an Android
fixture with flavors and variants, a KMP fixture with custom compilations,
a Java/Kotlin fixture, and a regression test of the whole chain.

Why the fixtures are needed at all: the collector that decides what
production code is reads the SOURCE MODEL OF THE BUILD — the source sets,
the directories they are compiled from, and which compilations are
production. The gate of #3381 compares the inventory with the model of
THIS build. This build has no flavors, no variant-specific source sets, and
(besides `dev`/`deviceTest`/`hostTest`) no custom Kotlin compilations. A
collector that broke on one of those shapes would still agree with the
inventory here: the map would be NARROW rather than wrong, and nothing
would turn red. That is the failure direction the whole work of #3371 was
about — a hole in the map is not a red build, it is a smaller selection.

Three facts the collector had to answer by RULE, and the rules turned out
to be wrong or missing as soon as the fixtures existed:

1. **Android production source sets.** The rule was "the base source set —
   the one whose directories are in EVERY variant". Under it `debug` and
   `release` were not production, and a change in `androidApp/src/debug`
   selected nothing. But AGP compiles the debug variant from `src/debug`,
   and that code ships in the debug build: it is production code of the
   repository. The rule is now a UNION over the variants — a source set is
   production when AT LEAST ONE variant compiles from it.
2. **Custom Kotlin compilations.** The rule was "the compilation Kotlin
   calls `main`"; everything else was either test code or a build failure.
   A custom compilation called `integrationTest` is test code in one build
   and production code in the next, and the NAME says nothing. The role of
   every custom compilation is now written down in a file, and a custom
   compilation that file does not name FAILS THE BUILD BY NAME.
3. **Generated directories.** A directory under the build directory is not
   a source a developer writes, so it cannot be a root. The rule is about
   the PATH, so it holds whether the directory is there or not.

And the metadata target: a KMP metadata compilation compiles `commonMain`
and every platform source set, so it cannot classify any of them by
itself — the platform target does that. A module whose only compilation is
the metadata one fails the build by name.

## Idea

Build the missing shapes as modules of THIS build, behind a flag, and check
the collector against them — and check the whole chain on the real
repository.

## Decision

- **The fixtures are MODULES of this build, not a second build and not a
  framework.** Four of them live under `scripts/source-roots-fixtures/`:
  an Android application module with one flavor dimension (`free`, `paid`),
  the build types `debug`/`release`/`qa`, a KMP module with a JVM target and
  two custom compilations, a Kotlin JVM module with Java and Kotlin sources,
  and a KMP module without a platform target (the metadata case). They are
  behind `-PsourceRootsFixtures=true` in `settings.gradle.kts`, so the free
  configuration — the one every gate runs — does not carry them.
- **A fixture holds a FILE in every source set that is checked.** A check
  on an empty directory proves nothing, and the directory names alone are
  not the behaviour. One test says so, over the expectations file.
- **The roles of the custom compilations live in
  `config/source-roots-compilations.tsv`** — one line per compilation, with
  `production` or `test`. The compilations of the real build are named
  there too (`:shared dev/deviceTest/hostTest`, `:desktopApp dev`,
  `:mvi-consumer hostTest` — all `test`: `dev` is hot-reload code the build
  does not ship). A compilation the file does not name fails the build with
  the module, the compilation and the file named.
- **The metadata target classifies nothing by itself.** It is checked
  separately: a source set that only the metadata target compiles is a
  build that FAILS, and the failure says so by name.
- **The expectations live in a FILE, not in the test code:**
  `config/source-roots-fixtures.tsv` holds 72 expectations, one per line, in
  four tab-separated fields — the kind of the expectation (`set`, `code`,
  `dir`, `absent`), the module, the subject and what the build has to say
  about it. The judge reads that file and the model, and says what differs.
- **The judge is a script, not a rule inside a `doLast` block.**
  `scripts/check-source-roots-fixtures.py` reads the model through the
  reader of `scripts/check-source-roots.py` (loaded by importlib): ONE
  reader of the model, and no second set of rules about it. It exits 0,
  1 for findings and 2 for an unreadable input — the codes of the other
  gate scripts.
- **The three test files say three different things.**
  `scripts/tests/test_check_source_roots_fixtures.py` (11 tests, no Gradle)
  plants ONE defect per test and says the judge finds it — a test source
  set read as production, a source set without code, a directory that is not
  a root, a missing module, a missing model, broken expectations.
  `scripts/tests/test_source_roots_fixtures.py` (4 tests, Gradle) says the
  build agrees with the expectations, that the two builds that must fail
  fail, and that every checked source set holds a file.
  `scripts/tests/test_source_roots_selector_regression.py` (4 tests) is the
  SCENARIO of #3381 end to end, against this repository: a change in
  `androidApp/src/debug` is found to be in a production root, the selector
  gets that root, and the tests the change can break are selected.
- **The Gradle-backed test is armed, not assumed.** It runs when
  `SOURCE_ROOTS_FIXTURES_GRADLE=1` is set and skips without it; the step
  that runs it sets it — a skipped test is a green test that checked
  nothing.
- **The Java sources of the fixture are ignored by git, and tracked
  anyway.** The SCIP indexer the architecture gate runs (scip-java) dies
  with a `ConcurrentModificationException` on ANY `.java` file in the
  tree: its Gradle plugin walks the configurations of every project to
  print the resolved dependencies, and the walk mutates the collection it
  walks. The repository held no Java code until this fixture asked for it,
  and the CI job `easement` would have gone red on the fixture itself
  (verified on scip-java 0.13.2 and 0.14.2). The indexer skips the files
  the checkout ignores, so the two Java directories of the fixture are in
  `.gitignore` — and the sources inside them are tracked: `git add -f`
  takes them.
- **The gate lives in the two places a gate lives:** a step of the `detekt`
  job in CI (a job with a Gradle home — the static lane has none) and a
  `gate: …` step in `hk.pkl`. The fixture gate is not in the `fast` lane:
  it is a test suite, and the lane for those is `!fast`.

## Rationale

- **A collector that only ever runs against THIS build proves little.** The
  Android variants, the flavor source sets and the custom Kotlin
  compilations are cases the build happens to have; a change in the
  collector that broke one of them would stay unnoticed until a real build
  had that shape.
- **The failure direction of the map is silent.** A source set the collector
  reads as test code is a source set the selector does not read: the change
  selects fewer tests and reports green. A fixture turns that silence into
  a red build.
- **A fixture that holds no file proves nothing.** Hence the file in every
  checked source set, and hence the test that says so over the expectations
  file — the check and the fixture are checked against each other.
- **The facts the check compares live where both sides can read them.** The
  expectations are a file for the same reason the inventory is a file: a
  rule in the test code is a rule nobody can read but the test.
- **One reader of the model.** The judge loads the reader of the other
  gate script instead of copying it: two parsers of the model would be two
  answers to the same question, and they would drift.
- **The regression test runs against the real repository.** The roots it
  reads are the roots the build has, and the tests it selects are the tests
  this repository has — a synthetic tree would prove the script, not the
  gate.
- **The workaround belongs to the checkout, not to the tool.** The
  other way out was to leave the repository free of `.java` files and to
  carry a Kotlin file in the Java directory of the fixture. The fixture
  would still have classified the directory, but it would no longer have
  been the Java fixture the review asked for — and the fix would have
  hidden the shape instead of naming it. A fixture is not production code:
  the architecture index has no business reading it, and the indexer
  already skips what the checkout ignores.
- **The union over the variants is the build's answer, not a convention.**
  AGP compiles the debug variant from `src/debug`; the collector asks the
  variants which source sets they compile from, and a source set that one
  of them compiles is production. The old rule (the base source set, the
  one in EVERY variant) answered a question nobody asked.

## Consequences

- **`:androidApp/src/debug` is a production root now**, and the inventory
  carries it: a change in it selects the gates that read that tree, where
  before it selected nothing. This record CORRECTS that one rule of
  `2026-12-05-the-selector-reads-its-source-roots-from-one-inventory` —
  the rest of that record stands.
- **The custom compilations of the build are named in a file.** Adding a
  compilation is now a decision with a file to write it in; a compilation
  nobody classified stops the build instead of being read by a rule.
- **The fixtures are outside the inventory's scope**, and they say so in
  `config/source-roots-excluded.tsv`: a fixture holds no code of the
  application, and the selector does not map it.
- **The model of the fixtures is a different file** from the model of the
  build (`build/source-roots/model-fixtures.tsv`), so the two cannot be
  confused and the gate of the real build keeps judging the real model.
- **The fixture gate needs Gradle**, so it lives in the CI job that has a
  Gradle home and not in the static lane; the same reason the gate of
  #3381 lives there.
- **`git add` refuses the two Java sources of the fixture**, because
  the `.gitignore` rule is above them: `git add -f` takes them. The rule
  says so in a comment next to it, and the fixture build script repeats
  it.
- **The review surface grows by three files and a gate step** — and the
  things that could go wrong (an Android variant, a custom compilation, a
  metadata-only module) are now red builds instead of narrow maps.

## Links

- Issue #3371 — the inventory and the gate this work builds on
- Issue #3285 — the canonical source-root inventory
- PR #3381 — the pull request this work continues
- `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md` —
  the inventory, the judge and the model
- `scripts/source-roots-fixtures/` — the fixture modules
- `config/source-roots-compilations.tsv` — the roles of the custom compilations
- `config/source-roots-fixtures.tsv` — the expectations of the fixtures
- `scripts/check-source-roots-fixtures.py` — the judge of the fixtures
- `scripts/tests/test_check_source_roots_fixtures.py` — the tests of the judge
- `scripts/tests/test_source_roots_fixtures.py` — the tests of the fixtures
- `scripts/tests/test_source_roots_selector_regression.py` — the end-to-end scenario
- `.gitignore` — the rule that keeps the indexer away from the Java fixture
