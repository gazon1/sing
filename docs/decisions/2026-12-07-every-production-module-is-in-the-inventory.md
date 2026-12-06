---
title: Every production module is in the inventory, and an exclusion says which gap it is
status: accepted
date: 2026-12-07
tags: [tooling, testing, gates]
doesNotSupersede: 2026-12-05-the-selector-reads-its-source-roots-from-one-inventory
---

# Every production module is in the inventory

## Context

The review of #3381 found a MAJOR hole, and the hole had a shape: it was
written down.

`config/source-roots-excluded.tsv` carried `:desktopApp` with the reason
"not mapped yet", and the judge of the inventory accepted the file as a
complete inventory. The desktop application is production code of this
repository — the JVM entry point of the app — and a change in it selected
NO test class. Nothing was red: the exclusion was in the file of "the
modules we deliberately do not map", and the judge skips the production
source sets of every excluded module. The reason in the file even said that
the module's own gate does not prove the exclusion is safe.

The deeper problem is that three DIFFERENT gaps were written down with one
kind of word:

* a module the selector deliberately does not map — a decision, and the
  reader can judge it;
* a module that holds no production code — a FACT of the build, and the
  build can check it;
* a module whose production code the map does not cover yet — UNFINISHED
  WORK. A hole that is written down is still a hole, and the file that
  holds the holes is the file that says the map is complete.

With one word for all three, the file could hold the third kind and the
gate would call it complete.

## Idea

Give every exclusion the kind of gap it is, let the judge act on the kind,
and map the production code that was not mapped.

## Decision

- **An exclusion names its CATEGORY.** Three categories, and the judge
  treats them differently:
  - `not mapped by decision` — a decision. The build cannot argue with it,
    and the verdict NAMES it, so a reader of a green gate sees which
    production code the selector does not protect;
  - `no production code` — a fact of the build, and the build is the
    answer to it: a module the build compiles into production code cannot
    hide behind the claim, and the judge says so by name;
  - `not mapped yet` — unfinished work. It is NOT an exclusion: the module
    holds production code and the map has to cover it. The judge REFUSES
    this category, and it refuses it as an invalid entry — an inventory
    that is green has no hole in it, and a hole that somebody wanted to
    write down had to be written down somewhere else.
- **The exclusions file has THREE fields**: module, category, reason. The
  category is machine-readable, and the reason is the sentence a reader
  needs to judge the decision.
- **`:desktopApp` is in the inventory**: `:desktopApp main desktopApp/src/main -`.
  Its production source set is mapped by the real Gradle model, not by an
  assumption about the layout of the directory: the collector reports the
  source sets of the module, and the judge compares them with the file.
- **A production change in the desktop application selects tests now** —
  the scope of the file and the tree-wide gates that read a whole tree.

## Rationale

- **A hole in the map is not a red build, it is a smaller selection.** The
  change looks harmless, the suite is green, and the gate that would have
  said otherwise never ran. Writing the hole down does not make it smaller,
  but it makes it VISIBLE — and a visible hole that is still there is the
  failure the review is about.
- **The category is what the judge can act on.** "Not mapped yet" cannot be
  checked against the build: the build says where the production code is,
  not when somebody will map it. But it can be REFUSED, and refusing it is
  what keeps the inventory from being a place where holes go to hide.
- **"No production code" is checkable, so it is checked.** The build says
  which modules it compiles into production code, and the judge compares
  that with the claim. A claim that is checkable and unchecked is a promise;
  the same sentence checked against the build is a fact.
- **The decision is worth showing.** A module left out on purpose is not a
  finding, and it is not a silence either: the verdict names the modules
  the selector does not map, so the reader does not have to open a file to
  learn which production code is unprotected.
- **The desktop application was mapped, not excused.** The inventory is
  checked against the Gradle model, so a root is a fact about the build and
  not a guess about where the code sits.

## Consequences

- **The exclusions file changed shape**: three fields instead of one, and
  every line names a category. A reader (and a reviewer) sees the kind of
  gap in the line itself.
- **`:desktopApp` is a mapped module.** A change in the desktop
  application selects tests where before it selected none.
- **The verdict of the gate names the modules the selector does not map**,
  with the reason each one carries.
- **A module cannot be parked in the exclusions file while its mapping is
  unfinished.** The gate says so by name, and the work has to be done
  rather than filed.
- **The selectors of the module list are unchanged** for the modules that
  were excluded by decision: they are still not mapped, and the reason they
  carry is now a category plus a sentence.
- **The measurement of the change grew a second planned kind.** The
  comparison of the old and the new selector over every tracked path now
  knows two: a build file, and a production path that selected nothing
  before and selects the gates now. The roots this decision adds —
  `:desktopApp`, `:androidApp debug` — are of the second kind, and the
  comparison names them as such instead of failing on them.

## Links

- Issue #3371 — the inventory and the gate this work builds on
- Issue #3285 — the canonical source-root inventory
- PR #3381 — the pull request this work continues
- `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md` —
  the inventory, the judge and the model
- `docs/decisions/2026-12-06-the-collector-is-checked-against-source-set-fixtures.md` —
  the fixtures of the collector
- `config/source-roots.tsv` — the production roots
- `config/source-roots-excluded.tsv` — the modules the selector does not map
- `scripts/src/source_roots.py` — the categories and the readers
- `scripts/check-source-roots.py` — the judge of the inventory
