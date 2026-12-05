#!/usr/bin/env python3
"""Tests for the gate-tooling preflight.

The preflight is a diagnostic: its job is to fail loudly, with the name of
the missing tool and the command that installs it. A diagnostic that cannot
be exercised is a diagnostic nobody knows still works, so these tests build
a fixture tree, point the script at it, and check both of its verdicts.

The hk version lockstep is checked the way it is used: by the exit code of
the script itself. A test that reads two strings and asserts that they
differ proves that the reader reads — not that the check acts.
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

#: The tools the preflight looks for on PATH. The fixture stubs answer to
#: their name and do nothing else: the preflight asks whether a tool is
#: there, not what the tool does.
TOOLS = ('lychee', 'yamllint', 'actionlint', 'shellcheck', 'ktlint', 'rumdl')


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
        self.root = pathlib.Path(root).resolve()
        ci = self.root / 'scripts' / 'ci'
        ci.mkdir(parents=True, exist_ok=True)
        shutil.copy(SCRIPT, ci / SCRIPT.name)
        self._stub_the_tools()

    def _stub_the_tools(self) -> None:
        """The tools the preflight looks for, and the sgate of this tree.

        The sgate the preflight wants is the one that serves this checkout:
        importable from `scripts/src/`, and saying so when asked where it
        lives. The stub says the fixture's root, which is the checkout the
        preflight is looking at.
        """
        self.bin_dir = self.root / 'stub-bin'
        self.bin_dir.mkdir(exist_ok=True)
        for tool in TOOLS:
            self._stub(tool, '#!/bin/sh\nexit 0\n')
        self._stub('sgate', '#!/bin/sh\necho ' + str(self.root) + '\n')
        package = self.root / 'scripts' / 'src' / 'sgate'
        package.mkdir(parents=True, exist_ok=True)
        (package / '__init__.py').write_text('', encoding='utf-8')

    def _stub(self, name: str, body: str) -> None:
        path = self.bin_dir / name
        path.write_text(body, encoding='utf-8')
        path.chmod(0o755)

    def write_hk_versions(self, mise: str, pkl: str) -> None:
        (self.root / 'mise.toml').write_text(
            '[tools]\nhk = "' + mise + '"\n', encoding='utf-8'
        )
        (self.root / 'hk.pkl').write_text(
            'amends "hk@' + pkl + '#fixture"\n', encoding='utf-8'
        )

    def write_hk_version_in_mise(self, mise: str) -> None:
        (self.root / 'mise.toml').write_text(
            '[tools]\nhk = "' + mise + '"\n', encoding='utf-8'
        )

    def write_hk_version_in_pkl(self, pkl: str) -> None:
        (self.root / 'hk.pkl').write_text(
            'amends "hk@' + pkl + '#fixture"\n', encoding='utf-8'
        )

    def run(self, path: str | None = None) -> subprocess.CompletedProcess:
        """The script, run over the fixture.

        Without a PATH of its own the run has the stub tools on PATH and the
        fixture's sgate importable — the state in which the preflight has
        nothing to complain about except the hk versions.
        """
        env = dict(os.environ)
        env['PATH'] = path if path is not None else str(self.bin_dir)
        env['PYTHONPATH'] = str(self.root / 'scripts' / 'src')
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

        self.assertIn('scripts/ci/setup-local-tools.py', result.stderr)


class HkVersionLockstep(unittest.TestCase):
    """The hk version lockstep, as the preflight behaves — not as it reads.

    Every test here runs the script and reads its exit code: a mismatch has
    to fail the preflight, versions that agree have to let it pass, and a
    version that cannot be compared has to say so.
    """

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = pathlib.Path(self._tmp.name)
        self.fixture = PreflightFixture(self.root)
        self.module = load_module(self.root)

    def test_the_two_versions_are_read_from_the_tree(self):
        self.fixture.write_hk_versions('mise-version', 'pkl-version')

        self.assertEqual(self.module.hk_versions(), ('mise-version', 'pkl-version'))

    def test_a_mismatch_fails_the_preflight(self):
        self.fixture.write_hk_versions('9.9.9', '8.8.8')

        result = self.fixture.run()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('hk version mismatch', result.stderr)
        self.assertIn('9.9.9', result.stderr)
        self.assertIn('8.8.8', result.stderr)

    def test_versions_that_agree_let_the_preflight_pass(self):
        self.fixture.write_hk_versions('9.9.9', '9.9.9')

        result = self.fixture.run()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('all present', result.stdout)

    def test_a_missing_mise_toml_is_reported(self):
        self.fixture.write_hk_version_in_pkl('9.9.9')

        result = self.fixture.run()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('mise.toml', result.stderr)

    def test_a_missing_hk_pkl_is_reported(self):
        self.fixture.write_hk_version_in_mise('9.9.9')

        result = self.fixture.run()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('hk.pkl', result.stderr)

    def test_a_version_that_is_not_a_version_is_reported(self):
        self.fixture.write_hk_versions('latest', 'latest')

        result = self.fixture.run()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('not a version', result.stderr)
        self.assertIn('latest', result.stderr)


if __name__ == '__main__':
    unittest.main()
