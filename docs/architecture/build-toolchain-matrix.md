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
| Android Gradle Plugin | 9.5.1 | `gradle/libs.versions.toml` (`agp`) |
| Android KMP library plugin | 9.5.1 | `gradle/libs.versions.toml` (`androidMultiplatformLibrary`, version ref `agp`, id `com.android.kotlin.multiplatform.library`) |
| Gradle wrapper | 9.9.1 | `gradle/wrapper/gradle-wrapper.properties` |

## Official compatibility evidence

Evidence checked on 2026-11-30:

| Source | What it says | Link |
|---|---|---|
| Kotlin Multiplatform compatibility guide | The guide publishes one row per Kotlin line. The rows this repository judges against are listed under "Published compatibility ranges" below, and that table is the one the gate reads. | https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html |
| AGP 9.5.0 release notes | AGP 9.5 default/minimum Gradle 9.6.0; JDK 17; SDK Build Tools 36.0.0. Android publishes no separate 9.5.1 notes page — the 9.5.0 page carries the 9.5.1 fixes — so this is the release-notes source for the pinned AGP 9.5.1. | https://developer.android.com/build/releases/agp-9-5-0-release-notes |
| KGP Gradle configuration docs | Kotlin Gradle plugin is applied through Gradle plugin DSL; project uses Kotlin/JVM/Multiplatform with AGP via version catalog. | https://kotlinlang.org/docs/gradle-configure-project.html |

## Published compatibility ranges

The guide publishes one row per Kotlin line. The rows below are the ones this
repository judges against — the line it pins, and the line published after it
(the one a future bump would land on) — as checked on 2026-11-30. The pinned
Kotlin version is judged against the row that covers it, so a Kotlin line the
guide publishes is not mistaken for a line it does not. A Kotlin line that is
not in this table has no published range here, and the gate then asks for an
evidence-backed exception rather than assuming one.

| Kotlin line | Gradle | AGP |
|---|---|---|
| 2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0 |
| 2.4.20-2.4.21 | 7.6.3-9.7.0 | 8.5.2-9.3.1 |

Source: https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html

## Contract decision

The pinned combination is **outside the published Kotlin Multiplatform compatibility range**
for Kotlin 2.4.10: judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`
above, Gradle 9.9.1 is above the listed 9.5.0 maximum, and AGP 9.5.1 is above the
listed 9.1.0 maximum. AGP 9.5.x itself requires Gradle 9.6.0+, so the Gradle 9.9.1
wrapper is compatible with AGP 9.5.1 but not listed as supported by the Kotlin
2.4.10 KMP compatibility row.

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

Local verification recorded for this decision (2026-11-30, this worktree, on the
pinned Kotlin 2.4.10 / AGP 9.5.1 / Gradle 9.9.1 combination, from a clean tree):

| Command | Result | Cost |
|---|---|---|
| `./gw clean` | BUILD SUCCESSFUL | 6 s |
| `./gw :androidApp:assembleDebug` | BUILD SUCCESSFUL | 5 m 22 s |
| `./gw :mvi:jvmTest :mvi:checkKotlinAbi` | BUILD SUCCESSFUL | 12 s |
| `./gw :mvi-consumer:jvmTest` | BUILD SUCCESSFUL | 4 s |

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
| `./gw :mvi:checkKotlinAbi` (warm, up-to-date) | 3 s |
| `./gw :mvi:internalDumpKotlinAbi --rerun-tasks` (cold dump) | 19 s |

The check is configuration-cache compatible, so it costs its own task time and
nothing more; it rides in the existing MVI boundary lane rather than adding a
lane.

## Change rule

When changing Kotlin, AGP, the Android KMP library plugin, or the Gradle
wrapper:

1. Update the version source (`gradle/libs.versions.toml` or
   `gradle/wrapper/gradle-wrapper.properties`).
2. Update this matrix with official compatibility evidence, including the
   published ranges table if the guide's rows have changed.
3. Run `python3 scripts/check-build-toolchain-matrix.py`.
4. Run clean Android and JVM verification relevant to the changed toolchain.
5. Do not bundle unrelated dependency refreshes into the same change.
