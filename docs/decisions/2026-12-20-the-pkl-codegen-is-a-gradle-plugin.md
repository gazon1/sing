---
title: "The Pkl codegen is a Gradle plugin of this repository, not an inline block of a module"
date: 2026-12-20
status: accepted
tags: ["build", "pkl", "gradle", "architecture"]
issue: 3798
updated: 2026-12-21
---

# The Pkl codegen is a Gradle plugin of this repository, not an inline block of a module

> **Updated on 2026-12-21 (#3841).** The plugin no longer runs the Python
> scripts: the policy, the value channel and the check of the generated tree
> moved into the plugin, and the official Pkl CLI is the only program the
> pipeline runs. The DSL lost `policy`, `valuesAdapter` and `policyCheck`,
> because they named the deleted scripts. See
> `docs/decisions/2026-12-21-the-pkl-pipeline-runs-no-python.md`.

## Context

The Pkl integration of the application configuration was written inline, in
`shared/build.gradle.kts`: the task that runs the official Pkl Kotlin code
generator, the task that evaluates the root module into JSON, the task that
turns the JSON into Kotlin values, the task that proves the policy against the
fixtures, and the registration of the generated Kotlin as a source directory of
`commonMain`.

The integration is real, and it is used: the generated Kotlin is compiled by
`commonMain`, and the CI, the hooks and `scripts/changed-modules.py` know the
task names (`generateAppConfig`, `evaluateAppConfig`,
`generateAppConfigValues`, `checkAppConfigPolicy`).

What it was not is **reusable**. Everything the integration needs is in the
build script of one module: the tasks, their input and output declarations, the
sanitized environment, and the registration of the generated source directory.
A second configuration — another Pkl corpus, another module, another consumer —
would have to copy that block, and a copied block is a second implementation
that drifts: a task that forgets its `@CacheableTask`, a registration that
forgets its `dependsOn`, an environment that is read at configuration time
instead of through a provider.

Two things constrained the shape of the answer:

- **A plugin project of the main build cannot be applied by a module of that
  build.** The plugin classes would have to be on the buildscript classpath of
  a project that does not depend on them, and a buildscript classpath cannot
  carry a project dependency. The plugin has to be resolvable **by id**, and the
  only way to have an id without publishing an artifact anywhere is a composite
  build.
- **The plugin has to see the Kotlin Multiplatform DSL, and it must not ship
  it.** The registration of the generated Kotlin goes through
  `KotlinMultiplatformExtension.sourceSets`, and that class belongs to the
  Kotlin Gradle Plugin — the very plugin the consuming build already applies. A
  copy of the DSL on the plugin's own classpath would be a second class with
  the same name, and the extension the plugin reads would not be the one the
  project applied.

## Idea

- Extract the integration into a plugin of this repository, applied by id, and
  keep the **behaviour** — the task names, the flags the policy receives, the
  output layout, the cache guarantees — exactly as it was.
- Keep the **policy** where it was. What the evaluation may read, and what it
  must refuse, lives in `scripts/evaluate-app-config.py`, and the plugin passes
  that script the arguments it has always been passed.
  (Superseded by #3841: the policy moved into the plugin, and the official
  CLI is the only program the pipeline runs.)
- Prove the plugin with its own tests, against a real Kotlin Multiplatform
  project, and let a change of the plugin select them.

## Decision

- **The plugin lives in `build-logic/pkl`, as an INCLUDED build.** The root
  `settings.gradle.kts` includes it in `pluginManagement`, and a module
  applies it with `id("singularity.pkl")`. The plugin id is
  `singularity.pkl`; the implementation class is
  `com.singularity.todo.pkl.PklCodegenPlugin` — and the package carries no
  `build` component, because the `.gitignore` of the repository carries `**/build/`
  for the outputs of the modules, and that pattern matches a DIRECTORY named
  `build` anywhere — the package directory of the plugin included. The sources
  under `com/singularity/todo/build/pkl/` were silently ignored by git: a file
  that git does not track is a file nobody reviews and nobody builds.
- **The DSL is `pklCodegen { … }`** and declares: `name`, `modules`,
  `rootModule`, `rootClass`, `allowlist`, `fixtures`, `outputDir` and
  `sourceSets`. (`policy`, `valuesAdapter` and `policyCheck` were part of it
  until #3841 — they named the Python scripts, and the scripts are gone. The
  `fixtures` decide whether the policy-check task exists at all.)
- **The task names are derived from `name`** and did not change:
  `generateAppConfig`, `evaluateAppConfig`, `generateAppConfigValues` and
  `checkAppConfigPolicy`. A task that is renamed is a task that the CI, the
  hooks and the scripts have to be told about, and a rename nobody is told
  about is a task that runs when nobody asked for it.
- **The output layout did not change**: `types/kotlin`, `values` and
  `<Root>.json` under the declared `outputDir`.
- **The registration goes through the PUBLIC Kotlin Multiplatform API.** The
  Kotlin Gradle Plugin is a `compileOnly` dependency of the plugin build: the
  plugin reads the project's own instance of the DSL and ships none.
- **The dependency of the compilations on the generation is EXPLICIT.** Every
  `KotlinCompilationTask` of the consuming module depends on the generation
  task, because a source directory that is not the output of a task carries no
  dependency.
- **The tasks are wired in `afterEvaluate`.** The name of the configuration —
  and therefore the names of the tasks — is known only after the build script
  has been evaluated.
- **The version catalogue is the root one.** The included build reads
  `gradle/libs.versions.toml` through
  `versionCatalogs { create("libs") { from(files("../../gradle/libs.versions.toml")) } }`,
  so the plugin compiles against the same Kotlin the application compiles with.
- **The dead code went with the extraction.** `IsolatedProcessTask`,
  `appConfigPython` and `absoluteExecutable` were never used by any task of
  the module; they are gone rather than carried into a plugin that would own
  them.
- **The plugin has tests, and a change of it selects them.**
  `scripts/changed-modules.py` routes a change under `build-logic/` (or of
  `settings.gradle.kts`) to the task `:pklPluginTest`, which is a bridge to the
  test task of the included build — a task of an included build is not
  addressable as `:pkl:test` from the main build. The CI runs the same task in
  the toolchain lane.

## Rationale

**A plugin is the shape the requirement names.** The requirement is that a
second consumer may generate its configuration from Pkl without copying the
integration. A copy is not a reuse: the copies drift, and the drift is silent
until a build cache serves a stale result. One implementation, applied by id,
is the only thing that makes the second consumer a declaration rather than a
fork.

**The composite build is the only way to have an id without publishing.** A
module of the main build cannot be applied by a module of the same build —
the plugin classes would have to be on the buildscript classpath of a project
that does not depend on them, and a buildscript classpath cannot carry a
project dependency. Publishing to a repository would make every change of the
build logic a release of the repository, which is a cost the requirement does
not ask for.

**The behaviour did not have to change, and it did not.** The task names are
referenced by `scripts/changed-modules.py`, by `hk.pkl` and by the CI; the flags
are read by `scripts/evaluate-app-config.py` and by
`scripts/check-app-config-policy.py`; the output layout is read by the value
channel and by the gates that prove the configuration is not duplicated in the
tree. A refactoring that changes one of them is a change of behaviour, and it
would have to be proved as such.

**The policy stayed in the script.** The plugin knows how to run a policy; it
does not know what the policy is. The flags that say what the evaluation may
read are one answer, and a second copy of them — in the plugin — is a second
answer to the question "what may this read".
 (Superseded by #3841: the policy and the flags are one program now — the
 plugin — and the only program it runs is the official CLI.)

**`compileOnly` for the Kotlin plugin is the correct coupling.** The plugin
runs inside a build that already applies the Kotlin plugin. Shipping a second
copy of the DSL classes would mean two classes with the same name, and the
extension the plugin reads would not be the one the project applied.

**The plugin needs its own tests, because "applied" is not "working".** The
suite runs against a real Kotlin Multiplatform project: a stub of the Kotlin
API would prove that the stub works and not that the plugin does. The tests
assert on facts — the tasks that exist, the source directories that were
registered, the flags the policy received, the reuse of the configuration cache
— and not on the shape of a Gradle object.

## Consequences

- **A second configuration is a declaration.** A module applies
  `id("singularity.pkl")`, adds the tools to `pklTools`, and fills in the
  `pklCodegen` block. It carries no copy of the tasks.
- **The build has one more included build.** The plugin build resolves its own
  dependencies, declares its own repositories (an included build inherits
  nothing), and pins the daemon JVM the same way the root build does.
- **The plugin is versioned by the repository, not by a release.** There is no
  plugin version to bump and nothing to publish; the plugin id resolves to the
  code of this checkout.
- **The plugin refuses two mistakes loudly.** A module that does not apply the
  Kotlin Multiplatform plugin, and a configuration that declares no source set,
fail at configuration time with a message that names the mistake.
- **The wiring is checked in one place now.** The registration of the generated
  Kotlin and the dependency of the compilations on it live in the plugin; the
  module keeps the Compose stability contract and nothing else of the build
  logic of the generation.
- **A change of the plugin is a change of the build**, and the build selects the
  toolchain lane and the plugin's tests for it — locally through
  `scripts/changed-modules.py`, and in CI through the `build` path filter.
- **The extraction is behaviour-preserving and reversible.** The rollback is one
  `git revert`: the tasks go back into `shared/build.gradle.kts` with the same
  names, the same flags and the same layout, and nothing that consumes the
  generated Kotlin changes.

## Links

- #3798 (this change), #3664 (the boundary of the configuration),
  #3665 (the spike whose outcome the integration is)
- `build-logic/pkl/` — the plugin
- `docs/architecture/pkl-codegen-plugin.md` — the reference of the DSL and of
  the guarantees
- `settings.gradle.kts` — `pluginManagement { includeBuild("build-logic/pkl") }`
- `shared/build.gradle.kts` — the consumer of the plugin
- `build.gradle.kts` — the bridge task `:pklPluginTest`
- `scripts/changed-modules.py` — the routing of a change of the plugin
- `docs/decisions/2026-12-16-the-pkl-app-config-boundary.md` — the boundary
  the plugin implements
