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

    for label, value in {
        "Kotlin version": kotlin,
        "AGP version": agp,
        "Gradle wrapper version": gradle,
        "Android KMP library plugin id": kmp_id,
        "Android KMP library plugin version": kmp_version,
    }.items():
        _matrix_has(matrix, value, label, problems)

    _matrix_has(matrix, KMP_COMPAT_URL, "KMP compatibility guide link", problems)
    _matrix_has(matrix, AGP_RELEASE_NOTES_URL, "AGP release notes link", problems)
    _matrix_has(matrix, "gradle/libs.versions.toml", "version catalog source", problems)
    _matrix_has(matrix, "gradle/wrapper/gradle-wrapper.properties", "wrapper source", problems)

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

    if in_kotlin_line and not (gradle_ok and agp_ok):
        for phrase in ["outside the published Kotlin Multiplatform compatibility range", "evidence-backed exception"]:
            if phrase.lower() not in matrix.lower():
                problems.append(
                    "Pinned Kotlin is in the 2.4.0-2.4.10 line but Gradle/AGP are outside the "
                    f"published range ({published['gradle_min']}-{published['gradle_max']} / "
                    f"{published['agp_min']}-{published['agp_max']}); matrix must record an explicit "
                    f"evidence-backed exception containing: {phrase!r}"
                )
                break
        if "not a claim of upstream support" not in matrix.lower():
            problems.append(
                "Out-of-range toolchain matrix must say it is not a claim of upstream support"
            )

    if not in_kotlin_line:
        _matrix_has(matrix, "compatibility", "compatibility decision for non-2.4.10 Kotlin line", problems)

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
