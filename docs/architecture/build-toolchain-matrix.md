# Build toolchain compatibility matrix

> Pinned toolchain contract for this repository. This file is the documented
> matrix checked by `scripts/check-build-toolchain-matrix.py` and the
> `build toolchain matrix` gate. It records the pinned versions, the official
> compatibility evidence consulted, and the evidence-backed decision for
> combinations that fall outside a published support range.

## Pinned versions

The versions below are read from the build, not copied by hand:

| Component | Version | Source |
|---|---:|---|
| Kotlin Gradle Plugin | 2.4.10 | `gradle/libs.versions.toml` (`kotlin`) |
| Android Gradle Plugin | 9.5.3 | `gradle/libs.versions.toml` (`agp`) |
| Android KMP library plugin | 9.5.3 | `gradle/libs.versions.toml` (`androidMultiplatformLibrary`, version ref `agp`, id `com.android.kotlin.multiplatform.library`) |
| Gradle wrapper | 9.9.4 | `gradle/wrapper/gradle-wrapper.properties` |
| Node.js (release tooling only) | 26.15.0 | `mise.toml` (`node`) |

The Node toolchain is not part of the application build: it exists for the
release tooling (`semantic-release` and `commitlint`), whose exact versions are
pinned in `package-lock.json`. It is installed with
`npm ci --ignore-scripts --no-audit --no-fund` — the lockfile is installed
without lifecycle scripts, so a `postinstall` of a dependency is code that
never runs in a workflow a fork can start. The version authority runs
`semantic-release --dry-run --no-ci` for a manual run and `semantic-release`
for the production one; see `docs/how-to/release.md`.

## Official compatibility evidence

Evidence checked on 2026-11-30, re-checked on 2026-12-17 after the AGP 9.5.3 /
Gradle 9.9.4 bump: the Kotlin guide rows, the AGP 9.5 compatibility table and
the 9.5.3 section of the AGP 9.5.0 release notes page were read again on that
date.

| Source | What it says | Link |
|---|---|---|
| Kotlin Multiplatform compatibility guide | The guide publishes one row per Kotlin line. The rows this repository judges against are listed under "Published compatibility ranges" below, and that table is the one the gate reads. | https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html |
| AGP 9.5.0 release notes | AGP 9.5 default/minimum Gradle 9.6.0; JDK 17; SDK Build Tools 36.0.0. Android publishes no separate notes page for a 9.5.x patch release — the 9.5.0 page carries the 9.5.x fixes — so this is the release-notes source for the pinned AGP 9.5.3. | https://developer.android.com/build/releases/agp-9-5-0-release-notes |
| AGP/Gradle compatibility page | "Which version of Gradle is required for each version of the Android Gradle plugin" — the source of the 8.x rows of the "AGP minimum Gradle versions" table below. | https://developer.android.com/build/releases/gradle-plugin |
| AGP release notes compatibility tables | Each AGP release notes page carries a "Compatibility" table with the minimum Gradle version that release requires — the source of the 9.x rows of the table below. | https://developer.android.com/build/releases/agp-9-1-0-release-notes |
| KGP Gradle configuration docs | Kotlin Gradle plugin is applied through Gradle plugin DSL; project uses Kotlin/JVM/Multiplatform with AGP via version catalog. | https://kotlinlang.org/docs/gradle-configure-project.html |

## Published compatibility ranges

The guide publishes one row per Kotlin line. The rows below are the ones this
repository judges against — the line it pins, and the lines published after it
(the ones a future bump would land on) — as checked on 2026-12-17. The pinned
Kotlin version is judged against the row that covers it, so a Kotlin line the
guide publishes is not mistaken for a line it does not. A Kotlin line that is
not in this table has no published range here, and the gate then asks for an
evidence-backed exception rather than assuming one.

| Kotlin line | Gradle | AGP |
|---|---|---|
| 2.5.0 | 8.14-9.8.1 | 8.8.2-9.4.1 |
| 2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0 |
| 2.4.20-2.4.21 | 7.6.3-9.7.0 | 8.5.2-9.3.1 |

Source: https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html

## AGP minimum Gradle versions

The Kotlin compatibility range says which Gradle and AGP versions work *together
with a given Kotlin line*. It does not say that every Gradle version inside that
range works with every AGP version inside it: each AGP release has its own
minimum Gradle version, and a combination that satisfies the Kotlin row can
still be refused by AGP. The table below records those minimums, so the gate can
check the pinned AGP against the pinned wrapper independently of the Kotlin row.

| AGP | Minimum Gradle |
|---|---|
| 8.5 | 8.7 |
| 8.6 | 8.7 |
| 8.7 | 8.9 |
| 8.8 | 8.10.2 |
| 8.9 | 8.11.1 |
| 8.10 | 8.11.1 |
| 8.11 | 8.13 |
| 8.12 | 8.13 |
| 8.13 | 8.13 |
| 9.0 | 9.1.0 |
| 9.1 | 9.3.1 |
| 9.2 | 9.4.1 |
| 9.3 | 9.5.0 |
| 9.4 | 9.6.0 |
| 9.5 | 9.6.0 |
| 9.6 | 9.8.2 |

Source: the 8.x rows come from the AGP/Gradle compatibility page
(https://developer.android.com/build/releases/gradle-plugin); the 9.x rows come
from each release's own compatibility table
(https://developer.android.com/build/releases/agp-9-0-0-release-notes,
https://developer.android.com/build/releases/agp-9-1-0-release-notes,
https://developer.android.com/build/releases/agp-9-2-0-release-notes,
https://developer.android.com/build/releases/agp-9-3-0-release-notes,
https://developer.android.com/build/releases/agp-9-4-0-release-notes,
https://developer.android.com/build/releases/agp-9-5-0-release-notes,
https://developer.android.com/build/releases/agp-9-6-0-release-notes), checked on
2026-11-30.

The gate reads the row that covers the pinned AGP (9.5 covers 9.5.3) and
requires the pinned Gradle wrapper to be at least that minimum. An AGP version
no row covers is a failure, not a pass: the table is the evidence the gate
checks against, so a missing row is missing evidence.

## Contract decision

The pinned combination is **outside the published Kotlin Multiplatform compatibility range**
for Kotlin 2.4.10: judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`
above, Gradle 9.9.4 is above the listed 9.5.0 maximum, and AGP 9.5.3 is above the
listed 9.1.0 maximum. AGP 9.5.x itself requires Gradle 9.6.0+, so the Gradle 9.9.4
wrapper is compatible with AGP 9.5.3 but not listed as supported by the Kotlin
2.4.10 KMP compatibility row.

That AGP requirement is checked on its own, independently of the Kotlin row: the
gate reads the "AGP minimum Gradle versions" table above and requires the pinned
wrapper to satisfy the pinned AGP's minimum, whether the combination is inside or
outside the published Kotlin range. The pinned AGP 9.5.3 requires Gradle 9.6.0 or
newer, and the pinned wrapper 9.9.4 satisfies it.

**Decision (evidence-backed exception, not upstream support claim):** retain the
current pinned versions for now. The repository already uses this combination on
main; the MVI ABI evaluation and other build work must not silently change
toolchain versions. A clean local Android/JVM build verification was run on the
pinned combination and is recorded under "Verification evidence" below — it
passes, so the combination is retained as an explicit exception.
This is not a claim of upstream support. Future toolchain bumps must either
move inside a documented supported range or update this matrix with fresh
evidence and verification.

The gate reads the claims above from this section: the exception wording and
the pinned versions are read here, and the rest of the record is the evidence
behind them. A wording that appears only in another section does not discharge
the decision's obligation.

## Verification evidence

Local verification recorded for this decision (2026-12-17, this worktree, on the
pinned Kotlin 2.4.10 / AGP 9.5.3 / Gradle 9.9.4 combination, from a clean tree):

| Command | Result | Cost |
|---|---|---|
| `./gw clean` | BUILD SUCCESSFUL | 9 s |
| `./gw :androidApp:assembleDebug` | BUILD SUCCESSFUL | 11 m 40 s |
| `./gw :mvi:jvmTest :mvi:checkKotlinAbi` | BUILD SUCCESSFUL | 29 s |
| `./gw :mvi-consumer:jvmTest` | BUILD SUCCESSFUL | 10 s |

The Android build ran on a machine shared with other worktrees, so its cost is
an upper bound rather than the floor this repository would see alone.

No upstream compatibility warning was raised by any of these: the only
deprecation output is application-level (deprecated `MasterKey`,
`EncryptedSharedPreferences` and Material icons in `:shared`), and Gradle's own
"Deprecated Gradle features were used in this build" notice, which is a
Gradle 10 forward-compatibility notice and not a Kotlin/AGP compatibility
signal. A clean Android build and a clean JVM build therefore pass on the
pinned combination — which is why the combination is *retained*, and why this
is recorded as an explicit exception rather than as upstream support.

The ABI check's own cost, measured on the same tree:

| Invocation | Cost |
|---|---|
| `./gw :mvi:checkKotlinAbi` (warm, up-to-date) | 10 s |
| `./gw :mvi:internalDumpKotlinAbi --rerun-tasks` (cold dump) | 7 s |

The check is configuration-cache compatible, so it costs its own task time and
nothing more; it rides in the existing MVI boundary lane rather than adding a
lane.

## Change rule

When changing Kotlin, AGP, the Android KMP library plugin, or the Gradle
wrapper:

1. Update the version source (`gradle/libs.versions.toml` or
   `gradle/wrapper/gradle-wrapper.properties`).
2. Update this matrix with official compatibility evidence, including the
   published ranges table if the guide's rows have changed and the
   "AGP minimum Gradle versions" table if the pinned AGP's minimum Gradle
   version is not in it yet.
3. Run `python3 scripts/check-build-toolchain-matrix.py`.
4. Run clean Android and JVM verification relevant to the changed toolchain.
5. Do not bundle unrelated dependency refreshes into the same change.
