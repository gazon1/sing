#!/usr/bin/env python3
"""Unit tests for check-build-toolchain-matrix.py."""

from __future__ import annotations

import importlib.util
import pathlib
import sys
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "check-build-toolchain-matrix.py"
spec = importlib.util.spec_from_file_location("check_build_toolchain_matrix", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)


class BuildToolchainMatrixTest(unittest.TestCase):
    def test_current_repository_passes(self) -> None:
        self.assertEqual([], mod.check())

    def test_version_tuple(self) -> None:
        self.assertEqual((9, 9, 1), mod._version_tuple("9.9.1"))

    def test_in_range(self) -> None:
        self.assertTrue(mod._in_range("9.5.0", "7.6.3", "9.5.0"))
        self.assertFalse(mod._in_range("9.9.1", "7.6.3", "9.5.0"))


if __name__ == "__main__":
    unittest.main()
