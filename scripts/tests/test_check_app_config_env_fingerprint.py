#!/usr/bin/env python3
"""Tests for `scripts/check-app-config-env-fingerprint.py`.

The gate proves a property of the BUILD: a value that is approved is an
input of the evaluation, and a build that ran with another value must not
reuse the result of the build before it.

The proof is the gate itself — it runs real builds, and nothing else proves
it. What these tests hold is the gate to the shape the proof needs: it reads
the log of a build correctly, it approves the variable it reads, and it is
declared in the places a gate has to be declared in.
"""

import importlib.util
import pathlib
import sys
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

_spec = importlib.util.spec_from_file_location(
    "app_config_env_fingerprint",
    ROOT / "scripts" / "check-app-config-env-fingerprint.py",
)
fingerprint = importlib.util.module_from_spec(_spec)
sys.modules["app_config_env_fingerprint"] = fingerprint
_spec.loader.exec_module(fingerprint)


class TaskOutcomeTest(unittest.TestCase):
    """What the log of a build says about the evaluation task."""

    def test_a_task_that_ran_is_read_as_ran(self):
        log = "> Task :shared:buildAppConfigPklBundle\n"

        self.assertTrue(fingerprint.task_ran(log))

    def test_an_up_to_date_task_is_read_as_ran_nothing(self):
        log = "> Task :shared:buildAppConfigPklBundle UP-TO-DATE\n"

        self.assertFalse(fingerprint.task_ran(log))

    def test_a_task_from_the_cache_is_read_as_ran_nothing(self):
        log = "> Task :shared:buildAppConfigPklBundle FROM-CACHE\n"

        self.assertFalse(fingerprint.task_ran(log))

    def test_a_log_that_does_not_mention_the_task_is_a_failure(self):
        with self.assertRaises(fingerprint.FingerprintError):
            fingerprint.task_ran("BUILD SUCCESSFUL\n")


class FixtureTest(unittest.TestCase):
    """The configuration the gate runs the builds against."""

    def test_the_fixture_reads_the_approved_variable(self):
        self.assertIn(
            f'read("env:{fingerprint.VARIABLE}")',
            fingerprint.FIXTURE_TEMPLATE,
            "the fixture does not read the approved variable — the fingerprint of a "
            "variable nothing reads is the fingerprint of nothing",
        )

    def test_the_fixture_carries_a_marker_of_the_run(self):
        # The build cache is keyed by the CONTENT of the inputs. A fixture that
        # is the same as the one of an earlier run is restored FROM-CACHE, and
        # the gate that reads that as "the evaluation did not happen" fails on
        # the second run of the day. The marker makes every run its own input.
        self.assertIn('{marker}', fingerprint.FIXTURE_TEMPLATE)

    def test_the_allowlist_approves_the_variable_it_reads(self):
        self.assertIn(fingerprint.VARIABLE, fingerprint.ALLOWLIST)
        self.assertIn(
            "public-identifier",
            fingerprint.ALLOWLIST,
            "the approved variable of the fixture is not classified — an unclassified "
            "variable is not approved",
        )

    def test_the_two_values_are_distinct(self):
        self.assertNotEqual(fingerprint.FIRST_VALUE, fingerprint.SECOND_VALUE)
        self.assertNotIn(fingerprint.FIRST_VALUE, fingerprint.SECOND_VALUE)
        self.assertNotIn(fingerprint.SECOND_VALUE, fingerprint.FIRST_VALUE)


class RegistrationTest(unittest.TestCase):
    """A gate lives in three places, and two of them are files."""

    def test_the_gate_is_declared_in_ci(self):
        ci = (ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")

        self.assertIn(
            "scripts/check-app-config-env-fingerprint.py",
            ci,
            "the gate does not run in CI — a check that runs in one place and not in "
            "the other is a check that does not run",
        )

    def test_the_gate_is_declared_locally(self):
        hk = (ROOT / "hk.pkl").read_text(encoding="utf-8")

        self.assertIn(
            "scripts/check-app-config-env-fingerprint.py",
            hk,
            "the gate does not run locally — a gate that only runs in CI is a gate "
            "that runs after the mistake",
        )


if __name__ == "__main__":
    unittest.main()
