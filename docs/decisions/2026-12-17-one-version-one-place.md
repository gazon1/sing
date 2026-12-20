---
title: "One version, one place: the catalog owns the app's libraries, gradle.properties owns the build's plugins"
date: 2026-12-17
status: accepted
tags: [build, gradle, dependabot, kover, version-catalog]
---

# Context

This repository had two version homes that both claimed to be "the source of
truth", and the overlap between them was where the build went red:

- `gradle/libs.versions.toml` — the catalogue of what the application ships
  and consumes: libraries, and the plugin versions that came with them.
- `gradle.properties` — the place Gradle reads BEFORE any script runs, and the
  only place a version can be read by the settings script.

The duplication was visible in three places at once, and each of them had its
own owner:

- Kover's version was in BOTH the catalog (`kover = "0.9.11"`) and the
  settings script (`id("org.jetbrains.kotlinx.kover.aggregation") version
  "0.9.11"`). The catalog entry was what Dependabot saw; the literal was what
  the build applied — so a Dependabot bump of the catalog entry changed
  NOTHING about the plugin the build used, and the only thing that noticed was
  `scripts/build-version-catalog-gate.py`, which existed for that single
  comparison.
- AGP was pinned by the catalog alias `libs.plugins.androidApplication`, so
  every module that needed AGP had to apply THAT alias — a copy of the number
  in every module's `plugins { }` block.
- The Koin compiler plugin and KSP were pinned the same way, through catalog
  aliases whose versions were plain version keys (`koin-compiler-plugin`,
  `ksp`) with no library behind them.

# Idea

Give every version exactly one address, and let the address follow what the
version belongs to:

- What the app ships or consumes → `gradle/libs.versions.toml`, read through
  `libs.*`.
- What only the build uses → `gradle.properties`, read by the settings script
  and handed to the build as the DEFAULT version of a plugin id.

A version that exists once cannot drift from itself, and the build that applies
it is the thing that fails when the version is wrong. Once the duplication is
gone, there is nothing left for a gate to compare — and a gate that compares
nothing is a gate that always passes, which is worse than no gate at all.

# Decision

**Plugin versions live in `gradle.properties`, and the settings script declares
them as the default version of their plugin id.** Four versions move:

| Property                    | Plugin                                       | Was                                    |
| --------------------------- | -------------------------------------------- | -------------------------------------- |
| `agpVersion`                | `com.android.application`, `com.android.kotlin.multiplatform.library` | catalog key `agp` + two aliases        |
| `kspVersion`                | `com.google.devtools.ksp`                    | catalog key `ksp` + alias              |
| `koinCompilerPluginVersion` | `io.insert-koin.compiler.plugin`              | catalog key `koin-compiler-plugin` + alias |
| `koverVersion`              | `org.jetbrains.kotlinx.kover.aggregation`    | catalog key `kover` + alias + a literal in `settings.gradle.kts` |

`settings.gradle.kts` declares the defaults in `pluginManagement.plugins`:

```kotlin
plugins {
    id("com.android.application").version(providers.gradleProperty("agpVersion").get()).apply(false)
    // …
}
```

and a module applies the plugin by its id alone — `id("com.android.application")` —
with no version of its own. The catalog keeps the aliases of the plugins that
travel with a library version (`kotlin`, `composeMultiplatform`, `room`,
`detekt`, `koin`, `tracer`) and every library version, alias and bundle.

**The catalog gate is deleted.** `scripts/build-version-catalog-gate.py` and
`scripts/tests/test_build_version_catalog_gate.py` are deleted, together with
the step in `.github/workflows/ci.yml` and the gate in `hk.pkl`.

**Dependabot keeps covering the toolchain it can see.** The Gradle ecosystem
reads plugin versions out of `settings.gradle.kts` as well as out of build files
(`dependabot-core`'s Gradle file parser treats a settings script as a build
file for the `plugins { }` block), and version-catalog entries out of
`gradle/libs.versions.toml`, so the group pattern in `.github/dependabot.yml`
covers the toolchain that is still visible to it.

# Rationale

**Why gradle.properties and not the catalog.** The catalog hands a version to a
plugin ONLY through an alias, and an alias in a module's `plugins { }` block is
a second copy of the number in every module. A module that applies
`id("com.android.application")` cannot drift from the module that applies
`id("com.android.kotlin.multiplatform.library")`, because neither of them
carries a version. The catalog's job is the app's dependencies; a coverage
tool and a compiler plugin are not the app's dependencies.

**Why the settings script can carry the default.** `pluginManagement.plugins`
is evaluated in the FIRST stage of the settings script, before the script body
runs: a top-level `val` is invisible there, `providers` is not. So the version
is read as `providers.gradleProperty("agpVersion").get()` — the same string,
from the same file, that every module's plugin request will resolve to.

**What the settings script cannot do.** It cannot read the version catalog: the
`libs` accessor does not resolve there — not in the `plugins { }` block, not in
`pluginManagement`, not in the body (Gradle limitation, gradle/gradle#24876),
and `settings.dependencyResolutionManagement.versionCatalogs` is an empty
builder container at settings-evaluation time. So the alternative to a property
— reading the catalog's `agp` entry from the settings script — was measured,
and it does not work without parsing the catalog file by hand. A property is the
smaller thing.

**The trap that had to be measured.** A plugin whose version comes from the
default declared in `pluginManagement.plugins` arrives at
`resolutionStrategy.eachPlugin` with a NULL `requested.version` — the default
is applied AFTER that strategy runs. The Koin compiler plugin has no
plugin-marker artifact, so its coordinate is written by that strategy, and
`${requested.version}` there produced
`io.insert-koin:koin-compiler-gradle-plugin:null` and a red build. The
strategy therefore reads the property itself: one number, read in two places
that are the same place.

**The DOT form of `version(...)` is deliberate.** Dependabot's Gradle parser
reads a plugin's version out of a `plugins { }` block with the regex
`version\s+<token>`: the infix form `version <expression>` matches it, and
the token it captures here is `providers.gradleProperty(` — not a version. The
dot form has no whitespace after `version`, so the parser finds no version and
leaves the plugin alone: a bogus version in the parser's dependency set would
be a dependency it cannot resolve, and an update it cannot write back. The
four plugin versions are the build's own; bumping them is a change of
`gradle.properties`.

**Why the gate goes with it.** The gate compared versions in two places, and
the comparison was the only thing it did that was not a lint of the build files
themselves. After the move, the pairs it compared were: the catalog against
itself (the catalog's versions are read by the build through `libs.*`, so a
disagreement was impossible by construction), the settings script against the
catalog (the Kover case — now one address), and the `gradle.properties` prefix
`version.*` against the catalog (the catalog owns those versions; a property
that repeats one is a duplicate, and there are none left). What remained was
the check for a hardcoded `group:artifact:version` literal in a build script: a
real class of rot — the build stays green and the library is a version somebody
wrote down months ago — but a class that no compilation can see and that a
review reads in the diff anyway. Keeping a Python parser alive to re-read the
build files that the diff already shows was the same mistake the toolchain
matrix was: a second reader of facts the build already states.

# Consequences

- One version, one address: AGP, KSP, the Koin compiler plugin and Kover are
  in `gradle.properties`; the catalog mentions none of them, and no module
  repeats them.
- **The honest cost: Dependabot no longer proposes bumps for these four.**
  The Gradle ecosystem of Dependabot creates dependencies out of build files,
  settings scripts and version catalogs — it fetches `gradle.properties` but
  parses nothing out of it (`dependabot-core`'s Gradle file parser only reads
  `gradle-wrapper.properties` for the distribution), so a version that lives
  only there stops being offered for a bump. What stays in the loop: every
  library in the catalog, and every plugin version that travels with one
  (`kotlin`, `composeMultiplatform`, `room`, `detekt`, `koin`, `tracer`). If
  automatic bumps of the four build plugins matter more than the single
  address, they go back into the catalog as version keys — that is the trade
  this ADR takes, and it is taken in full view of it.
- The catalog gate is gone, and so is the step that ran it in CI and the gate
  that ran it locally. The `Toolchain build` lane now starts at the compile.
- What is no longer caught by a script: a hardcoded `group:artifact:version`
  literal in a build file, and a version in `gradle.properties` that repeats a
  catalog version. Both are review questions now, and `CODING_STANDARDS.md` is
  where they are written down.
- `2026-11-10-the-catalog-owns-the-version.md` said "the catalog owns the
  versions" and "the gate owns the constraint". The first is still true of the
  versions the app uses; this ADR narrows it, because "the versions" also
  included a tool the app does not use. The second is gone: the constraint
  moved into the build, which refuses to run a detekt build compiled against
  another Kotlin (ADR `2026-12-17-the-build-is-the-toolchain-check.md`).
- A plugin that is a dependency of the APP belongs in the catalog. A plugin
  that only the build uses belongs in `gradle.properties`. The question to ask
  when adding a version is "who consumes this?", not "where do versions usually
  go?".

# Links

- Files: `gradle.properties`, `settings.gradle.kts`, `gradle/libs.versions.toml`,
  `hk.pkl`, `.github/workflows/ci.yml`, `.github/dependabot.yml`
- Related: `2026-11-10-the-catalog-owns-the-version.md`,
  `2026-12-17-the-build-is-the-toolchain-check.md`,
  `2026-12-17-a-version-bump-is-compiled-before-it-merges.md`
- Upstream: <https://github.com/gradle/gradle/issues/24876>
