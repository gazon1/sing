---
title: Production code the selector cannot read falls back to the module and its reach
status: accepted
date: 2026-12-07
tags: [tooling, testing]
supersedes: 2026-12-07-production-code-in-no-tree-falls-back
---

# Production code the selector cannot read falls back to the module and its reach

## Context

The selector reads a changed file in two steps: it decides whether the file is
production code (the inventory says so), and then it decides which tests can
break because of it. The second step has two rules, and both of them are
Kotlin-shaped: a change in a SCOPE selects the tests of that scope, and a
change in a class selects the tests that MENTION that class — the names come
from the file the map parses.

A file that is production code and that is not Kotlin has neither: a Java file
declares classes the map does not read, and a resource declares nothing at
all. Such a file used to select the gates of the tree it was in — and, in a
root that belongs to no tree, every tree-wide gate. Nothing more.

That is a smaller selection than the change can deserve, and it is smaller in
the direction that hides a broken change: a Java class of the shared module
was changed, the ordinary tests of that module did not run, and the report
said the change breaks nothing. The inventory already says which MODULE owns
the root — that is a fact it carries — and the module graph already says
which modules compile against it. The map read neither.

## Idea

Use the facts the repository already has. A production file the selector
cannot narrow falls back to the tests of the module that owns it and of the
modules that compile against it, plus every tree-wide gate. When even the
reach is unknown, the answer is every test — and not the gates that happen to
read a tree.

## Decision

- **A production file that is not Kotlin falls back to the module and its
  reach.** The tests selected are the tests of the module that owns the file
  (`config/source-roots.tsv` says which one) and of the modules that compile
  against it (`scripts/changed-modules.py` says which ones those are), plus
  every tree-wide gate. The reach is READ from the module graph and not
  written again: a second copy of the graph is a second opinion about what a
  change reaches, and the two can disagree.
- **An unknown reach selects EVERY test.** A module the graph does not name
  has no known reach, and a reach that is unknown is not a narrow one: the
  fallback is the whole population, and the reason line says so. The tree
  gates are not a substitute — a gate reads a tree, and a Java file is not a
  tree.
- **The Kotlin rules keep their precision.** A `.kt` file is still selected by
  its scope, by the tests that mention the classes it declares, and by the
  gates of its tree. The fallback is for the files the Kotlin rules cannot
  read, and for nothing else.
- **A file that is not production code keeps the old answer.** A document, a
  flow, a schema export: the gates whose tree it is in, and nothing more.
- **The fallback is REPORTED.** The reason of every selected class says
  "production code the selector cannot narrow — the conservative fallback",
  and names the module whose tests were selected.
- **No Java parser, no own dependency analyzer.** The map reads the reach the
  build already declares. A parser would be a second, worse answer to a
  question the build files answer.

## Rationale

- **A selection that leaves a test out is the failure this map refuses.** The
  gates are the tests that read a whole tree; the ordinary tests of a module
  are the ones that know its rules. A resource change or a Java change can
  break them, and the map said nothing about it.
- **The module and its reach are facts, not guesses.** The inventory says
  which module owns a root, and the module graph says what compiles against
  that module. Both are checked against the build — the inventory by the
  Gradle task, the graph by the verdict that reads it.
- **The wide answer is the one that can be defended without a parser.** The
  alternative — the scope of the path, or the classes a Java file declares —
  needs a second opinion about the build's own structure. The fallback needs
  none.
- **The narrow path stays narrow.** The fallback applies to the files the
  Kotlin rules cannot read. A Kotlin change still selects the tests of its
  scope, and widening it to the module would make the map slow for every
  change.

## Consequences

- **A change in a Java file or in a resource selects the tests of its module.**
  For a file of the shared module that is most of the suite of the modules
  that compile against it — the price of not parsing Java, and it is paid only
  by the changes that need it.
- **The comparison of the old and the new selector has a third planned kind
  of difference**: a production file the selector cannot read, whose
  selection the fallback WIDENED. A narrowing on such a path is still a
  failure.
- **The old decision is superseded.** "Production code in no tree falls back
  to the tree-wide gates" was right while the map did not know which module
  owns a root. It knows now, and the fallback for a production file is the
  same rule whether the file is in a tree or not.
- **The map reads the module graph.** One more reader of
  `scripts/changed-modules.py`, and one more reason to keep it the one place
  that says what a change reaches.

## Links

- `docs/decisions/2026-12-07-production-code-in-no-tree-falls-back.md` — the
  decision this one replaces
- `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md` —
  the inventory the module of a root comes from
- `scripts/test-impact-map.py` — the selector
- `scripts/changed-modules.py` — the graph of what a change reaches
- `scripts/tests/test_test_impact_map.py` — the rules of the fallback
- `scripts/tests/test_source_roots_selector_regression.py` — the scenarios
  over the roots of this repository
