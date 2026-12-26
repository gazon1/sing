---
title: "The CodeQL scan waits for a compiler it can instrument, and says so in the run"
date: 2026-12-25
status: accepted
tags: [ci, security, kotlin, codeql]
---

## Context

The CodeQL workflow of `main` has been red on every push since the Kotlin upgrade
of 2026-12-17. The failure is not a finding about the code:

```
Kotlin version 2.5.0 is too recent. CodeQL currently supports versions below 2.4.30
```

The refusal comes from the Kotlin extractor of the CodeQL bundle, and it is a
refusal of the **compiler**, not of the sources: the check runs inside the Kotlin
compilation, so it fires for every Kotlin compilation of the build — including the
one of `:pkl:compileKotlin`, the module that compiles the Pkl code generator and
therefore compiles before the modules the scanner wanted.

Measured on 2026-12-25:

- the failing runs (`51736728829`, `51713658354`, `51700604053`, `51684231955`,
  `51660821133`) all use the bundle `codeql-bundle-v2.27.7`;
- that bundle is the newest published one — `codeql-bundle-v2.27.7`, 2026-12-14 —
  and the newest action pin (`github/codeql-action` `v4.39.7`) carries it;
- the last green CodeQL run is `49639391301` (2026-12-15), the day before the
  Kotlin upgrade ADR.

So no pin of the action, and no bundle that exists today, changes the verdict:
the scanner cannot instrument this code.

## Idea

- **A. Downgrade Kotlin.** The scanner would run, and the repository would go
  back to the pins that lie outside the published compatibility range.
- **B. Leave the scan failing.** The check stays red on `main` until the tool
  catches up, and it says nothing about the code in the meantime.
- **C. Pause the scan explicitly, and let the run say why.** The workflow reads
  the Kotlin version of the repository, compares it with the highest Kotlin the
  extractor accepts, and skips the scan when the comparison says the scan cannot
  work — with the reason in the run summary and in the issue that tracks it.

## Decision

**C: the scan is paused by a condition the workflow itself evaluates, not by a
permanent switch.**

`CODEQL_MAX_KOTLIN` (`2.4.30`) is declared once, in
`.github/pkl/workflows/codeql.pkl`. The job reads the Kotlin version from the
version catalog — `gradle/libs.versions.toml` is the one place the Kotlin of the
repository is written down — and compares the two with `sort -V`. While the
repository's Kotlin is newer than the ceiling, the three scan steps are skipped
and a fourth step writes the reason into the run summary:

> CodeQL: the Kotlin scan is paused — the extractor cannot instrument Kotlin 2.5.0.

When a bundle accepts the Kotlin of the repository, the ceiling moves with it and
the scan runs again. The decision is exercised by
`CodeQLScanContractTest` (`scripts/tests/test_workflow_contracts.py`), which runs
the workflow's own shell against a catalog that pins a supported Kotlin and
against one that pins an unsupported one: the contract is the behaviour, not the
text of the step.

## Rationale

- **A is not a decision about the scanner; it is a decision about the toolchain.**
  The Kotlin `2.5.0` of this repository is a deliberate, accepted state
  (`2026-12-17-kotlin-2-5-upgrade.md`): it is the first combination that lies
  inside the published Kotlin/AGP/Gradle compatibility range. A scanner that does
  not support it does not get to decide the toolchain.
- **B is worse than no scan.** A red check that nobody can fix teaches everyone
  to read past red checks, and the day the scan finds something real, that habit
  is already there. A paused scan that names its blocker is legible.
- **C keeps the pause honest.** The condition is evaluated in the run, from the
  version the repository actually uses, so it cannot rot silently: either the
  repository's Kotlin drops below the ceiling and the scan runs, or the ceiling
  moves up and the scan runs. The number that has to be watched is one number,
  and the issue that tracks it says which.
- **The scan is not a gate of the pull-request pipeline.** ADR
  `2026-10-19-security-workflows-from-upstream-templates.md` keeps it out of the
  pull-request trigger set on purpose: it is a check on the repository, not on
  the change. So the pause costs the repository a weekly reading of its own code
  and costs a contribution nothing.

## Consequences

- **`main` stops carrying a permanently red check.** The CodeQL run is green, and
  its summary says that the scan is paused and why.
- **The code scanning tab stops receiving new analysis.** The last successful
  analysis is from 2026-12-15, before the Kotlin upgrade. The alerts that exist
  are still there; no new ones arrive until the scan resumes.
- **The pause is a decision with a restore condition, not a disable.**
  `CODEQL_MAX_KOTLIN` is the number to move, issue #4012 tracks it, and the ADR
  names the blocker (the bundle, not the repository).
- **The Kotlin of the repository may not silently become unsupported again.** The
  condition is a comparison, so a downgrade below the ceiling turns the scan back
  on by itself.

## Links

- Files: `.github/pkl/workflows/codeql.pkl`, `.github/workflows/codeql.yml`,
  `scripts/tests/test_workflow_contracts.py`
- ADR: `2026-12-17-kotlin-2-5-upgrade.md`,
  `2026-10-19-security-workflows-from-upstream-templates.md`
- Issue: #4012
- Upstream: <https://github.com/github/codeql-action/releases>,
  <https://github.com/github/codeql-cli-binaries/releases>
