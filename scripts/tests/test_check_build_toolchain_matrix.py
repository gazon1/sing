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


def _pinned_agp() -> str:
    """The AGP version the build pins right now.

    The tests read the pinned versions from the build instead of repeating
    them: a hardcoded copy is a second source of truth that goes stale the
    moment dependabot moves the catalog, and then every test fails for a
    reason that has nothing to do with the gate.
    """
    return mod._catalog_version(mod._read(mod.CATALOG), "agp")


def _pinned_gradle() -> str:
    """The Gradle wrapper version the build pins right now."""
    return mod._wrapper_gradle(mod._read(mod.WRAPPER))


IN_RANGE_DECISION = """
The pinned combination is inside the published Kotlin Multiplatform range:
judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, Kotlin 2.4.10
with Gradle 9.5.0 and AGP 9.1.0 is listed by the guide.
"""


def _scenario(agp: str, gradle: str, out_of_range: bool = False) -> tuple[str, str, str]:
    """A build with the given AGP and Gradle, with the matrix edited to agree.

    The matrix is edited to agree with the build, so the only thing left for
    the gate to catch is a constraint the Kotlin row does not express.
    """
    pinned_agp = _pinned_agp()
    pinned_gradle = _pinned_gradle()
    catalog = mod._read(mod.CATALOG).replace(f'agp = "{pinned_agp}"', f'agp = "{agp}"')
    wrapper = mod._read(mod.WRAPPER).replace(
        f"gradle-{pinned_gradle}-bin.zip", f"gradle-{gradle}-bin.zip"
    )
    matrix = (
        mod._read(mod.MATRIX)
        .replace(
            f"| Android Gradle Plugin | {pinned_agp} |",
            f"| Android Gradle Plugin | {agp} |",
        )
        .replace(
            f"| Android KMP library plugin | {pinned_agp} |",
            f"| Android KMP library plugin | {agp} |",
        )
        .replace(
            f"| Gradle wrapper | {pinned_gradle} |",
            f"| Gradle wrapper | {gradle} |",
        )
    )
    if out_of_range:
        decision = (
            "\nThe pinned combination is outside the published Kotlin Multiplatform "
            "compatibility range: judged against the published row "
            "`2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, AGP "
            f"{agp} is above the listed 9.1.0 maximum. Kotlin 2.4.10 with Gradle "
            f"{gradle} and AGP {agp} is retained as an evidence-backed exception, "
            "not a claim of upstream support.\n"
        )
    else:
        decision = (
            "\nThe pinned combination is inside the published Kotlin Multiplatform range:\n"
            "judged against the published row `2.4.0-2.4.10 | 7.6.3-9.5.0 | 8.5.2-9.1.0`, "
            f"Kotlin 2.4.10 with Gradle {gradle} and AGP {agp} is listed by the guide.\n"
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
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.20"')
        problems = _check_with(catalog=catalog)
        self.assertTrue(
            any("Kotlin Gradle Plugin is 2.4.10, the build says 2.4.20" in p for p in problems),
            problems,
        )

    def test_a_moved_agp_version_is_detected(self) -> None:
        moved = "9.5.99"
        catalog = mod._read(mod.CATALOG).replace(
            f'agp = "{_pinned_agp()}"', f'agp = "{moved}"'
        )
        problems = _check_with(catalog=catalog)
        self.assertTrue(any("Android Gradle Plugin" in p and moved in p for p in problems), problems)

    def test_a_moved_gradle_wrapper_is_detected(self) -> None:
        moved = "9.9.99"
        wrapper = mod._read(mod.WRAPPER).replace(
            f"gradle-{_pinned_gradle()}-bin.zip", f"gradle-{moved}-bin.zip"
        )
        problems = _check_with(wrapper=wrapper)
        self.assertTrue(any("Gradle wrapper" in p and moved in p for p in problems), problems)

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
            f"| Gradle wrapper | {_pinned_gradle()} | `gradle/wrapper/gradle-wrapper.properties` |",
            "",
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
        pinned_agp = _pinned_agp()
        pinned_gradle = _pinned_gradle()
        catalog = mod._read(mod.CATALOG).replace(f'agp = "{pinned_agp}"', 'agp = "9.1.0"')
        wrapper = mod._read(mod.WRAPPER).replace(
            f"gradle-{pinned_gradle}-bin.zip", "gradle-9.5.0-bin.zip"
        )
        matrix = (
            mod._read(mod.MATRIX)
            .replace(
                f"| Android Gradle Plugin | {pinned_agp} |",
                "| Android Gradle Plugin | 9.1.0 |",
            )
            .replace(
                f"| Android KMP library plugin | {pinned_agp} |",
                "| Android KMP library plugin | 9.1.0 |",
            )
            .replace(
                f"| Gradle wrapper | {pinned_gradle} |", "| Gradle wrapper | 9.5.0 |"
            )
        )
        matrix = _set_decision(matrix, IN_RANGE_DECISION)
        self.assertEqual([], _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix))

    def test_an_in_range_decision_must_not_claim_the_exception(self) -> None:
        pinned_agp = _pinned_agp()
        pinned_gradle = _pinned_gradle()
        catalog = mod._read(mod.CATALOG).replace(f'agp = "{pinned_agp}"', 'agp = "9.1.0"')
        wrapper = mod._read(mod.WRAPPER).replace(
            f"gradle-{pinned_gradle}-bin.zip", "gradle-9.5.0-bin.zip"
        )
        matrix = (
            mod._read(mod.MATRIX)
            .replace(
                f"| Android Gradle Plugin | {pinned_agp} |",
                "| Android Gradle Plugin | 9.1.0 |",
            )
            .replace(
                f"| Android KMP library plugin | {pinned_agp} |",
                "| Android KMP library plugin | 9.1.0 |",
            )
            .replace(
                f"| Gradle wrapper | {pinned_gradle} |", "| Gradle wrapper | 9.5.0 |"
            )
        )
        # The decision still claims the combination is outside the range even
        # though it is inside it.
        matrix = _set_decision(matrix, IN_RANGE_DECISION + "\nIt is outside the published range.\n")
        problems = _check_with(catalog=catalog, wrapper=wrapper, matrix=matrix)
        self.assertTrue(any("must not claim" in p for p in problems), problems)
    def test_a_kotlin_line_the_guide_does_not_publish_needs_the_exception(self) -> None:
        # Kotlin 2.6.0 has no published row: unknown is not in range.
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.6.0"')
        matrix = (
            mod._read(mod.MATRIX)
            .replace("| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.6.0 |")
            .replace("not a claim of upstream support", "upstream support is fully guaranteed")
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(
            any("no published range covers Kotlin 2.6.0" in p for p in problems),
            problems,
        )

    def test_the_next_published_kotlin_line_is_in_the_table(self) -> None:
        # The guide publishes 2.5.0, so a future bump lands on a published
        # line: the gate must find its row instead of calling it unknown.
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.5.0"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.5.0 |"
        )
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertFalse(
            any("no published range covers Kotlin 2.5.0" in p for p in problems), problems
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
        pinned_agp = _pinned_agp()
        catalog = mod._read(mod.CATALOG).replace(f'agp = "{pinned_agp}"', 'agp = "9.5.0"')
        matrix = mod._read(mod.MATRIX).replace(
            f"| Android Gradle Plugin | {pinned_agp} |",
            "| Android Gradle Plugin | 9.5.0 |",
        ).replace(
            f"| Android KMP library plugin | {pinned_agp} |",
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
        pinned_agp = _pinned_agp()
        row = mod._covering_agp_row(pinned_agp, rows)
        self.assertIsNotNone(row)
        agp_line, minimum = row  # type: ignore[misc]
        self.assertEqual(".".join(pinned_agp.split(".")[:2]), agp_line)
        self.assertGreaterEqual(mod._version_tuple(_pinned_gradle()), mod._version_tuple(minimum))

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
