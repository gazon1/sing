---
title: "The search index answers in the search feature's words"
date: 2026-12-13
status: accepted
tags: [search, architecture, testing]
issue: 3506
---

# The search index answers in the search feature's words

## Context

`core/search/SearchTextIndex` was a contract in the features' vocabulary:

```kotlin
fun observeTasks(query: TextMatchQuery): Flow<List<IndexedRecord<Task>>>
fun observeNotes(query: TextMatchQuery): Flow<List<IndexedRecord<Note>>>
fun observeProjects(query: TextMatchQuery): Flow<List<IndexedRecord<Project>>>
fun observeTags(query: TextMatchQuery): Flow<List<IndexedRecord<Tag>>>
```

The core package therefore owned an API it could not answer in its own words,
while the implementation of that API — `feature/search/data/SearchTextIndexImpl` —
lived in the feature and imported all four feature models. The dependency
pointed the wrong way, and the only thing that kept it compiling was that both
packages sat in the same module.

The index is a cross-feature read: the search screen reads tasks, notes,
projects and tags, and it reads them through one query. It is not a neutral
low-level primitive that happens to return four kinds of rows — the four kinds
are the whole point of the contract.

The audit that found this is #3506, a child of the epic #3510.

## Idea

Let the search feature own the contract that speaks in its models, and let the
infrastructure keep the mechanics that are genuinely neutral — the FTS DAO,
its rows, and the byte-to-character conversion of the offsets.

The move alone is a rename with a new import path, and a rename is not a rule:
nothing would stop the next core package from publishing a `Task` again. So the
move comes with a dependency rule that says the same thing the move said.

## Decision

1. **The port moves to the feature.** `SearchTextIndex` lives in
   `shared/src/commonMain/kotlin/com/singularity/todo/feature/search/domain/port/`,
   and `IndexedRecord` — the record and the ranges the match was found at —
   lives in `feature/search/domain/`.

2. **The binding moves with it.** `core/di/SearchDiModule.kt` becomes
   `feature/search/SearchDiModule.kt`, still exporting `searchModule()`; the
   aggregator in `core/di/Modules.kt` composes it like any other feature module.

3. **The neutral vocabulary stays neutral.** `TextMatchQuery`,
   `TextMatchRange`, `SearchColumn`, `FreeTextRule`, `TextMatchPlan` and
   `SearchMode` stay in `:core-domain`'s `com.singularity.todo.core.search`.
   The FTS DAO in `:core-database` speaks them, and so does the shared text
   renderer in `core/ui/text/HighlightedText` — neither is a search feature.
   Moving them for symmetry would buy a tidy package tree at the price of a
   core-database → feature dependency, which is the same defect in the other
   direction. #3506 says as much: `TextMatchRange` is not moved merely to
   satisfy package symmetry.

4. **A rule says what the move said.**

   > Superseded by `2026-12-13-the-core-does-not-depend-on-the-features`: the
   > rule is now about packages rather than about four model names, and it is
   > read with Konsist instead of with the repository's own Kotlin scanner.
   > The move this point describes stays; the rule below is the old one.

   `CoreDeclaresNoFeatureModelsTest` reads
   the core packages of `:shared`, `:core-domain` and `:core-database` and fails
   when a declaration that the outside world can see names `Task`, `Note`,
   `Project` or `Tag` in its receiver, its parameters or its return type. A
   mention in a body is not an API, and neither is a `private` declaration.

   The rule reads *every* source set of those modules — `commonMain`,
   `jvmMain`, `androidMain` and `jvmAndroidMain` of `:shared`, `commonMain` of
   `:core-domain`, and `commonMain`, `jvmMain` and `androidMain` of
   `:core-database`. A rule that read only `commonMain` would leave the
   platform sources — where a core port may just as well be published — to a
   later, unlucky reader. The build hands each tree over under a named system
   property, and a test asserts that every root the rule names is a root the
   build hands over, and a second one asserts that every root the rule names
   has core sources to read: a scan over nothing reports green.

   The rule reads a type whole, not its outermost name. The port this ADR is
   about published `Flow<List<IndexedRecord<Task>>>` — the model sits inside a
   generic, one level down — and a rule that stopped at `Flow` would have passed
   the very declaration that started the change. A control test says so.

   A published API is more than a function and a property. A class publishes its
   supertypes (`class Seed : Task()` is a task), the parameters of its primary
   constructor (`class Seed(val task: Task)` and `class Seed(task: Task)` both
   publish a task), the parameters of its secondary constructors, and the bounds
   of its type parameters (`fun <T : Task> process(value: T)` publishes a task).
   An extension publishes its receiver: `val Task.dueLabel: String` publishes a
   task as plainly as `fun Task.dueLabel(): String` does.
   The bound of a generic extension is published too: `fun <T : Task> T.process()`
   and `val <T : Task> T.label: String` name a task in their bound, and the
   receiver itself is only a type parameter.
   A typealias publishes the type it aliases — and so does every declaration
   that returns the alias, because the alias names the model behind it. It also
   publishes the bounds of its own type parameters: `typealias Bounded<T : Task> = T`
   names the model nowhere but in the bound.

   A `private` declaration publishes nothing — nobody outside the class can call
   it, so the model in the signature of a private constructor is the
   implementation's own business. The properties a private constructor declares
   are a different matter: a `val` parameter of a private constructor is a
   member of the class, and the outside world reads it. The constructor of an
   enum class is private the same way, whether or not the source writes the
   word: an enum is built by its entries.

   **The types are resolved, not matched.** The rule reads the Kotlin syntax
   tree — the compiler's own PSI, the one the other gates in this package
   already use — and resolves every named type against the scope of the file
   that names it. So the name that reaches the model is not one shape but four:
   the plain import (`import ...model.Task`), the aliased import
   (`import ...model.Task as WorkItem` — the model is in scope under another
   name), the star import (`import ...model.*` — the name is in scope without
   being written), the fully qualified name
   (`com.singularity.todo.feature.tasks.domain.model.Task` — no import at all)
   and the aliased package (`import ...domain.model as models`, and then
   `models.Task`).
   A typealias resolves in the scope of the file that declares it, so the alias
   index reaches the whole tree and not only the core packages.

   The flip side is the false positive: a core type that merely *shares* a
   simple name with a model is not the model. `import com.singularity.todo.core.other.Task`
   names a core type, and the rule leaves it alone — a control test says so.

   The scan reads each file once, inside an environment of its own, and keeps
   only the answer — the names a file brings into scope, the aliases of the tree
   and the types each file publishes. The syntax trees are let go as the scan
   goes on: a gate that reads the whole core tree and keeps its trees is a gate
   that dies on a memory-limited worker, and a gate that dies is a gate that
   reports nothing.

   The earlier version of this rule filtered the models by the exact imports of
   the file and then looked for the simple names in the text. That is not a
   check of the Kotlin API: an alias, a star import, a qualified name and a
   typealias all walked past it. The rule now resolves the names, and each of
   those four has a control test that fails when the resolution is broken.

   The rule is stricter than the acceptance criterion of #3506, which asks for
   no *public* API in core to name a feature model: it also reads `internal`
   declarations as published, because a core package that hands a `Task` to the
   rest of the module is already speaking the feature's vocabulary.

5. **The three exceptions are named, and each has an owner.** `core/database/Mappers.kt`
   (the entity-to-model mapping), `core/seed/SeedTaskWriter.kt` (#3507) and
   `core/tree/Cascade.kt` (#3509) are allowlisted, each with the issue that owns
   it. A test asserts the allowlist has no dead entries, so an entry goes when
   the file it names is fixed — the entry cannot outlive the debt.

   The exception is the *declaration*, not the file and not the name. The
   allowlist names the path and, within it, the signature of the declaration
   that owes the debt — the receiver, the name, the parameter types and the
   model it is allowed to name: `TaskEntity.toTask(List<TagId>, Set<TaskId>,
   Set<TaskId>)|Task`. `Mappers.kt` is excused for that one declaration, for
   `toProject`, `projectWithInheritance` and `replaceInheritedTagGroups`, and
   for nothing else in it. A file-wide exemption would let the next `Task`
   into the file silently; an exemption by *name* would let the next overload
   of an allowed function in silently, which is the same hole with a smaller
   door. A control test adds an overload to an allowed function and asserts it
   is a finding.

   The key is the path the scan builds — the module, the source set and the
   path of the file inside it — and a test reads every key back and asserts that
   it names a file that exists. A key that names nothing excuses nothing and
   hides the next one.

   An entry that names a declaration that no longer declares a feature model is
   debt that was paid without the entry being removed, and the next reader
   trusts the list. A second test asserts that every entry still matches a
   declaration that owes it, so the entry goes when the debt is paid.

6. **Nothing else moves.** No new Gradle module, no Room schema change, no FTS
   schema change, and no change to the sync format. The scoping, the order, the
   offsets and the limits are the same answers, in the same places.

7. **One answer changes, and it changes back to what the port promised.**
   `SearchTextIndexImpl.observeTasks` paired the rows of the index with the
   tasks they enrich by position — `matched.zip(tasks)`. The two flows do not
   emit in step: the enrichment also emits when a tag or a dependency changes,
   and the index says nothing then, because no row of the index moved. So an
   enrichment that arrived alone was waited for and never paired — the tag of a
   task never reached the search while the search stayed open — and the pair
   that was finally made was the new rows with the *previous* tasks, so the
   record that was drawn was the record the index had already replaced.

   The two are paired by their latest values now, and the ranges are found by
   the id of the task they were measured in. This is the port's own promise
   made true — "the records it returns are the records the repositories
   return" — not a new contract. It was found while reviewing this change; it
   is fixed here because the implementation is a file this change already
   touches, and the test file this change adds is the one that pins it.

8. **The gate is invalidated by what it reads.** The rule reads four trees that
   are outside `:shared` — `:core-domain`'s `commonMain` and `:core-database`'s
   `commonMain`, `jvmMain` and `androidMain` — and the build declares each of
   them as a task input. They used to be declared for the architecture task
   only, and two of them not at all, while the roots were handed to *both* test
   tasks: `:core-database`'s `androidMain` tree is not on the JVM classpath at
   all, so editing it invalidated nothing and the architecture task went
   UP-TO-DATE and re-reported the previous run's verdict about files it had
   never re-read. The trees are named, not the repository: four directories,
   each with the module it belongs to.

   The gate that enforces this — `scripts/check-test-task-inputs.py` — read the
   roots by a pattern that matched `layout.projectDirectory` *inside*
   `rootProject.layout.projectDirectory`, so every repo-relative root resolved
   as if it were module-relative and was skipped as "inside the module". The
   pattern now prefers the repo-relative base, and the gate checks twice as
   many roots as it did (seven of fourteen at the time of writing).

## Rationale

The contract is the vocabulary. A package that publishes `Task` is a package
that has taken on the questions of a feature — and it cannot answer them, because
the models and the rules that make them meaningful live elsewhere. The
implementation was already in the feature; only the name of the door was in the
core.

The rule is what makes the move stick. A move without a rule is a rename that
the next contributor undoes, and the audit that found the defect would find it
again. The rule has positive controls — a synthetic file that returns a `Task`,
one that returns a `Task` nested inside a generic, and a synthetic file whose
only mention is private or local — because a rule
that has never fired is indistinguishable from a rule that is not looking.

The controls cover every way the name can reach the model, because each of them
is a way the earlier version of the rule walked past: the plain import, the
aliased import, the star import, the fully qualified name, the typealias and
its use, the constructor parameter, the secondary constructor and the type
parameter's bound. The negative controls matter just as much — a `private`
declaration, a local variable, a core type that merely shares a model's simple
name, and a new overload of an allowed declaration. A rule that fires on every
mention of the word `Task` would pass all of those positively and be worthless.

The allowlist is deliberately small and deliberately owned. Three files, three
issues. The alternative — no allowlist — would have meant moving the mapping
boundary of the database tier, which is a different change with a different
owner, and the epic that owns it already exists.

## Consequences

- The consumers — the task, note and internal-link repositories, the related-task
  picker, and the tests — import the port from `feature/search/domain/port`.
- A core package that wants to publish a feature model has nowhere to put it:
  the contract belongs to the feature, and the rule says so at the gate.
- The allowlist shrinks as #3507, #3509 and #3510 land. The last entry to go
  is `core/database/Mappers.kt`, the mapping boundary of the database tier.
- The FTS DAO still speaks `TextMatchQuery` and returns rows, and it still knows
  nothing about the features' models — the boundary below the port stays where
  it was.
- The enrichment of a record reaches the search while the search stays open.
  That was the port's promise, and it was broken by a pairing by position; it
  holds now, and two tests in `SearchTextIndexImplTest` say so.
- `core/ui/components/ContentStateMapper.kt` is gone. The strengthened rule
  found it: a core package that published `Note` and `Tag` in its return types,
  written out in full. The file had no caller anywhere — every screen owns a
  private `toContentState()` of its own — so it was deleted rather than
  allowlisted. An exception is a debt with an owner, and dead code has no
  owner but its own deletion.

## Links

- Issue #3506 (this change), epic #3510.
- ADR `2026-10-21-the-index-answers-through-one-door` — the port as one door.
- ADR `2026-10-22-the-index-says-where-the-word-is` — `IndexedRecord` and the
  byte-to-character conversion of the offsets.
