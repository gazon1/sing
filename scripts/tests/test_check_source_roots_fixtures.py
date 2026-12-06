#!/usr/bin/env python3
"""Tests for check-source-roots-fixtures.py — what the build says about the fixtures.

A gate nobody has seen fail is a gate that is green by accident, so the gate
has a test of its own (see `docs/architecture/registering-a-gate.md`).

Each test builds a throwaway tree — the script takes its root from its own
location, so the tree is the fixture — plants ONE defect in it, and asserts
that the defect is reported and that the exit code says "findings" instead of
"clean".

The fixture is a small build: one module with a production source set, a test
source set, a source set the build declares and the checkout does not hold,
and a directory no source set claims. The MODEL is what the build reports —
every source set with the directories it is compiled from and whether it holds
production code — so every test starts from a build that is true, and a
finding in a test is the defect the test planted.
"""

import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
JUDGE = SCRIPTS / 'check-source-roots-fixtures.py'
READER = SCRIPTS / 'check-source-roots.py'
MODEL_MODULE = SCRIPTS / 'src' / 'source_roots.py'

MODULE = ':scripts:source-roots-fixtures:android'
DIRECTORY = 'scripts/source-roots-fixtures/android'


class Fixture:
    """A throwaway tree the gate script can run over."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        (root / 'scripts' / 'src').mkdir(parents=True)
        (root / 'config').mkdir()
        (root / 'build' / 'source-roots').mkdir(parents=True)
        shutil.copy(JUDGE, root / 'scripts' / JUDGE.name)
        shutil.copy(READER, root / 'scripts' / READER.name)
        shutil.copy(MODEL_MODULE, root / 'scripts' / 'src' / MODEL_MODULE.name)

        self.expectations: list[str] = [
            f'set\t{MODULE}\tmain\tyes',
            f'set\t{MODULE}\ttest\tno',
            f'code\t{MODULE}\tmain\tyes',
            f'code\t{MODULE}\ttest\tyes',
            f'code\t{MODULE}\tqa\tno',
            f'dir\t{MODULE}\t{DIRECTORY}/src/main/kotlin\tyes',
            f'dir\t{MODULE}\t{DIRECTORY}/src/test/kotlin\tno',
            f'absent\t{MODULE}\tfreeTest\tyes',
        ]
        self.model: list[str] = [
            f'{MODULE}\t{DIRECTORY}\tmain\tyes\t{DIRECTORY}/src/main/kotlin',
            f'{MODULE}\t{DIRECTORY}\ttest\tno\t{DIRECTORY}/src/test/kotlin',
            f'{MODULE}\t{DIRECTORY}\tqa\tyes\t{DIRECTORY}/src/qa/kotlin',
        ]
        self.make_dir(f'{DIRECTORY}/src/main/kotlin')
        self.make_dir(f'{DIRECTORY}/src/test/kotlin')

    def make_dir(self, relative: str) -> None:
        """Give the checkout a directory."""
        (self.root / relative).mkdir(parents=True, exist_ok=True)

    def write(self) -> None:
        (self.root / 'config' / 'source-roots-fixtures.tsv').write_text(
            '\n'.join(self.expectations) + '\n' if self.expectations else '',
            encoding='utf-8',
        )
        (self.root / 'build' / 'source-roots' / 'model-fixtures.tsv').write_text(
            '\n'.join(self.model) + '\n' if self.model else '',
            encoding='utf-8',
        )

    def run(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(self.root / 'scripts' / JUDGE.name), *args],
            capture_output=True,
            text=True,
            cwd=self.root,
        )


class SourceRootsFixturesGateTest(unittest.TestCase):
    """The gate, one planted defect at a time."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.fixture = Fixture(pathlib.Path(self._tmp.name))

    def check(self) -> subprocess.CompletedProcess[str]:
        self.fixture.write()
        return self.fixture.run()

    def test_a_matching_model_is_clean(self) -> None:
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('expectations of the fixtures', result.stdout)

    def test_a_quiet_run_says_nothing(self) -> None:
        self.fixture.write()
        result = self.fixture.run('--quiet')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), '')

    def test_a_test_source_set_called_production_is_reported(self) -> None:
        self.fixture.model[1] = (
            f'{MODULE}\t{DIRECTORY}\ttest\tyes\t{DIRECTORY}/src/test/kotlin'
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('the build calls it production', result.stdout)
        self.assertIn(f'{MODULE} / test', result.stdout)

    def test_a_source_set_that_holds_no_code_is_reported(self) -> None:
        self.fixture.expectations[2] = f'code\t{MODULE}\tmain\tno'
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('holds code', result.stdout)

    def test_a_production_directory_that_is_not_one_is_reported(self) -> None:
        self.fixture.model[1] = (
            f'{MODULE}\t{DIRECTORY}\ttest\tno\t{DIRECTORY}/src/test/kotlin'
        )
        self.fixture.expectations[6] = (
            f'dir\t{MODULE}\t{DIRECTORY}/src/test/kotlin\tyes'
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('does not name it', result.stdout)

    def test_a_source_set_the_build_declares_is_reported(self) -> None:
        self.fixture.model.append(
            f'{MODULE}\t{DIRECTORY}\tfreeTest\tno\t{DIRECTORY}/src/freeTest/kotlin',
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('the build declares such a source set', result.stdout)

    def test_a_module_the_build_lacks_is_reported(self) -> None:
        self.fixture.model = [
            ':scripts:source-roots-fixtures:other\tother\tmain\tyes\tother/src/main/kotlin',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('the build has no such module', result.stdout)

    def test_a_source_set_the_build_lacks_is_reported(self) -> None:
        self.fixture.model = [
            f'{MODULE}\t{DIRECTORY}\tmain\tyes\t{DIRECTORY}/src/main/kotlin',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('the build declares no such source set', result.stdout)

    def test_a_missing_model_is_unreadable(self) -> None:
        self.fixture.write()
        (self.fixture.root / 'build' / 'source-roots' / 'model-fixtures.tsv').unlink()
        result = self.fixture.run()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('is missing', result.stderr)

    def test_a_broken_expectation_file_is_unreadable(self) -> None:
        self.fixture.expectations = [f'set\t{MODULE}\tmain']
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('expected 4 tab-separated fields', result.stderr)

    def test_an_unknown_kind_is_unreadable(self) -> None:
        self.fixture.expectations = [f'guess\t{MODULE}\tmain\tyes']
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('the kind must be one of', result.stderr)


if __name__ == '__main__':
    unittest.main()
