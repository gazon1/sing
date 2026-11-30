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
3. **Out-of-range combinations are explicit.** If the pinned Kotlin/Gradle/AGP
   row is outside the published KMP 2.4.10 range, the matrix must say so and
   record an evidence-backed decision.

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

# The words an out-of-range matrix owes its reader. They are literals, not
# synonyms: a matrix that says something close to them is a matrix that says
# something else.
REQUIRED_EXCEPTION_PHRASES = (
    "outside the published Kotlin Multiplatform compatibility range",
    "evidence-backed exception",
    "not a claim of upstream support",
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


def _pinned_section(matrix: str) -> str:
    """The matrix' pinned-versions section — the rows that claim what is pinned."""
    parts = matrix.split("## Pinned versions", 1)
    if len(parts) == 1:
        return ""
    return parts[1].split("\n## ", 1)[0]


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

    # Published KMP compatibility range for Kotlin 2.4.0-2.4.10, as checked on
    # 2026-11-30 from the official Kotlin Multiplatform compatibility guide.
    # The gate requires the matrix to acknowledge drift when outside this range;
    # it does not fetch the web during a normal run.
    published = {
        "kotlin_min": "2.4.0",
        "kotlin_max": "2.4.10",
        "gradle_min": "7.6.3",
        "gradle_max": "9.5.0",
        "agp_min": "8.5.2",
        "agp_max": "9.1.0",
    }
    in_kotlin_line = _in_range(kotlin, published["kotlin_min"], published["kotlin_max"])
    gradle_ok = _in_range(gradle, published["gradle_min"], published["gradle_max"])
    agp_ok = _in_range(agp, published["agp_min"], published["agp_max"])

    # Every combination that is not inside the published range needs the same
    # words — a Kotlin line the guide does not publish ranges for is out of
    # range too, and the evidence-backed exception is what the matrix owes
    # then. The rule is one rule, not one per branch.
    if not (in_kotlin_line and gradle_ok and agp_ok):
        for phrase in REQUIRED_EXCEPTION_PHRASES:
            if phrase.lower() not in matrix.lower():
                problems.append(
                    "Pinned toolchain is outside the published Kotlin Multiplatform range "
                    f"(Kotlin {published['kotlin_min']}-{published['kotlin_max']}, "
                    f"Gradle {published['gradle_min']}-{published['gradle_max']}, "
                    f"AGP {published['agp_min']}-{published['agp_max']}); matrix must record an "
                    f"evidence-backed exception containing: {phrase!r}"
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
