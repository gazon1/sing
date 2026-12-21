#!/usr/bin/env python3
"""The gate of the release build: the release names a production project.

Issue #3850 asks that a release build fail with a clear, actionable
diagnostic when the production Supabase configuration is missing, and that a
release never silently fall back to the development one.

The gate reads the EVALUATED configuration — the same JSON the value channel
turns into Kotlin — and the tests below give it the shapes it has to judge:
both pairs, the development pair alone, the production pair alone, and
neither.

The tests run the script as a process: the gate is a build step, and what a
build step does is what its exit code says.
"""

from __future__ import annotations

import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "check-production-app-config.py"
ALLOWLIST = ROOT / "config" / "app-config" / "approved-environment.tsv"

DEVELOPMENT_URL = "https://development.supabase.co"
PRODUCTION_URL = "https://production.supabase.co"
PUBLISHABLE_KEY = "sb_publishable_abcdefghijklmnopqrst_1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0"


def evaluated_configuration(development: bool, production: bool) -> dict:
    """An evaluated configuration with the pairs that were named."""
    return {
        "supabase": {
            "development": (
                {"url": DEVELOPMENT_URL, "anonKey": PUBLISHABLE_KEY} if development else None
            ),
            "production": (
                {"url": PRODUCTION_URL, "anonKey": PUBLISHABLE_KEY} if production else None
            ),
        },
    }


def run_gate(configuration: dict, *arguments: str) -> subprocess.CompletedProcess:
    """The gate, run as a process against the given configuration."""
    with tempfile.TemporaryDirectory() as directory:
        evaluated = pathlib.Path(directory) / "AppConfig.json"
        evaluated.write_text(json.dumps(configuration), encoding="utf-8")
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--evaluated", str(evaluated), *arguments],
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )


class TheGateTest(unittest.TestCase):
    """What the gate refuses, and what it allows."""

    def test_a_release_that_names_a_production_project_passes(self):
        result = run_gate(evaluated_configuration(development=True, production=True))

        self.assertEqual(result.returncode, 0, result.stderr)

    def test_a_release_that_names_only_a_development_project_fails(self):
        result = run_gate(evaluated_configuration(development=True, production=False))

        self.assertEqual(result.returncode, 1, "the release was allowed")
        self.assertIn("SUPABASE_PRODUCTION_URL", result.stderr)
        self.assertIn("SUPABASE_PRODUCTION_ANON_KEY", result.stderr)
        self.assertIn("supabase.production.url", result.stderr)
        self.assertIn("supabase.production.anonKey", result.stderr)

    def test_a_release_that_names_no_project_at_all_is_allowed(self):
        result = run_gate(evaluated_configuration(development=False, production=False))

        self.assertEqual(result.returncode, 0, result.stderr)

    def test_a_release_that_names_no_project_at_all_fails_when_it_is_required(self):
        result = run_gate(evaluated_configuration(development=False, production=False), "--require")

        self.assertEqual(result.returncode, 1, "the release was allowed")
        self.assertIn("SUPABASE_PRODUCTION_URL", result.stderr)

    def test_a_release_that_names_only_a_production_project_passes(self):
        result = run_gate(evaluated_configuration(development=False, production=True), "--require")

        self.assertEqual(result.returncode, 0, result.stderr)

    def test_the_diagnostics_never_print_a_value(self):
        result = run_gate(evaluated_configuration(development=True, production=False))

        self.assertNotIn(PUBLISHABLE_KEY, result.stderr)
        self.assertNotIn(DEVELOPMENT_URL, result.stderr)

    def test_a_configuration_that_does_not_exist_is_a_failure(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--evaluated", "/nonexistent/AppConfig.json"],
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )

        self.assertEqual(result.returncode, 1)


class TheAllowListTest(unittest.TestCase):
    """The allow-list names the production project, and the file keys with it.

    The allow-list is the ONE list of what the configuration may read, and the
    gate names the same variables and the same keys: a variable that the
    allow-list does not approve is a variable the build never reads, and the
    message of the gate would be a message about a value that cannot be
    supplied.
    """

    def _rows(self) -> dict[str, list[str]]:
        rows = {}
        for line in ALLOWLIST.read_text(encoding="utf-8").splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            fields = [field.strip() for field in stripped.split("\t")]
            rows[fields[0]] = fields
        return rows

    def test_the_production_url_is_approved(self):
        rows = self._rows()

        self.assertIn("SUPABASE_PRODUCTION_URL", rows)
        self.assertEqual(rows["SUPABASE_PRODUCTION_URL"][3], "supabase.production.url")

    def test_the_production_anon_key_is_approved(self):
        rows = self._rows()

        self.assertIn("SUPABASE_PRODUCTION_ANON_KEY", rows)
        self.assertEqual(
            rows["SUPABASE_PRODUCTION_ANON_KEY"][3], "supabase.production.anonKey"
        )

    def test_the_production_values_are_publishable_and_not_secrets(self):
        rows = self._rows()

        for name in ("SUPABASE_PRODUCTION_URL", "SUPABASE_PRODUCTION_ANON_KEY"):
            self.assertEqual(rows[name][1], "publishable-client-config")


if __name__ == "__main__":
    unittest.main()
