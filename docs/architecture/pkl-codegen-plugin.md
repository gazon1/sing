# The Pkl codegen plugin

**What this file is:** how a Kotlin Multiplatform module turns Pkl modules into
Kotlin, and what the plugin that does it guarantees.

The plugin is `dev.gazon1.pkl-kmp`. It is the **external** plugin from
[`gazon1/pkl-kotlin-gradle-plugin`](https://github.com/gazon1/pkl-kotlin-gradle-plugin),
resolved from JitPack under an immutable release tag. It is not a module of
this repository and not an included build of it: this repository used to own
that plugin, and the ownership moved (ADR
[`2026-12-28-the-pkl-codegen-is-an-external-plugin.md`](../decisions/2026-12-28-the-pkl-codegen-is-an-external-plugin.md)).

## The ownership split

Two owners, one boundary:

| Owner | Contract |
|---|---|
| The external plugin | The reusable Gradle/Pkl integration: the tasks, the lifecycle of the tools, the sanitized environment, the flags of the official CLI, the secret scan, the output publication and the registration of the generated Kotlin in the Kotlin Multiplatform source sets. |
| This repository | The AppConfig schema, the declared inputs (the environment variables the generation reads and the checkout's own file), the policy fixtures and their expectations, and the release gate that refuses a release that names the wrong project. |

Nothing of the plugin is copied into this repository, and nothing of the
application policy is pushed into the plugin: a second implementation of the
integration is a second answer to the question "what may this read".

The boundary decisions are ADR
[`2026-12-16-the-pkl-app-config-boundary.md`](../decisions/2026-12-16-the-pkl-app-config-boundary.md),
ADR
[`2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md`](../decisions/2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md)
and ADR
[`2026-12-21-the-pkl-pipeline-runs-no-python.md`](../decisions/2026-12-21-the-pkl-pipeline-runs-no-python.md).

## How it is resolved

The plugin is applied by id, and the version is declared ONCE, in
`gradle.properties`:

```kotlin
// gradle.properties
pklKmpPluginVersion=v0.1.1
```

```kotlin
// settings.gradle.kts — pluginManagement
exclusiveContent {
    forRepository {
        maven {
            name = "JitPack"
            url = uri("https://jitpack.io")
        }
    }
    filter {
        includeModule("com.github.gazon1", "pkl-kotlin-gradle-plugin")
    }
}
```

```kotlin
// settings.gradle.kts — resolutionStrategy.eachPlugin
if (requested.id.id == "dev.gazon1.pkl-kmp") {
    useModule(
        "com.github.gazon1:pkl-kotlin-gradle-plugin:" +
            providers.gradleProperty("pklKmpPluginVersion").get(),
    )
}
```

The coordinate is an immutable **release tag**, never a branch and never a
floating version: a build that resolves a different plugin than the one that
was verified is a build that was never verified. JitPack serves one group,
and it serves it from anywhere on the internet, so it is fenced with
`exclusiveContent` — the plugin is resolved from JitPack and from nowhere
else, and nothing else of this build is ever looked up there.

The plugin is published as a MODULE and not as a plugin-marker artifact, so
the `plugins {}` DSL alone cannot resolve it: the coordinate is named in the
resolution strategy, above.

## The DSL

```kotlin
import dev.gazon1.pkl.PklEnvironmentVariable

pklCodegens {
    register("AppConfig") {
        modules.set(rootProject.layout.projectDirectory.dir("config/app-config"))
        rootModule.set("AppConfig.pkl")
        rootClass.set("AppConfig")
        outputDir.set(layout.buildDirectory.dir("generated/pkl/appConfig"))
        sourceSets.add("commonMain")
        environment.put("SUPABASE_URL", PklEnvironmentVariable(propertyKey = "supabase.url"))
        propertiesFile.set(rootProject.layout.projectDirectory.file("local.properties"))
    }
}
```

| Property | Meaning |
|---|---|
| the registration name | The name of the configuration. The **tasks are named after it** — see below. It must be UpperCamelCase. |
| `modules` | The directory that holds the Pkl modules. It is the root: nothing outside it is read. |
| `rootModule` | The root module, relative to `modules`. The evaluation evaluates it and the types are named after it. |
| `rootClass` | The class the root module generates, as the value channel writes it. |
| `outputDir` | Where the generated Kotlin lands. Under `build/`, always. |
| `sourceSets` | The Kotlin Multiplatform source sets that compile the generated Kotlin. |
| `environment` | The declared environment names, and the key of the properties file each of them falls back to. |
| `propertiesFile` | The checkout's own `local.properties`. The fallback of the environment. **Optional** — a checkout without one is a supported checkout. |
| `javaVersion` | The version of the JVM the Pkl tools run with. Optional, `21` by default. |
| `fixtures { … }` | The fixtures the policy check is judged by, and the manifest that declares the scenarios. **Optional** — it decides whether the check task exists. |

The plugin does **not** decide what the configuration contains — the Pkl modules
do that. What the evaluation **may read** is declared by the consumer, and the
consumer of this repository declares it in the build script of the module that
owns the configuration.

## The declaration of the environment inputs

The declaration is the answer to the question "what may this read": a name
that is not declared is not readable by a module, and the declaration is what
a reviewer reads. It is a literal map in `shared/build.gradle.kts`:

```kotlin
val appConfigEnvironmentInputs: Map<String, String> =
    mapOf(
        "SUPABASE_URL" to "supabase.url",
        // … the six variables of the configuration
    )
```

The key is the one the checkout's own `local.properties` uses for the
variable: the environment wins, and the file answers for an absent or an empty
variable. The map is handed to the plugin through the `environment` property
of the registration — the contract of the plugin, unchanged.

There is **no classification** of the variables here, and there is no file to
read: a variable is either declared or not declared. The safety of the inputs
comes from that explicit contract and not from a homemade classification of
the names — the plugin refuses a value that has the **shape** of a secret,
whatever the variable is called, and the policy fixtures prove that it does.

The **values** are read when the plugin snapshots its inputs, and they are an
`@Input` of the generation task: a changed value invalidates the task and the
build cache key, and the configuration cache cannot carry the value of an
earlier build.

## The tasks

The names are derived from the registration name, and they are the names the
CI, the hooks and the scripts of the repository know:

| `register("AppConfig")` | What it does | Group |
|---|---|---|
| `generateAppConfig` | Evaluates the root module, runs the official Pkl Kotlin code generator over the modules, writes the value channel and **publishes** the result. | `build` |
| `buildAppConfigPklBundle` | The evaluation and the generation, before the publication. Cacheable. | `build` |
| `checkAppConfigPolicy` | Proves the policy against the fixtures. Registered only when `fixtures` is declared. | `verification` |
| `guardPklOutputs` | The lease that keeps a publication and a `clean` from stepping on each other. | — |

The lease is also what keeps TWO builds in the same checkout apart: the second
one refuses to publish while the first one holds the lease, and says so. A
checkout that runs two builds at once waits for the first one instead of
racing it for the same directory.

The output layout under `outputDir` is the plugin's, and it is the one the
application configuration has always had:

```
<outputDir>/types/kotlin   the generated types
<outputDir>/values         the generated values
<outputDir>/AppConfig.json the evaluated root module
```

## The policy of the evaluation

The evaluation is the one place where the build touches the outside world, and
the plugin keeps that touch small:

- the process that evaluates the configuration starts with an environment that
  holds the **approved variables and nothing else** — no `PATH`, no `HOME`, no
  variable of the shell that started the build;
- the names are **declared in the repository** (in the build script of the
  module that owns the configuration), and a name nobody read is a name
  nobody declared;
- the flags of the official CLI refuse everything else:
  `--no-project`, `--allowed-modules=file:` and
  `--allowed-resources=env:,prop:pkl.outputFormat`;
- a value that has the **shape** of a secret is refused, whatever it is
  called;
- a declaration that is named like a secret is refused **before** the evaluator
  runs, and the evaluated configuration is checked the same way, recursively: a
  value that is *computed* is exactly the value the application reads;
- a diagnostic never prints the value of an approved variable.

## The checkout's own file

The build reads the values of the configuration from TWO channels: the
environment of the build, and the file of the checkout. The environment comes
first — a build that says what it wants says it louder than a file that says
what it usually wants — and the file is the fallback.

The consumer says WHICH file it is, and the plugin owns the channel:

```kotlin
propertiesFile.set(rootProject.layout.projectDirectory.file("local.properties"))
```

The file is OPTIONAL, and only the keys the declaration names are read: the file
holds the keys of the whole checkout — the path of the SDK among them — and a
value that no approved variable names is neither configuration nor an input of
the build.

The file is read with `java.util.Properties` — the parser of the format is the
one the platform reads it with everywhere else — and the values are trimmed. An
EMPTY environment variable does not win: a variable that is set to nothing says
nothing, and a channel that took it as the answer would drop a value the
checkout does carry. A variable that is set to something wrong stays the
answer, so that the validation fails loudly instead of being masked by a
fallback.

## The policy fixtures

The fixtures are **this repository's**: the fixture modules under
`config/test-fixtures/app-config` and the expectations of
`config/test-fixtures/app-config/scenarios.json` are the AppConfig policy. The
plugin only runs them — the manifest names the scenario, the fixture, the
approved names of the scenario, the environment of the scenario and what the
scenario must prove.

```bash
./gw :shared:checkAppConfigPolicy
```

The scenarios are the two halves of a contract: the positive ones — a module
that is valid evaluates, an approved variable reaches the output, the one
allowed property is readable — and the negative ones — an unapproved variable
is invisible, a system property is refused, a package module is refused, a file
outside the configuration root is refused, a malformed module fails with
diagnostics that name it, a property that is named like a secret is refused, a
value that has the shape of one is refused. The generated tree is proved too: a
declaration that was removed leaves no Kotlin behind, and a failed generation
leaves no output that could be mistaken for a complete one.

## What the plugin guarantees

- **The generated Kotlin is a source set of the consuming module.** The
  registration goes through the public Kotlin Multiplatform API
  (`kotlin { sourceSets { … } }`), not through the Java `SourceSet` the
  official Pkl plugin wants: that one does not exist in a Kotlin Multiplatform
  module, and the internals of the Kotlin Gradle Plugin are not an API to build
  a plugin on.
- **The source sets are discovered lazily.** A source set that is declared
  AFTER the registration is registered as well: the plugin tracks the source
  sets of the module as they are created, and a registration that came first
  does not lose a target that came second.
- **Every Kotlin compilation of the module depends on the generation.** The
  dependency is explicit: a source directory that is not the output of a task
  carries no dependency, and a compilation that ran before the generation would
  compile the previous generation — or nothing at all on a clean checkout.
- **The evaluation is cacheable, and the check is not.** The evaluation is a
  pure function of the Pkl modules, of the tools, of the declared environment
  and of the JVM the tools run with, so the bundle task is cacheable. A check
  that a build cache can restore is a check that stops running, so the policy
  check is not cacheable.
- **Every value that changes the result is an input.** The modules, the root
  module, the tools, the declared environment and the **identity of the JVM**
  are declared inputs of the tasks that run the tools. The **path** of the JVM
  is not one: a path is a property of the machine, and a build cache entry that
  carries it does not travel. The identity — the vendor and the version — is
  what says whether the result of a build may be reused.
- **The declared environment is an input, and it is read late.** The names come
  from the declaration and the values from the environment of the build, read
  when the task snapshots its inputs — so the value is never captured by the
  configuration cache at configuration time. A variable that is **not** declared
  is not an input of anything.
- **Nothing is published half-written, and a failed publication destroys
  nothing.** The result is prepared in a staging place **next to** the place it
  belongs to — the same filesystem, so that publishing it is a rename and not a
  copy — and published by a transaction: the result that is there is moved
  aside to a backup, the staging takes its place, and the backup is removed. A
  publication that fails puts the backup back, so the output of the build
  before it is left exactly as it was.
- **Nothing of Pkl reaches an artifact.** The tools sit on the classpath of the
  **tasks**, and on no compilation and no runtime.
- **The output is reproducible.** The official generator writes a Java-mapper
  properties file next to the Kotlin, and its content carries the time of the
  run. The plugin removes it, and a removal that failed fails the task.

## The release gate

The gate that refuses a release that names the wrong project is **this
repository's**, and it lives in `shared/build.gradle.kts`
(`checkProductionAppConfig`): it reads the **evaluated** configuration — the
JSON the plugin published — and it depends on the task that wrote it. The gate
is ordinary build logic, and it is wired to the declared output of the
generation: a gate that reads a file before its producer wrote it is a gate
that reads the file of the build before it.

## How a second consumer applies it

```kotlin
plugins {
    id("dev.gazon1.pkl-kmp")
    id("org.jetbrains.kotlin.multiplatform")
}

dependencies {
    add("pklTools", libs.pkl.tools)
}

pklCodegens {
    register("MyConfig") {
        modules.set(layout.projectDirectory.dir("config/my-config"))
        rootModule.set("MyConfig.pkl")
        rootClass.set("MyConfig")
        outputDir.set(layout.buildDirectory.dir("generated/pkl/myConfig"))
        sourceSets.add("commonMain")
    }
}
```

The task of that consumer is `generateMyConfig`, and its value API is
`MyConfigValues` — the file `MyConfigValues.kt` in the package of the generated
types. The consumer keeps its own `outputDir`, so two configurations of two
modules never write into the same tree.

The `pklTools` configuration is created by the plugin, so the consumer's
`dependencies {}` block can add the tools to it: a configuration that exists
only after the build script was evaluated is a configuration that nothing can
depend on. The tools are **not** on the runtime classpath of the consumer —
the configuration is not extended by any other one.

## The tests of the plugin

The suite of the plugin lives in the **external repository**
(`gazon1/pkl-kotlin-gradle-plugin`), and it runs against a **real** Kotlin
Multiplatform project and the **real** Pkl tools. This repository proves its
own half:

- `./gw :shared:checkAppConfigPolicy` — the policy of the AppConfig
  evaluation, against the fixtures of this repository;
- `python3 scripts/check-app-config-runtime-deps.py` — no Pkl artifact reaches
  a runtime classpath.

## Links

- `gazon1/pkl-kotlin-gradle-plugin` — the plugin, its documentation and its suite
- `config/app-config/` — the AppConfig modules; the declaration of the environment inputs is in `shared/build.gradle.kts`
- `config/test-fixtures/app-config/` — the policy fixtures and their expectations
- `docs/decisions/2026-12-28-the-pkl-codegen-is-an-external-plugin.md` — the ownership
- `docs/decisions/2026-12-21-the-pkl-pipeline-runs-no-python.md` — the decision
- `docs/decisions/2026-12-21-the-checkouts-own-file-is-a-channel-of-the-build.md` — the channel of the checkout's own file
- `docs/decisions/2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md` — the extraction
- `docs/decisions/2026-12-16-the-pkl-app-config-boundary.md` — the boundary of the configuration
- `docs/decisions/2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md` — the declaration of the environment inputs
- `shared/build.gradle.kts` — the consumer of the plugin
