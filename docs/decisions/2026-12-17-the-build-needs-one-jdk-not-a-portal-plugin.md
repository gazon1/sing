---
title: "The build asks for one JDK, so it needs no toolchain resolver from the Gradle Plugin Portal"
date: 2026-12-17
status: accepted
tags: ["build", "gradle", "ci", "infrastructure"]
---

# The build needs one JDK, not a portal plugin

## Context

On 2026-12-16 the GitHub-hosted runners stopped being able to reach the
Gradle Plugin Portal. Every job of this repository died the same way, at the
same place, before a single task ran:

```
* Where: Settings file '.../settings.gradle.kts' line: 81
* What went wrong:
Plugin [id: 'org.gradle.toolchains.foojay-resolver-convention', version: '1.0.0']
was not found in any of the following sources:
  - Plugin Repositories (could not resolve plugin artifact
    'org.gradle.toolchains.foojay-resolver-convention:...:1.0.0')
```

The failure was not this branch's fault. `dev` failed with the identical
error in run `49791153109` (2026-12-16 11:58Z), while the earlier `dev` run
`49776282661` (10:34Z) had been green — the portal went away between the two
runs. From a developer machine the same artifact answers `200`; only the
runners lost it.

Two facts make the diagnosis what it is:

- **The plugin exists and the version is right.** `1.0.0` is the current
  release of `org.gradle.toolchains.foojay-resolver-convention` on the portal.
- **The plugin is nowhere else.** `org.gradle.toolchains:foojay-resolver`
  answers `404` on `repo1.maven.org` and on Google's Central mirror, and the
  plugin marker answers `404` on the mirror too. Central carries zero
  artifacts for the group `org.gradle.toolchains`.

So the portal was not a fallback for this plugin — it was the only source.
And because the plugin was applied in the `plugins {}` block of
`settings.gradle.kts`, its resolution happened during *settings evaluation*:
an unreachable portal took the whole build down, not one task.

The plugin was there to provision JDKs. Two modules asked for a JDK that the
repository could not otherwise supply: `:detekt-rules` and
`:tools:unwritten-properties` asked for `jvmToolchain(17)`, and 17 was not
installed on the runners — Gradle had to download it, and the foojay resolver
was what registered the download repository.

## Decision

- **The foojay resolver is not applied.** `settings.gradle.kts` no longer
  declares `org.gradle.toolchains.foojay-resolver-convention`.
- **Every module asks for JDK 21.** `:detekt-rules` and
  `:tools:unwritten-properties` move from `jvmToolchain(17)` to
  `jvmToolchain(21)`, which is what every other module already asked for.
- **JDK 21 comes from the daemon JVM criteria.**
  `gradle/gradle-daemon-jvm.properties` pins the daemon to Zulu 21 and gives
  Gradle a download URL for it. Gradle 9's own toolchain provisioning service
  installs that JDK for a `jvmToolchain(21)` request — no plugin required.
- **CI keeps installing JDK 21** through `.github/actions/setup-jvm-gradle`
  (`actions/setup-java`, Zulu 21), which is what the current JVM and the
  daemon criteria agree on.

## Rationale

The alternative was to keep the plugin and make its resolution non-fatal.
That is not possible: a plugin in the `plugins {}` block is resolved eagerly,
and a resolution failure there aborts settings evaluation. Applying the plugin
imperatively (`pluginManager.apply(...)`) does not help either — measured, not
assumed:

- `pluginManager.apply('org.gradle.toolchains.foojay-resolver-convention')`
  fails with *Plugin with id '…' not found*, because the imperative form only
  applies plugins that are already on the buildscript classpath, and it does
  not pick up a default version declared in `pluginManagement.plugins`.
- `pluginManager.apply('org.gradle.toolchains.foojay-resolver-convention:1.0.0')`
  fails with *Plugin with id 'org.gradle.toolchains.foojay-resolver-convention:1.0.0'
  not found* — the `id:version` notation is not understood there.
- A version injected through `pluginManagement.resolutionStrategy.eachPlugin`
  is not consulted by the imperative form either (same failure).

So the portal dependency could only be removed by not needing the plugin.

Not needing it is cheap, because Gradle 9 provisions the JDK the build asks
for without any plugin. Measured with a cold `GRADLE_USER_HOME` and no
foojay plugin: a `jvmToolchain(21)` request provisioned Zulu 21 from the
daemon criteria URL and the build compiled — while the same request for 17
failed with *Cannot find a Java installation on your machine … Toolchain
download repositories have not been configured*. The built-in service serves
the pinned JDK, not an arbitrary one, so the build has to ask for the JDK the
repository already pins. That is why both modules moved to 21 rather than the
resolver being kept for them.

17 bought nothing: the Gradle daemon runs on Zulu 21 (the daemon criteria pin
it), detekt runs inside that daemon, and the `:detekt-rules` plugin JAR is
loaded by a 21 JVM. A 17 target was a second JDK requirement paid for with a
dependency on a single host.

## Consequences

- **The build no longer needs `plugins.gradle.org` to evaluate.** The portal
  stays in `pluginManagement.repositories` as the last fallback, but no plugin
  in this build resolves only from it, so its outage cannot stop a job.
- **The build needs exactly one JDK, 21.** A developer machine with any JDK
  21 is enough; the daemon criteria provision Zulu 21 when the current JVM is
  something else. A machine with neither has to install a JDK 21 — which is
  the same requirement every other module of this repository already had.
- **The runners keep a JDK 17 that nothing asks for.** The GitHub runner image
  ships one and Gradle auto-detects it; it is simply not used any more.
- **`api.foojay.io` is still in the path** — through the daemon JVM criteria
  URL — for a developer whose current JVM is not Zulu 21. That dependency
  predates this decision, and it is a different host from the plugin portal:
  the portal serves plugin markers, `api.foojay.io` serves JDK downloads.
- **The lesson is not that the portal is unreliable, but that a settings-level
  plugin is a single point of failure for the whole build.** The Kover
  plugin in the same block failed the same way on 2026-11-18 (ADR
  2026-11-19-maven-central-mirror-is-listed-first); the mirror fixed that
  one. This ADR removes the last plugin that had no second source.

## Links

- `settings.gradle.kts` — `pluginManagement.repositories`, `plugins {}`
- `gradle/gradle-daemon-jvm.properties` — the pinned Zulu 21 and its download URL
- `.github/actions/setup-jvm-gradle/action.yml` — the JDK 21 that CI installs
- `detekt-rules/build.gradle.kts`, `tools/unwritten-properties/build.gradle.kts`
  — the two modules that moved from 17 to 21
- `docs/decisions/2026-11-19-maven-central-mirror-is-listed-first.md` — the
  earlier outage, and the portal's last job in this build
- Runs `49776282661` (green) and `49791153109` (red) of `dev`, 2026-12-16
