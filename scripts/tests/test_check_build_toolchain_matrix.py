#!/usr/bin/env python3
"""Unit tests for check-build-toolchain-matrix.py."""

from __future__ import annotations

import importlib.util
import pathlib
import sys
import unittest
from unittest import mock

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "check-build-toolchain-matrix.py"
spec = importlib.util.spec_from_file_location("check_build_toolchain_matrix", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)


# The versions the repository currently pins, read from the build rather than
# copied into this file.
#
# These tests used to spell the pins out (`agp = "9.5.1"`, `gradle-9.9.1-bin.zip`,
# the pinned rows of the matrix). Every toolchain bump then left the tests
# editing a string that was no longer there: the edit became a no-op, the
# scenario stopped being the scenario it claimed to be, and the tooling's own
# tests failed on a repository whose gate was fine. A test that reads the pin
# from the build keeps saying what it says when the pin moves.
_PINNED_KOTLIN = mod._catalog_version(mod._read(mod.CATALOG), "kotlin")
_PINNED_AGP = mod._catalog_version(mod._read(mod.CATALOG), "agp")
_PINNED_GRADLE = mod._wrapper_gradle(mod._read(mod.WRAPPER))


def _agp_line(agp: str) -> str:
    """The catalog line that pins AGP to `agp`."""
    return f'agp = "{agp}"'


def _gradle_zip(gradle: str) -> str:
    """The wrapper's distribution file for `gradle`."""
    return f"gradle-{gradle}-bin.zip"


def _pinned_row(label: str, version: str) -> str:
    """The matrix row that declares `label` pinned to `version`."""
    return f"| {label} | {version} |"


def _check_with(catalog: str | None = None, wrapper: str | None = None, matrix: str | None = None) -> list[str]:
    """Run the gate against edited copies of the three sources it reads."""
    real_read = mod._read

    def fake_read(path: pathlib.Path) -> str:
        if path == mod.CATALOG and catalog is not None:
            return catalog
        if path == mod.WRAPPER and wrapper is not None:
            return wrapper
        if path == mod.MATRIX and matrix is not None:
            return matrix
        return real_read(path)

    with mock.patch.object(mod, "_read", side_effect=fake_read):
        return mod.check()


def _set_decision(matrix: str, body: str) -> str:
    """Replace the body of the matrix' contract-decision section."""
    head, sep, rest = matrix.partition("## Contract decision")
    assert sep, "the matrix has no contract-decision section"
    tail = rest.split("\n## ", 1)
    after = "\n## " + tail[1] if len(tail) > 1 else ""
    return head + "## Contract decision" + body + after


IN_RANGE_DECISION = f"""
The pinned combination is inside the published Kotlin Multiplatform range:
judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, Kotlin {_PINNED_KOTLIN}
with Gradle 9.5.0 and AGP 9.1.0 is listed by the guide.
"""


def _scenario(agp: str, gradle: str, out_of_range: bool = False) -> tuple[str, str, str]:
    """A build with the given AGP and Gradle, with the matrix edited to agree.

    The matrix is edited to agree with the build, so the only thing left for
    the gate to catch is a constraint the Kotlin row does not express.
    """
    catalog = mod._read(mod.CATALOG).replace(_agp_line(_PINNED_AGP), _agp_line(agp))
    wrapper = mod._read(mod.WRAPPER).replace(
        _gradle_zip(_PINNED_GRADLE), _gradle_zip(gradle)
    )
    matrix = (
        mod._read(mod.MATRIX)
        .replace(
            _pinned_row("Android Gradle Plugin", _PINNED_AGP),
            _pinned_row("Android Gradle Plugin", agp),
        )
        .replace(
            _pinned_row("Android KMP library plugin", _PINNED_AGP),
            _pinned_row("Android KMP library plugin", agp),
        )
        .replace(
            _pinned_row("Gradle wrapper", _PINNED_GRADLE),
            _pinned_row("Gradle wrapper", gradle),
        )
    )
    if out_of_range:
        decision = (
            "\nThe pinned combination is outside the published Kotlin Multiplatform "
            "compatibility range: judged against the published row "
            "`2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, AGP "
            f"{agp} is above the listed 9.1.0 maximum. Kotlin {_PINNED_KOTLIN} with Gradle "
            f"{gradle} and AGP {agp} is retained as an evidence-backed exception, "
            "not a claim of upstream support.\n"
        )
    else:
        decision = (
            "\nThe pinned combination is inside the published Kotlin Multiplatform range:\n"
            "judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, "
            f"Kotlin {_PINNED_KOTLIN} with Gradle {gradle} and AGP {agp} is listed by the guide.\n"
        )
    return catalog, wrapper, _set_decision(matrix, decision)


class BuildToolchainMatrixTest(unittest.TestCase):
    def test_current_repository_passes(self) -> None:
        self.assertEqual([], mod.check())

    def test_version_tuple(self) -> None:
        self.assertEqual((9, 9, 1), mod._version_tuple("9.9.1"))

    def test_in_range(self) -> None:
        self.assertTrue(mod._in_range("9.5.0", "7.6.3", "9.5.0"))
        self.assertFalse(mod._in_range("9.9.1", "7.6.3", "9.5.0"))

    # The failure paths. A gate whose only test is "the repository passes"
    # cannot tell a check from a rubber stamp.

    def test_a_moved_kotlin_version_is_detected(self) -> None:
        catalog = mod._read(mod.CATALOG).replace(
            f'kotlin = "{_PINNED_KOTLIN}"', 'kotlin = "2.4.20"'
        )
        problems = _check_with(catalog=catalog)
        self.assertTrue(
            any(
                f"Kotlin Gradle Plugin is {_PINNED_KOTLIN}, the build says 2.4.20" in p
                for p in problems
            ),
            problems,
        )

    def test_a_moved_agp_version_is_detected(self) -> None:
        catalog = mod._read(mod.CATALOG).replace(
            _agp_line(_PINNED_AGP), _agp_line("9.4.0")
        )
        problems = _check_with(catalog=catalog)
        self.assertTrue(any("Android Gradle Plugin" in p and "9.4.0" in p for p in problems), problems)

    def test_a_moved_gradle_wrapper_is_detected(self) -> None:
        wrapper = mod._read(mod.WRAPPER).replace(
            _gradle_zip(_PINNED_GRADLE), _gradle_zip("9.8.2")
        )
        problems = _check_with(wrapper=wrapper)
        self.assertTrue(any("Gradle wrapper" in p and "9.8.2" in p for p in problems), problems)

    def test_a_matrix_that_drops_the_exception_wording_fails(self) -> None:
        matrix = mod._read(mod.MATRIX).replace(
            "not a claim of upstream support", "upstream support is fully guaranteed"
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(any("not a claim of upstream support" in p for p in problems), problems)

    def test_a_matrix_that_drops_the_out_of_range_wording_fails(self) -> None:
        matrix = mod._read(mod.MATRIX).replace(
            "outside the published Kotlin Multiplatform compatibility range",
            "somewhere near the published range",
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(any("outside the published Kotlin Multiplatform compatibility range" in p for p in problems), problems)

    def test_a_pinned_row_that_is_missing_fails(self) -> None:
        matrix = mod._read(mod.MATRIX).replace(
            f"| Gradle wrapper | {_PINNED_GRADLE} | `gradle/wrapper/gradle-wrapper.properties` |", ""
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(any("no row for the Gradle wrapper" in p for p in problems), problems)

    def test_a_kotlin_line_outside_the_published_range_needs_the_exception(self) -> None:
        # The matrix and the build agree on 2.4.20 — a line the guide publishes
        # — but the pinned Gradle is above that row's 9.7.0 maximum, so
        # the combination is outside the published range and the matrix owes
        # the reader the exception. Take the wording away and the gate has to
        # notice.
        catalog = mod._read(mod.CATALOG).replace(
            f'kotlin = "{_PINNED_KOTLIN}"', 'kotlin = "2.4.20"'
        )
        matrix = mod._read(mod.MATRIX).replace(
            _pinned_row("Kotlin Gradle Plugin", _PINNED_KOTLIN),
            _pinned_row("Kotlin Gradle Plugin", "2.4.20"),
        ).replace("not a claim of upstream support", "upstream support is fully guaranteed")
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(any("outside the published Kotlin Multiplatform range" in p for p in problems), problems)

    # A published Kotlin line is judged against the row that covers it: the
    # gate must not declare a combination out of range when the guide lists it.

    def test_an_in_range_combination_passes_without_exception_wording(self) -> None:
        catalog = mod._read(mod.CATALOG).replace(_agp_line(_PINNED_AGP), _agp_line("9.1.0"))
        wrapper = mod._read(mod.WRAPPER).replace(
            _gradle_zip(_PINNED_GRADLE), _gradle_zip("9.5.0")
        )
        matrix = (
            mod._read(mod.MATRIX)
            .replace(
                _pinned_row("Android Gradle Plugin", _PINNED_AGP),
                _pinned_row("Android Gradle Plugin", "9.1.0"),
            )
            .replace(
                _pinned_row("Android KMP library plugin", _PINNED_AGP),
                _pinned_row("Android KMP library plugin", "9.1.0"),
            )
            .replace(
                _pinned_row("Gradle wrapper", _PINNED_GRADLE),
                _pinned_row("Gradle wrapper", "9.5.0"),
            )
        )
        matrix = _set_decision(matrix, IN_RANGE_DECISION)
        self.assertEqual([], _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix))

    def test_an_in_range_decision_must_not_claim_the_exception(self) -> None:
        catalog = mod._read(mod.CATALOG).replace(_agp_line(_PINNED_AGP), _agp_line("9.1.0"))
        wrapper = mod._read(mod.WRAPPER).replace(
            _gradle_zip(_PINNED_GRADLE), _gradle_zip("9.5.0")
        )
        matrix = (
            mod._read(mod.MATRIX)
            .replace(
                _pinned_row("Android Gradle Plugin", _PINNED_AGP),
                _pinned_row("Android Gradle Plugin", "9.1.0"),
            )
            .replace(
                _pinned_row("Android KMP library plugin", _PINNED_AGP),
                _pinned_row("Android KMP library plugin", "9.1.0"),
            )
            .replace(
                _pinned_row("Gradle wrapper", _PINNED_GRADLE),
                _pinned_row("Gradle wrapper", "9.5.0"),
            )
        )
        # The decision still claims the combination is outside the range even
        # though it is inside it.
        matrix = _set_decision(matrix, IN_RANGE_DECISION + "\nIt is outside the published range.\n")
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(any("must not claim" in p for p in problems), problems)
    def test_a_kotlin_line_the_guide_does_not_publish_needs_the_exception(self) -> None:
        # Kotlin 2.5.0 has no published row: unknown is not in range.
        catalog = mod._read(mod.CATALOG).replace(
            f'kotlin = "{_PINNED_KOTLIN}"', 'kotlin = "2.5.0"'
        )
        matrix = (
            mod._read(mod.MATRIX)
            .replace(
                _pinned_row("Kotlin Gradle Plugin", _PINNED_KOTLIN),
                _pinned_row("Kotlin Gradle Plugin", "2.5.0"),
            )
            .replace("not a claim of upstream support", "upstream support is fully guaranteed")
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("no published range covers Kotlin 2.5.0" in p for p in problems),
            problems,
        )

    def test_a_stale_decision_is_detected(self) -> None:
        # The build and the pinned table move together, but the decision keeps
        # naming the old Kotlin version: a stale decision is not a decision.
        catalog = mod._read(mod.CATALOG).replace(
            f'kotlin = "{_PINNED_KOTLIN}"', 'kotlin = "2.4.20"'
        )
        matrix = mod._read(mod.MATRIX).replace(
            _pinned_row("Kotlin Gradle Plugin", _PINNED_KOTLIN),
            _pinned_row("Kotlin Gradle Plugin", "2.4.20"),
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("does not name the pinned Kotlin version 2.4.20" in p for p in problems),
            problems,
        )

    def test_a_stale_decision_is_detected_when_the_version_is_a_substring(self) -> None:
        # The decision quotes the published range, and the quote contains other
        # version numbers. A pinned version that appears in that quote is not
        # the decision naming it.
        catalog = mod._read(mod.CATALOG).replace(
            f'kotlin = "{_PINNED_KOTLIN}"', 'kotlin = "2.4.0"'
        )
        matrix = mod._read(mod.MATRIX).replace(
            _pinned_row("Kotlin Gradle Plugin", _PINNED_KOTLIN),
            _pinned_row("Kotlin Gradle Plugin", "2.4.0"),
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("does not name the pinned Kotlin version 2.4.0" in p for p in problems),
            problems,
        )

    def test_a_stale_agp_decision_is_detected(self) -> None:
        # AGP 9.5.0 is a substring of the quoted Gradle maximum 9.5.0 in the
        # decision; a plain substring search calls the stale decision fresh.
        catalog = mod._read(mod.CATALOG).replace(
            _agp_line(_PINNED_AGP), _agp_line("9.5.0")
        )
        matrix = mod._read(mod.MATRIX).replace(
            _pinned_row("Android Gradle Plugin", _PINNED_AGP),
            _pinned_row("Android Gradle Plugin", "9.5.0"),
        ).replace(
            _pinned_row("Android KMP library plugin", _PINNED_AGP),
            _pinned_row("Android KMP library plugin", "9.5.0"),
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("does not name the pinned AGP version 9.5.0" in p for p in problems),
            problems,
        )

    def test_the_exception_wording_is_read_from_the_decision_section(self) -> None:
        # The wording lives in the decision. Wording that only appears in
        # another section does not discharge the decision's obligation.
        matrix = mod._read(mod.MATRIX)
        matrix = matrix.replace(
            "outside the published Kotlin Multiplatform compatibility range",
            "outside the published range",
        ).replace("evidence-backed exception", "recorded exception").replace(
            "not a claim of upstream support", "not an upstream claim"
        )
        # The phrases are still in the document — in the evidence section.
        matrix = matrix.replace(
            "## Published compatibility ranges",
            "outside the published Kotlin Multiplatform compatibility range; "
            "evidence-backed exception; not a claim of upstream support.\n\n"
            "## Published compatibility ranges",
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(
            any("not a claim of upstream support" in p for p in problems),
            problems,
        )

    def test_a_missing_published_ranges_table_fails(self) -> None:
        matrix = mod._read(mod.MATRIX)
        matrix = matrix.replace("| 2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0 |", "")
        matrix = matrix.replace("| 2.4.20-2.4.21 | 7.6.3-9.7.0 | 8.5.2-9.3.1 |", "")
        problems = _check_with(matrix=matrix)
        self.assertTrue(any("Published compatibility ranges" in p for p in problems), problems)

    # AGP has a minimum Gradle version of its own. The Kotlin compatibility
    # range does not express it, so a pair can sit inside the published row and
    # still be refused by AGP.

    def test_a_gradle_below_the_agp_minimum_fails_even_inside_the_published_range(self) -> None:
        # Kotlin 2.4.10 + AGP 9.1.0 + Gradle 8.13: the Kotlin row permits
        # Gradle 7.6.3-9.5.0 and AGP 8.5.2-9.1.0, but AGP 9.1 requires
        # Gradle 9.3.1 or newer.
        catalog, wrapper, matrix = _scenario("9.1.0", "8.13")
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(
            any(
                "Gradle 8.13 is below the minimum Gradle 9.3.1" in p
                and "AGP 9.1" in p
                for p in problems
            ),
            problems,
        )

    def test_the_pinned_agp_row_exists_and_the_wrapper_satisfies_it(self) -> None:
        # The pinned AGP needs Gradle 9.6.0; the pinned wrapper satisfies it,
        # so the repository passes.
        rows, unreadable = mod._agp_min_gradle_rows(mod._read(mod.MATRIX))
        self.assertEqual([], unreadable)
        row = mod._covering_agp_row(_PINNED_AGP, rows)
        self.assertIsNotNone(row)
        agp_line, minimum = row  # type: ignore[misc]
        self.assertTrue(
            _PINNED_AGP == agp_line or _PINNED_AGP.startswith(f"{agp_line}."),
            f"the row {agp_line} does not cover the pinned AGP {_PINNED_AGP}",
        )
        self.assertGreaterEqual(mod._version_tuple(_PINNED_GRADLE), mod._version_tuple(minimum))

    def test_an_agp_without_a_minimum_gradle_row_fails(self) -> None:
        # AGP 9.7.0 has no row in the table: missing evidence is a failure,
        # not a pass.
        catalog, wrapper, matrix = _scenario("9.7.0", "9.5.0", out_of_range=True)
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(
            any("no AGP minimum Gradle version covering the pinned AGP 9.7.0" in p for p in problems),
            problems,
        )

    def test_a_released_agp_line_is_in_the_table(self) -> None:
        # AGP 9.6 requires Gradle 9.8.2 — a wrapper below that is refused.
        catalog, wrapper, matrix = _scenario("9.6.0", "9.8.1", out_of_range=True)
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(
            any("minimum Gradle 9.8.2 that AGP 9.6 requires" in p for p in problems),
            problems,
        )

    def test_a_missing_agp_minimum_gradle_section_fails(self) -> None:
        matrix = mod._read(mod.MATRIX).replace(
            "## AGP minimum Gradle versions", "## AGP Gradle notes"
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(
            any("no 'AGP minimum Gradle versions' section" in p for p in problems),
            problems,
        )

    def test_an_unsourced_agp_minimum_gradle_table_fails(self) -> None:
        matrix = mod._read(mod.MATRIX).replace(
            "https://developer.android.com/build/releases/gradle-plugin",
            "https://example.invalid/gradle-compatibility",
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(
            any("AGP minimum Gradle versions source" in p for p in problems),
            problems,
        )

    def test_the_agp_row_covers_the_patch_release(self) -> None:
        # The table names release lines ("9.5"); a patch release of that line
        # is covered by it, and a different line is not.
        rows = [("9.5", "9.6.0"), ("9.1", "9.3.1")]
        self.assertEqual(("9.5", "9.6.0"), mod._covering_agp_row("9.5.1", rows))
        self.assertEqual(("9.1", "9.3.1"), mod._covering_agp_row("9.1.0", rows))
        self.assertIsNone(mod._covering_agp_row("9.50", rows))
        self.assertIsNone(mod._covering_agp_row("9.6.0", rows))

    def test_the_most_specific_agp_row_wins(self) -> None:
        rows = [("9", "9.1.0"), ("9.5", "9.6.0")]
        self.assertEqual(("9.5", "9.6.0"), mod._covering_agp_row("9.5.1", rows))

    def test_agp_lines_that_share_a_prefix_do_not_collide(self) -> None:
        # "8.1" is not a prefix of "8.10", and "9.1" is not a prefix of
        # "9.10": a line must not borrow another line's minimum.
        rows = [("8.1", "8.0"), ("8.10", "8.11.1"), ("9.1", "9.3.1"), ("9.10", "9.11.0")]
        self.assertEqual(("8.10", "8.11.1"), mod._covering_agp_row("8.10.1", rows))
        self.assertEqual(("9.10", "9.11.0"), mod._covering_agp_row("9.10.0", rows))
        self.assertEqual(("8.1", "8.0"), mod._covering_agp_row("8.1.0", rows))

    def test_an_unreadable_agp_row_fails_instead_of_being_dropped(self) -> None:
        # A malformed row the gate cannot read must be reported: dropped
        # silently, the pinned AGP would fall back to a broader row and the
        # enforcement would quietly weaken.
        matrix = mod._read(mod.MATRIX).replace(
            "| 9.5 | 9.6.0 |", "| 9.5 | Gradle 9.6.0 |"
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(
            any("is not readable" in p and "9.5" in p for p in problems),
            problems,
        )


if __name__ == "__main__":
    unittest.main()
