"""Tests for scripts/ci/select_test_population.py."""

from __future__ import annotations

import importlib.util
import io
import os
import pathlib
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ci" / "select_test_population.py"

spec = importlib.util.spec_from_file_location("select_test_population", SCRIPT)
assert spec is not None and spec.loader is not None
mod = importlib.util.module_from_spec(spec)
sys.modules["select_test_population"] = mod
spec.loader.exec_module(mod)


class SelectTestPopulationTest(unittest.TestCase):
    def test_schedule_is_full(self) -> None:
        self.assertEqual("full", mod.select_population(event_name="schedule"))

    def test_workflow_dispatch_uses_manual_population(self) -> None:
        self.assertEqual(
            "slow",
            mod.select_population(event_name="workflow_dispatch", manual_population="slow"),
        )

    def test_workflow_dispatch_requires_population(self) -> None:
        with self.assertRaises(ValueError):
            mod.select_population(event_name="workflow_dispatch", manual_population="")

    def test_workflow_dispatch_rejects_invalid_name(self) -> None:
        with self.assertRaises(ValueError):
            mod.select_population(event_name="workflow_dispatch", manual_population="full;rm -rf /")

    def test_push_dev_and_main_are_fast(self) -> None:
        self.assertEqual("fast", mod.select_population(event_name="push", push_branch="dev"))
        self.assertEqual("fast", mod.select_population(event_name="push", push_branch="main"))

    def test_push_other_branch_fails(self) -> None:
        with self.assertRaises(ValueError):
            mod.select_population(event_name="push", push_branch="feature/x")

    def test_pr_to_main_is_full(self) -> None:
        self.assertEqual(
            "full",
            mod.select_population(event_name="pull_request", pr_base="main", pr_head="dev"),
        )

    def test_pr_to_dev_is_fast(self) -> None:
        self.assertEqual(
            "fast",
            mod.select_population(event_name="pull_request", pr_base="dev", pr_head="feature/x"),
        )

    def test_pr_requires_branch_pair(self) -> None:
        with self.assertRaises(ValueError):
            mod.select_population(event_name="pull_request", pr_base="dev", pr_head="dev")

    def test_unknown_event_fails(self) -> None:
        with self.assertRaises(ValueError):
            mod.select_population(event_name="release")

    def test_main_writes_github_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp) / "out.txt"
            env = {
                "EVENT_NAME": "pull_request",
                "PR_BASE": "dev",
                "PR_HEAD": "feature/x",
                "PUSH_BRANCH": "",
                "MANUAL_POPULATION": "",
                "GITHUB_OUTPUT": str(out),
            }
            with mock.patch.dict(os.environ, env, clear=False):
                code = mod.main([])
            self.assertEqual(0, code)
            self.assertEqual("TEST_POPULATION=fast\n", out.read_text(encoding="utf-8"))

    def test_main_reports_error(self) -> None:
        err = io.StringIO()
        with mock.patch.dict(
            os.environ, {"EVENT_NAME": "nope", "GITHUB_OUTPUT": "/tmp/x"}, clear=False
        ):
            with redirect_stderr(err):
                code = mod.main([])
        self.assertEqual(1, code)
        self.assertIn("unsupported event", err.getvalue())


if __name__ == "__main__":
    unittest.main()
