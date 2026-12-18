# Quality rules

> **Reference, not a procedure.** This describes the thresholds and rules this
> repository actually enforces. The values below are the ones
> `config/detekt/detekt.yml` and `config/detekt/detekt-rules-module.yml`
> declare, so a change to a threshold updates this file and that file in the
> same commit. Nothing reads this page: it is a reference, and a reviewer reads
> it.

## The thresholds this repository uses

Detekt's defaults are stricter than this code wants in some places and looser in
others. The config is `config/detekt/detekt.yml`; the reasons live in comments
*inside* that file, and this page is the index of them.

The two value columns are a comma-separated list of `option=value` pairs, named
as detekt names them — `active=off` for a rule that is switched off — because the
gate compares them with the config rather than reading them as prose. *Here* is
what the config in force does, including the shipped default for any option the
config leaves alone; *Detekt default* is what the pinned detekt ships for that
rule.

| Rule | Here | Detekt default | Why |
|---|---|---|---|
| `LongMethod` | `allowedLines=80` | `allowedLines=60` | The house shape of a ViewModel handler is a `when` over the intents, and those are longer than 60 lines. |
| `CyclomaticComplexMethod` | `allowedComplexity=20` | `allowedComplexity=14` | The same handlers. A method at 21 is a method to split — the ceiling is high enough to stop a mechanism from being split for the sake of a number. |
| `TooManyFunctions` | `allowedFunctionsPerFile=25, allowedFunctionsPerClass=16, allowedFunctionsPerInterface=13` | `allowedFunctionsPerFile=11, allowedFunctionsPerClass=11, allowedFunctionsPerInterface=11` | A ViewModel has one handler per intent; the interface of a repository *is* its contract. The file limit is the one that catches accidental bloat, and it is the limit that carries the largest raise. |
| `LongParameterList` | `allowedFunctionParameters=8, allowedConstructorParameters=8, ignoreDataClasses=true` | `allowedFunctionParameters=5, allowedConstructorParameters=6, ignoreDataClasses=true` | The canonical constructors are wide on purpose. |
| `NestedBlockDepth` | `allowedDepth=5` | `allowedDepth=4` | |
| `LargeClass` | `allowedLines=600` | `allowedLines=600` | |
| `ReturnCount` | `max=4` | `max=2` | |
| `MaxLineLength` | `active=off` | `active=on` | ktlint owns line length: `.editorconfig` sets `max_line_length = 120`, and detekt's own rule is off so the two tools cannot argue about one line. |
| `WildcardImport` | `active=off` | `active=on` | ktlint owns it: `standard:no-wildcard-imports`. |
| `UnusedImport` | `active=off` | `active=off` | ktlint owns it: `standard:no-unused-imports` — experimental, so `.editorconfig` enables it by name. Detekt's rule was on here and reported none of the imports ktlint found. |
| `TrailingWhitespace` | `active=off` | `active=off` | ktlint owns it: `standard:no-trailing-spaces`. Detekt's rule was on here too — the ktlint takeover left it on, and it was switched off with the other two. |

`config/detekt/baseline-*.xml` holds what is already known. **The baseline only ever
shrinks** — a new finding is a finding, not a line to add to the baseline.

### Two baselines per module: the light one and the typed one

The module task `:module:detekt` runs **two** analyses, and they do not report the same
findings:

| Run | What it sees | Baseline |
|---|---|---|
| the plain aggregate (`detekt`) | the module's source list, **no classpath** | `config/detekt/baseline-<module>.xml` |
| the per-compilation tasks (`detektMainJvm`, `detektDebug`, …) | the compilation's own source sets, **with that compilation's classpath** | `config/detekt/baseline-<module>-typed.xml` |

The second run is the one the rules that need a resolved symbol
(`UnusedPrivateFunction`, `UseOrEmpty`, `NoNameShadowing`, …) live in: without a classpath
they are skipped, so the light run alone is not the whole verdict. It costs roughly twice as
much, and it is wired into `:module:detekt` itself, so every entry point — `hk`, CI,
`check.sh`, the commit hook — gets it without naming another task.

The typed baseline is a file of its own because one file cannot hold both runs' findings
without either growing the light baseline (which the ratchet forbids) or hiding the new
findings. `scripts/gen-detekt-typed-baselines.py` writes it from the per-compilation
baselines, and `scripts/check-baseline-ratchet.py` ratchets it like any other baseline.

The baseline is written and checked by the build, not by a human remembering a script:
`mergeDetektTypedBaselines` writes it, `checkDetektTypedBaselines` checks that it **covers**
every finding of a fresh run, and the `detekt` job of CI runs the root
`checkDetektTypedBaselines`, which reaches every module the build declares. The list of modules
is the build's — the script takes the module and the tasks to read as arguments, so a module that
joins the build is in the pipeline from the build, and CI does not carry a list of modules of its
own either.

**Coverage, not equality.** A finding the committed baseline does not cover is reported by the
analysis and fails the build — the file has to name it, or the gate fails. The other direction —
an entry of the file that the run does not report — is a finding of another tree: CI checks out
the **merge result** of a pull request, while the file describes the branch it was written on, so
the file is a superset of the measurement. Such an entry hides nothing (the finding it was
written for does not exist), it is printed by the check, and the ratchet
(`scripts/check-baseline-ratchet.py`) is what governs the size of the file: a baseline may
shrink, never grow. ADR `docs/decisions/2026-12-13-the-typed-baseline-check-asks-for-coverage.md`
has the measurement.

**The gate is the aggregate task, and the typed tasks run with it.** `:module:detekt` runs the
per-compilation tasks as **finalizers**, not as dependencies: Gradle does not run a task whose
dependency failed, so a finding in `detektMainJvm` would skip `detekt` itself and the module
would lose the light verdict and the corrections `--auto-correct` makes. A finalizer runs when the
finalized task is done, failed or not, so both verdicts are always taken.

**The correction is a Gradle property, not a command-line option.** `--auto-correct` is a task
option: it reaches the task it is written next to and no other task, and the typed tasks are other
tasks. `-Pdetekt.autoCorrect=true` reaches the detekt extension of the module, and the extension
is the convention of every detekt task of that module. ADR
`docs/decisions/2026-10-17-detekt-auto-correct-works-use-it.md` has the measurement.

**To see what the build thinks it covers**, run `./gw detektTypedCoverage`. It prints one row
per compilation of every module with the detekt plugin:

```
Module | Compilation | Task | Classpath | Baseline | Source roots
:shared | main / jvm | detektMainJvm | typed | baseline-shared-typed.xml | shared/src/commonMain/kotlin, shared/src/jvmMain/kotlin
```

`typed` means the task carries the compilation's classpath, `light` means it does not. The last
column is the directories the analysis of that compilation reads.

**The task is the check, not a report.** A compilation that has no typed task fails the build by
name, and so does a compilation whose source roots the analysis does not read — the failure names
the root that is not read. The comparison needs the files under a root, so it is the work of a
task and not of the build script: a traversal of the source tree while the build is configured is
slow, and it makes the configuration cache depend on files that are the input of nothing.

**A new baseline is registered.** `config/detekt/baseline-bootstrap.json` names every baseline
that appears in a branch, the number of findings it starts from, and why it starts there. A
baseline that is not named there is refused by `scripts/check-baseline-ratchet.py`, and so is one
that grew past the size it was registered with — the shrink-only rule applies to a new baseline
from the moment it exists.

**The workflow measures a fresh run.** The per-compilation outputs are removed before every run
of the workflow, by `cleanDetektBaselineOutputs`, which the create-baseline tasks depend on. A
file left over from an earlier run is not the result of this one: a compilation whose sources
are gone has no findings any more, and its finding must stop suppressing itself the moment the
sources are gone. The removal cannot live in the action of the create-baseline task — a task
whose source is empty does not run its action, and neither would the removal.

ADR `docs/decisions/2026-12-12-detekt-runs-with-type-resolution.md` has the measurement, the
source sets that are not covered, and the accuracy caveat.

## The rules that are not obvious

### ktlint: `BlankLineBetweenWhenConditions`

**If at least one branch of a `when` is multi-line, there must be a blank line
between *all* the branches. If every branch is single-line, there must be no blank
lines at all.**

This is not written down anywhere in the repository's own docs, and it is the rule
that gets re-learned by reading the ktlint bytecode. It applies to `when`
*expressions* (and `if`/`else` chains) whose branches are separated by blank lines:
the blank line is either a separator between all of them, or none of them.

So a `when` cannot have one multi-line branch standing out among single-line ones —
either all branches get a blank line before them, or the multi-line branch is broken
out of the `when` entirely.

`scripts/lint/normalize-when-blank-lines.py` applies that rule to a file: it reads
the branches, works out whether any of them is multi-line, and puts the blank lines
where the rule wants them. It is a helper, not a gate — the gate is ktlint's.

### detekt: `ClassSignature`

The primary constructor of a `data class` has to fit on one line. `.editorconfig`
sets `ktlint_class_signature_rule_force_multiline_when_parameter_count_greater_or_equal_than`
to a value no real count reaches, so ktlint does not fight the rule.
ADR `2026-10-09-detekt-class-signature-gotcha`.

### ktlint: the layout rules detekt gave up

detekt's own `MaxLineLength`, `WildcardImport`, `UnusedImport` and `TrailingWhitespace`
are **off** — ktlint owns line length through `.editorconfig` (120), wildcard imports
(`standard:no-wildcard-imports`), unused imports (`standard:no-unused-imports`) and
trailing whitespace (`standard:no-trailing-spaces`). Two owners of one rule is how a
formatter and a gate end up arguing.

`standard:no-unused-imports` is an experimental ktlint rule, so `.editorconfig` enables
it by name (`ktlint_standard_no-unused-imports = enabled`) — without that line, an
unused import would be caught by nothing.

## The two tools

`config/detekt/detekt.yml` holds the **semantic** rules: logic, complexity,
naming, performance, exceptions, style. The **layout** rules — indentation,
wrapping, imports, line length — belong to ktlint, and they are configured in
`.editorconfig`, not in detekt. The two are separate tools now, run separately:

```bash
just ktlint        # full-tree layout check through Gradle
just detekt        # the semantics — minutes
```

ADR `2026-11-02-ktlint-cli-replaces-the-detekt-formatting-layer.md`.
The maintained Gradle ktlint plugin owns full-tree check and format tasks.
The pinned CLI is retained for the explicit staged and changed paths, as
recorded in `2026-12-19-gradle-owns-full-tree-ktlint.md`.

## Python tooling

`ruff check scripts` is the Python import and module-docstring gate. It is declared
in both `hk.pkl` and the CI static job, and Ruff is pinned in `mise.toml`; the
checkout's `.venv` is put on PATH by `mise.toml`, so the same command runs locally
and on a runner. The `scripts/pyproject.toml` file carries only Ruff configuration.

## The rules this repository wrote for itself

`detekt-rules/` — 25 rules, each about a mistake that the compiler cannot catch and
that the code review kept missing. The ones that bite most often:

| Rule | What it forbids |
|---|---|
| `PassThroughUseCase` | A use case that only forwards to a repository. The use case must carry logic of its own. |
| `NoCoroutineLaunchInInit` | `launch` in a ViewModel's `init` — the collector has to be a property initializer, so it cannot observe a half-built ViewModel. |
| `NoRunCatchingInSuspend` | `runCatching` in a suspend function — it swallows `CancellationException`. |
| `NoViewModelScopeInProduction` | `viewModelScope` — a ViewModel takes an injected scope. |
| `NoRunBlocking` | `runBlocking` outside tests. |
| `NoRealDelayInTest` | `delay()` in a test — virtual time instead. |
| `NoStateIn` / `NoOpUpdateState` | Mutable state and no-op updates in a ViewModel. |
| `NoDroppedUiStateProperty` | A UI state property that is not a parameter of every variant. |
| `NoTextFieldStateInViewModel` / `NoValueBasedTextField` | A text field's state inside a ViewModel, and the value-based text field API. |
| `NoFactoryViewModel` | `factory { ViewModel(...) }` — a ViewModel is not a factory product. |
| `NoDirectClockSystem` / `NoDirectDispatchers` | `Clock.System` and `Dispatchers.IO` called directly — they are injected. |
| `NoUnreportedFailurePath` | A `Result` whose failure nobody reports. |
| `UserScopedRepository` | A repository that is not scoped to a user. |
| `AppErrorCode` | An error without a code. |
| `KDoc` rules | A public declaration without a KDoc that says what it is for. |

## What catches what, and when

| When | What runs | Scope |
|---|---|---|
| On commit | `.githooks/pre-commit` | ktlint over the staged Kotlin files and an advisory markdown check over the staged Markdown files — seconds, and no Gradle. The compile of the modules a change touches is Gradle's job, not the commit's (ADR `2026-12-15-the-commit-runs-only-cheap-staged-checks`). |
| On pull request | `.github/workflows/ci.yml` | A `dev` PR runs the fast signal (affected tests, path-filtered static gates and minimal Android compilation); a `dev -> main` PR runs the full static, test, detekt, Android and concurrency verdict on the merge result. The merge is blocked while `CI gate` or `easement` is red. |
| Locally, on demand | `./gw :shared:detekt` | The whole module. |
| Everywhere | `hk check --all` | Every gate of the local loop — one line per step. |

**`just lint-changed` is the fast loop.** It runs the same rules with the same
config and the same baseline as the module-wide task; only the input is narrower. A
mechanical violation is therefore visible in the file that was just written, instead
of minutes later in a module-wide run.

**The gates are plain scripts** (`scripts/check-<name>.py`), declared twice by
hand: a step in the `static` job of `ci.yml`, and a `gate: <name>` step in
`hk.pkl`. There is no registry and nothing is generated.

## Where the findings are

`shared/build/reports/detekt/detekt.xml` — path, line, rule. The Gradle console
gives a counter, not the findings. When the report is long, summarise it: rule →
count → place. A dump of forty findings is forty lines of context; the answer is
almost always in the first twenty.
