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


IN_RANGE_DECISION = """
The pinned combination is inside the published Kotlin Multiplatform range:
judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, Kotlin 2.4.10
with Gradle 9.5.0 and AGP 9.1.0 is listed by the guide.
"""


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
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.20"')
        problems = _check_with(catalog=catalog)
        self.assertTrue(
            any("Kotlin Gradle Plugin is 2.4.10, the build says 2.4.20" in p for p in problems),
            problems,
        )

    def test_a_moved_agp_version_is_detected(self) -> None:
        catalog = mod._read(mod.CATALOG).replace('agp = "9.5.1"', 'agp = "9.5.2"')
        problems = _check_with(catalog=catalog)
        self.assertTrue(any("Android Gradle Plugin" in p and "9.5.2" in p for p in problems), problems)

    def test_a_moved_gradle_wrapper_is_detected(self) -> None:
        wrapper = mod._read(mod.WRAPPER).replace("gradle-9.9.1-bin.zip", "gradle-9.9.2-bin.zip")
        problems = _check_with(wrapper=wrapper)
        self.assertTrue(any("Gradle wrapper" in p and "9.9.2" in p for p in problems), problems)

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
            "| Gradle wrapper | 9.9.1 | `gradle/wrapper/gradle-wrapper.properties` |", ""
        )
        problems = _check_with(matrix=matrix)
        self.assertTrue(any("no row for the Gradle wrapper" in p for p in problems), problems)

    def test_a_kotlin_line_outside_the_published_range_needs_the_exception(self) -> None:
        # The matrix and the build agree on 2.4.20 — a line the guide publishes
        # — but the pinned Gradle 9.9.1 is above that row's 9.7.0 maximum, so
        # the combination is outside the published range and the matrix owes
        # the reader the exception. Take the wording away and the gate has to
        # notice.
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.20"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.4.20 |"
        ).replace("not a claim of upstream support", "upstream support is fully guaranteed")
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(any("outside the published Kotlin Multiplatform range" in p for p in problems), problems)

    # A published Kotlin line is judged against the row that covers it: the
    # gate must not declare a combination out of range when the guide lists it.

    def test_an_in_range_combination_passes_without_exception_wording(self) -> None:
        catalog = mod._read(mod.CATALOG).replace('agp = "9.5.1"', 'agp = "9.1.0"')
        wrapper = mod._read(mod.WRAPPER).replace("gradle-9.9.1-bin.zip", "gradle-9.5.0-bin.zip")
        matrix = (
            mod._read(mod.MATRIX)
            .replace("| Android Gradle Plugin | 9.5.1 |", "| Android Gradle Plugin | 9.1.0 |")
            .replace(
                "| Android KMP library plugin | 9.5.1 |",
                "| Android KMP library plugin | 9.1.0 |",
            )
            .replace(
                "| Gradle wrapper | 9.9.1 |", "| Gradle wrapper | 9.5.0 |"
            )
        )
        matrix = _set_decision(matrix, IN_RANGE_DECISION)
        self.assertEqual([], _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix))

    def test_an_in_range_decision_must_not_claim_the_exception(self) -> None:
        catalog = mod._read(mod.CATALOG).replace('agp = "9.5.1"', 'agp = "9.1.0"')
        wrapper = mod._read(mod.WRAPPER).replace("gradle-9.9.1-bin.zip", "gradle-9.5.0-bin.zip")
        matrix = (
            mod._read(mod.MATRIX)
            .replace("| Android Gradle Plugin | 9.5.1 |", "| Android Gradle Plugin | 9.1.0 |")
            .replace(
                "| Android KMP library plugin | 9.5.1 |",
                "| Android KMP library plugin | 9.1.0 |",
            )
            .replace(
                "| Gradle wrapper | 9.9.1 |", "| Gradle wrapper | 9.5.0 |"
            )
        )
        # The decision still claims the combination is outside the range even
        # though it is inside it.
        matrix = _set_decision(matrix, IN_RANGE_DECISION + "\nIt is outside the published range.\n")
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(any("must not claim" in p for p in problems), problems)
    def test_a_kotlin_line_the_guide_does_not_publish_needs_the_exception(self) -> None:
        # Kotlin 2.5.0 has no published row: unknown is not in range.
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.5.0"')
        matrix = (
            mod._read(mod.MATRIX)
            .replace("| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.5.0 |")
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
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.20"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.4.20 |"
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
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.0"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.4.0 |"
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("does not name the pinned Kotlin version 2.4.0" in p for p in problems),
            problems,
        )

    def test_a_stale_agp_decision_is_detected(self) -> None:
        # AGP 9.5.0 is a substring of the quoted Gradle maximum 9.5.0 in the
        # decision; a plain substring search calls the stale decision fresh.
        catalog = mod._read(mod.CATALOG).replace('agp = "9.5.1"', 'agp = "9.5.0"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Android Gradle Plugin | 9.5.1 |", "| Android Gradle Plugin | 9.5.0 |"
        ).replace(
            "| Android KMP library plugin | 9.5.1 |",
            "| Android KMP library plugin | 9.5.0 |",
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


if __name__ == "__main__":
    unittest.main()
