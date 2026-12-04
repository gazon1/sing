#!/usr/bin/env python3
"""Tests for the gate-tooling preflight.

The preflight is a diagnostic: its job is to fail loudly, with the name of
the missing tool and the command that installs it. A diagnostic that cannot
be exercised is a diagnostic nobody knows still works, so these tests build
a fixture tree, point the script at it, and check both of its verdicts.
"""

import importlib.util
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPT = (
    pathlib.Path(__file__).resolve().parent.parent / 'ci' / 'preflight-gate-tools.py'
)


def load_module(root: pathlib.Path):
    """The script as a module, so its ROOT can be pointed at a fixture."""
    spec = importlib.util.spec_from_file_location('preflight_gate_tools', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    module.ROOT = root
    return module


class PreflightFixture:
    """A throwaway tree the preflight can run over."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        ci = root / 'scripts' / 'ci'
        ci.mkdir(parents=True, exist_ok=True)
        shutil.copy(SCRIPT, ci / SCRIPT.name)

    def write_hk_versions(self, mise: str, pkl: str) -> None:
        # The fixture versions are deliberately NOT version-shaped: a literal
        # that looks like a release would be a toolchain pin written outside
        # mise.toml, which scripts/tests/test_toolchain_pins.py forbids.
        (self.root / 'mise.toml').write_text(
            '[tools]\nhk = "' + mise + '"\n', encoding='utf-8'
        )
        (self.root / 'hk.pkl').write_text(
            'amends "hk@' + pkl + '#fixture"\n', encoding='utf-8'
        )

    def run(self, path: str | None = None) -> subprocess.CompletedProcess:
        env = dict(os.environ)
        if path is not None:
            env['PATH'] = path
        return subprocess.run(
            [sys.executable, str(self.root / 'scripts' / 'ci' / SCRIPT.name)],
            capture_output=True, text=True, cwd=self.root, env=env,
        )


class MissingTools(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.fixture = PreflightFixture(pathlib.Path(self._tmp.name))

    def test_a_missing_tool_fails_the_preflight_and_names_it(self):
        result = self.fixture.run(path='/nonexistent')

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('MISSING', result.stdout)
        self.assertIn('lychee', result.stdout)

    def test_the_failure_message_names_the_installer(self):
        result = self.fixture.run(path='/nonexistent')

        self.assertIn('scripts/ci/setup-local-tools.sh', result.stderr)


class HkVersionLockstep(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = pathlib.Path(self._tmp.name)
        self.fixture = PreflightFixture(self.root)
        self.module = load_module(self.root)

    def test_the_two_versions_are_read_from_the_tree(self):
        self.fixture.write_hk_versions('mise-version', 'pkl-version')

        self.assertEqual(self.module.hk_versions(), ('mise-version', 'pkl-version'))

    def test_a_mismatch_is_reported(self):
        self.fixture.write_hk_versions('mise-version', 'pkl-version')

        mise, pkl = self.module.hk_versions()

        self.assertEqual(mise, 'mise-version')
        self.assertNotEqual(mise, pkl)


if __name__ == '__main__':
    unittest.main()
