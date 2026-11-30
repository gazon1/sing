---
title: "KGP JVM ABI dump complements the MVI source scan"
date: 2026-11-30
status: accepted
tags: [mvi, abi, build, toolchain, verification]
issues: ["#3313", "#3314"]
---

# KGP JVM ABI dump complements the MVI source scan

## Context

`#3313` asked whether Kotlin Gradle Plugin built-in ABI validation can replace
the custom `:mvi-consumer` source scanner. The scanner (`ApiSurfaceScan.kt` +
`ConsumerApiVisibilityTest.kt`) and dependency/fixture boundary checks protect
the small internal `:mvi` runtime. `#3314` required the pinned
Kotlin/Gradle/AGP compatibility matrix to be explicit before attributing ABI
task behavior to the ABI feature.

Pinned toolchain at evaluation time: Kotlin 2.4.10, AGP 9.5.1, Android KMP
library plugin 9.5.1 (`com.android.kotlin.multiplatform.library`), Gradle
9.9.1. The Kotlin Multiplatform compatibility guide lists Kotlin 2.4.0-2.4.10
with Gradle 7.6.3-9.5.0 and AGP 8.5.2-9.1.0; the repository is outside that
published range. The matrix decision is recorded in
`docs/architecture/build-toolchain-matrix.md` and enforced by
`scripts/check-build-toolchain-matrix.py`; that gate reads the guide's rows
from the matrix's own "Published compatibility ranges" table and judges the
pinned Kotlin against the row that covers it, so a Kotlin line the guide
publishes is not mistaken for a line it does not. The gate also checks AGP's own
minimum Gradle version, from the matrix's "AGP minimum Gradle versions" table,
because that constraint is independent of the Kotlin row: a Gradle/AGP pair can
sit inside the published range and still be refused by AGP. The ABI evaluation below is
based on the pinned KGP 2.4.10 behavior observed on this repository; it is not
a claim of upstream support for the out-of-range Gradle/AGP combination.

## Idea

Enable KGP `abiValidation()` for `:mvi`, generate a JVM ABI dump, and compare
its guarantees against the existing custom checks. Remove custom parsing only
where replacement demonstrably covers the same contract.

## Decision

Adopt **KGP ABI validation alongside retained focused checks**. Do not remove
the custom source scan, fixture import check, or dependency-boundary checks.

KGP built-in ABI validation is enabled in `mvi/build.gradle.kts` via
`@OptIn(ExperimentalAbiValidation::class) abiValidation()`. The JVM reference
dump lives at `mvi/api/jvm/mvi.api`. `:mvi:checkKotlinAbi` compares the current
JVM ABI against that dump; `:mvi:updateKotlinAbi` updates it for intentional
public API changes.

## Comparison

| Existing guarantee | KGP ABI validation (2.4.10, observed) | Retained / enforcing check |
|---|---|---|
| Public top-level declarations across all production source sets are enumerated | **Not covered as a cross-source-set top-level scan.** KGP produces ABI dumps per target; for this KMP android+jvm module it generated `mvi/api/jvm/mvi.api` only. A probe public declaration in `androidMain` compiled but did not appear in generated ABI dumps and did not cause a JVM dump change. | **Retained.** `ConsumerApiVisibilityTest.the library publishes exactly the documented top-level declarations()` scans every production source set (`*Main`) by kind and fully-qualified name. |
| Published declaration kind and fully-qualified name | **Partially covered.** JVM dump represents JVM public ABI signatures; it is not a source-set-by-source-set kind+FQN scan over common/android/jvm production roots. | **Retained.** `ConsumerApiVisibilityTest` + `ApiSurfaceScan.kt`. |
| Selected member/helper visibility assertions inside published types | **Covered more strongly for JVM target.** ABI dump includes public/protected member signatures; a visibility/member change in JVM ABI changes `mvi/api/jvm/mvi.api` and fails `checkKotlinAbi`. | **Retained as focused proof.** `ConsumerApiVisibilityTest.the helpers of the base class are not public()` still pins the base-class helper contract explicitly. |
| Public member additions/visibility changes | **Covered for JVM ABI dump.** `checkKotlinAbi` fails on JVM public ABI differences. Android-target/publication-specific member changes are not proven by JVM-only dump. | **KGP `:mvi:checkKotlinAbi`** is the enforcing JVM member-level check; source scan remains for top-level cross-source-set inventory. Limitation documented here. |
| Fixture import restrictions (`:mvi-consumer` imports only published `:mvi` surface) | **Not covered.** ABI validation checks library ABI, not consumer imports. | **Retained.** `ConsumerApiVisibilityTest.the fixture imports nothing outside the published API()`. |
| Resolved dependency-graph boundary (`:mvi` and `:mvi-consumer`) | **Not covered.** ABI validation does not inspect dependency graphs. | **Retained.** `:mvi:verifyDependencyBoundary`, `:mvi-consumer:verifyConsumerBoundary`, `scripts/verify-consumer-boundary.py`. |
| Platform-specific production declarations cannot silently escape | **Not fully covered by KGP dump alone.** AndroidMain-only probe declaration was absent from generated ABI dumps. | **Retained.** Source scan over every `*Main` source set catches top-level declarations in platform source roots; dependency boundaries remain. Any future platform-specific public API shape must be reviewed against this limitation. |

## Rationale

- KGP ABI validation gives a real member-level JVM ABI contract with low
  maintenance: update the dump on intentional API changes. This is stronger
  than the source scan for JVM member visibility.
- The source scan still proves properties KGP ABI does not prove here: exact
  top-level kind+FQN inventory across every production source set, including
  platform source roots; fixture import discipline; and dependency boundaries.
- The androidMain-only probe showed a concrete coverage gap for this module's
  target layout on KGP 2.4.10. Removing the scan would weaken the contract.
- Build/toolchain compatibility is documented separately (#3314). The ABI check
  is pinned to observed behavior on the current toolchain and should be
  re-evaluated when moving into/out of a supported KMP compatibility range.

### The probes behind this table

Both coverage claims were measured on the pinned toolchain, not inferred from
the documentation. Each probe was applied to the tree, run, and reverted:

1. **A public member added to a published type is caught.** A
   `fun probePublicMember(): String` added to the `MviDiagnostics` interface
   made `:mvi:checkKotlinAbi` fail with `<<<ABI has changed>>>`, naming the
   added signature against `mvi/api/jvm/mvi.api`. The source scan did *not*
   catch it — that is the gap the ABI dump closes.
2. **An androidMain-only public declaration escapes the ABI check.** A public
   `object ProbeAndroidOnly` in `mvi/src/androidMain` compiled
   (`:mvi:compileAndroidMain` succeeded) and `:mvi:checkKotlinAbi` still passed:
   KGP produced `mvi/api/jvm/mvi.api` only, and no `api/android/` dump was
   generated for this module's target layout. The source scan *did* catch it —
   `:mvi-consumer:jvmTest` failed naming
   `PublishedApi(kind=TYPE, qualifiedName=com.singularity.todo.core.ui.ProbeAndroidOnly)`.

The two probes are the reason for the decision rather than a removal of the
scan: the ABI check proves something the scan cannot, and the scan proves
something the ABI check cannot. Neither subsumes the other.

Both probes were reverted, so the tree does not carry them: the evidence for
them is the build logs of the runs that measured them, not a fixture a reader
can re-run. A reader who wants to check the claim repeats the probe — add a
public member to `MviDiagnostics`, or a public declaration to
`mvi/src/androidMain`, and read the two task outcomes.

## Consequences

- Intentional `:mvi` JVM public API changes require `./gw :mvi:updateKotlinAbi`
  and committing `mvi/api/jvm/mvi.api`.
- `:mvi:checkKotlinAbi` runs in `hk.pkl` (`!fast`), `scripts/changed-modules.py`
  for `mvi`, and CI's `MVI library boundaries` step.
- The custom source scan remains the cross-source-set top-level inventory and
  fails closed on unreadable declarations.
- No external ABI compatibility/SemVer promise is made; this is internal
  public-surface discipline for `:mvi`.

## Links

- Issue #3313, #3314
- `mvi/build.gradle.kts`
- `mvi/api/jvm/mvi.api`
- `mvi-consumer/src/jvmTest/kotlin/com/singularity/mvi/consumer/ConsumerApiVisibilityTest.kt`
- `mvi-consumer/src/jvmTest/kotlin/com/singularity/mvi/consumer/ApiSurfaceScan.kt`
- `scripts/verify-consumer-boundary.py`
- `docs/architecture/mvi-consumer-guide.md`
- `docs/architecture/mvi-library-boundary.md`
- `docs/architecture/build-toolchain-matrix.md`
