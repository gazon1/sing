"""Tests for scripts/ci/flake_rate_verdict.py."""

from __future__ import annotations

import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest
from io import StringIO
from contextlib import redirect_stdout

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ci" / "flake_rate_verdict.py"

spec = importlib.util.spec_from_file_location("flake_rate_verdict", SCRIPT)
assert spec is not None and spec.loader is not None
mod = importlib.util.module_from_spec(spec)
sys.modules["flake_rate_verdict"] = mod
spec.loader.exec_module(mod)


class FlakeRateVerdictTest(unittest.TestCase):
    def test_field_reads_state(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "v.json"
            p.write_text(json.dumps({"state": "found"}), encoding="utf-8")
            out = StringIO()
            with redirect_stdout(out):
                code = mod.main(
                    ["field", "--file", str(p), "--field", "state", "--default", "broken"]
                )
        self.assertEqual(0, code)
        self.assertEqual("found\n", out.getvalue())

    def test_field_uses_default_for_missing_file(self) -> None:
        out = StringIO()
        with redirect_stdout(out):
            code = mod.main(
                ["field", "--file", "/nope.json", "--field", "state", "--default", "broken"]
            )
        self.assertEqual(0, code)
        self.assertEqual("broken\n", out.getvalue())

    def test_issue_body_found_renders_ids(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            verdict = root / "v.json"
            out = root / "body.md"
            verdict.write_text(json.dumps({"unacknowledged": ["A", "B"]}), encoding="utf-8")
            code = mod.main(
                [
                    "issue-body",
                    "--file",
                    str(verdict),
                    "--kind",
                    "found",
                    "--run-url",
                    "https://example/run/1",
                    "--output",
                    str(out),
                ]
            )
            body = out.read_text(encoding="utf-8")
        self.assertEqual(0, code)
        self.assertIn("**unacknowledged** flaky tests", body)
        self.assertIn("A\nB", body)
        self.assertIn("https://example/run/1", body)

    def test_issue_body_broken_uses_reason_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            out = root / "body.md"
            code = mod.main(
                [
                    "issue-body",
                    "--file",
                    str(root / "missing.json"),
                    "--kind",
                    "broken",
                    "--run-url",
                    "https://example/run/2",
                    "--output",
                    str(out),
                ]
            )
            body = out.read_text(encoding="utf-8")
        self.assertEqual(0, code)
        self.assertIn("did not complete", body)
        self.assertIn("did not produce a verdict", body)


if __name__ == "__main__":
    unittest.main()
