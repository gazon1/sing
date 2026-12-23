#!/usr/bin/env python3
"""Tests about the gate that measures the configuration cache.

The gate (`scripts/verify-source-roots-configuration-cache.py`) is a CI step:
it deletes the model, runs the build twice with the configuration cache and
asks whether the model came back. The MEASUREMENT needs Gradle and is
measured in CI; the VERDICT — what the gate answers for what the runs said —
is decided here.

The wording of Gradle's "cache entry reused" marker is Gradle's own, so it
is matched loosely. That matching is what these tests hold in place.
"""

import importlib.util
import pathlib
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent

DIGEST = 'a' * 64
OTHER = 'b' * 64
REUSED_LOG = 'Configuration cache entry reused.\n'
NOT_REUSED_LOG = 'Configuration cache problems found.\n'


def _gate():
    """The gate, as a module: it is the one that measures the cache."""
    script = SCRIPTS / 'verify-source-roots-configuration-cache.py'
    spec = importlib.util.spec_from_file_location(
        'verify_source_roots_configuration_cache',
        script,
    )
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


GATE = _gate()


class VerdictTest(unittest.TestCase):
    """What the gate answers, given what the two runs said."""

    def test_a_reused_run_with_the_same_model_is_a_pass(self):
        code, reason = GATE.verdict(REUSED_LOG, DIGEST, DIGEST)
        self.assertEqual(code, GATE.CLEAN)
        self.assertIn('carries the model', reason)

    def test_a_run_that_did_not_reuse_the_cache_is_a_finding(self):
        code, reason = GATE.verdict(NOT_REUSED_LOG, DIGEST, DIGEST)
        self.assertEqual(code, GATE.FINDINGS)
        self.assertIn('did not reuse', reason)

    def test_a_model_that_did_not_come_back_is_a_finding(self):
        code, reason = GATE.verdict(REUSED_LOG, DIGEST, None)
        self.assertEqual(code, GATE.FINDINGS)
        self.assertIn('was not written', reason)

    def test_a_model_that_came_back_different_is_a_finding(self):
        code, reason = GATE.verdict(REUSED_LOG, DIGEST, OTHER)
        self.assertEqual(code, GATE.FINDINGS)
        self.assertIn('differs', reason)

    def test_the_exit_codes_are_the_ones_the_gate_documents(self):
        self.assertEqual((GATE.CLEAN, GATE.FINDINGS, GATE.UNREADABLE), (0, 1, 2))


class MarkerTest(unittest.TestCase):
    """The marker of Gradle — its wording is not ours, and it may change."""

    def test_the_current_wording_is_recognised(self):
        self.assertTrue(GATE._reused(REUSED_LOG))

    def test_the_wording_of_other_gradle_versions_is_recognised(self):
        self.assertTrue(GATE._reused('Reusing configuration cache.\n'))

    def test_a_log_without_the_marker_is_not_a_reuse(self):
        self.assertFalse(GATE._reused(NOT_REUSED_LOG))

    def test_an_empty_log_is_not_a_reuse(self):
        self.assertFalse(GATE._reused(''))


if __name__ == '__main__':
    unittest.main()
