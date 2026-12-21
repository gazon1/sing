---
title: 'The module graph stays as it is: no new Gradle module is justified by what is left'
date: 2026-12-14
status: accepted
tags: ['architecture', 'modules', 'spike']
issue: '#3525'
---

# The module graph stays as it is: no new Gradle module is justified by what is left

## Context

Issue #3525 asks the question that the ownership refactors left open. After #3506
(the search contract), #3507 (the seed composition), #3508 (the profile content
reset) and #3509 (the repository and tree leaks) moved code to the layer that
owns it, is any *new Gradle module* justified by what is left? The four
refactors moved code between packages inside `:shared`; none of them moved code
between modules. So the module graph the inventory reported before them is still
the module graph, and the question is open rather than answered.

### The audited tree

The tree read here is `origin/main` at
**`33a124eeca66a555bda03d29dd532f2fd47d53e1`** — 'docs(testing): add test-task
routing guide for coding agents (#3529) (#3533)' — the tip of `main` at the time
of this decision, and the tree the pull request is based on. The code it reads
is the code of the merge before it (`df3dc8081c6`, 'fix(tasks): one meaning for
endDate — the deadline, and not an event's end'); the commit on top of it
changes documents only. The inventory in `build-investigation/dependency-graph/`
was regenerated on the tree: the branch is based on `main` and changes
documents only, so the branch's source tree and `main`'s are the same tree, and
the source-input digest in `source-inputs.sha256` is the proof of it (it hashes
every Kotlin file and every build file the scan reads).

The report names the commit it was generated from, and that commit is `main`'s
tip — the revision the numbers were taken at. The generator pins `HEAD` when
it writes, and `HEAD` cannot be the commit that carries the generated files:
the report renders `analysis.md`, and `analysis.md` is one of the inputs the
digest covers, so the commit that names itself does not exist yet. The pin is
therefore the revision the scanned sources come from, and the digest carries
the rest. `python3 scripts/package-dependency-graph.py --check` re-renders the
inventory with that pin and compares every generated file with the checked-in
one: the *digest*, not the named commit, is what fails the check when a source
input moves.

What the regenerated inventory says:

- 1624 Kotlin files in 11 modules, 19 analyzed roots and 4 auxiliary roots;
- 263 declared packages, 16680 import statements, 2053 package edges;
- 2 package SCCs, the largest covering 195 packages;
- 0 project imports that did not resolve to a declared package;
- 29 declared project dependencies: 16 main-compile, 1 test, 12 tooling.

### The modules that exist, and what each one owns

| module | owns | source sets | production Kotlin files |
|---|---|---|---:|
| `:core-base` | the platform facts and the ports the adapters implement (`core.platform`) | commonMain, androidMain, jvmMain | 10 |
| `:core-domain` | the neutral domain contracts, including the FTS vocabulary `core.search` | commonMain | 50 |
| `:core-database` | Room entities, DAOs, the KSP output, the schema and the migrations | commonMain, androidMain, jvmMain | 92 |
| `:mvi` | the reusable MVI runtime | commonMain | 5 |
| `:adr-core` | the ADR-writing core, `:adr-cli`'s only library dependency | commonMain | 4 |
| `:shared` | everything else: `core/*`, `feature/*`, `application/*`, `bootstrap/*`, `preview/*`, `shell/*` | commonMain, androidMain, jvmMain, jvmAndroidMain | 1434 |
| `:adr-cli`, `:import-cli`, `:mcp-server` | the command-line and server front ends | main (JVM) | — |
| `:pro` | the conditional product variant | main (JVM) | 2 |
| `:androidApp`, `:desktopApp` | the application shells | Android / JVM | — |
| `:mvi-consumer` | the deliberate second consumer of `:mvi` | commonMain | 3 |

### The resolved graph is acyclic — in the compile classpaths and in the runtime ones

The declarations and the resolved graph agree, and the resolved graph was read
off the real configurations, not off the `build.gradle.kts` files. Two
projections were kept apart, because the issue asks for both:

- the **declared** table in `gradle-project-dependencies.tsv` — what the build
  files say, including the 12 `detektPlugins` edges that never reach a
  classpath;
- the **resolved** table below — the project components the real configurations
  resolve to.

The compile side was read from `jvmCompileClasspath` (the multiplatform
modules), `compileClasspath` (the JVM front ends), `debugCompileClasspath`
(`:pro`, `:androidApp`) — every project component those configurations resolve
is a project that compiles into the consumer's own compilation. The runtime
side was read from the matching `*RuntimeClasspath` configurations, with
`-PwithPro=true` so that the conditional variant is in the graph.

| module | resolved compile classpath | resolved runtime classpath |
|---|---|---|
| `:core-base` | — | — |
| `:core-domain` | — | — |
| `:mvi` | — | — |
| `:mvi-consumer` | `:mvi` | `:mvi` |
| `:adr-core` | `:core-base` | `:core-base` |
| `:core-database` | `:core-domain` | `:core-domain` |
| `:shared` | `:adr-core`, `:core-database`, `:core-domain`, `:mvi` | the same |
| `:adr-cli` | `:adr-core` | `:adr-core` |
| `:import-cli` | `:shared` | `:shared` |
| `:mcp-server` | `:shared` | `:shared` |
| `:pro` | `:shared` | `:shared` |
| `:desktopApp` | `:core-database`, `:import-cli`, `:shared` | the same |
| `:androidApp` | `:shared`, `:pro` | the same |

`:shared` reaches `:core-base` through `:adr-core`, which publishes it with
`api`; the table lists the direct edges only. `:androidApp` reaches `:pro`
only under `-PwithPro=true` — without that flag the variant is not in the build,
and the ordinary graph is one edge shorter.

Both projections are the same graph, and it is acyclic: neutral contracts at the
bottom (`:core-domain`), infrastructure above them (`:core-database`), the
application above that (`:shared`), and the thin front ends above it. A new
module has to fit that shape or it is not a module — it is a rename.

No Android-only edge hides behind that resolution. The declared table is parsed
out of the build files themselves, so a dependency declared in an
Android-specific configuration would appear in it as a row of its own — and
none does: every main-compile row is a plain `implementation` or `api`, and the
only configuration in the table that is neither is `:androidApp`'s
`androidTestImplementation` on `:core-database`. The Android side of the graph
therefore carries no project edge that the JVM classpaths do not carry either.

### One property of the tree constrains every future cut

Packages are split across modules. `core.ids`, `core.text`, `core.emoji`,
`core.search`, `feature.tasks.domain.model`,
`feature.projects.domain.model` and others have files in `:core-domain` *and*
in `:shared`; `core.platform` exists in both `:core-base` and `:shared`. A
module boundary that falls inside such a package cannot be drawn without
splitting the package itself, which is a source change and not a build-graph
change.

### The pending follow-ups put their own constraints on a cut

The behaviour and recovery follow-ups (#3521, #3526, #3527) are not
prerequisites for this decision — the issue says so — but they fix constraints
that a future cut would have to carry, so they are recorded here:

- **#3521** — `core.tree`'s `cascadeUp()` keeps its default `stopOn = { false }`
  as a public contract of the generic algorithm, and the repair belongs in the
  rule (`feature.tasks.domain.logic`), not in the walk. A cut that moved the
  walk and changed its default would change every caller that relies on it.
- **#3526** — one reset invocation binds to one typed identity captured at
  entry, every destructive participant receives that identity explicitly, the
  deletes stay in the same outer `UnitOfWork.write` transaction and keep their
  tombstones, and the attachment paths are captured before their rows
  disappear, with the physical cleanup post-commit. A cut of the coordinator
  would have to carry that typed identity and that transaction participation
  across the module boundary: it is not application logic that can be
  relocated as a package.
- **#3527** — the post-commit attachment cleanup becomes a durable journal
  written in the same Room transaction that deletes the attachment rows, and
  kept out of sync payloads and backup content. The journal is a Room table in
  `:core-database` and an additive schema migration, so `:core-database` grows
  a table whatever the module graph says.

### Who consumes what from outside `:shared`

Only these packages are imported by a module outside `:shared`, so only these
are the consumers a new module could claim:

| consumer | what it imports from `:shared` |
|---|---|
| `:adr-cli` | `core.platform`, `feature.ai.tools` |
| `:import-cli` | `core.backup`, `core.files`, `core.ids`, `core.links`, `core.serialization`, `core.version`, `feature.agenda.domain.logic`, `feature.agenda.domain.model`, `feature.tasks.domain.model` |
| `:mcp-server` | `feature.tasks.domain.model`, `feature.tasks.domain.port` |
| `:pro` | `core.observability`, `core.log` |
| `:mvi-consumer` | `core.ui` |

The list is the production imports; two more reach `:import-cli` only from its
test source sets (`core.error`, `feature.search.query`), and the ADR below uses
the production list when it argues that a consumer could leave `:shared` behind
a new module.

### What was measured

All three figures were taken on the audited tree, on a host that was running
other Gradle builds at the time — so they are upper bounds, not clean figures.

- `:shared` is 1434 production Kotlin files. A full
  `:shared:compileKotlinJvm --rerun-tasks` took **3m 41s** (26 tasks executed)
  on this machine.
- `:adr-cli:installDist` succeeds: **5.0 MB, 9 jars**. That is what depending on
  `:core-base` instead of `:shared` buys a command-line tool.
- `:import-cli:installDist` **fails**: `Entry lib/runtime-desktop-1.13.0-beta02.jar
  is a duplicate but no duplicate handling strategy has been set`. The partial
  distribution is 110 MB / 142 jars — 37 MB of it `material-icons-extended`,
  20 MB `shared-jvm.jar`, then the Compose Desktop and the Koog/OpenAI stacks.

## Idea

Three shapes were on the table, and the third is the one the issue names as the
bar:

1. **Extract a narrow application-orchestration module** — move `application/`,
   `bootstrap/` and the orchestration packages that name features (`core.seed`,
   `core.wipe`, `core.refresh`, `core.work`) out of `:shared` into a module of
   their own, so the composition root is a layer rather than a package.
2. **Extract only a neutral core library with a real independent consumer** — find
   the closed set of genuinely neutral packages that something outside `:shared`
   already uses, and give it a module so that consumer stops depending on the
   application.
3. **Keep the current modules** — say so, with the evidence, if nothing meets the
   bar.

## Decision

**No new Gradle module. Option 3.**

No candidate meets the bar the issue sets: a cohesive responsibility, a real
consumer outside the current owner, a closed and acyclic dependency closure, and
a measured reason to exist. Each candidate is recorded below with what it would
have taken and why it fails.

### A. An application-orchestration module — rejected: it is a cycle

The orchestration layer names features; that is what makes it orchestration. The
consequence is that it cannot be a module below `:shared`:

- `application/di/ApplicationDiModule.kt` binds `ContentResetter` to
  `ProfileContentResetCoordinator`, and resolves thirteen DAOs and six repositories
  by type — the DAOs live in `:core-database`, the repositories in `:shared`.
- `core/di/Modules.kt` — in `:shared` — calls `applicationModule()` and the other
  twenty-odd feature module factories.

So the module would depend on `:shared` (for the feature repositories it
coordinates) and `:shared` would depend on it (for the Koin module it
assembles): a cycle in the resolved compile graph, where today there is none.
Breaking it means the binding moves out of `core/di/Modules.kt` and the
composition root stops being in `:shared` — a change to how the application is
assembled, not a module cut.

The coordinator would also carry the identity and transaction constraints of
`#3526` and `#3527` across that boundary (see above), which makes the cut a
behaviour change rather than a packaging one.

The package-level evidence agrees: the transitive closure of `core.seed`,
`core.backup` and `core.observability` covers 241 of the 263 packages, because
the composition root reaches every feature. There is no clean cut; an
extraction here renames a package boundary and nothing else.

### B. A backup-format library — rejected: the format is not neutral

`:import-cli` is the one consumer that clearly wants a library of its own, and
the obvious subject is the backup format: `core.backup` holds `BackupPayload`,
`BackupFormat`, `BackupManifest`, the DTOs and `JvmBackupCodec`, and the CLI
reads all of them.

`core.backup` depends on 22 packages. Two of them decide the question:

- `core.database` (48 references) — `BackupTaskDtos`, `BackupNoteDtos`,
  `BackupProjectDtos`, `BackupProfileDtos`, `BackupTagDtos` and
  `BackupSavedViewDtos` all import Room entities, because a DTO is built from
  the entity it describes. The backup *format* is the backup *schema*.
- `feature.ai.chat.data`, `feature.ai.chat.persistence`, `feature.notes`,
  `feature.profile`, `feature.tasks.domain.model`, `feature.timetracking.data` —
  feature-owned types.

A module holding this API would need `:core-database` — Room, KSP and the
schema — in its public surface, and six feature packages beside it. The CLI
would then link Room and the schema to read a JSON file it already knows how to
read. The alternative, splitting the DTOs from the entity mapping, is a package
split, and a package split is not a module: the DTOs are still the shape of the
Room rows.

The cleanup journal of #3527 does not widen that surface — it is deliberately
kept out of the backup content — but it is written in the same Room
transaction as the attachment deletes, so the Room side of this candidate
grows a table either way.

### C. A file-and-port library — rejected: it is closed, and it buys nothing

This is the one candidate that is genuinely closed. `core.files` (24 production
files: 10 commonMain, 7 androidMain, 7 jvmMain) imports exactly one thing
inside the project — `core.error.runCatchingCancellable`. `core.error` (5
production files) and `core.version` (3) import nothing of the project's at all.
Over the whole package graph, the transitive closure of those three packages is
those three packages. A module holding them would be small, dependency-free,
source-set-complete (Android + JVM, with the `expect`/`actual` pairs intact)
and would have exactly the shape `:core-base` already has.

Its consumer is `:import-cli`, which imports `core.files.FileSystem`,
`JvmFileSystem`, `ByteSink` — so the consumer is real.

And it buys nothing, because `:import-cli` also imports `core.backup`, which
needs `:core-database` (see B). The CLI keeps `:shared` either way, and keeps
the 110 MB distribution and the 142 jars with it. What the module would change
is the *direction* of the rebuild: today a change to `core.files` recompiles
`:shared` (1434 files, 3m 41s measured above); after the cut, a change to the
new module recompiles the new module **and** `:shared`, because `:shared`
depends on it. The cut makes the common case slower, not faster, and the one
consumer that could have benefited still links the whole application.

The same verdict covers the version of this cut that needs no new module:
moving `core.files`, `core.error` and `core.version` into the existing
`:core-base` instead. `:core-base` exists for exactly this reason — `:shared`
brings Compose, Room, Koin and Koog, so a tool that wants the platform facts
without an application pays for an application — and it works for `:adr-cli`,
which is 5.0 MB over `:core-base` against the 110 MB `:import-cli` pays over
`:shared`. It does not work for `:import-cli`, for the same reason as above.

### D. An observability library — rejected: it is not a leaf

`:pro` imports `core.observability.CrashReportingPort` and `core.log` — a small
and appealing cut. But `core.observability` is not a leaf: `RoomUsageRecorder`
in it reads `LlmUsageDao`, `LlmUsageEntity`, `DailyUsageRow`, `ModelUsageRow`
and `ToolUsageRow` from `:core-database`. The package reaches Room, so a module
holding it drags KSP in with it, and `:pro` — the consumer that was supposed to
benefit — would carry the schema.

The genuinely neutral part is `CrashReportingPort` alone: two files, one
interface. Splitting it out of `core.observability` is a package split, and a
two-file module is not worth the build graph it adds.

### E. Keeping the current modules — chosen

The four refactors that the ownership work produced did not need a module, and
the graph they left behind is acyclic, layered and already has the property the
issue asks for: every module that exists has a consumer outside its owner.
`:core-base` exists because `:adr-cli` needs a clock without an application.
`:core-domain` exists because `:core-database` and `:shared` need contracts that
name no feature. `:core-database` exists because the schema is infrastructure.
`:mvi` exists because the MVI runtime is reusable, and `:mvi-consumer` exists
to prove it against a consumer that is not `:shared`.

The cost of keeping them is the cost of `:shared`: 1434 files in one module,
and a command-line tool that pays for Compose, Room and the Koog stack because
it wants to read a backup file. That cost is real and it is measured above.
It is not this decision's cost to pay, because no candidate that would remove it
survives the criteria — and the one defect in it that *is* removable on its own
terms (the duplicate jar that breaks `:import-cli:installDist`) is a build
configuration fix, not a module.

## Rationale

A module boundary is a promise: the code behind it can be compiled and read
without the code in front of it. The bar for cutting one is therefore not
'this package would look better in its own module' but 'someone outside the
current owner needs this, and can have it without dragging the owner along'.
Every candidate that fails here fails on the second half of that sentence.

- The orchestration packages need the features. A module of their own would
  have to depend on `:shared`, and `:shared` would have to depend on it for the
  Koin binding — a cycle where the graph is acyclic today.
- The backup format is the Room schema. A module of its own would put KSP in
  the CLI's public dependency surface, which is the opposite of what the CLI
  wants.
- The file port is closed and real, but its consumer cannot leave `:shared`
  behind it, because the CLI also needs the backup format. A module that does
  not remove a dependency adds a node to the graph and a rebuild edge to the
  hot path.
- The observability port reaches the schema through its own recorder.

The measurements sharpen the last point. The module graph is not an abstract
preference here: a full `:shared` recompile takes minutes, and a cut that puts a
low-level, frequently-touched library *below* `:shared` turns every change to it
into a `:shared` recompile anyway. The only cuts with a real payoff are the ones
that let a consumer stop depending on `:shared` — and `:adr-cli` already has
one, `:import-cli` cannot have one, and the other two front ends are
applications by definition.

The option that was rejected on the merits is not rejected on cost. If a
future change makes the backup format independent of the Room schema — DTOs
built by hand, entities mapped outside the format package — then the backup
format becomes a real candidate, and this decision should be superseded rather
than worked around. That condition is written down here so the next reader
knows what would change the answer.

## Consequences

- **No new Gradle module is created**, and no existing module is renamed,
  merged or split. The module graph stays as the inventory reports it.
- **No production code, dependency, public API, Room schema, KSP output,
  backup format, sync order, persisted key or navigation route changes.** This
  decision is a decision about the build graph and about nothing else.
- **The inventory is the record.** `build-investigation/dependency-graph/` is
  regenerated on the tree named above, and `python3
  scripts/package-dependency-graph.py --check` must pass on it. The hand-written
  analysis in `analysis.md` describes that tree; it is the input the report
  renders, and it is updated with the tree, not beside it.
- **The pinned commit is not the currency check.** `--check` regenerates the
  inventory from the working tree and compares it, digest included, with the
  checked-in files; a source input that moves makes it fail. The commit the
  report names is the revision the numbers were taken at — `main`'s tip — and
  the tree the numbers describe is `main`'s. The digest is the proof of that,
  and it covers the hand-written analysis the report renders as well.
- **A new module must earn its place.** A proposal has to name the consumer
  outside the current owner, the closed dependency closure, the resolved
  configuration it lands in, and a measured build effect. 'It is neutral' and
  'it is used by another module' are not the same statement, and the second one
  without the first is what the `:core-base` precedent is.
- **Packages are split across modules, and a cut has to live with that.** A
  boundary that falls inside a package that exists in two modules (`core.ids`,
  `core.text`, `core.emoji`, `core.search`,
  `feature.tasks.domain.model`, `feature.projects.domain.model`,
  `core.platform`, and others) is a source change, not a build-graph change.
- **The known build defect is tracked separately.** `:import-cli:installDist`
  fails on a duplicate `runtime-desktop-1.13.0-beta02.jar` entry; the fix is a
  `duplicatesStrategy` on the distribution task (the way `:adr-cli` already
  does it), and it is a defect of its own — this decision neither fixes it nor
  lets it hide behind a module. It is #3534.
- **The incremental-build benefit of any candidate stays unmeasured**, and that
  is deliberate: no candidate survived, so there was nothing to measure a
  rebuild for. The plan, if a candidate ever appears, is to compile the module
  and its former owner from clean and to record the difference — the same way
  the 3m 41s figure above was taken.
- **What is not known is written down.** The Koin compiler plugin
  (`koin-compiler-plugin` 1.2.1) verifies a module's graph per compilation
  unit; a cut that moved a binding into a new module would need the plugin
  applied there with its own `compileSafety`, and the graph test with it. The
  Room and KSP side is known exactly — `:core-database` is the only module that
  runs KSP, and a candidate whose API mentions an entity inherits it. Reflection
  (`core/version`'s `Class.forName` for `BuildConfig`) and the string-keyed
  registries (`core/sync/HandlerRegistry.kt`,
  `feature/nav/deeplink/DeepLinkRegistry.kt`,
  `feature/genui/render/ComponentRegistry.kt`) are invisible to the import
  graph and would have to be read by hand for any future cut. The conditional
  `:pro` variant is in the graph only under `-PwithPro=true`, and a cut that
  touches the shell has to be checked with it on.

## Links

- `build-investigation/dependency-graph/report.md` — the regenerated
  inventory, pinned to the revision named above.
- `build-investigation/dependency-graph/analysis.md` — the hand-written
  ownership reading the report renders.
- `docs/decisions/2026-12-13-the-seed-composition-belongs-to-the-application.md`
  — the seed composition that moved to `bootstrap/` (#3507).
- `docs/decisions/2026-12-13-the-profile-content-reset-lives-in-the-application-layer.md`
  — the reset that moved to `application/profile` (#3508).
- `docs/decisions/2026-12-13-the-search-index-answers-in-the-search-features-words.md`
  — the search inversion that removed `core.search` from `:shared` (#3506).
- `docs/decisions/2026-12-13-the-ambient-identity-is-a-neutral-port.md` — the
  repository and tree split that made both packages genuinely neutral (#3509).
- `core-base/build.gradle.kts` — the module that already exists for the reason
  a file-and-port module would have existed for.
- Issue #3521 — the cascade rule's defect, and the walk's default it does not
  touch.
- Issue #3526 — the reset's one captured identity and one outer transaction.
- Issue #3527 — the post-commit cleanup journal and the Room table it writes.
- Issue #3525 (this spike), epic #3510.
