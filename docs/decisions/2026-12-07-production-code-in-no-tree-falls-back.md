---
title: A change in production code that no tree claims falls back to the tree-wide gates
status: superseded
superseded-by: 2026-12-07-production-code-the-selector-cannot-read-falls-back-to-the-module
date: 2026-12-07
tags: [tooling, testing]
doesNotSupersede: 2026-12-05-the-selector-reads-its-source-roots-from-one-inventory
---

# Production code in no tree falls back to the tree-wide gates

## Context

The selector answers a question about a changed file in two steps: it
decides whether the file is production code (the inventory says so), and
then it decides which tests can break because of it (the trees say so — a
gate that reads a whole tree can break because of any change in that tree).

The second step had no answer for a file that is production code and that
NO tree claims. The manifest of the Android application is such a file:
`androidApp/src/main/AndroidManifest.xml` is production code of a shipped
application, and the tree of the Android resources is
`androidApp/src/main/res/` — the manifest is beside it, not in it. The
same holds for every non-Kotlin file of the desktop application and of the
MCP server, whose roots belong to no tree by decision.

Such a change selected NOTHING. The report said "no test class claims it",
the selection was empty, and the tool answered with the marker of an empty
selection and exit code 0 — the same answer it gives for a change that
genuinely breaks nothing. That is the failure direction of this whole
work: not a red build, but a SMALLER selection.

## Idea

Make the absence of a tree impossible to mistake for the absence of a
test: a change in production code always selects something, and the
selection says that it is a fallback.

## Decision

- **Production code in no tree falls back to EVERY tree-wide gate.** The
  tree-wide gates are the ones that read a whole tree, and they are the
  widest selection the map knows for production code: a production source
  file already selects all of them, whatever tree it is in. The fallback
  therefore does not invent a new selection — it applies the rule the
  production branch already applies to a file whose tree is unknown.
- **The fallback is REPORTED, not silent.** The reason of the selected
  class says "production code no tree claims — the conservative fallback",
  so a reader of `--explain` sees that the tree table does not cover this
  root, and not only that something was selected.
- **A file that is NOT production code keeps the old answer.** A document,
  a configuration file, anything outside the production roots: "no test
  class claims it", and an empty selection. The fallback is for production
  code and for nothing else — a wide selection for every file would be a
  wide selection nobody reads.
- **The tree table stays the narrow path.** The fallback is what happens
  when the table does not answer; it is not a reason to widen the table.
  A root that belongs to a tree is selected by the gates that read that
  tree, as before.

## Rationale

- **An empty selection for production code is indistinguishable from a
  change that breaks nothing.** The tool reports the empty selection
  loudly, but the CALLER reads it as "this change claims no test class" —
  and for a file in the manifest of the shipped application that is false.
- **The fallback is the answer the production branch already gives.** A
  production `.kt` file in a tree the map does not know selects every
  tree-wide gate; a production resource file in the same tree selected
  nothing. The difference was an accident of the file extension, not a
  difference in what the change can break.
- **A narrower fallback would leave the same hole open.** Selecting the
  gates of the module, or the gates of the tree the module is in, is
  narrower than "every tree-wide gate" — and the map does not know which
  tree a root without a tree belongs to. The wide answer is the one that
  can be defended without a guess.
- **The report has to say it.** A selection that is wide because of a
  fallback and a selection that is wide because of a tree look the same in
  the list of test classes. The reason line is where the difference shows.

## Consequences

- **A change in `androidApp/src/main/AndroidManifest.xml` selects the
  tree-wide gates** where it selected nothing before.
- **The production branch of the selector has two answers, not one**: the
  gates of the tree, and the fallback. Both are named in the report.
- **The tree table keeps its meaning.** The narrow path is still the path,
  and a root that no tree claims is still visible as such — in the reason
  of the selection, and in the review of the tree table itself.
- **The acceptance criterion of the inventory is checkable**: a change in
  every production root of the inventory selects at least one test class.
  The selector regression test says so over the inventory itself, and the
  comparison of the old and the new selector says it over every tracked
  path: a production path that selects nothing is the false empty, and the
  comparison fails on it.

## Links

- Issue #3371 — the inventory and the gate this work builds on
- PR #3381 — the pull request this work continues
- `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md` —
  the inventory, the judge and the model
- `docs/decisions/2026-12-07-every-production-module-is-in-the-inventory.md` —
  the categories of the exclusions and the desktop application
- `scripts/test-impact-map.py` — the selector
- `scripts/tests/test_source_roots_selector_regression.py` — the scenarios
