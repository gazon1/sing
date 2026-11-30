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
        # The matrix and the build agree on 2.4.20 — but no published range is
        # known for that line, so the matrix owes the reader the exception.
        # Take the wording away and the gate has to notice.
        catalog = mod._read(mod.CATALOG).replace('kotlin = "2.4.10"', 'kotlin = "2.4.20"')
        matrix = mod._read(mod.MATRIX).replace(
            "| Kotlin Gradle Plugin | 2.4.10 |", "| Kotlin Gradle Plugin | 2.4.20 |"
        ).replace("not a claim of upstream support", "upstream support is fully guaranteed")
        problems = _check_with(catalog=catalog, matrix=matrix)
        self.assertTrue(any("outside the published Kotlin Multiplatform range" in p for p in problems), problems)


if __name__ == "__main__":
    unittest.main()
