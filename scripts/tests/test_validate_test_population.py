"""Tests for scripts/ci/validate_test_population.py."""

from __future__ import annotations

import importlib.util
import io
import pathlib
import sys
import unittest
from contextlib import redirect_stderr
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ci" / "validate_test_population.py"

spec = importlib.util.spec_from_file_location("validate_test_population", SCRIPT)
assert spec is not None and spec.loader is not None
mod = importlib.util.module_from_spec(spec)
sys.modules["validate_test_population"] = mod
spec.loader.exec_module(mod)


class ValidateTestPopulationTest(unittest.TestCase):
    def test_accepts_known_population(self) -> None:
        self.assertEqual(
            "full", mod.validate("full", {"fast": ("fast",), "full": ("fast", "slow")})
        )

    def test_rejects_empty_population(self) -> None:
        with self.assertRaises(ValueError):
            mod.validate("", {"fast": ("fast",)})

    def test_rejects_unknown_population(self) -> None:
        with self.assertRaises(ValueError):
            mod.validate("wat", {"fast": ("fast",), "full": ("fast", "slow")})

    def test_main_reads_env_and_reports_error(self) -> None:
        err = io.StringIO()
        with mock.patch.dict("os.environ", {"TEST_POPULATION": ""}, clear=False):
            with redirect_stderr(err):
                code = mod.main([])
        self.assertEqual(1, code)
        self.assertIn("TEST_POPULATION is empty", err.getvalue())

    def test_main_accepts_known_population(self) -> None:
        with mock.patch.object(mod, "validate", return_value="fast") as validate:
            code = mod.main(["--population", "fast"])
        self.assertEqual(0, code)
        validate.assert_called_once_with("fast")


if __name__ == "__main__":
    unittest.main()
