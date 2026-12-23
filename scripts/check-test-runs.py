#!/usr/bin/env python3
"""check-test-runs.py — fail when a test run executed fewer tests than the baseline.

## The defect this catches

A green test task is not evidence that the tests ran. Gradle reports
`BUILD SUCCESSFUL` whether a suite executed 1500 tests or none, and JUnit's
`includeTags(...)` matches tags **per class**, so an untagged (or
wrongly-engine'd) class is dropped from the run without a warning.

That is not hypothetical. `ci.yml` ran `-Ptest.tags=fast,slow` while only 16 of
218 test classes carried a `@Tag`, and 23 desktopApp classes were JUnit 4 on the
Vintage engine, where `org.junit.jupiter.api.Tag` is invisible to the filter.
CI executed 16 classes in `shared` and **zero** in `desktopApp` and stayed green:
no navigation test and no desktop flow test had ever run.

`TestTagCoverageTest` closes the tag half of that hole at the source level, and
`failOnNoDiscoveredTests` closes the "nothing ran" half. Neither catches a
*partial* skip — 1500 of 1500 → 1400 of 1500 still passes both. This gate does:
it compares the executed counts against a committed baseline and fails when a
source set runs fewer tests than the floor.

## The second half, and why the floor was not enough

A floor compares a run against a *number recorded earlier*. That is blind to
the case that actually happens when someone adds a test: the new class is not
in the baseline, so dropping it lowers nothing the floor can see, and the gate
stays green while the test never executes once. The two untagged recurrence
classes were exactly this — invisible to the tag gate whose predicate matched
only `@Test`, absent from a baseline that had not been written yet.

So this gate also asks the question directly: for every `@Tag("fast")` class the
sources declare, is there a JUnit suite by that name in the XML? That is a fact
about the run rather than a comparison, which is why it survives a JUnit
annotation form no text predicate knows about. `fast` is the right scope and not
a convenience. CI always passes an explicit tag list, so the question that
matters there is "did a declared `fast` class run", and
`TestTagCoverageTest` separately holds the untagged population at zero — which
is what makes `fast` the whole of what CI should have run. Checking `slow` as
well would fail every local run, because `shared/build.gradle.kts:290-296` maps
an absent `-Ptest.tags` to `excludeTags("slow")` and a `slow` class is excluded
by that default by design.

Note that the local default and CI's selection are *different*, not nested: the
default also runs untagged classes, and CI's `includeTags` does not. That
distinction was previously written down here as the opposite ("the default runs
exactly the fast classes, and CI is a superset") and it was wrong; the
correction is in ADR `2026-10-05-gate-audit-text-shape-vs-fact`.

The class list is produced by `scripts/src/scanners/test_classes.py` — one
scanner, shared, because "is this class runnable" had already been implemented
three times and the copies had drifted apart twice. It used to live in
`infra/kiwi/sync.py`, which made deleting the Kiwi TCMS stand look like it would
take the run floors with it.

The point is that "tests passed" and "the tests ran" are different claims, and
only the second one is worth recording. A verification step that reports
pass/fail without reporting *how much ran* is not a baseline.

## Freshness

The gate reads whatever JUnit XML is on disk, and Gradle only rewrites a source
set's directory when that task actually runs. A partial run therefore leaves the
other sets' results from hours or days earlier, and the floor is satisfied by a run
that never happened — which is the same defect as the one this script exists to
catch, one level down. It bit while recording this baseline: `desktopApp:test` read
27 classes / 77 tests from a leftover `-Ptest.tags=fast,slow` run while a plain
`./gradlew :desktopApp:test` executes 10 / 30.

Two options, because one of them is wrong in a way that only shows up locally:

- `--since <epoch-seconds>` — **strict**: a source set whose newest report predates
  the instant is reported as produced nothing. Correct in CI, where the checkout is
  fresh and every test task runs.
- `--max-age <seconds>` — **tolerant**: the same check with a window. Correct for a
  local loop, and it exists because of a measured failure mode: when a test task is
  UP-TO-DATE, Gradle does not rewrite its results directory, so `--since` marks a
  perfectly valid run as stale. Two consecutive `check.sh` invocations would fail the
  second one for having reused correct results.

When a run manifest records `finishedAt`, that execution timestamp also bounds
freshness. Copying or restoring an old XML file cannot refresh the execution time.

**`--gradle-log PATH`** — passes the Gradle build log. A source set whose test
task is `UP-TO-DATE` can retain its local reports within the requested freshness
window. `FROM-CACHE` is a policy
violation: restored reports cannot be evidence of a test execution.

`./check.sh` uses `--max-age`; CI uses `--since`.

## Baseline

`config/docs/test-runs-baseline.txt`, one line per source set:

    <source-set> <tests> <max-skipped>

The class column is gone. The by-results check already fails when a declared
class produced no report — by name, not by subtraction — which is the same
defect the class floor was there to catch, and `tests` fires wherever
`classes` would have. `load_baseline` still reads the older four-column shape,
so an old file degrades to a parsed value rather than to a crash mid-run.

Counts only XML reports that exist, so a source set that was never run is
reported as missing rather than silently absent from the comparison.

`tests` is a **floor**: running fewer means a suite stopped being
selected. `max-skipped` is a **ceiling**: it is 0 across the board, and any
non-zero value is a defect, not a baseline to grow into.

A skipped test is the other silent green. `@Disabled` on a class, or a
`@EnabledIf`/`assumeTrue` guard that starts failing, removes real coverage while
the run still reports the same test count — the count floor cannot see it,
because JUnit counts a skipped testcase in `tests=` exactly like a passing one.
That is how `TaskOutgoingLinksTest` sat `@Disabled` with 15 tests for a month
(ADR `2026-09-25-test-jvm-heap-default`) behind a fully green task.

## No report, or a report below the floor

Two facts, two verdicts, two exit codes, because they are two investigations:

- **no report** — the source set produced no JUnit XML at all (no results
  directory, or a directory that holds no report). Nothing ran, so no floor was
  compared. Exit `EXIT_NO_RUN` (3), the code that means "fails on a clean tree"
  (ADR `2026-10-16-readers-first-and-nothing-ran`).
- **a report below the floor** — a report exists and it ran fewer tests than the
  floor records. The run happened; its report is the evidence, and it is short.
  Exit `1`, the regression code.

The boundary is the report, not the count. A report that exists and reports
*zero* tests is the second case, not the first: the run happened, wrote a
report, and that report is below the floor. Reading it as "nothing ran" sent
the reader to re-run the tests instead of investigating the suite, and it
exited with the code that means the opposite of what happened.

## Usage

    scripts/check-test-runs.py                    # compare against the baseline
    scripts/check-test-runs.py --quiet            # failures only
    scripts/check-test-runs.py --update-baseline  # after adding tests
    scripts/check-test-runs.py --since 1770000000    # strict: results must be from this run
    scripts/check-test-runs.py --max-age 21600       # tolerant: results no older than 6h

Regenerate the baseline whenever tests are *added* (counts go up, which is
fine). Investigate before regenerating whenever they go *down* — a drop means a
class stopped being selected, which is the defect.
"""
from __future__ import annotations

import pathlib
import re
import sys
import time

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)
# The architecture suite's declaration lives next to this script, and the
# reader of it is the one implementation of "what the arch suite is".
_SCRIPTS_DIR = str(pathlib.Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import arch_suite  # noqa: PLC0415 — scripts are not a package
from sgate.commands.base import run  # noqa: PLC0415 — scripts are not a package
from traceability.junit_xml import JUNIT_READ_ERRORS, parse_junit_file_raw  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
BASELINE = ROOT / "config" / "docs" / "test-runs-baseline.txt"

#: source set label -> JUnit XML directory, relative to the repo root.
SOURCE_SETS = {
    "shared:jvmTest": "shared/build/test-results/jvmTest",
    "shared:archTest": arch_suite.report_dir(),
    "shared:testAndroidHostTest": "shared/build/test-results/testAndroidHostTest",
    "core-domain:jvmTest": "core-domain/build/test-results/jvmTest",
    "desktopApp:test": "desktopApp/build/test-results/test",
    "mcp-server:test": "mcp-server/build/test-results/test",
    # The Android module's JVM unit tests. AGP writes the report of the
    # `testDebugUnitTest` variant — the task CI names is the `:androidApp:test`
    # lifecycle, and the variant task is the one that produces the XML.
    "androidApp:test": "androidApp/build/test-results/testDebugUnitTest",
}

SUITE_RE = re.compile(r'tests="(\d+)"')

# Reverse index: Gradle task path -> SOURCE_SETS label (built from SOURCE_SETS below).
_TASK_PATH_TO_LABEL: dict[str, str] = {
    ":shared:jvmTest": "shared:jvmTest",
    ":shared:archTest": "shared:archTest",
    ":shared:testAndroidHostTest": "shared:testAndroidHostTest",
    ":core-domain:jvmTest": "core-domain:jvmTest",
    ":desktopApp:test": "desktopApp:test",
    ":mcp-server:test": "mcp-server:test",
    ":androidApp:test": "androidApp:test",
    ":androidApp:testDebugUnitTest": "androidApp:test",
}

#: Pattern matching a Gradle task outcome line in the build log.
#: "> Task :shared:jvmTest UP-TO-DATE"
#: "> Task :desktopApp:test FROM-CACHE"
TASK_OUTCOME_RE = re.compile(r"^> Task (?P<path>:[\w:.-]+)\s+(?P<outcome>UP-TO-DATE|FROM-CACHE)\s*$")
# Positive shape of a test execution task name. The explicit alternatives are
# the JVM/KMP/AGP tasks this gate has floors for; the last alternative is the
# fallback for custom Test tasks (`integrationTest`, `uiTests`, ...). Whether a
# name that ends in Test/Tests actually RUNS tests is a separate question — see
# is_test_execution_task_name(): the suffix alone also matches AGP pre-compile
# tasks whose unit-test component is named `...UnitTest`.
TEST_TASK_NAME_RE = re.compile(
    r"(?:test|jvmTest|archTest|testAndroidHostTest|test\w+UnitTest"
    r"|\w+(?:Test|Tests))"
)

# Build-action verbs that mark a task as compilation/code generation rather
# than test execution, as whole lowercased camelCase segments. The fallback has
# always excluded compile*/generate* tasks; matching whole segments rather than
# a start-anchored prefix also catches AGP's `javaPreCompile<Variant>` naming,
# where the verb sits behind the `javaPre` prefix and the task still ends in the
# variant's `UnitTest`. Whole-segment (not substring) matching keeps a suite FOR
# a compiler, e.g. `compilerTest`, classified as a test task.
NON_TEST_TASK_VERBS = frozenset({"compile", "generate"})

_CAMEL_SEGMENT_RE = re.compile(r"[A-Z]+(?=[A-Z][a-z])|[A-Z]?[a-z]+|[A-Z]+|[0-9]+")


def is_test_execution_task_name(task: str) -> bool:
    """Whether an unknown FROM-CACHE task path names a test executor.

    The log carries only the task path and its outcome, never the Gradle task
    type, so the type is inferred from the name. A name ending in Test/Tests is
    the positive signal; a compile/codegen verb as a complete camelCase segment
    is the negative one.

    The negative check is position-independent on purpose. A start-anchored
    `compile*`/`generate*` lookahead missed `javaPreCompileDebugUnitTest`: AGP
    names the unit-test pre-compile task `javaPreCompile` + the `DebugUnitTest`
    component, so the compile verb is mid-name while the whole name still ends
    in `Test`. That task is cacheable and legitimately restored FROM-CACHE;
    flagging it as restored test evidence failed the whole JVM job on a benign
    compilation cache hit (CI run 50807673341).
    """
    if not TEST_TASK_NAME_RE.fullmatch(task):
        return False
    segments = (segment.lower() for segment in _CAMEL_SEGMENT_RE.findall(task))
    return not any(segment in NON_TEST_TASK_VERBS for segment in segments)


def parse_gradle_log_outcomes(log_path: pathlib.Path) -> dict[str, set[str]]:
    """Distinguish local up-to-date results from restored Build Cache results."""
    outcomes: dict[str, set[str]] = {"UP-TO-DATE": set(), "FROM-CACHE": set()}
    text = log_path.read_text(encoding="utf-8", errors="replace")
    for line in text.splitlines():
        m = TASK_OUTCOME_RE.match(line)
        if m:
            path, outcome = m.group("path", "outcome")
            label = _TASK_PATH_TO_LABEL.get(path)
            if label:
                outcomes[outcome].add(label)
            elif outcome == "FROM-CACHE":
                # The root Test convention writes a manifest for every task,
                # including custom task names beyond the historical count floors.
                *project, task = path.removeprefix(":").split(":")
                if any(part in ("", ".", "..") for part in [*project, task]):
                    continue
                reports = ROOT.joinpath(*project, "build", "test-results", task)
                # The manifest is authoritative: the root Test convention writes
                # one only for Test tasks. The name heuristic is the fallback for
                # a cached Test task outside that convention (no manifest), and it
                # must not flag a restored compile/codegen task such as AGP's
                # `javaPreCompileDebugUnitTest`.
                if (is_test_execution_task_name(task)
                        or (reports / "run-manifest.properties").is_file()):
                    outcomes[outcome].add(path.removeprefix(":"))
    return outcomes


#: Gradle writes suite names in two shapes and this gate has to read both:
#:
#:   shared      `RecurrenceRuleMapperTest[jvm]`      — simple name, target suffix
#:   desktopApp  `com.singularity.todo.core.ui.menu.MenuBarTest`
#:   mcp-server  `com.singularity.todo.mcp.schema.AppToolSchemaTest`
#:
#: Not a cosmetic difference: comparing a source class name against a
#: fully-qualified report name reports every class as missing, and a check that
#: always fails is a check nobody runs. The target suffix is stripped first,
#: then everything up to the last dot, so both shapes reduce to the simple name.
#: A JUnit `@Nested` suite (`OuterTest$NestedTest`) therefore stays distinct from
#: its outer class rather than colliding with it.
TARGET_SUFFIX_RE = re.compile(r"\[[^\]]+\]$")

#: `--update-baseline` rewrites only what is between these two lines, so the
#: hand-written notes in the file survive a regeneration. Same convention as
#: `Maestro/TAGS.md`.
GENERATED_BEGIN = "# GENERATED:BEGIN — rewritten by --update-baseline; do not hand-edit"
GENERATED_END = "# GENERATED:END"


def prose_outside_block(text: str) -> list[str]:
    """The lines of a baseline file that `--update-baseline` must not touch.

    Everything before GENERATED_BEGIN and after GENERATED_END. On a file with no
    markers yet — the state this shipped in — the whole file counts as prose and is
    returned untouched, so the first run after the markers are introduced cannot lose
    anything either. The caller appends a fresh generated block below it.

    Interior blank lines are kept and only the leading and trailing ones are dropped,
    so regenerating an already-correct file is a no-op down to the byte. A tool that
    reorders or reflows a committed file on every run trains people to distrust its
    diff, which is the thing that makes a real change get missed.
    """
    lines = text.split("\n")
    try:
        start = next(i for i, line in enumerate(lines) if line.startswith(GENERATED_BEGIN[:16]))
    except StopIteration:
        return _trim_blank_edges(lines)
    try:
        end = next(i for i, line in enumerate(lines) if line.startswith(GENERATED_END))
    except StopIteration:
        end = len(lines)
    return _trim_blank_edges(lines[:start]) + _trim_blank_edges(lines[end + 1:])


def _trim_blank_edges(lines: list[str]) -> list[str]:
    start = 0
    while start < len(lines) and not lines[start].strip():
        start += 1
    end = len(lines)
    while end > start and not lines[end - 1].strip():
        end -= 1
    return lines[start:end]

#: source set label -> source roots whose *fast* classes it must have executed.
#:
#: Only the Gradle module roots are listed. `TEST_ROOTS` in `infra/kiwi/sync.py`
#: also covers androidHostTest, androidTest and detekt-rules, which are not this
#: gate's source sets — see `androidApp` and `detekt-rules` in SOURCE_SETS.
#:
#: The choice of *fast* is what makes this check true for both callers without a
#: second mode. CI always passes an explicit tag list, so "did a declared `fast`
#: class run" is the question there, and `TestTagCoverageTest` holds the untagged
#: population at zero. A `local` run additionally covers untagged classes, which
#: is why it is a superset of `fast` rather than equal to it; requiring `slow`
#: would fail every local run, since the absent-`-Ptest.tags` default is
#: `excludeTags("slow")`.
EXPECTED_CLASS_SOURCES = {
    "shared:jvmTest": (
        "shared/src/commonTest/kotlin",
        "shared/src/jvmTest/kotlin",
    ),
    "shared:archTest": (
        "shared/src/jvmTest/kotlin",
    ),
    "core-domain:jvmTest": ("core-domain/src/commonTest/kotlin",),
    "desktopApp:test": ("desktopApp/src/jvmTest/kotlin",),
    "androidApp:test": ("androidApp/src/test/kotlin",),
    "mcp-server:test": ("mcp-server/src/test/kotlin",),
}

#: The path fragments whose classes do NOT belong to a label.
#:
#: The architecture gates have a task of their own (`archTest`), so the classes
#: under the architecture package are expected to run THERE and not in
#: `jvmTest`. Without this, the `jvmTest` floor asks for classes that its own
#: results directory does not have — the floor would report every architecture
#: gate as "did not run", for the sake of a run in which they did.
#:
#: The fragment is the one the DECLARATION holds
#: (`config/docs/arch-suite.properties`), not a copy of it: the build filters
#: its test tasks by the same package, and a copy here is a copy that can
#: drift.
EXCLUDED_PATHS: dict[str, tuple[str, ...]] = {
    "shared:jvmTest": (arch_suite.path_fragment(),),
}

#: The path fragments a label keeps, when it does not keep all of them.
#:
#: `archTest` runs the architecture gates and nothing else, so the label names
#: the package it keeps — the same split the build makes, in the same place,
#: from the same declaration.
INCLUDED_PATHS: dict[str, tuple[str, ...]] = {
    "shared:archTest": (arch_suite.path_fragment(),),
}


class ScannerUnavailable(RuntimeError):
    """The repository scanner could not be loaded, so the by-results check cannot run.

    A dedicated type so the caller can fail loudly instead of skipping. Returning
    None here and treating it as "nothing to check" is the vacuous green this
    gate exists to prevent: measured by appending a failing import to the
    scanner, the gate reported "Test run floors met" and exit 0 while the
    by-results half was not running at all.
    """


def _load_sync():
    """The repository scanner, from `scripts/scanning.py`.

    Reusing the one implementation that already answers "is this class runnable"
    is the point. This gate previously asked the same question a third time, and
    the three answers had already drifted apart twice.

    Raises [ScannerUnavailable] rather than returning None. The caller has results
    to check, so "could not check" must be a failure, not an absence.
    """
    # `scripts/`, not ROOT: ROOT is monkeypatched by the tests that prove this
    # raises, and sys.path[0] is `scripts/tests` when this file is loaded by path.
    scripts_dir = str(pathlib.Path(__file__).resolve().parent)
    added = scripts_dir not in sys.path
    if added:
        sys.path.insert(0, scripts_dir)
    try:
        import scanning
    except ImportError as exc:
        raise ScannerUnavailable(f"scanning.py could not be imported: {exc!r}") from exc
    finally:
        if added:
            sys.path.remove(scripts_dir)
    return scanning


def population_tags(population: str) -> tuple[str, ...]:
    """The tags the named population selects.

    Read from `config/test-populations.properties` through the one reader that
    already exists — `workflow_gradle` — so this gate, the build and the
    workflow all resolve a population name the same way. A second reader of
    the same file is a second answer waiting to drift.
    """
    scripts_dir = str(pathlib.Path(__file__).resolve().parent / "src")
    added = scripts_dir not in sys.path
    if added:
        sys.path.insert(0, scripts_dir)
    try:
        import workflow_gradle
    except ImportError as exc:  # pragma: no cover — the package is in the repo
        raise RuntimeError(f"workflow_gradle could not be imported: {exc!r}") from exc
    finally:
        if added:
            sys.path.remove(scripts_dir)
    return workflow_gradle.population_tags(population)


def expected_classes_with_tag(label: str, tag: str):
    """Class names the source declares that carry `@Tag(tag)`, or None if out of scope.

    None means *this gate has no opinion about that source set* — there are no
    roots configured for it. It never means "could not check": an unavailable
    scanner raises [ScannerUnavailable] instead, because a check that quietly
    does not run is indistinguishable from a check that passed.
    """
    roots = EXPECTED_CLASS_SOURCES.get(label)
    if not roots:
        return None
    excluded = EXCLUDED_PATHS.get(label, ())
    included = INCLUDED_PATHS.get(label)
    sync = _load_sync()
    names = set()
    for rel in roots:
        root = ROOT / rel
        if not root.is_dir():
            continue
        for kt in root.rglob("*Test.kt"):
            if any(fragment in kt.as_posix() for fragment in excluded):
                continue
            if included is not None and not any(
                fragment in kt.as_posix() for fragment in included
            ):
                continue
            source = kt.read_text(encoding="utf-8", errors="replace")
            for name in sync.test_classes_in(source):
                if sync.read_tag(source, name) == tag:
                    names.add(name)
    return names


def expected_fast_classes(label: str):
    """Class names the source declares that are `@Tag("fast")`, or None if out of scope.

    None means *this gate has no opinion about that source set* — there are no
    roots configured for it. It never means "could not check": an unavailable
    scanner raises [ScannerUnavailable] instead, because a check that quietly
    does not run is indistinguishable from a check that passed.
    """
    return expected_classes_with_tag(label, "fast")


def expected_slow_classes(label: str):
    """Class names the source declares that are `@Tag("slow")`, or None if out of scope.

    The mirror of [expected_fast_classes], and the other half of the same
    guarantee: a run that measured the slow population must have executed
    every declared slow class. The count floor cannot say that — it is
    one-sided, so a run that executed fewer slow classes than the last one is
    still "above the floor" (REQ-19).
    """
    return expected_classes_with_tag(label, "slow")


def population_includes_slow(label: str, executed: set[str], slow_expected: set[str]) -> bool:
    """Did this run measure a population that includes `@Tag("slow")` classes?

    Two signals, in order of authority:

    1. The run manifest's `population=` — the build wrote down which named
       population it selected, so this is a fact rather than an inference. The
       name is resolved through `config/test-populations.properties`, the same
       file the build reads, so the gate and the build cannot disagree about
       what "full" selects. A manifest written before the population existed
       carries `tags=` instead, and that is the second spelling of the same
       signal.
    2. The executed set itself — a declared slow class that produced a report
       can only have run if the population included slow.

    Signal 2 alone cannot catch the worst case: a filter that selects NO slow
    class at all is indistinguishable from a deliberate fast-only run. That is
    why signal 1 exists, and why the manifest writes the selector down.
    """
    manifest = read_run_manifest(ROOT / SOURCE_SETS[label])
    if manifest:
        population = manifest.get("population", "")
        if population:
            return "slow" in population_tags(population)
        tags = manifest.get("tags", "")
        if tags:
            return "slow" in {part.strip() for part in tags.split(",")}
    return bool(executed & slow_expected)


def executed_classes(detail_dir: pathlib.Path) -> set[str]:
    """Every class that produced a JUnit suite in *detail_dir*."""
    executed = set()
    if not detail_dir.is_dir():
        return executed
    for xml in detail_dir.glob("**/*.xml"):
        try:
            root = parse_junit_file_raw(xml)
        except JUNIT_READ_ERRORS:
            continue
        if root.tag != "testsuite":
            continue
        name = root.get("name")
        if name:
            executed.add(TARGET_SUFFIX_RE.sub("", name).rsplit(".", 1)[-1])
    return executed


def missing_classes(expected: set[str], executed: set[str]) -> list[str]:
    """Declared-but-not-executed class names, sorted.

    Kept as a free function so the rule can be tested without a Gradle run, a
    temp tree, or the real scanner — the three things that make every other
    assertion in this file slow enough that nobody adds any.
    """
    return sorted(expected - executed)


def read_run_manifest(detail_dir: pathlib.Path):
    """The manifest the root build script writes beside the XML, or None.

    Absent is normal and means "before this existed", not "filtered": a tree whose test
    task predates the manifest must not be reported as a filtered run. So this returns None
    and every caller treats missing as unknown rather than as a verdict.
    """
    path = detail_dir / "run-manifest.properties"
    if not path.is_file():
        return None
    fields = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        fields[key.strip()] = value.strip()
    return fields


def newest_report(detail_dir: pathlib.Path):
    """Freshness of the JUnit output, bounded by the recorded execution time.

    Restoring or copying reports can refresh their filesystem timestamps. The
    manifest's finish time is written by the Test task only when it executes.
    Older reports without a finish time retain the XML timestamp fallback.
    """
    if not detail_dir.is_dir():
        return None
    stamps = [xml.stat().st_mtime for xml in detail_dir.glob("**/*.xml")]
    if not stamps:
        return None
    newest = max(stamps)
    manifest = read_run_manifest(detail_dir)
    if manifest and "finishedAt" in manifest:
        try:
            finished = int(manifest["finishedAt"]) / 1000
        except ValueError:
            return 0.0  # A malformed finish time cannot prove recent execution.
        return min(newest, finished)
    return newest


def count(detail_dir: pathlib.Path, since: float | None = None, max_age: float | None = None):
    """(classes, tests, skipped) from the JUnit XML in *detail_dir*, or None if absent.

    A source set whose newest report fails the freshness check also returns None: its
    results are from a run that did not happen in this window, and a floor satisfied by
    yesterday's XML is not evidence about today.
    """
    if not detail_dir.is_dir():
        return None
    if since is not None or max_age is not None:
        newest = newest_report(detail_dir)
        if newest is None:
            return None
        if since is not None and newest < since:
            return None
        if max_age is not None and newest < time.time() - max_age:
            return None
    classes = tests = skipped = 0
    for xml in detail_dir.glob("**/*.xml"):
        try:
            root = parse_junit_file_raw(xml)
        except JUNIT_READ_ERRORS:
            continue
        if root.tag != "testsuite":
            continue
        classes += 1
        # Prefer the parsed attribute; fall back to the raw-text scan for reports
        # written by a tool that omits the attribute on the root element.
        total = root.get("tests")
        if total is None:
            match = SUITE_RE.search(xml.read_text(encoding="utf-8", errors="replace")[:2000])
            total = match.group(1) if match else 0
        tests += int(total)
        skipped += int(root.get("skipped", 0) or 0)
    return classes, tests, skipped


def load_baseline(path: pathlib.Path):
    """label -> (tests, max_skipped).

    Two data columns, and the class count is not one of them. It was, until the
    by-results check made it redundant: that check already fails when any declared
    class produced no report, which is the same defect the class floor was there
    to catch, and it catches it by name rather than by subtraction. A class count
    moved with the test count in every remaining case — delete a class, empty a
    class, merge two into one — so `tests` fires wherever `classes` would have, and
    `classes` never fires on its own.

    A 3-column line is still read, and its first number is treated as the test
    count, so an older file degrades to a wrong-but-parsed value rather than to a
    crash mid-run.
    """
    entries = {}
    if not path.exists():
        return entries
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) >= 4:
            # Legacy form: <source-set> <classes> <tests> <max-skipped>. The class
            # column is not read, because it is no longer a floor; the last two
            # numbers are the ones that still mean something.
            entries[parts[0]] = (int(parts[2]), int(parts[3]))
        elif len(parts) == 3:
            entries[parts[0]] = (int(parts[1]), int(parts[2]))
        elif len(parts) == 2:
            entries[parts[0]] = (int(parts[1]), 0)
    return entries


#: Distinct from 1 ("a suite stopped running") so a caller — CI, or a person at a
#: terminal — can tell the two apart without parsing prose. Both are failures; only
#: one of them is about the suite.
#:
#: Measured 2026-10-16 (#683). Locally, with no run on disk at all, this gate
#: reported "Test runs below the recorded floor — a suite stopped running" and then
#: listed all 326 declared `@Tag("fast")` classes as having produced no report. Both
#: sentences were true and neither was the fact: the suite had not stopped running,
#: it had never started, and the 326 classes were missing because there was no run to
#: be missing from. The volume of the wrong-but-true output is what makes a message
#: read as catastrophe, so the verdict is now its own.
EXIT_NO_RUN = 3


@click.command()
@click.option("--quiet", is_flag=True, help="print failures only")
@click.option(
    "--since",
    type=float,
    default=None,
    metavar="EPOCH",
    help="strict freshness: fail a source set whose newest JUnit report predates "
         "this epoch-seconds stamp",
)
@click.option(
    "--max-age",
    type=float,
    default=None,
    metavar="SECONDS",
    help="tolerant freshness: fail a source set whose newest report is older than "
         "this many seconds. Use this rather than --since wherever a Gradle test "
         "task may be UP-TO-DATE and therefore not rewrite its results",
)
@click.option("--update-baseline", is_flag=True, help="rewrite the baseline")
@click.option(
    "--allow-drop",
    is_flag=True,
    help="permit --update-baseline to record a LOWER count than the current "
         "floor. Off by default: a drop means tests stopped being selected, "
         "which is a defect to investigate, not a floor to regenerate.",
)
@click.option(
    "--require",
    default="",
    help="comma-separated source sets that MUST have produced results in this job "
         "(e.g. shared:jvmTest,desktopApp:test); others are skipped when absent",
)
@click.option(
    "--gradle-log",
    type=click.Path(path_type=pathlib.Path),
    default=None,
    metavar="PATH",
    help="path to the Gradle build log. When a source set's test task appears here "
         "with UP-TO-DATE, its local reports may be retained within the requested "
         "freshness window. FROM-CACHE is "
         "rejected because restored reports are not fresh execution evidence.",
)
@click.pass_context
def cli(
    ctx: click.Context,
    quiet: bool,
    since: float | None,
    max_age: float | None,
    update_baseline: bool,
    allow_drop: bool,
    require: str,
    gradle_log: pathlib.Path | None,
) -> None:
    if since is not None and max_age is not None:
        click.echo("--since and --max-age are mutually exclusive", err=True)
        raise ctx.exit(2)

    required = {r.strip() for r in require.split(",") if r.strip()}

    # A local UP-TO-DATE result may retain its report. A cross-home restore
    # cannot satisfy an execution floor, even if its files look recent.
    if gradle_log:
        try:
            outcomes = parse_gradle_log_outcomes(gradle_log)
        except OSError as error:
            click.echo(f"cannot read Gradle log: {error}", err=True)
            raise ctx.exit(2)
        restored = outcomes["FROM-CACHE"]
        if restored:
            click.echo(
                f"FROM-CACHE test reports cannot prove execution: {', '.join(sorted(restored))}",
                err=True,
            )
            raise ctx.exit(1)
        up_to_date = outcomes["UP-TO-DATE"]
        if up_to_date:
            print(f"  note: UP-TO-DATE in log: {', '.join(sorted(up_to_date))} — retained reports must meet the freshness window")

    observed = {}
    stale = []
    for label, rel in SOURCE_SETS.items():
        detail_dir = ROOT / rel
        newest = newest_report(detail_dir)
        if newest is not None:
            if since is not None and newest < since:
                stale.append(label)
            elif max_age is not None and newest < time.time() - max_age:
                stale.append(label)
        found = count(detail_dir, since=since, max_age=max_age)
        if found:
            observed[label] = found

    if update_baseline:
        # Only the block between the markers is generated. Everything outside it is
        # hand-written and is preserved verbatim.
        #
        # This is not a precaution. The first version of this function rewrote the
        # whole file from a header literal, and the header literal did not contain
        # the notes that had been added to the file afterwards — so regenerating
        # the floor silently deleted the record of the 1003/998 incident, which
        # was the most valuable thing in the file. A generated region inside a
        # hand-maintained file is the only structure that can hold both.
        #
        # The same convention already exists in this repository:
        # `Maestro/TAGS.md` bounds its generated tables with GENERATED:BEND/END
        # markers and a test verifies them.
        header = [
            "# Format: <source-set> <tests> <max-skipped>",
            "#",
            "# No class column. It became redundant once the by-results check existed: that",
            "# check already fails when a declared class produced no report, which is what",
            "# the class floor was for, and it fails by name rather than by subtraction.",
            "# Every other way a class count moves — a class deleted, a class emptied, two",
            "# classes merged — moves the test count too, so this column fires wherever the",
            "# class column would have, and the class column never fired on its own.",
            "#",
            "# Record the SMALLEST count any legitimate run produces. The default local",
            "# run (no -Ptest.tags) excludes @Tag(\"slow\") and therefore runs every",
            "# @Tag(\"fast\") class PLUS any untagged one — which is why it, and not the",
            "# nightly, is the run to record. CI names a population rather than a tag",
            "# list: `fast` on a pull request, which selects tagged classes only, and",
            "# `full` on the nightly, which selects the slow ones too.",
            "# Neither is a superset of the local run: both are a different selection,",
            "# narrower whenever a class is untagged. TestTagCoverageTest is what keeps",
            "# that population at zero. Recording the nightly numbers here instead",
            "# would make every plain local run look like a regression.",
            "#",
            "# A DROP means a test class stopped being selected — an untagged class, a",
            "# JUnit 4 class on the Vintage engine, or a narrowed filter. Investigate; do",
            "# not regenerate. A RISE just means tests were added — but see the warning",
            "# --update-baseline prints on a rise, because a rise measured with a wider",
            "# selection (`-Ptest.tags=fast,slow`) is not a floor at all.",
            "#",
            "# max-skipped is a CEILING, not a floor, and it is 0. A skipped test is a",
            "# silent green: JUnit counts it in tests= exactly like a passing one, so a",
            "# @Disabled class or a failing assumption guard removes real coverage with no",
            "# other symptom. Do not raise it to make this gate pass — re-enable the test.",
            "#",
            "# Only source sets that were actually measured are rewritten. A line for a",
            "# source set that did not run is carried over untouched — see the",
            "# --update-baseline section of this file for why deleting it is a defect.",
            "#",
            "# Regenerate with: python3 scripts/check-test-runs.py --update-baseline",
            "# (only the GENERATED block below is rewritten; the notes above it are not)",
        ]
        previous = load_baseline(BASELINE)

        # A drop is a defect until shown otherwise, and the baseline file says so in
        # its own header: "A DROP means a test class stopped being selected ...
        # investigate; do not regenerate." The tool did not enforce its own rule.
        #
        # Found by being bitten, on 2026-10-05: a filtered `./gradlew :shared:jvmTest
        # --tests <one class>` leaves one class of XML on disk, and `--update-baseline`
        # read it as a measurement and wrote a floor of **1 test** for a source set that
        # runs 1785. Nothing warned. This is the same incident as the 1003 that the
        # header documents, reached the same way — a results directory read as if it
        # were a full run — and it means the tool will happily record a number no
        # legitimate run produces.
        #
        # So a drop is refused by default and `--allow-drop` is the way to say you
        # meant it. Refusing costs one flag; not refusing costs a floor that can no
        # longer fail, because it is already at 1.
        drops = [
            (label, previous[label][0], observed[label][1])
            for label in sorted(observed)
            if label in previous and observed[label][1] < previous[label][0]
        ]
        if drops and not allow_drop:
            print(
                "refusing to rewrite the floor: these counts DROPPED, and a drop "
                "means tests stopped being selected rather than that the floor is "
                "wrong:",
                file=sys.stderr,
            )
            for label, before, after in drops:
                print(
                    f"  {label}: {before} -> {after} tests "
                    f"(-{before - after})",
                    file=sys.stderr,
                )
            print(
                "\nMost often this is a filtered or partial run: `--tests <pattern>` "
                "leaves only the matching\nsuites in the results directory, and "
                "`--update-baseline` reads that as a full run.\nRe-run the whole "
                "source set, or pass --allow-drop if you\nreally did delete tests.",
                file=sys.stderr,
            )
            raise ctx.exit(1)

        block = [GENERATED_BEGIN]
        for label in sorted(observed):
            _, tests, skipped = observed[label]
            block.append(f"{label} {tests} {skipped}")
        for label in sorted(previous):
            if label in observed:
                continue
            tests, max_skipped = previous[label]
            block.append(f"{label} {tests} {max_skipped}")
        block.append(GENERATED_END)

        if BASELINE.exists():
            # The existing file already carries its own header. The `header` literal
            # above is only for creating a file from scratch — appending it here is
            # how a second, contradictory copy of the same instructions ends up in
            # the file, which is worse than the duplication it was meant to avoid.
            existing = BASELINE.read_text(encoding="utf-8")
            content = prose_outside_block(existing) + block
        else:
            content = header + ["#"] + block
        BASELINE.parent.mkdir(parents=True, exist_ok=True)
        BASELINE.write_text("\n".join(content) + "\n", encoding="utf-8")
        print(f"baseline written: {BASELINE.relative_to(ROOT)} ({len(observed)} measured)")
        for label in sorted(observed):
            classes, tests, skipped = observed[label]
            print(f"  {label}: {classes} classes, {tests} tests, {skipped} skipped")
        carried = sorted(set(previous) - set(observed))
        if carried:
            print(
                f"  carried over unchanged (not run here): {', '.join(carried)}",
            )
        rises = [
            (label, previous[label], observed[label])
            for label in sorted(observed)
            if label in previous and observed[label][1] > previous[label][0]
        ]
        if rises:
            # A rise is only trustworthy as a floor when it came from the
            # floor-producing configuration — the default run, which excludes
            # @Tag("slow"). Recording a `-Ptest.tags=fast,slow` number here is
            # how this file once held 1003 when the sources contained 998: a
            # floor above the number of tests that exist cannot be satisfied by
            # any real run, and it failed a CI job on its first use.
            print(
                "\nWARNING: these counts ROSE. Confirm the run that produced them was the\n"
                "floor-producing one (no -Ptest.tags, which excludes @Tag(\"slow\")),\n"
                "not a wider selection such as `-Ptest.tags=fast,slow`. A floor recorded\n"
                "from a wider run makes every plain local run look like a regression:",
                file=sys.stderr,
            )
            for label, before, after in rises:
                print(
                    f"  {label}: {before[0]} -> {after[1]} tests",
                    file=sys.stderr,
                )
        raise ctx.exit(0)

    baseline = load_baseline(BASELINE)
    if not baseline:
        print(f"no baseline at {BASELINE.relative_to(ROOT)} — run --update-baseline", file=sys.stderr)
        raise ctx.exit(1)

    regressions = []
    nothing_ran: list[str] = []
    # Labels whose absence is already reported as "nothing ran". The by-results
    # check below would otherwise re-report every declared class as missing for the
    # same reason, which is how one absent run produced 326 lines of "class
    # produced no JUnit report" and read as a catastrophic loss of coverage.
    empty_results: set[str] = set()
    for label, (base_tests, max_skipped) in sorted(baseline.items()):
        actual = observed.get(label)
        if actual is None:
            # A source set that produced no results at all is only a failure where this
            # job is supposed to produce them; Gradle already fails a job whose own test
            # step failed, so silence elsewhere means "not this job's source set".
            if label in required:
                if label in stale:
                    freshness_option = "--since" if since is not None else "--max-age"
                    regressions.append(
                        f"{label}: results on disk are older than {freshness_option} — they are "
                        f"from an earlier run, not this one"
                    )
                else:
                    nothing_ran.append(
                        f"{label}: no JUnit report on disk — the source set produced "
                        f"no report"
                    )
                    empty_results.add(label)
            continue
        classes, tests, skipped = actual
        if label in required and tests == 0 and classes == 0:
            # No report at all is the same fact as a missing one: the task
            # produced nothing. Counting it as "0 tests against a floor of 2785"
            # describes a loss of 2785 tests, which is the opposite of true.
            #
            # The `classes == 0` half is load-bearing. A report that exists and
            # reports zero tests is a different fact: the run HAPPENED and wrote
            # a report, and that report is below the floor — which is a
            # regression to investigate, not an absence to re-run. Reporting it
            # as "nothing ran" sent the reader to the wrong investigation, and
            # it exited with the code that means "nothing ran" (REQ-18).
            nothing_ran.append(
                f"{label}: the results directory holds no JUnit report — the source "
                f"set produced no report"
            )
            empty_results.add(label)
            continue
        if tests < base_tests:
            if tests == 0:
                regressions.append(
                    f"{label}: the report exists and reports 0 tests in {classes} "
                    f"classes, baseline {base_tests} tests (-{base_tests}). "
                    f"The run happened and its report is below the floor: "
                    f"investigate, do not regenerate."
                )
            else:
                regressions.append(
                    f"{label}: {tests} tests in {classes} classes, "
                    f"baseline {base_tests} tests (-{base_tests - tests}). "
                    f"A drop means tests stopped running: investigate, do not regenerate."
                )
        if skipped > max_skipped:
            regressions.append(
                f"{label}: {skipped} skipped tests, ceiling {max_skipped} "
                f"(+{skipped - max_skipped}) — a @Disabled class or a failing "
                f"assumption guard is removing coverage silently"
            )
        # For non-required sets, do not compare against the floor — the results may be
        # from a previous job's run and the floor reflects a different configuration.
        # Only staleness is meaningful for them (checked above at the `actual is None` branch).
        if label not in required:
            continue

    if not quiet:
        for label in sorted(observed):
            classes, tests, skipped = observed[label]
            print(f"{label}: {classes} classes, {tests} tests, {skipped} skipped")

    # The by-results half. A count floor answers "did fewer things run than
    # last time", which is silent when a *new* class is the one that got
    # skipped: a baseline recorded before the class existed cannot notice its
    # absence. This asks the direct question instead — for every @Tag("fast")
    # class in the sources, did a JUnit suite by that name land in the XML?
    #
    # It is a fact about the run, not a judgement about the source, which is why
    # a form of JUnit annotation this file has never heard of is caught here even
    # if both text predicates miss it.
    for label in sorted(observed):
        if label not in EXPECTED_CLASS_SOURCES or label in empty_results:
            continue
        try:
            expected = expected_fast_classes(label)
        except ScannerUnavailable as exc:
            # Loudly, because the alternative — skipping the source set — is a
            # green light wired to nothing. That is the exact failure this gate
            # was written to catch, one level down.
            regressions.append(
                f"{label}: the by-results check could not run — {exc}. A check that "
                f"does not execute is not a passing check."
            )
            continue
        if expected is None:
            continue
        detail_dir = ROOT / SOURCE_SETS[label]
        executed = executed_classes(detail_dir)
        missing = missing_classes(expected, executed)
        if missing:
            regressions.append(
                f"{label}: {len(missing)} @Tag(\"fast\") class(es) declared in the "
                f"sources produced no JUnit report: {', '.join(missing)}"
            )

        # The slow half. A run that measured the slow population must have
        # executed every declared slow class — and the count floor cannot say
        # so, because the floor is one-sided: a run that executed fewer slow
        # classes than the previous one is still above it (REQ-19). Without
        # this, a nightly that stopped selecting slow classes would report
        # green and the loss would only surface as "the suite got faster".
        try:
            slow_expected = expected_slow_classes(label)
        except ScannerUnavailable as exc:
            regressions.append(
                f"{label}: the slow-class check could not run — {exc}. A check that "
                f"does not execute is not a passing check."
            )
            continue
        if not slow_expected:
            continue
        if not population_includes_slow(label, executed, slow_expected):
            # A fast-only population: slow classes were not supposed to run.
            continue
        missing_slow = missing_classes(slow_expected, executed)
        if missing_slow:
            regressions.append(
                f"{label}: {len(missing_slow)} @Tag(\"slow\") class(es) declared in the "
                f"sources produced no JUnit report, although this run selected the "
                f"slow population: {', '.join(missing_slow)}"
            )

    if nothing_ran:
        print("\nNothing ran — this is NOT a test regression:", file=sys.stderr)
        for line in nothing_ran:
            print(f"  {line}", file=sys.stderr)
        print(
            "\nThese source sets are required here, and no JUnit report was produced\n"
            "for them. There is no count to compare against a floor, so no floor was\n"
            "compared. A report that exists and is below the floor is a different\n"
            "fact, and it is reported as the regression it is.\n"
            "Run them (./gradlew :shared:jvmTest :desktopApp:test) and re-run this gate;\n"
            "the counts it prints afterwards are the ones worth reading.",
            file=sys.stderr,
        )
        print(
            "\nExit code 3, not 1: 'nothing ran' is a different fact from 'a suite\n"
            "stopped running', and a caller that conflates them sends the next person\n"
            "to investigate a regression that does not exist.",
            file=sys.stderr,
        )

    if regressions:
        print("\nTest runs below the recorded floor — a suite stopped running:", file=sys.stderr)
        for line in regressions:
            print(f"  {line}", file=sys.stderr)

        partial = [
            (label, read_run_manifest(ROOT / SOURCE_SETS[label]))
            for label in sorted(observed)
            if label in SOURCE_SETS
        ]
        partial = [(label, m) for label, m in partial if m and m.get("partial") == "true"]

        if partial:
            # The diagnosis, not a better answer (#222).
            #
            # Without this the gate says "a suite stopped running" about a tree where
            # nothing has: `./gw :shared:jvmTest --tests 'OneClass'` is an ordinary
            # development command, it rewrites the XML directory with one class's results,
            # and every gate that reads that directory inherits the damage. Observed twice
            # in one session, including a gate-proof run refusing to trust the
            # `test-runs` proof because the gate was "already failing on a clean tree" —
            # a true sentence that sends the next person to the wrong tree.
            #
            # So: the counts were never evidence, and the fix is to re-run, not to
            # investigate a regression that does not exist.
            print(
                "\nThese runs were FILTERED, so their counts are not evidence about the "
                "suite:",
                file=sys.stderr,
            )
            for label, manifest in partial:
                print(
                    f"  {label}: filters={manifest.get('filters', '?')} "
                    f"({manifest.get('executedClasses', '?')} classes ran)",
                    file=sys.stderr,
                )
            print(
                "Re-run without --tests before reading anything into the numbers above.\n"
                "Gradle leaves no other trace of a narrowed run, which is why "
                "shared/build.gradle.kts writes the manifest next to the XML.",
                file=sys.stderr,
            )
            raise ctx.exit(1)

        print(
            "\nUsually an untagged class, a JUnit 4 class on the Vintage engine, or a\n"
            "narrowed -Ptest.tags filter. See TestTagCoverageTest and the note in\n"
            "config/docs/test-runs-baseline.txt before regenerating.\n\n"
            "A class that is in the sources and absent from the XML was never\n"
            "selected — no count floor can see that when the class is newer than\n"
            "the baseline. Tag it (@Tag(\"fast\")) or find out why JUnit skipped it.",
            file=sys.stderr,
        )
        raise ctx.exit(1)

    if nothing_ran:
        raise ctx.exit(EXIT_NO_RUN)

    if not quiet:
        print("Test run floors met.")
    raise ctx.exit(0)


def main(argv=None) -> int:
    return run(cli.main, argv)


if __name__ == "__main__":
    raise SystemExit(main())
