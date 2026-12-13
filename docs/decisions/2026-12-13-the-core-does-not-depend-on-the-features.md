---
title: "The core does not depend on the features — a rule about packages"
date: 2026-12-13
status: accepted
tags: [architecture, testing, search]
issue: 3506
---

# The core does not depend on the features — a rule about packages

## Context

The rule that kept the search port in the feature's hands was a rule about
*names*. `CoreDeclaresNoFeatureModelsTest` named four models — `Task`, `Note`,
`Project`, `Tag` — and failed when a core declaration that the outside world
can see named one of them. To answer "does this declaration name a model?"
it walked the Kotlin syntax tree (`CoreFeatureModelScan.kt`, about 540 lines):
it resolved every named type against the scope of the file that named it, it
followed import aliases and star imports, it followed chains of typealiases
with a depth limit of its own (`MAX_ALIAS_DEPTH`), and it collected the types
each declaration published.

That is a parser of the Kotlin language, written to answer one question, and
it cost more than the answer is worth:

- the rule had a list of names to keep up to date. A fifth model published by a
  core package walked past it, and so did a model that arrived under a name
  the list did not hold;
- the list of names was the rule's blind spot in the other direction too: a
  core type that merely *shared* a simple name with a model had to be
  excused, and every shape of that excuse was a rule of its own — the
  private constructor (`CorePrivateConstructorTest`), the enum constructor,
  the local variable, the new overload of an allowed declaration;
- the alias resolution was the half of the scanner that was never exercised
  by the tree itself: no core file used a typealias to a feature model, so
  the chain walker and its depth limit guarded a case that did not exist,
  while the case that did exist — a plain import — was the easy one.

The rule was also hard to read as a rule. "A core package must not publish a
`Task`" is a sentence about four words; "a core package must not depend on a
feature package" is a sentence about the shape of the tree, and it says the
same thing for the model that exists and for the model that arrives next
week.

## Idea

Keep the sentence, drop the parser. The boundary the audit found is a
boundary between *packages*: the core libraries do not speak the features'
vocabulary. A rule about packages needs no list of names, and it is answered
by the imports of a file — which the tree already knows how to read.

## Decision

1. **The rule is a package rule.** A file in a `com.singularity.todo.core.*`
   package must not depend on a package under `com.singularity.todo.feature.*`
   — neither by an import, nor by a fully qualified name written in the code.
   The gate is `CoreDoesNotDependOnFeatureTest`.

2. **Konsist reads the imports; the repository's own text scanner reads the
   fully qualified names.** Konsist is the library the other architecture
   gates read the tree with, and it reads an import the way the compiler
   does: the plain import, the aliased import (`import ...model.Task as
   WorkItem`) and the star import (`import ...model.*`) all name the same
   package. The fully qualified names are found in the code of the file with
   `KotlinText.stripCode`, which blanks the comments and the literals: a name
   in a KDoc, in a comment or in a string is prose, not a dependency.

   The own parser is gone: `CoreFeatureModelScan.kt`, with its import
   resolution, its alias chains and its `MAX_ALIAS_DEPTH`, and with it the two
   tests that were built on it.

3. **The scope is every source set of the three modules where the application
   meets the core**: `commonMain`, `jvmMain`, `androidMain` and
   `jvmAndroidMain` of `:shared`, `commonMain` of `:core-domain`, and
   `commonMain`, `jvmMain` and `androidMain` of `:core-database`. The build
   hands each tree over under a named system property, and the test asserts
   that every root the rule names is a root the build hands over: a rule over
   nothing reports green.

4. **The neutral vocabulary of `:core-domain` stays neutral.**
   `TextMatchQuery`, `TextMatchRange`, `SearchColumn`, `FreeTextRule`,
   `TextMatchPlan` and `SearchMode` live in `:core-domain`'s
   `com.singularity.todo.core.search` — under the core's own package — and
   the FTS DAO and the shared text renderer speak them. A core package may
   depend on those; the rule is about the *features'* packages.

5. **The debt is named as packages, and the tree says whether the list is
   right.** The core packages that reach into the features are listed in
   `DEBT_PACKAGES`, each with the reason it is there; epic #3510 owns the
   debt. A test asserts that the list and the tree agree in *both*
   directions: an entry that owes nothing goes when the package is
   decoupled, and a package that owes something and is not named is a
   finding. The list is a package list and not a name list, because a name
   list would be a rule about names again.

6. **What the rule does not see, stated plainly.** Konsist reads the imports
   of a file, and the rule reads the fully qualified names out of the code. A
   type that arrives through a typealias declared in another file, or through
   a package alias (`import ...domain.model as models`), is not a reference
   the rule resolves. The old scanner followed those chains; this one does
   not. What it gives up is the alias chain that the tree does not use, and
   what it gains is a rule that a new feature package falls under without
   anybody adding it to a list.

7. **Nothing else moves.** The port stays in `feature/search/domain/port`,
   `IndexedRecord` stays in the feature's domain, the binding stays in
   `feature/search/SearchDiModule.kt`, and the neutral models stay in
   `:core-domain`. No Gradle module, no Room schema, no sync format, no DI
   wiring.

## Rationale

The scanner was a second Kotlin parser in the test tree. Every question it
answered — what does this file import, what does this name refer to — was
already answered by a library the repository depends on, and the answers
disagreed in the places where the scanner had to guess: a typealias chain, a
star import, a package alias. A rule that rests on a guess is a rule whose
next version is a bug report.

A package rule is also the rule the boundary actually is. The audit that
started this found `core/search` publishing `Flow<List<IndexedRecord<Task>>>`;
the defect was not the word `Task` but the direction of the dependency. Read
as a package rule, the same sentence covers the case that the name list
walked past — a core package that imports `com.singularity.todo.feature.…`
whatever the type is called — and it covers the case that has not happened
yet.

The debt list is longer than the old allowlist, and that is honest rather
than alarming: the old rule only saw *published* API and only four names, so
it could report three declarations of debt in a tree that owes seventeen
packages. The new rule sees every dependency and names them all. The epic
that owns them (#3510) is the same epic, and the list is the measurement the
epic works against.

The rule keeps the properties the old one had and the task asked for: it
reads the actual packages rather than the names of the classes, it reads an
import and a fully qualified name, it does not forbid the neutral vocabulary
of `:core-domain`, and it does not read prose. It has controls for each of
those, because a rule that has never fired is indistinguishable from a rule
that is not looking.

## Consequences

- `CoreFeatureModelScan.kt`, `CoreDeclaresNoFeatureModelsTest.kt` and
  `CorePrivateConstructorTest.kt` are gone. The last one went with the
  scanner: "a private constructor publishes nothing" was a rule about the
  published API of a *named* model, and a package rule does not make an
  import of a feature package disappear because the type that uses it is
  private.
- A core package that depends on a feature package is a finding, and the
  packages that still do are named. The list shrinks as #3510 lands.
- The rule is one file and one rule, and it is a `fast` gate: the Konsist
  scope over the eight roots is built once per JVM and the class runs in
  under two seconds.
- A type that reaches a feature through a typealias is not seen. The rule
  says so rather than pretending otherwise.

## Links

- Issue #3506 (this change), epic #3510.
- ADR `2026-12-13-the-search-index-answers-in-the-search-features-words` —
  the move this rule keeps.
- ADR `2026-09-26-konsist-architecture-tests` — Konsist as the tree reader.

