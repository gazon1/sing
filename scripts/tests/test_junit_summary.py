"""Tests for scripts/ci/junit_summary.py."""

from __future__ import annotations

import importlib.util
import pathlib
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "ci" / "junit_summary.py"

spec = importlib.util.spec_from_file_location("junit_summary", SCRIPT)
assert spec is not None and spec.loader is not None
mod = importlib.util.module_from_spec(spec)
sys.modules["junit_summary"] = mod
spec.loader.exec_module(mod)


class JunitSummaryTest(unittest.TestCase):
    def test_summarize_counts_tests_failures_and_errors(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp)
            (p / "a.xml").write_text(
                '<testsuite tests="3" failures="1" errors="0"></testsuite>',
                encoding="utf-8",
            )
            (p / "b.xml").write_text(
                '<testsuite tests="2" failures="0" errors="1"></testsuite>',
                encoding="utf-8",
            )
            summary = mod.summarize([str(p / "a.xml"), str(p / "b.xml")])
        self.assertEqual({"files": 2, "tests": 5, "failures": 2}, summary)

    def test_main_reports_zero_when_no_files_match(self) -> None:
        from io import StringIO
        from contextlib import redirect_stdout

        out = StringIO()
        with redirect_stdout(out):
            code = mod.main(["--glob", "/nope/*.xml", "--label", "migration tests"])
        self.assertEqual(0, code)
        self.assertEqual("migration tests: 0 failures: 0\n", out.getvalue())

    def test_main_prints_summary(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp)
            (p / "a.xml").write_text(
                '<testsuite tests="4" failures="1" errors="1"></testsuite>',
                encoding="utf-8",
            )
            from io import StringIO
            from contextlib import redirect_stdout

            out = StringIO()
            with redirect_stdout(out):
                code = mod.main(["--glob", str(p / "*.xml"), "--label", "migration tests"])
        self.assertEqual(0, code)
        self.assertEqual("migration tests: 4 failures: 2\n", out.getvalue())


if __name__ == "__main__":
    unittest.main()
