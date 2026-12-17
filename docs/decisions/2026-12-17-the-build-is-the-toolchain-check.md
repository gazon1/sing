---
title: "The build is the toolchain compatibility check"
date: 2026-12-17
status: accepted
tags: [build, gradle, kotlin, agp, ci, dependabot]
---

# Context

On 2026-11-30 the repository gained a toolchain matrix: a documentation page
`docs/architecture/build-toolchain-matrix.md` that recorded the pinned Kotlin,
AGP and Gradle versions and the upstream compatibility ranges they sit in,
plus a gate `scripts/check-build-toolchain-matrix.py` that refused a pinned
combination outside a published range unless the exception was written down.

On 2026-12-17 two dependabot bumps moved the pins — AGP `9.5.1` → `9.5.3`
(#3339) and the Gradle wrapper `9.9.1` → `9.9.4` (#3656) — and the matrix
still named the old ones. The static job failed with nine errors. The gate had
done its job: it noticed that a version lived in two places and one of them had
moved.

That is also the reason the mechanism was the wrong shape. The matrix was a
second copy of the pins, and a copy of the upstream compatibility tables,
maintained by hand. The pins already have an owner:
`gradle/libs.versions.toml` and `gradle/wrapper/gradle-wrapper.properties`.
The first toolchain matrix is the second time this repository paid for that
duplication; the first was the Kotlin/detekt mismatch recorded in
`2026-11-10-the-catalog-owns-the-version.md`.

The alternative was tried and removed in the same session: the compatibility
tables move into `scripts/build-version-catalog-gate.py`, next to the existing
`DETEKT_KOTLIN_COMPATIBILITY` table. That is the same transcribed upstream
table, one gate closer to the pins — and the same drift, with a second copy of
the upstream rows to keep in step with the pages they came from. That table
went the same way in the same session: the analyser itself refuses to run
against a Kotlin it was not compiled with, and that refusal is the check
(`2026-12-17-a-version-bump-is-compiled-before-it-merges.md`).

# Idea

The toolchain is checked by the build. An incompatible pair of tools does not
compile, and the pins that do compile are the pins the repository ships.

# Decision

**The toolchain matrix, its gate and its tests are deleted. The pins live in
the version catalog and the Gradle wrapper, and nothing else writes them
down.**

- `docs/architecture/build-toolchain-matrix.md` — deleted.
- `scripts/check-build-toolchain-matrix.py` — deleted.
- `scripts/tests/test_check_build_toolchain_matrix.py` — deleted.
- The `DETEKT_KOTLIN_COMPATIBILITY` table in
  `scripts/build-version-catalog-gate.py` — deleted, with the tests that
  mirrored it.
- The `the build toolchain matrix is declared` step — removed from
  `.github/workflows/ci.yml` and from `hk.pkl`.
- No transcribed upstream compatibility table replaces it: not in the catalog
  gate, not in the documentation tree.

The pinned toolchain is therefore whatever `gradle/libs.versions.toml` and
`gradle/wrapper/gradle-wrapper.properties` say, and the repository's claim
about that combination is the one the build supports: **it compiles**. It is
not a claim that the combination is inside a range Kotlin or Google publishes
as supported.

# Rationale

**What the build already enforces.** AGP refuses to run on a Gradle older
than its own minimum, at configuration time, before a single task runs. That
was verified on 2026-12-17 in this worktree, on the pinned AGP `9.5.3`:

| Wrapper | Result |
|---|---|
| `9.9.4` (pinned) | `:androidApp:assembleDebug` — BUILD SUCCESSFUL |
| `9.5.1` | BUILD FAILED — `Minimum supported Gradle version is 9.6.0. Current version is 9.5.1.` |
| `8.14.6` | BUILD FAILED — the project's own Kotlin DSL fails first (`Unresolved reference: failOnNoDiscoveredTests`) |

An AGP/Gradle pair that cannot work never reaches `main`: the build refuses
it, with a message that names the version it wants.

The Kotlin/AGP pairing has no floor like that, and this repository does not add
one: nothing here holds an upstream table to compare it against, and the build
is the only evidence it accepts. A Kotlin/AGP pair that misconfigures but
compiles is accepted, like every other combination that compiles.

**What a gate over the pins cannot add.** The versions the gate read are the
versions the build read. A gate that compares them against a transcribed table
adds a third place where the answer lives, and that place is the one nobody
updates. The failure of 2026-12-17 was not a missing check; it was a check
whose copy of the answer went stale while the real answer moved.

**What this gives up.** A combination that is outside the published Kotlin
Multiplatform range and nevertheless builds is no longer flagged. Until
2026-12-17 the pins were exactly such a combination: the guide's row for
Kotlin `2.4.0`–`2.4.10` lists Gradle up to `9.5.0` and AGP up to `9.1.0`,
and the pins were Gradle `9.9.4` and AGP `9.5.3`. The repository accepted
that and did not claim upstream support for it — the build was the evidence,
and the claim was limited to it. The pins were moved inside the published
range the same day (`2026-12-17-kotlin-2-5-upgrade.md`), but the gate that
would have insisted on it is gone: the next bump can again land outside the
published range and the build will accept it. This is the accepted limit of
the decision, stated here so that it is a choice and not an oversight:
**the repository stops policing upstream support and keeps only the versions
that compile.**

**Why the bumps are still reviewed.** The dependabot path classifies a bump as
patch, minor or major to decide whether it may auto-merge; it does not check
compatibility, and it never did. What changed is that an incompatible bump now
fails at the build — on the pull request, before it lands — instead of at a
documentation gate that has to be maintained alongside the pins.

# Consequences

- The static job loses one step, and the repository loses a documentation page
  that had to be edited by hand on every toolchain bump.
- A toolchain bump that compiles is accepted, by design. The review of such a
  bump is the build, plus the diff of `gradle/libs.versions.toml` and
  `gradle/wrapper/gradle-wrapper.properties`.
- A toolchain bump that does not compile fails the build, on the pull request.
- The repository no longer carries a copy of the Kotlin Multiplatform
  compatibility guide or of the AGP release notes. Anyone who needs those
  numbers reads the upstream pages; the pages are the source, and a
  transcription of them is a copy that will drift.
- `2026-11-30-mvi-jvm-abi-dump-complements-source-scan.md` and
  `2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
  name the deleted page and gate in their bodies. Their bodies are a record of
  what was decided then and are not rewritten; this ADR is the record of the
  deletion.

# Links

- Files: `gradle/libs.versions.toml`,
  `gradle/wrapper/gradle-wrapper.properties`, `.github/workflows/ci.yml`,
  `hk.pkl`
- Related: `2026-11-10-the-catalog-owns-the-version.md`,
  `2026-11-30-mvi-jvm-abi-dump-complements-source-scan.md`,
  `2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
- Upstream: <https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html>,
  <https://developer.android.com/build/releases/agp-9-5-0-release-notes>
