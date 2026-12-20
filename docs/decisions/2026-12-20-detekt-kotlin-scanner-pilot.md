---
title: Pilot Kotlin-local touch-target analysis with Detekt PSI
date: 2026-12-20
status: accepted
tags: [detekt, quality, accessibility, tooling]
---

## Context

Issue #3814 asks which source scanners can use the pinned Detekt 2.0.0-alpha.8
without losing the policy and repository inventory checks they enforce. The
2026-12-12 type-resolution decision wires the aggregate Detekt gate to the
compilations' own classpaths. Issues #3472, #2449 and #3696 are closed. This spike
uses that wiring and the existing Detekt test utilities.

All three Python gates are blocking steps in both `hk.pkl` and
`.github/workflows/ci.yml`. The dispositions below describe ownership of each
assertion and its remaining evidence gaps.

## Idea

Use Kotlin PSI for the local shape of a call, declaration or expression. Use
resolved symbols only when their identity changes the answer. Retain repository
policy where the result requires comparing an inventory, an exemption or a
historical register across files. Use the Gradle model for actual compiler
configuration and compilation membership.

## Decision

### Selectable text

`check-selectable-text-coverage.py` scans `shared/src/commonMain/kotlin/com/singularity/todo`
only. It emits the first uncovered prose literal per unclassified file. The
`SelectableTextConventionTest` fast architecture test checks the same registry's
widget imports, treatment and stale rows. There is no dedicated Python fixture
suite for the prose scanner.

| Assertion | Disposition | Evidence and gaps |
| --- | --- | --- |
| Identify `Text(...)` with a first positional or `text =` string argument | `DETEKT_PSI_RULE` | `TEXT_CALL`, `strip_comment_lines`. PSI distinguishes calls, comments and string contents. Existing pattern misses raw strings, reordered named arguments and multiline comments. |
| Distinguish the Compose `Text` symbol from same-name functions, aliases and fully qualified calls | `DETEKT_ANALYSIS_API_RULE` | Current regex recognizes names only. Resolution needs each compilation's classpath and explicit unresolved-call reporting. |
| Prose heuristic (at least three words, exclude braces/templates) | `KEEP_PYTHON_POLICY` | `looks_like_prose` applies a text heuristic. The length shortcut still ends at the three-word regex. PSI can supply the literal and the heuristic decides whether it is user-facing prose. |
| One finding per unclassified file, selectable/linkified/excluded treatment, reason and stale inventory rows | `KEEP_PYTHON_POLICY` | `registry_paths`, `uncovered_surfaces`, and the existing architecture test. A local rule cannot establish that a removed file or unreferenced inventory row is stale. |
| Scan root and production/test selection | `KEEP_PYTHON_POLICY` | The commonMain-only contract is narrower than the full Detekt gate. Expanding it or distributing the Markdown allow-list into rule configuration would change the contract. |

A probe of the current scanner found `Text("This is prose")` and the same text
inside a trailing line comment. It skipped the raw-string form, a reordered
named `text` argument, a two-word label, a braced template and a long single
word. These are observed gaps and heuristic boundaries.

A local literal detector could eventually supply facts to the inventory check.
A standalone pilot here would need the inventory join to reproduce the current
verdict, so it is deferred.

### Compose stability

`check-compose-stability-config.py` resolves contract entries against commonMain
of `shared`, `core-domain` and `core-database` by default. The separate debt
register searches `src/*/kotlin` in `REGISTER_MODULES`, including tests and pro
when present. Keep those two scopes. The script's fixtures in
`test_check_compose_stability_config.py` cover nested declarations, annotations,
private constructors, wildcard matching, same-name packages, import shadowing,
mutable factories, inheritance, deleted sites/parameters, missing files and the
debt ratchet. The existing `NoUnstableCollectionParamRule` checks the type at each
registered parameter.

| Assertion | Disposition | Evidence and gaps |
| --- | --- | --- |
| Extract qualified/nested declarations, class/interface/object/typealias, constructor and body properties, `var`, declared types and imports | `DETEKT_PSI_RULE` | `declared_declarations`, `_class_parts`, `_properties_of`, `imported_types`. PSI replaces delimiter and indentation reconstruction, including parentheses inside default strings. Facts alone cannot decide contract membership. |
| Mutable property in a contracted declaration | `DETEKT_PSI_RULE` | `check_contract_honesty` can inspect `var` directly once covered declarations are supplied. The cross-file decision that a declaration is covered stays with the contract owner. |
| Mutable collection types, inferred mutable factories, supertypes and implementations | `DETEKT_ANALYSIS_API_RULE` | `_is_mutable_collection`, `_initializer_factory`, `_ancestors`, `_implementations_of`. Resolution handles aliases, shadowing and inferred types. A read-only collection can still be mutated elsewhere, so resolved type alone cannot prove immutability. |
| Valid FQN/wildcard grammar, nonempty contract, project types exist, library imports used, wildcard coverage, object/typealias entries are redundant/ineffective | `KEEP_PYTHON_POLICY` | `check_entries`, `_covered_types`. Requires complete declaration/import facts and comparison against the external compiler config. A per-file rule cannot find an entry that matches no files. |
| Compiler receives `stability_config.conf` in both owning modules | `GRADLE_MODEL_CHECK` | `check_wiring` currently checks two strings in `shared/build.gradle.kts` and `desktopApp/build.gradle.kts`. The eventual check should inspect the configured compiler argument/file collection. Text presence alone does not prove wiring. |
| Registered composable sites and parameter names still exist across overloads | `KEEP_PYTHON_POLICY` | `check_register_sites`, `check_register_parameters`. PSI can supply declaration and parameter facts, but absence is a whole-scope property. |
| Missing register/baseline, exact site and parameter counts, shrink-only ratchet | `KEEP_PYTHON_POLICY` | `read_register`, `read_debt_baseline`, `check_debt_size`. No Kotlin syntax is needed to enforce the recorded budget. |

Do not create a second contract registry in Detekt. The substantial gain here
requires separating fact collection from cross-file comparisons and proving the
compiler configuration. That migration is outside this pilot.

### Touch targets

`check-touch-targets.py` walks every `*.kt` below the repository root except
`build` directory components and source sets named `test` or ending in `Test`
immediately after `src`. This includes independent builds, tooling and opt-in
fixtures. Its tests plant violations in the five listed production roots, six
test roots and a production package named `test`.

| Assertion | Disposition | Evidence and gaps |
| --- | --- | --- |
| Read the six size modifiers, four interactive modifiers, two expansion modifiers, their chain membership and order | `DETEKT_PSI_RULE` | `_chains`, `_violations`. PSI distinguishes nested lambda calls, comments and unrelated statements. |
| One finding for each single positional decimal literal below 48.dp before any expansion in that chain | `DETEKT_PSI_RULE` | `SIZE_RE` and `MIN_DP` are covered by threshold and multiple-size witnesses in the existing tests. Preserve the literal scope. |
| Establish that a call really resolves to the Compose modifier or project helper, evaluate alias/constant values, and follow custom layout or composed modifiers | `DETEKT_ANALYSIS_API_RULE` | Existing gate compares spellings and does not evaluate values. Those cases need semantic analysis and possibly layout analysis. No claim of coverage for computed sizes, named/multiple arguments, custom modifiers or Material controls. |
| Production/test source selection and generated-output exclusion | `KEEP_PYTHON_POLICY` | `_is_test_source`, `SKIPPED_DIRS`, `scan`. The complete Python traversal also covers roots outside the configured Gradle build. |
| 48.dp accessibility policy, CLI JSON/exit semantics and gate orchestration | `KEEP_PYTHON_POLICY` | `CODING_STANDARDS.md`, `cli`, existing CI and hk entries. Preserve threshold, exemptions, report and blocking verdict. |

Implement `SmallTouchTarget` as a PSI pilot in the existing rule module. The rule
has info severity in the normal Detekt configuration and uses source-set path
exclusions for the existing test convention. The Python gate continues to
block. The pilot compares the existing names and literal shapes. Resolved
identity and custom modifier behavior remain open questions. The baseline
configuration disables only this rule during baseline creation. In a planted
production control, Detekt included an `Info` finding in the typed baseline
without that override, which would have turned the pilot into a blocking debt
check. With the override, the normal analysis report still carries the finding
and the baseline contains no pilot debt.

## Rationale

The prior decision `2026-10-31-touch-targets-live-in-one-gate-with-a-positive-control`
keeps the Python gate as the accessibility enforcement point. This experiment
adds independently testable PSI feedback before any change to that gate.

At base `ba69a88f74a5c4a88333969d2ab1b8ef01e3a21f`, the legacy scan and the PSI
experiment covered 1,775 eligible Kotlin paths (including the pilot's source
file). Both returned zero findings. The reproducible Gradle comparison also parses
every eligible file and fails with its path on any PSI parse error. The 11 original named fixtures returned ten
findings in both implementations, at the same files and lines. The extra fixtures demonstrate concrete differences.

| Shape | Python | PSI | Explanation |
| --- | ---: | ---: | --- |
| `.size(40.dp)` followed by a comment containing `.clickable {}` | 1 | 0 | Comment is not a call. |
| Separate `size` and `clickable` statements on one line | 1 | 0 | The expressions are separate chains. |
| A `touchTarget()` in a separate statement before an undersized clickable | 0 | 1 | Expansion belongs to another chain. |
| Size argument split across lines with a trailing comma | 0 | 1 | The argument remains a single PSI expression. |
| Expansion inside the clickable lambda | 1 | 1 | The cap precedes the unrelated nested expansion. |
| Parenthesized receiver with size cap | 1 | 1 | Parentheses do not break the modifier chain. |

Repeat the full-tree and fixture comparison using the following command.

```sh
TOUCH_TARGET_DETEKT_GRADLE=1 python3 -m unittest discover -s scripts/tests -p test_check_touch_targets.py -v
```

It copies the legacy gate's eligible files, runs the old scanner, and compares
finding locations with the PSI rule through the existing Gradle test task. The
reviewed fixture differences are explicit expectations. Corpus files are
registered as test inputs. The integration run additionally plants a probe in
`:mvi` production and test sources and checks the normal, Android and JVM
Detekt reports and both baseline creation surfaces, including a finding from
an established rule. The ordinary test suite also covers each supported
size and interactive modifier, threshold boundaries, both expansion names,
multiline calls and chain order.

### Verification on the updated base

The differential and production probe tests passed again on
`3e7019b9c72ba9908108e23fa095640b5d2ca880` (22 tests). The final comparison
reported 0 versus 0 findings across 1,775 Kotlin files and 14 versus 14
findings across the 17 fixtures, with the four location/value differences
listed above. The normal, JVM and Android
Detekt reports each contained the one production finding. The test report was
empty. The light and typed baseline outputs each kept the planted
`NoRunBlocking` finding and excluded the informational pilot finding.

`detektTypedCoverage` passed in the free build and with `-PwithPro=true`.
The latter includes `androidApp/src/pro/kotlin` in both the debug and release
compilations and includes the `:pro` variant tasks. The free source-root inventory
check passed. The separate `verifySourceRootsInventory -PwithPro=true` check
failed because `:androidApp / main` includes `androidApp/src/pro/kotlin` outside
`androidApp/src/main`. The same failure was reproduced in a clean worktree of the
base commit. The existing inventory policy remains in force.

The full Detekt rules test suite, Kover verification and the free Gradle
verification run passed. The second identical Gradle invocation reused its
Configuration Cache entry. All three original Python gates passed on the tree.

## Consequences

- The pilot uses the existing Gradle/Detekt rule registry and PSI dependency.
  No new version, parser, baseline entry or second gate is introduced. The
  pilot-only baseline override preserves the existing findings and shrink-only
  policy of every other rule.
- The current production/test conventions are preserved by the blocking Python
  gate. The Detekt pipeline covers the configured compilation roots and reports
  unsupported compilations. `build-investigation/`, `build-logic/`, `tools/` and
  opt-in fixture roots demonstrate why that coverage alone does not establish
  parity with the repository-wide traversal.
- Review the remaining chain shapes and scope discrepancies before replacing the
  Python gate. A syntax-only finding cannot certify the runtime identity of a
  call or its hit area.
- Configuration and debt inventory checks remain at their current entry points.

## Links

- #3814 — the scanner assessment and pilot
- #3472, #2449, #3696 — Detekt analysis and compatibility
- [Touch-target gate decision](2026-10-31-touch-targets-live-in-one-gate-with-a-positive-control.md)
- [Compose stability decision](2026-10-22-compose-stability-contract.md)
- [Typed Detekt decision](2026-12-12-detekt-runs-with-type-resolution.md)
