---
title: "Renovate replaces Dependabot for dependency PRs"
date: 2026-12-17
status: accepted
tags: [ci, dependencies, renovate, gradle]
---

# Context

Dependency PRs were created by Dependabot (`.github/dependabot.yml`) plus a
Dependabot auto-merge workflow. Four build-plugin versions live only in
`gradle.properties` (`agpVersion`, `kspVersion`, `koinCompilerPluginVersion`,
`koverVersion`) and are declared as `pluginManagement.plugins` defaults in
`settings.gradle.kts` (ADR `2026-12-17-one-version-one-place.md`). Dependabot's
Gradle ecosystem does not parse arbitrary version properties from
`gradle.properties`, so these four versions stopped receiving update PRs.

The repo also needs to keep one source of truth per version. Moving the four
versions back into `libs.versions.toml` would reintroduce duplicate/alias
ownership only to satisfy Dependabot.

# Idea

Use Renovate as the dependency PR bot. Keep Gradle catalog/wrapper and GitHub
Actions updates, and cover the four `gradle.properties` plugin versions with
narrow `custom.regex` managers that name exact Maven coordinates.

# Decision

- Add `renovate.json` at repo root.
- Enable managers: `gradle`, `gradle-wrapper`, `github-actions`, `custom.regex`,
  `npm`, `pep621`, `mise` (mise limited to Node.js runtime pin; other mise tools
  remain repo-policy managed).
- Target `dev`, weekly schedule (UTC, before 06:00 Monday), `prConcurrentLimit: 10`.
- Keep Kotlin/Compose/Detekt/Gradle-wrapper updates grouped as `build toolchain`.
- Keep the existing Kotlin ignore (`<2.5.1`) until detekt ships a build compiled
  for a newer Kotlin.
- Add four `custom.regex` managers, one per property/coordinate:
  - `agpVersion` → `com.android.application:com.android.application.gradle.plugin` (Google Maven)
  - `kspVersion` → `com.google.devtools.ksp:com.google.devtools.ksp.gradle.plugin` (Maven Central)
  - `koinCompilerPluginVersion` → `io.insert-koin:koin-compiler-gradle-plugin` (Maven Central)
  - `koverVersion` → `org.jetbrains.kotlinx.kover.aggregation:org.jetbrains.kotlinx.kover.aggregation.gradle.plugin` (Maven Central)
- Do not group these four `gradle.properties` bumps; update each property separately.
- Keep Node.js release-toolchain updates (`package.json`/`package-lock.json`,
  npm manager) grouped separately from Gradle/Kotlin and Python updates; isolate
  major from non-major updates. The Node.js runtime pin is managed from
  `mise.toml` (`mise` manager, node-only rule); duplicate npm `engines.node`
  updates are disabled.
- Keep Python scripts-project updates (`scripts/src/pyproject.toml`, pep621
  manager) grouped separately from Gradle/Kotlin and Node.js updates; isolate
  major from non-major updates. `scripts/pyproject.toml` is ruff config only (no
  dependency manifest) and is intentionally not a pep621 dependency source.
- Remove `.github/dependabot.yml`, `.github/workflows/dependabot-auto-merge.yml`,
  and Dependabot-only helper scripts/tests.
- Run Renovate via `.github/workflows/renovate.yml` (GitHub Actions,
  `renovatebot/github-action`, pinned by full SHA) on a schedule and manual
  dispatch with a pinned Renovate CLI version (`43.288.0`) and a required
  `RENOVATE_TOKEN`. Missing `RENOVATE_TOKEN` fails the workflow explicitly. The
  repo also remains compatible with the Renovate GitHub App if it is enabled
  instead.

# Rationale

Renovate supports Gradle repos and custom regex managers for non-standard version
locations. The regex managers are narrow (one property key, one file, one
coordinate) so Renovate edits only the existing property value in
`gradle.properties` and cannot create a second version source.

The self-hosted workflow is checked in so the deployment mode is explicit in the
repo; it needs a `RENOVATE_TOKEN` secret with repo access. If the Renovate
GitHub App is preferred/available, the workflow can be disabled and the app used
without changing `renovate.json`.

# Consequences

- Dependabot no longer creates PRs.
- AGP/KSP/Koin compiler/Kover updates become Renovate PRs against `dev`.
- `gradle.properties` remains the single source of truth for those four plugin
  versions.
- The `Toolchain build` CI lane still compiles/analyzes build-changing PRs
  (including dependency bumps) before merge.

# Links

- Issue: https://github.com/gazon1/sing/issues/3732
- Config: `renovate.json`, `.github/workflows/renovate.yml`
- Related: `2026-12-17-one-version-one-place.md`, `2026-12-17-a-version-bump-is-compiled-before-it-merges.md`
