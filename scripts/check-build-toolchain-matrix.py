#!/usr/bin/env python3
"""check-build-toolchain-matrix.py — pinned Kotlin/Gradle/AGP contract is explicit.

What went wrong
---------------
Issue #3314 found that the repository's pinned Kotlin Gradle Plugin, Gradle
wrapper, and Android Gradle Plugin were outside the Kotlin Multiplatform
compatibility range published for Kotlin 2.4.10. A successful local build does
not prove upstream support, and a compatibility table in prose rots when the
version catalog moves.

This gate keeps the pinned versions, the documented matrix, and the declared
evidence in one explicit contract. It does not claim upstream support; it
requires the repository to say, with evidence, whether the pinned combination
is inside a documented supported range or covered by an explicit exception.

The rule
--------
1. **The matrix names the pinned versions.** Kotlin, AGP, Android KMP library
   plugin, and Gradle wrapper versions must match the build sources.
2. **The matrix names official evidence.** The Kotlin Multiplatform
   compatibility guide and AGP release notes links must be present.
3. **Out-of-range combinations are explicit.** The matrix declares the
   published compatibility ranges (the guide's rows, checked on a date) in its
   own table. The pinned Kotlin version is judged against the row that covers
   it, so a Kotlin line the guide publishes is not mistaken for a line it does
   not. If the pinned Kotlin/Gradle/AGP combination falls outside that row,
   the decision must say so and record an evidence-backed decision — and it
   must name the versions it judges, so a moved build cannot be covered by a
   stale decision. A combination inside the published range must not carry the
   out-of-range claim at all.
4. **AGP's own minimum Gradle version holds.** The Kotlin range does not
   license every Gradle/AGP pair inside it: each AGP release requires a
   minimum Gradle version of its own. The matrix declares those minimums in
   the "AGP minimum Gradle versions" table, and the gate requires the pinned
   wrapper to satisfy the minimum for the pinned AGP — independently of the
   Kotlin row, and whether the combination is inside or outside it.

Usage
-----
    python3 scripts/check-build-toolchain-matrix.py [--verbose]
    python3 scripts/check-build-toolchain-matrix.py --json

Exit codes
----------
    0 — matrix matches the pinned build sources and records the contract
    1 — drift or missing evidence/decision
    2 — I/O or parse error
"""

from __future__ import annotations

import json
import pathlib
import re
import sys

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import (  # noqa: PLC0415 — scripts are not a package
    CLEAN,
    CONFIG_ERROR,
    INTERNAL_ERROR,
    VALIDATION_FAILURE,
    run,
)

ROOT = pathlib.Path(__file__).resolve().parent.parent
CATALOG = ROOT / "gradle/libs.versions.toml"
WRAPPER = ROOT / "gradle/wrapper/gradle-wrapper.properties"
MATRIX = ROOT / "docs/architecture/build-toolchain-matrix.md"

KMP_COMPAT_URL = "https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html"
AGP_RELEASE_NOTES_URL = "https://developer.android.com/build/releases/agp-9-5-0-release-notes"
AGP_GRADLE_COMPAT_URL = "https://developer.android.com/build/releases/gradle-plugin"

# The words an out-of-range matrix owes its reader. They are literals, not
# synonyms: a matrix that says something close to them is a matrix that says
# something else.
REQUIRED_EXCEPTION_PHRASES = (
    "outside the published Kotlin Multiplatform compatibility range",
    "evidence-backed exception",
    "not a claim of upstream support",
)

# The same words are false for a combination that is inside the published
# range, so their presence in the decision is itself a finding. The markers
# are deliberately short: a decision that says "outside the published range"
# in a shorter form is still the out-of-range claim.
FORBIDDEN_IN_RANGE_PHRASES = (
    "outside the published",
    "evidence-backed exception",
)


class Problem(Exception):
    pass


def _read(path: pathlib.Path) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except OSError as exc:
        raise Problem(f"cannot read {path.relative_to(ROOT)}: {exc}") from exc


def _catalog_version(text: str, key: str) -> str:
    m = re.search(rf'^{re.escape(key)}\s*=\s*"([^"]+)"', text, re.M)
    if not m:
        raise Problem(f"gradle/libs.versions.toml has no `{key}` version")
    return m.group(1)


def _wrapper_gradle(text: str) -> str:
    m = re.search(r"gradle-([0-9.]+)-bin\.zip", text)
    if not m:
        raise Problem("gradle/wrapper/gradle-wrapper.properties has no Gradle distribution version")
    return m.group(1)


def _version_tuple(value: str) -> tuple[int, ...]:
    return tuple(int(part) for part in value.split("."))


def _in_range(version: str, minimum: str, maximum: str) -> bool:
    v = _version_tuple(version)
    return _version_tuple(minimum) <= v <= _version_tuple(maximum)


def _matrix_has(matrix: str, needle: str, label: str, problems: list[str]) -> None:
    if needle not in matrix:
        problems.append(f"{label}: matrix is missing `{needle}`")


def _section(matrix: str, heading: str) -> str:
    """The body of one `## heading` section of the matrix document."""
    parts = matrix.split(heading, 1)
    if len(parts) == 1:
        return ""
    return parts[1].split("\n## ", 1)[0]


def _pinned_section(matrix: str) -> str:
    """The matrix' pinned-versions section — the rows that claim what is pinned."""
    return _section(matrix, "## Pinned versions")


def _pinned_rows(matrix: str) -> dict[str, str]:
    """The versions the pinned table declares, keyed by the component label.

    A whole-document substring search is not a version check: "Kotlin 2.4.20"
    appears in this matrix' own evidence row, so a catalog that moved to 2.4.20
    would find its own number in the document and read as declared. Only the
    pinned table says what is pinned.
    """
    rows: dict[str, str] = {}
    for line in _pinned_section(matrix).splitlines():
        line = line.strip()
        if not line.startswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 2:
            continue
        label, version = cells[0], cells[1].strip("`")
        if not label or not re.fullmatch(r"[0-9][0-9A-Za-z.\-+]*", version):
            continue
        rows[label.lower()] = version
    return rows


def _pinned_version(rows: dict[str, str], keywords: tuple[str, ...]) -> str | None:
    for label, version in rows.items():
        if all(keyword in label for keyword in keywords):
            return version
    return None


def _published_ranges(matrix: str) -> list[tuple[str, str, str, str, str, str]]:
    """The published compatibility rows the matrix declares.

    Each row is (kotlin_min, kotlin_max, gradle_min, gradle_max, agp_min,
    agp_max). The gate reads them from the document instead of hardcoding one
    Kotlin line: the guide publishes a row per Kotlin line, and a line it
    publishes is not a line it does not.
    """
    section = _section(matrix, "## Published compatibility ranges")
    rows: list[tuple[str, str, str, str, str, str]] = []
    for line in section.splitlines():
        line = line.strip()
        if not line.startswith("|"):
            continue
        cells = [cell.strip().strip("`") for cell in line.strip("|").split("|")]
        if len(cells) != 3:
            continue
        bounds: list[str] = []
        for cell in cells:
            # The guide marks some rows with a footnote `*`; the marker is not
            # part of the version.
            match = re.fullmatch(r"([0-9]+(?:\.[0-9]+)*)\s*-\s*([0-9]+(?:\.[0-9]+)*)\*?", cell)
            if not match:
                break
            bounds.extend(match.groups())
        if len(bounds) == 6:
            rows.append((bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]))
    return rows


def _covering_row(
    version: str, rows: list[tuple[str, str, str, str, str, str]]
) -> tuple[str, str, str, str, str, str] | None:
    """The published row whose Kotlin line covers `version`, if any."""
    for row in rows:
        if _in_range(version, row[0], row[1]):
            return row
    return None


def _agp_min_gradle_rows(matrix: str) -> tuple[list[tuple[str, str]], list[str]]:
    """The AGP minimum Gradle versions the matrix declares.

    Each row is (agp, minimum Gradle). The AGP column names a release line
    ("9.5"), the way the release notes name it, so a patch release of that
    line (9.5.1) is covered by the row for the line.

    A row that starts like a version but does not parse is returned as
    unreadable rather than dropped: a dropped row is a silently weaker
    enforcement, and the pinned AGP would fall back to a broader row.
    """
    section = _section(matrix, "## AGP minimum Gradle versions")
    rows: list[tuple[str, str]] = []
    unreadable: list[str] = []
    for line in section.splitlines():
        line = line.strip()
        if not line.startswith("|"):
            continue
        cells = [cell.strip().strip("`") for cell in line.strip("|").split("|")]
        if len(cells) < 2:
            continue
        agp, gradle = cells[0], cells[1]
        if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)*", agp):
            if re.match(r"[0-9]", agp):
                unreadable.append(f"| {agp} | {gradle} |")
            continue
        if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)*", gradle):
            unreadable.append(f"| {agp} | {gradle} |")
            continue
        rows.append((agp, gradle))
    return rows, unreadable


def _covering_agp_row(version: str, rows: list[tuple[str, str]]) -> tuple[str, str] | None:
    """The row whose AGP line covers `version`, if any.

    A row covers an AGP version when the version is that line or a patch of
    it: "9.5" covers "9.5" and "9.5.1", but not "9.50". The most specific row
    wins, so a table that carries both "9" and "9.5" picks "9.5".
    """
    best: tuple[str, str] | None = None
    for agp, gradle in rows:
        if version == agp or version.startswith(f"{agp}."):
            if best is None or len(agp) > len(best[0]):
                best = (agp, gradle)
    return best


def check(verbose: bool = False) -> list[str]:
    problems: list[str] = []
    catalog = _read(CATALOG)
    wrapper = _read(WRAPPER)
    matrix = _read(MATRIX)

    kotlin = _catalog_version(catalog, "kotlin")
    agp = _catalog_version(catalog, "agp")
    gradle = _wrapper_gradle(wrapper)

    kmp_plugin = re.search(
        r'androidMultiplatformLibrary\s*=\s*\{[^}]*id\s*=\s*"([^"]+)"[^}]*version\.ref\s*=\s*"([^"]+)"',
        catalog,
        re.S,
    )
    if not kmp_plugin:
        problems.append("gradle/libs.versions.toml: androidMultiplatformLibrary plugin is missing")
        kmp_id = "com.android.kotlin.multiplatform.library"
        kmp_ref = "agp"
    else:
        kmp_id, kmp_ref = kmp_plugin.group(1), kmp_plugin.group(2)
    kmp_version = _catalog_version(catalog, kmp_ref)

    if verbose:
        click.echo(f"kotlin={kotlin} agp={agp} gradle={gradle} kmp={kmp_id}:{kmp_version}")

    # The versions are checked against the pinned table below, exactly. A
    # whole-document substring search is not a version check — the matrix'
    # own evidence row names other Kotlin versions.
    _matrix_has(matrix, kmp_id, "Android KMP library plugin id", problems)

    _matrix_has(matrix, KMP_COMPAT_URL, "KMP compatibility guide link", problems)
    _matrix_has(matrix, AGP_RELEASE_NOTES_URL, "AGP release notes link", problems)
    _matrix_has(matrix, "gradle/libs.versions.toml", "version catalog source", problems)
    _matrix_has(matrix, "gradle/wrapper/gradle-wrapper.properties", "wrapper source", problems)

    # The pinned table is the claim; the catalog and the wrapper are the build.
    # They have to agree, component by component.
    rows = _pinned_rows(matrix)
    for label, keywords, built in (
        ("Kotlin Gradle Plugin", ("kotlin", "gradle plugin"), kotlin),
        ("Android KMP library plugin", ("kmp", "plugin"), kmp_version),
        ("Android Gradle Plugin", ("android", "gradle plugin"), agp),
        ("Gradle wrapper", ("wrapper",), gradle),
    ):
        declared = _pinned_version(rows, keywords)
        if declared is None:
            problems.append(f"matrix pinned table has no row for the {label}")
        elif declared != built:
            problems.append(
                f"matrix pinned table says {label} is {declared}, the build says {built}"
            )

    # The published compatibility ranges live in the matrix document, in the
    # table the guide's rows were transcribed into. The gate does not fetch the
    # web during a normal run; it checks that the document declares the ranges
    # and that the pinned combination is judged against the row covering its
    # Kotlin line.
    published_section = _section(matrix, "## Published compatibility ranges")
    published_rows = _published_ranges(matrix)
    if not published_rows:
        problems.append("matrix has no 'Published compatibility ranges' rows to judge the pinned build against")
    _matrix_has(
        published_section,
        KMP_COMPAT_URL,
        "published compatibility ranges source (guide link)",
        problems,
    )

    decision = _section(matrix, "## Contract decision")
    if not decision:
        problems.append("matrix has no '## Contract decision' section")

    # AGP has a minimum Gradle version of its own, and the Kotlin range does
    # not license every pair inside it: Kotlin 2.4.10 + AGP 9.1.0 + Gradle
    # 8.13 sits inside the published row and is still refused by AGP. The
    # matrix declares the minimums, and the gate checks the pinned wrapper
    # against the pinned AGP — inside the published range or outside it.
    agp_section = _section(matrix, "## AGP minimum Gradle versions")
    agp_rows, unreadable_agp_rows = _agp_min_gradle_rows(matrix)
    if not agp_section:
        problems.append("matrix has no 'AGP minimum Gradle versions' section")
    elif not agp_rows and not unreadable_agp_rows:
        problems.append("matrix has no 'AGP minimum Gradle versions' rows")
    else:
        for row in unreadable_agp_rows:
            problems.append(
                f"matrix row {row} in 'AGP minimum Gradle versions' is not readable; "
                "a row the gate cannot read is a row the gate cannot enforce"
            )
        if not agp_rows:
            covering_agp = None
        else:
            _matrix_has(
                agp_section,
                AGP_GRADLE_COMPAT_URL,
                "AGP minimum Gradle versions source (compatibility page link)",
                problems,
            )
            covering_agp = _covering_agp_row(agp, agp_rows)
        if covering_agp is None:
            problems.append(
                f"matrix has no AGP minimum Gradle version covering the pinned AGP {agp}"
            )
        elif _version_tuple(gradle) < _version_tuple(covering_agp[1]):
            problems.append(
                f"pinned Gradle {gradle} is below the minimum Gradle {covering_agp[1]} "
                f"that AGP {covering_agp[0]} requires"
            )

    # The decision is about the current build. If the build moves and the
    # decision keeps naming the old versions, the decision is stale — and a
    # stale decision is not a decision.
    #
    # The version has to be named as the version the decision judges —
    # "Kotlin 2.4.10", not a "2.4.10" that appears somewhere in the text.
    # The decision quotes the published range, and that quote contains other
    # version numbers: a plain substring search finds the pinned version in
    # the quote of a *different* line and calls a stale decision fresh.
    for label, version in (
        ("Kotlin", kotlin),
        ("Gradle", gradle),
        ("AGP", agp),
    ):
        if decision and not re.search(rf"{label} {re.escape(version)}(?![0-9])", decision):
            problems.append(
                f"contract decision does not name the pinned {label} version {version}; "
                "the decision is stale"
            )

    covering = _covering_row(kotlin, published_rows) if published_rows else None
    if covering is None:
        out_of_range = True
        range_text = f"no published range covers Kotlin {kotlin}"
    else:
        gradle_ok = _in_range(gradle, covering[2], covering[3])
        agp_ok = _in_range(agp, covering[4], covering[5])
        out_of_range = not (gradle_ok and agp_ok)
        range_text = (
            f"Kotlin {covering[0]}-{covering[1]}, "
            f"Gradle {covering[2]}-{covering[3]}, "
            f"AGP {covering[4]}-{covering[5]}"
        )

    # Every combination that is not inside the published range needs the same
    # words — a Kotlin line the guide does not publish ranges for is out of
    # range too, and the evidence-backed exception is what the matrix owes
    # then. The rule is one rule, not one per branch.
    if out_of_range:
        for phrase in REQUIRED_EXCEPTION_PHRASES:
            if phrase.lower() not in decision.lower():
                problems.append(
                    f"Pinned toolchain is outside the published Kotlin Multiplatform range "
                    f"({range_text}); the contract decision must record an "
                    f"evidence-backed exception containing: {phrase!r}"
                )
    else:
        for phrase in FORBIDDEN_IN_RANGE_PHRASES:
            if phrase.lower() in decision.lower():
                problems.append(
                    f"Pinned toolchain is inside the published Kotlin Multiplatform range "
                    f"({range_text}); the contract decision must not claim {phrase!r}"
                )

    return problems


@click.command(context_settings={"help_option_names": ["-h", "--help"]})
@click.option("--verbose", is_flag=True, help="Print resolved versions.")
@click.option("--json", "emit_json", is_flag=True, help="Emit the verdict as JSON.")
@click.pass_context
def cli(ctx: click.Context, verbose: bool, emit_json: bool) -> None:
    """Check the pinned build toolchain matrix."""
    try:
        problems = check(verbose=verbose)
    except Problem as exc:
        message = str(exc)
        if emit_json:
            click.echo(
                json.dumps(
                    {"passed": False, "blocking_errors": [message], "warnings": []},
                    ensure_ascii=False,
                )
            )
        else:
            click.echo(f"build-toolchain-matrix: {message}", err=True)
        raise ctx.exit(CONFIG_ERROR)

    if emit_json:
        click.echo(
            json.dumps(
                {
                    "passed": not problems,
                    "blocking_errors": problems,
                    "warnings": [],
                },
                ensure_ascii=False,
            )
        )
        raise ctx.exit(CLEAN if not problems else VALIDATION_FAILURE)

    if problems:
        click.echo("build-toolchain-matrix: FAILED", err=True)
        for problem in problems:
            click.echo(f"  - {problem}", err=True)
        raise ctx.exit(VALIDATION_FAILURE)
    click.echo("build-toolchain-matrix: ok")


def main(argv: list[str] | None = None) -> int:
    """The gate's entry point; the exit code the registry reads."""
    try:
        return run(cli.main, argv)
    except SystemExit:
        raise
    except Exception as exc:  # noqa: BLE001 — an internal error is an exit code, not a traceback
        click.echo(f"check-build-toolchain-matrix: internal error: {exc}", err=True)
        return INTERNAL_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
