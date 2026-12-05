#!/usr/bin/env python3
"""Tests for check-source-roots.py — the inventory against the build.

A gate nobody has seen fail is a gate that is green by accident, so the gate
has a test of its own (see `docs/architecture/registering-a-gate.md`).

Each test builds a throwaway tree — the script takes its root from its own
location, so the tree is the fixture — plants ONE defect in it, and asserts
that the defect is reported and that the exit code says "findings" instead
of "clean".

The fixture is a small build: two modules, four production roots, a test
source set and a variant source set. The MODEL is what the build reports —
every source set with the directories it is compiled from and whether it
holds production code — so every test starts from a build that is true, and
a finding in a test is the defect the test planted.
"""

import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
SCRIPT = SCRIPTS / 'check-source-roots.py'
MODEL_MODULE = SCRIPTS / 'src' / 'source_roots.py'


class Fixture:
    """A throwaway tree the gate script can run over."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        (root / 'scripts' / 'src').mkdir(parents=True)
        (root / 'config').mkdir()
        (root / 'build' / 'source-roots').mkdir(parents=True)
        shutil.copy(SCRIPT, root / 'scripts' / SCRIPT.name)
        shutil.copy(MODEL_MODULE, root / 'scripts' / 'src' / MODEL_MODULE.name)

        self.roots: list[str] = [
            ':core-base\tcommonMain\tcore-base/src/commonMain\tcommonMain',
            ':core-base\tandroidMain\tcore-base/src/androidMain\tcommonMain',
            ':core-base\tjvmMain\tcore-base/src/jvmMain\tcommonMain',
            ':app\tmain\tapp/src/main\t-',
        ]
        self.excluded: list[str] = []
        self.model: list[str] = [
            ':core-base\tcore-base\tcommonMain\tyes\tcore-base/src/commonMain/kotlin',
            ':core-base\tcore-base\tandroidMain\tyes\tcore-base/src/androidMain/kotlin',
            ':core-base\tcore-base\tjvmMain\tyes\tcore-base/src/jvmMain/kotlin',
            ':core-base\tcore-base\tcommonTest\tno\tcore-base/src/commonTest/kotlin',
            ':core-base\tcore-base\tdebug\tno\tcore-base/src/debug/kotlin',
            ':app\tapp\tmain\tyes\tapp/src/main/kotlin',
        ]
        for module, source_set in (
            ('core-base', 'commonMain'),
            ('core-base', 'androidMain'),
            ('core-base', 'jvmMain'),
            ('core-base', 'commonTest'),
            ('core-base', 'debug'),
            ('app', 'main'),
        ):
            self.source_dir(module, source_set)

    def write(self) -> None:
        (self.root / 'config' / 'source-roots.tsv').write_text(
            '\n'.join(self.roots) + '\n' if self.roots else '',
            encoding='utf-8',
        )
        (self.root / 'config' / 'source-roots-excluded.tsv').write_text(
            '\n'.join(self.excluded) + '\n' if self.excluded else '',
            encoding='utf-8',
        )
        (self.root / 'build' / 'source-roots' / 'model.tsv').write_text(
            '\n'.join(self.model) + '\n' if self.model else '',
            encoding='utf-8',
        )

    def source_dir(self, module: str, source_set: str) -> None:
        """Give a source set the directory the build compiles it from."""
        (self.root / module / 'src' / source_set / 'kotlin').mkdir(
            parents=True,
            exist_ok=True,
        )

    def run(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(self.root / 'scripts' / 'check-source-roots.py'), *args],
            capture_output=True,
            text=True,
            cwd=self.root,
        )


class SourceRootsGateTest(unittest.TestCase):
    """The gate, one planted defect at a time."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.fixture = Fixture(pathlib.Path(self._tmp.name))

    def check(self) -> subprocess.CompletedProcess[str]:
        self.fixture.write()
        return self.fixture.run()

    def test_a_matching_inventory_is_clean(self) -> None:
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('matches the build', result.stdout)

    def test_a_quiet_run_says_nothing(self) -> None:
        self.fixture.write()
        result = self.fixture.run('--quiet')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), '')

    def test_a_production_source_set_without_an_entry_is_missing(self) -> None:
        self.fixture.model.append(
            ':core-base\tcore-base\tnativeMain\tyes\tcore-base/src/nativeMain/kotlin'
        )
        self.fixture.source_dir('core-base', 'nativeMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Missing:', result.stdout)
        self.assertIn(':core-base / nativeMain', result.stdout)

    def test_a_module_the_build_has_and_the_inventory_ignores_is_missing(self) -> None:
        self.fixture.model.append(':extra\textra\tmain\tyes\textra/src/main/kotlin')
        self.fixture.source_dir('extra', 'main')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(':extra', result.stdout)
        self.assertIn('neither maps it nor excludes it', result.stdout)

    def test_an_excluded_module_is_not_missing(self) -> None:
        self.fixture.model.append(':extra\textra\tmain\tyes\textra/src/main/kotlin')
        self.fixture.source_dir('extra', 'main')
        self.fixture.excluded.append(':extra\tthe module is not application code')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_an_entry_for_a_module_the_build_lacks_is_stale(self) -> None:
        self.fixture.roots.append(':ghost\tcommonMain\tghost/src/commonMain\tcommonMain')
        self.fixture.source_dir('ghost', 'commonMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Stale:', result.stdout)
        self.assertIn(':ghost / commonMain', result.stdout)

    def test_an_entry_for_a_source_set_the_build_lacks_is_stale(self) -> None:
        self.fixture.roots.append(':core-base\tghostMain\tcore-base/src/ghostMain\tcommonMain')
        self.fixture.source_dir('core-base', 'ghostMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Stale:', result.stdout)
        self.assertIn(':core-base / ghostMain', result.stdout)
        self.assertIn('no such source set', result.stdout)

    def test_a_source_set_the_build_calls_a_variant_is_invalid(self) -> None:
        """The build says `debug` is a variant, and a variant is not production."""
        self.fixture.roots.append(':core-base\tdebug\tcore-base/src/debug\tcommonMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn(':core-base / debug', result.stdout)
        self.assertIn('does not compile it into production code', result.stdout)

    def test_a_root_that_does_not_hold_the_code_the_build_compiles_is_invalid(self) -> None:
        """The root has to hold the directory the build compiles the source set from."""
        self.fixture.roots = [
            ':core-base\tcommonMain\tcore-base/src/androidMain\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('core-base/src/commonMain/kotlin', result.stdout)
        self.assertIn('is not inside', result.stdout)

    def test_a_root_that_holds_the_code_of_another_source_set_is_invalid(self) -> None:
        """A root that holds two source sets maps both of them at once."""
        self.fixture.roots = [
            ':core-base\tcommonMain\tcore-base/src\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('also holds the code of', result.stdout)
        self.assertIn('androidMain', result.stdout)

    def test_a_root_of_another_module_is_invalid(self) -> None:
        self.fixture.roots = [
            ':core-base\tcommonMain\tapp/src/main\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('belongs to another module', result.stdout)

    def test_a_root_that_leaves_the_repository_is_invalid(self) -> None:
        self.fixture.roots = [
            ':core-base\tcommonMain\t../elsewhere\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('must not leave the repository', result.stdout)

    def test_an_absolute_root_is_invalid(self) -> None:
        self.fixture.roots = [
            ':core-base\tcommonMain\t/etc\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('must be relative to the repository root', result.stdout)

    def test_a_malformed_entry_is_reported(self) -> None:
        self.fixture.roots.append(':core-base\tcommonMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('expected 4 tab-separated fields', result.stdout)

    def test_a_declared_twice_root_is_reported(self) -> None:
        self.fixture.roots.append(':core-base\tcommonMain\tcore-base/src/commonMain\tcommonMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('is declared twice', result.stdout)

    def test_a_deleted_inventory_is_reported(self) -> None:
        self.fixture.write()
        (self.fixture.root / 'config' / 'source-roots.tsv').unlink()
        result = self.fixture.run()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('source-roots.tsv is missing', result.stdout)

    def test_a_missing_model_is_unreadable(self) -> None:
        self.fixture.write()
        (self.fixture.root / 'build' / 'source-roots' / 'model.tsv').unlink()
        result = self.fixture.run()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('the build model', result.stderr)

    def test_a_malformed_model_is_unreadable(self) -> None:
        self.fixture.model.append(':core-base\tcore-base')
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('The build model cannot be read', result.stderr)


if __name__ == '__main__':
    unittest.main()
