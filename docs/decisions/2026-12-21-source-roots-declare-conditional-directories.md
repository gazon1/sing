---
title: Source roots declare conditional compiled directories
date: 2026-12-21
status: accepted
tags: [build, testing, gradle, source-roots]
---

## Context

The Android application's `main` source set includes `androidApp/src/pro/kotlin`
when Gradle includes `:pro`. The affected-test selector maps `androidApp/src/main`
and excludes the Pro module by decision. The inventory judge therefore rejects
an additional compiled directory in a valid Pro build.

## Idea

Record the additional directory and its activation condition in the same
inventory that describes the selector's coverage.

## Decision

Keep the existing three-field module exclusions. A conditional directory
exclusion has five fields: module, source set, directory, condition module and
reason. The judge checks the exact directory against the live Gradle model.
It must be declared precisely when the condition module is present. In that
configuration it must exist, and the mapped root must still contain compiled
code. The directory must be disjoint from mapped roots.

The local and CI source-root steps verify Pro first and Free second. The Free
model remains available to subsequent consumers. The selector continues to
read its existing mapped roots.

## Rationale

The Pro overlay is already compiled by the Pro CI leg. An explicit condition
lets the inventory verify both configurations while preserving the existing
selection policy. Unexpected additional compiled directories remain errors.

## Consequences

The verdict names the conditional directory in Pro builds. Regression controls
cover both configurations, incorrect activation, a missing active directory
and unexpected additional directories.

## Links

- [Every production module is in the inventory](2026-12-07-every-production-module-is-in-the-inventory.md)
- `config/source-roots-excluded.tsv`
- `scripts/check-source-roots.py`
- #3285, PR #3804
