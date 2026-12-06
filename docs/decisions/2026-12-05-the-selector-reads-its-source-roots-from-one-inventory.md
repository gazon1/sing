---
title: The selector reads its source roots from one inventory, and the build checks that inventory
status: accepted
date: 2026-12-05
tags: [tooling, testing, ci, gates]
---

# The selector reads its source roots from one inventory

## Context

Issue #3371 owned the deletions that
`docs/decisions/2026-12-04-affected-test-selection-stays-custom.md` named, and
the fix for the false empty that same record measured: a change to
`shared/build.gradle.kts` selected **zero** test classes, while the
module-level plan selected **11 tasks** for the same path.

The script carried the production roots twice — `TREE_PATHS` and
`PRODUCTION_SOURCE_DIRS` — and neither list held `:core-base`, which the
canonical inventory of #3285 was supposed to own.

The first version of the fix moved the roots into a file
(`config/source-roots.properties`) and left the rest to the reader: the file
was parsed leniently, the platform source sets were still covered by a RULE
("a source set whose name ends in `Main` is production"), and nothing compared
the file with the build. A malformed line was skipped, a duplicate overwrote
its predecessor, and a module the file did not name was a module the map did
not know — silently, because the failure mode of a stale inventory is a
**smaller** selection and not a red build.

The second version made the inventory a file that is CHECKED — a strict
loader for the facts the file carries, and a Gradle task for the facts only
the build knows. But the facts it compared were still CONVENTIONS, on both
sides:

- production-ness was a rule in Python: a source set whose name ends in
  `Main` holds production code. The rule covered the platforms of today and
  said nothing about a source set the build calls production under another
  name;
- the correspondence between a root and the directory of its source set was
  the naming convention `<module>/src/<source set>` — a root was the right
  one because it was spelled the way the convention spells it, not because
  the build compiled the code from there.

Both are silent. A convention cannot be checked against the build, and a
convention that holds for every root of today holds just as long as nobody
writes a root that breaks it.

The third version made the build the source of truth: the model of the build
names the source sets of every module, the directories they are compiled
from, and which of them are production. Three questions were still open, and
each of them was answered by a convention rather than by a fact:

- **Does the source set hold code HERE?** The build DECLARES the directories
  of a source set; whether those directories exist in a checkout is a fact
  about the checkout. A KMP module declares `androidMain` and `jvmMain`
  whether or not it uses them — `:mvi` declares both and compiles neither,
  because the module has no platform code. An inventory that demands a root
  for a source set that holds nothing demands a directory that is not there;
  an inventory that stays silent about it cannot tell "the build has no such
  source set" from "the source set exists and holds nothing".
- **Whose directory is a root?** Ownership was decided by the module NAME and
  by the convention `<module>/src/<source set>`. A module whose `projectDir`
  is not the default was refused for a reason that had nothing to do with
  the code.
- **When is the model collected?** A source set can be created by another
  module's build script (`jvmDev` is), so the model is read after every
  build script has run — at `gradle.projectsEvaluated`. A review of this
  work named that hook as a threat to the configuration cache, so the claim
  that the cache stays usable had to be MEASURED instead of asserted — and
  the collection point had to be checked against the SOURCE of the rule (the
  requirements of Gradle 9.9.1), not against a memory of it.
- **What is production code?** The collector decided it with two strings of
  its own — the compilation `main` and the Android base source set `main` —
  and every module was read through them. A string is a convention, and a
  convention cannot be checked against the build: a module whose source model
  is neither of the two was read as if it were one of them.

## Idea

Make the inventory a file that is CHECKED, and make the check compare it with
what the BUILD says: the source sets of every module, the directories those
source sets are compiled from, and which of them hold production code.

## Decision

- **`config/source-roots.tsv` is the inventory.** One root per line, four
  tab-separated fields: the Gradle module, the source set, the root, and the
  trees of the selector the root belongs to (`-` for none). Every production
  source set of every covered module is there — `commonMain`, `androidMain`,
  `jvmMain`, `jvmAndroidMain` — so the platform roots are written down
  instead of covered by a rule.
- **`config/source-roots-excluded.tsv` is the other half.** The modules the
  selector deliberately does not map are named there, each with the reason.
  "Not covered" is a fact, and a module in neither file is a module the build
  has and the inventory does not know.
- **The loader is strict and fails loudly.** Both files are mandatory; every
  non-empty line has to match the format; the module and the root are
  mandatory; duplicates are refused; every root has to exist; a root has to
  stay inside the repository (an absolute path or a `..` is an error); a root
  that contains a comma is refused; and every problem is reported at once.
  What is PRODUCTION is not the loader's business: that is the build's answer,
  and the judge reads the production flag from the model. The selector refuses to
  answer over a broken inventory (exit code 2) — a broken input is not an
  empty answer. **Ownership is not the loader's business:** which module a
  root belongs to is a fact about the BUILD, and the judge reads it from the
  model.
- **The build reports what the build has.** The Gradle task
  `writeSourceRootsModel` writes one line per source set: the module, the
  directory of the module, the source set, whether it holds production code,
  and the directories the build compiles it from. A module with no source
  sets of its own is a line too — it is a module of the build, and the
  inventory has to say whether it maps it or excludes it.
- **The collector is a small reader of existing APIs, in three stages.**
  `build.gradle.kts` collects the facts from the Kotlin and the Android
  extensions (COLLECT), serializes the rows into the report (SERIALIZE), and
  the judge compares the report with the inventory (JUDGE). Nothing there is
  a framework of its own: no task graph of its own, no convention plugin, no
  rules — the collector asks KGP and AGP what they already know. It stays in
  the root build script because `build-logic/` is NOT wired into this build
  yet ("Not yet wired into the main build", in its own README): a second
  build for one task would be a bigger change than the task, and a convention
  plugin for a single task is the same mistake in a smaller package. If the
  collector grows again it becomes a small build-logic component — not
  before.
- **A fact the collector cannot name is reported where it is found.** The
  model lists the directories of a source set comma-separated, so a directory
  with a comma cannot be NAMED by the model. The collector refuses such a
  directory while it collects — at `gradle.projectsEvaluated`, where the fact
  is found — and the build fails with the directory named, instead of writing
  a model that cannot be read back.
- **The simplification was measured, not asserted.** The three-stage
  collector writes a model that is BYTE-IDENTICAL to the model of the
  one-stage version it replaced: same sha256, same 69 rows. The facts the
  build reports did not change — only the code that reports them.
- **Production-ness comes from the build, and every source model answers it
  in its own way.** The kind of a module is read from the plugin the module
  applies, and the model of that kind decides what production code is:

  - a Kotlin project — Multiplatform or JVM — compiles a production
    COMPILATION: the one Kotlin itself calls `main`
    (`KotlinCompilation.MAIN_COMPILATION_NAME`). Every source set of that
    compilation holds production code: `commonMain`, `androidMain`,
    `jvmMain`, `jvmAndroidMain` for a multiplatform module, `main` for a
    JVM module. The name is KGP's own, not a string of ours.
  - an Android project compiles a production SOURCE SET: the base one. AGP
    compiles every variant from the base source set PLUS the directories of
    the variant itself, so the base source set is the one whose directories
    are in EVERY variant the build declares. The name of that source set is
    not spelled out — the build says which one it is. The variants are read
    from `androidComponents.onVariants`, because AGP 9 has no public
    `getVariants()`.

  A module whose source model is none of these — a Java-only module, or a
  Kotlin plugin the collector does not know — is a BUILD THAT FAILS with the
  name of the module. It is not a module that is quietly read as a module
  without production code. A module with no source model of its own — `:tools`,
  the container of the KSP processor — is a row without source sets, and the
  judge then REQUIRES it to be excluded on purpose: the inventory has to say
  what it does with every module of the build, so a module of an unknown kind
  cannot slip into the inventory unnoticed.
- **The NAME of a source set is not evidence, and Python does not guess.** The
  loader used to refuse a source set whose name looked like a test one
  (`test`, `…Test`). That was a second opinion about a fact the build has
  already answered: a name can be production in another build, and a rule in
  Python that guesses it can forbid a real root. The rule is GONE. The judge
  refuses an entry the build does not compile into production code — `The
  build does not compile it into production code.` — and that refusal is made
  against the model, so it is a fact and not a convention. The failure
  direction is safe: a test source set in the inventory would select MORE
  tests, and the gate says so before the inventory is used.
- **The source sets of the build are the source sets of the build.** The
  Android source sets come from AGP, and the Kotlin source sets from the
  Kotlin extension — in EVERY module that has one, including an Android
  module, where the Kotlin plugin contributes the source sets of the variant
  test compilations (`debugUnitTest`, `debugAndroidTest`). A source set
  the build has but the report does not name is a hole in the report.
- **The facts did not change when the rule did.** The model this collector
  writes is BYTE-IDENTICAL to the model of the collector it replaces: the
  same sha256 (`cbf22f8b1dfbb3dc9e252b73c54f3d4d78fd80881990b893d56c56a1dd1dc660`),
  the same 69 rows. The rule that decides what production code is changed;
  the facts the build reports did not.
- **A source set that holds no code needs no root — and the verdict says
  so.** The model reports the directories the build DECLARES; the judge asks
  the checkout which of them exist. A production source set whose directories
  are not there holds no code: it needs no root in the inventory, and the
  verdict NAMES it (`:mvi / androidMain`, `:mvi / jvmMain`, and six more in
  this checkout). That is the difference between "the build has no such
  source set" — an error — and "the source set exists and holds nothing
  here" — a fact. The absence of a root is a printed fact, never a silence.
- **The module's directory is the fact of ownership.** The model carries the
  directory of every module — its `projectDir` — and the judge compares a
  root with that directory: a root has to lie inside the directory the build
  names for the module. A module with a custom `projectDir` is therefore
  SUPPORTED, not refused: the build is asked, the convention is not.
- **The correspondence is proved by the directories, not by the name.** The
  root of a source set has to HOLD every directory the build compiles that
  source set from, and must not hold the directory of another source set.
  The `<module>/src/<source set>` convention is not enforced anywhere: the
  build's directories are the fact, and the inventory says where they are.
- **Nesting is refused in BOTH directions.** A root may not HOLD the code of
  another source set (`also holds the code of`) and may not LIE INSIDE the
  code of another one (`lies inside the code of`). The first direction keeps
  two source sets from sharing one root; the second keeps a root from
  claiming a slice of another source set's code.
- **The format of the model is kept, and its limitation is written down.** The
  directories of a source set are comma-separated, so a directory that
  contains a comma cannot be NAMED by the model. The format is NOT changed to
  JSON or YAML to escape the corner: a second format is a second parser, and
  the one field that needs escaping is already refused by a rule that BOTH
  sides apply — the build refuses such a directory when it writes the model,
  and the loader refuses a root that contains one, so the two formats cannot
  disagree by accident. A review that asked for one directory per line (or for
  JSON) is answered the same way: one directory per line repeats the module's
  own facts on every row, and JSON adds a parser to write and another to read,
  for a format that holds nothing Gradle cannot say. The limitation is stated
  here, in the loader and in the collector, and the test that keeps the
  refusal is kept (`test_a_root_with_a_comma_is_refused`).
- **A module without source sets is declared once, and the judge reads it.**
  A module with no source set of its own is a row with `-` in the source set
  field. Such a row is declared ONCE per module — a second one is an error,
  and the error names both lines — and a module that HAS source sets cannot
  also carry such a row: the two say different things about the same module.
  Both rules live in `read_model()`, and both have tests that need no model
  file.
- **The excluded file gives three reasons, and they are not the same gap.**
  A module is `not mapped by decision` (it is not application code the
  selector protects), `not mapped yet` (it HAS production code and the mapping
  is not implemented — today `:desktopApp`), or `no production code of its own`
  (`:tools`, the container of the KSP processor). The reason says WHICH gap it
  is, because only one of the three is a decision: the second one is a piece
  of work that is owed, and it names the module that owes it.
- **A module's build file selects the build-file tree, and nothing more.** A
  change to `shared/build.gradle.kts` selects the 60 classes of the build-file
  tree — 48 of them in the `fast` population, in three gradle commands. The
  module-level plan of the repository selects eleven TASKS for the same path:
  the two strategies answer different questions, and the map is not turned
  into a module-level plan to make them agree. The selection stays
  conservative: the build scripts of the root and of every module are ONE
  tree, and a source file that happens to be named like a build script is not
  one.
- **The scope of this pull request is #3371.** It closes the issue: the
  selector reads one inventory, and the build checks that inventory against
  its own model. It does NOT migrate the arch tests to the inventory, does NOT
  change the routing of paths in CI, and does NOT add a HAND-WRITTEN list of
  modules to the selector: the modules the selector covers are the ones the
  inventory names (`:mvi` and `:core-base` are among them), and the ones it
  does not are named in the excluded file — `:desktopApp` today. #3285 is NOT
  closed by it: the canonical inventory of every consumer of the roots is a
  separate change, with its own regression surface.
- **`scripts/check-source-roots.py` JUDGES the inventory against the model**
  and says what is missing, stale or invalid. The judge has its own tests
  (`scripts/tests/test_check_source_roots.py`), because a rule inside a
  `doLast` block cannot be tested without breaking the build on purpose.
- **The split of the facts — three responsibilities, three files.**
  `scripts/src/source_roots.py` is the MANIFEST and its structure: the format
  of a line, the shape of a path, the module directory, the trees of the
  selector. `scripts/check-source-roots.py` is the COMPARISON: it parses the
  model of the build and owns what the BUILD says (which module a root
  belongs to, a module nobody mapped, a production source set nobody wrote
  down, a root that does not hold the code the build compiles, a module that
  no longer exists). `scripts/test-impact-map.py` is the SELECTION: the
  algorithm that maps a changed path onto the test classes it may have
  broken. The loader owns what the FILE says (format, duplicates, existence,
  path shape). Python does not parse the Gradle configuration: the model
  comes from the build, as a file.
- **The model is collected after every build script has run.** A source set
  can be created by another module's script (`jvmDev` is), so the model is
  read at `gradle.projectsEvaluated`, and the task action only writes what
  it was given — the serialized model travels to the task as a serializable
  property, and the action touches no `Project`. **The collection point stays**, and the
  evidence is measured, not asserted:

  - the rule is in the SOURCE and not in a memory of it. The requirements of
    the configuration cache in Gradle 9.9.1 forbid build listeners that are
    registered at configuration time and TRIGGERED AT EXECUTION TIME
    (`BuildListener`, `TaskExecutionListener`, `gradle.taskGraph.afterTask`,
    `gradle.buildFinished`) — the page says so, and says that those
    callbacks run as part of the configuration phase. `gradle.projectsEvaluated`
    is a configuration-phase callback, and the page does not mention it at
    all;
  - the API documentation of the same version agrees: `Gradle.buildFinished`
    is marked `Deprecated. This method is not supported when configuration
    caching is enabled.` — and `projectsEvaluated`, right next to it on the
    same page, carries no such note. The bytecode agrees too:
    `CrossProjectConfigurationReportingGradle` instruments
    `projectsEvaluated` for CROSS-PROJECT MODEL ACCESS, and not as an
    unsupported listener;
  - the build runs with `org.gradle.configuration-cache.problems=fail`, so a
    configuration cache problem fails the build instead of being reported
    and ignored;
  - the evidence is a SCRIPT and not a claim:
    `scripts/verify-source-roots-configuration-cache.py` deletes the model,
    runs the gate twice with the configuration cache, and checks that the
    second run REUSED the entry and that the model came back with the same
    content. The file on disk was deleted and the data was not: the cached
    configuration carries it.

  No configuration-time hook could avoid the collection: a module's source
  sets are final only after every build script has run. The alternatives —
  every module's build script contributing its own rows, or a convention
  plugin that collects them — are a different design, and the review that
  asked the question ruled them out of scope.
- **The hot path stays fast.** The selector reads the inventory at import
  time and never runs Gradle; the model is written by the build and read by
  the judge.
- **A build file is a build file at any depth, and only a build file.**
  `build.gradle.kts` and `settings.gradle.kts` are matched by name wherever
  they sit. The build AREAS are matched with their trailing slash
  (`gradle/`, `build-logic/`), and the build files at the repository root
  (`gradlew`, `gradle.properties`) are matched exactly — `gradlew-wrapper`
  and `gradle.properties.backup` are not the files they look like.
- **The selection does not change where it did not have to.** The modules
  whose production code the selector does not map yet (`desktopApp`,
  `adr-cli`, `import-cli`, `detekt-rules`, `tools/unwritten-properties`,
  `tools`, `pro`) stay out: adding a root changes WHICH tests a change
  selects, and that decision belongs to #3285.

## Rationale

- **A rule cannot be checked against the build.** "A source set whose name ends
  in `Main` is production" covered the platforms of today and said nothing
  about a module the rule never reached — and nothing about a platform that
  appears tomorrow. A file can be compared with the build, and a comparison
  that fails says so.
- **A convention is not a correspondence.** The rule `<module>/src/<source
  set>` said which directory a source set lives in — it did not say that the
  build compiles the code from there. The build knows its own source
  directories, and a root that does not hold them is a root the map reads
  and the build does not use.
- **The failure mode of a stale inventory is narrow.** A root that is not in
  the inventory is a directory the map does not read: the change selects
  fewer tests and reports green. So the inventory is checked in CI, and the
  check is a gate of its own.
- **The model is a report, the judge is the rule.** A rule inside a
  `doLast` block can only be seen by breaking the build on purpose. The
  judge is a script with a test suite, and the report it reads is written by
  a task that touches nothing at execution time — so the configuration cache
  stays usable.
- **"The build declares it" is not "the code is there".** A KMP module
  declares the platform source sets it does not use. Demanding a root for
  them would demand directories that do not exist; saying nothing about them
  would hide a production source set the map never reads. The verdict names
  them instead, and the absence of a root becomes a printed fact.
- **Ownership is a question for the build.** A module's `projectDir` is the
  build's own answer to "where does this module live". A root is checked
  against THAT, so a module with a non-standard directory is supported and a
  root that strays into another module's directory is caught — without the
  judge having to know the naming convention the repository happens to use.
- **A configuration-time hook is not an execution-time listener.** The
  configuration cache forbids listeners that run while the build EXECUTES;
  `gradle.projectsEvaluated` runs while the build is still CONFIGURING, and
  what it collects is stored in the cache entry like any other configuration
  result. The measured runs confirm it: two consecutive runs reuse the entry,
  with `configuration-cache.problems=fail` switched on.
- **A measurement that cannot be made again is a claim.** The comparison over
  the tracked paths of the repository is made by
  `scripts/compare-test-selection.py`: it reads the OLD selector from the
  history, asks both versions the same question about the same test classes,
  and prints every path whose selection differs. The build files are the
  EXPECTED difference — they selected nothing before (the false empty #3371
  was measured on) and now select the build-file tree — and they are printed,
  not hidden. A difference that is not a build file is a difference nobody
  planned for, and it fails the run.
- **The contract is the thing to protect.** The selection was compared before and after over EVERY tracked file of the
repository (7316 paths), by running the two versions of the selector over the
same list and diffing the selected test classes path by path. The change
alters the selection for 32 of them — all of them build files, which selected
NOTHING before (the false empty #3371 was measured on) and now select the 60
classes of the gate tree. No path selects fewer tests than before, and the
other 7241 paths select exactly the same classes. The last two versions of
the work — the model of the build, the declared-vs-existing distinction, the
ownership by the module's own directory — changed the selection for NO path
at all.

## Consequences

- `READ_TREES` (a constant nothing read) and `_reads_changed_tree()` (a
  function with no caller) are gone, and the deliberate omission of
  `core-database/schemas/` is a comment on the table that decides it.
- A change to a build file — the root's, a module's, the version catalogue's —
  selects the build-file tree instead of nothing.
- The gate lives in two places by hand: a step of the `detekt` job in CI
  (a job with a Gradle home — the static lane has none) and a `gate: …`
  step in `hk.pkl`.
- The configuration cache is checked in CI as well: the same job runs the gate
  twice with the cache and requires the entry to be REUSED and the model to
  come back unchanged (`scripts/verify-source-roots-configuration-cache.py`).
- The inventory is read once per process, and a broken one stops the map with
  exit code 2 instead of an empty selection.
- The model of the build has the shape the build has: a source set per line,
  with its directories and its production flag. A module that declares a
  production source set and compiles it from nowhere is reported with no
  directory, and the inventory does not have to map it — the verdict says so
  by name.
- The tests of the model skip only OUTSIDE CI. In the CI step the model is
  written first and `SOURCE_ROOTS_MODEL_REQUIRED=1` turns the skip into a
  failure: a test that silently stopped running is a green run that checked
  nothing. The step prints every test by name, so a skipped test is visible
  as skipped and not as passed.
- The tests that read the model of the build live in their own file
  (`scripts/tests/test_source_roots_model.py`): they compare the inventory
  with the real model, they skip with a pointer to `./gw
  writeSourceRootsModel` when the model has not been written, and CI runs
  them right after the gate.
- **This inventory is the selector's view of the build, and not more.** It
  centralizes the production roots for the affected-test selector ONLY. The
  other places that repeat the same roots — the `CommonMainKonsistScope`
  rule, the `SourceScan` tables, the Gradle test-task properties, the CI
  path routing — are NOT replaced by this file and are NOT checked against
  it: each of them is its own concern, and #3285 owns them. "One inventory"
  here means one inventory FOR THE SELECTOR. The pull request of this work
  finishes #3371 and nothing else: a wider centralization would grow the
  regression surface past what one change can be checked against.
- #3285 owns the canonical inventory. It extends these files (or replaces them
  with the Gradle project model) and decides which of the unmapped modules
  join.
- The map stays narrow where it can be and wide where it must be: the modules
  it does not map select nothing for a change in their production code, and
  that is a known gap, not an accident.

## Links

- Issue #3371 — this work
- Issue #3285 — the canonical source-root inventory
- Issue #3286 — the decision to keep the custom selector
- `docs/decisions/2026-12-04-affected-test-selection-stays-custom.md`
- `scripts/test-impact-map.py` — the selector
- `scripts/src/source_roots.py` — the manifest and its structure
- `scripts/check-source-roots.py` — the model of the build and the judge
- `build.gradle.kts` — the collector that writes the model
- `config/source-roots.tsv` — the inventory
- `config/source-roots-excluded.tsv` — the modules the selector does not map
- `scripts/tests/test_test_impact_map.py` — the tests of the selector
- `scripts/tests/test_check_source_roots.py` — the tests of the judge
- `scripts/tests/test_source_roots_model.py` — the tests of the inventory against the real model
- `scripts/compare-test-selection.py` — the comparison of the old and the new selector
- `scripts/verify-source-roots-configuration-cache.py` — the evidence that the configuration cache carries the model
- `scripts/tests/test_compare_test_selection.py` — the tests of the comparison
- `scripts/tests/test_verify_source_roots_configuration_cache.py` — the tests of the configuration-cache gate
