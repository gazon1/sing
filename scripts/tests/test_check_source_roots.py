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

    def make_dir(self, relative: str) -> None:
        """Give the checkout a directory."""
        (self.root / relative).mkdir(parents=True, exist_ok=True)

    def source_dir(self, module: str, source_set: str) -> None:
        """Give a source set the directory the build compiles it from."""
        self.make_dir(f'{module}/src/{source_set}/kotlin')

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

    def _conditional_directory(self, *, active: bool, declared: bool) -> None:
        self.fixture.excluded.append(
            ':app\tmain\tapp/src/pro/kotlin\t:pro\tcompiled by pro CI, excluded from the selector',
        )
        self.fixture.source_dir('app', 'pro')
        self.fixture.make_dir('pro')
        self.fixture.excluded.append(':pro\tnot mapped by decision\tconditional module')
        if declared:
            self.fixture.model[-1] += ',app/src/pro/kotlin'
        if active:
            self.fixture.model.append(':pro\tpro\t-\t-\t-')

    def test_a_conditional_directory_is_judged_in_both_builds(self):
        self._conditional_directory(active=False, declared=False)
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.fixture.model[-1] += ',app/src/pro/kotlin'
        self.fixture.model.append(':pro\tpro\t-\t-\t-')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('Conditional compiled directories excluded from the selector', result.stdout)
        self.assertIn('app/src/pro/kotlin', result.stdout)

    def test_a_conditional_directory_cannot_be_silently_omitted_or_added(self):
        self._conditional_directory(active=True, declared=False)
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('must be declared exactly when', result.stdout)
        self.fixture.model.pop()
        self.fixture.model[-1] += ',app/src/pro/kotlin'
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('must be declared exactly when', result.stdout)

    def test_a_conditional_exclusion_does_not_hide_other_directories(self):
        self._conditional_directory(active=True, declared=True)
        self.fixture.source_dir('app', 'other')
        self.fixture.model[-2] += ',app/src/other/kotlin'
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('app/src/other/kotlin', result.stdout)

    def test_conditional_directory_may_be_absent_only_in_the_free_build(self):
        self._conditional_directory(active=False, declared=False)
        shutil.rmtree(self.fixture.root / 'app/src/pro')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.fixture.model[-1] += ',app/src/pro/kotlin'
        self.fixture.model.append(':pro\tpro\t-\t-\t-')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn('Conditional directory `app/src/pro/kotlin` does not exist', result.stdout)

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

    def test_a_production_source_set_that_holds_no_code_needs_no_root(self) -> None:
        """The build declares the source set; the checkout holds no code.

        `:mvi` declares `androidMain`, and the directory is not there. There
        is nothing to map, and the inventory that leaves it out is right —
        but the verdict has to SAY that it was checked.
        """
        self.fixture.model.append(
            ':core-base\tcore-base\tnativeMain\tyes\tcore-base/src/nativeMain/kotlin'
        )
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn('Missing:', result.stdout)

    def test_the_verdict_names_the_source_sets_that_hold_no_code(self) -> None:
        """An absent root has to be a checked fact and not a silence."""
        self.fixture.model.append(
            ':core-base\tcore-base\tnativeMain\tyes\tcore-base/src/nativeMain/kotlin'
        )
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('hold no code', result.stdout)
        self.assertIn(':core-base / nativeMain', result.stdout)
        self.assertIn('core-base/src/nativeMain/kotlin', result.stdout)

    def test_an_entry_for_a_source_set_that_holds_no_code_is_invalid(self) -> None:
        """The inventory maps a root the build has no code for."""
        self.fixture.model.append(
            ':core-base\tcore-base\tnativeMain\tyes\tcore-base/src/nativeMain/kotlin'
        )
        self.fixture.roots.append(
            ':core-base\tnativeMain\tcore-base/src/nativeMain\tcommonMain'
        )
        self.fixture.make_dir('core-base/src/nativeMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn(':core-base / nativeMain', result.stdout)
        self.assertIn('and that directory is not there', result.stdout)

    def test_a_custom_source_set_of_the_production_compilation_is_required(self) -> None:
        """A source set the build attaches to its production compilation.

        The name of a source set says nothing: `customMain` is production
        because the build compiles it into the production code, and a
        production source set that holds code has to be in the inventory.
        """
        self.fixture.model.append(
            ':core-base\tcore-base\tcustomMain\tyes\tcore-base/src/customMain/kotlin'
        )
        self.fixture.source_dir('core-base', 'customMain')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Missing:', result.stdout)
        self.assertIn(':core-base / customMain', result.stdout)

    def test_a_test_source_set_is_not_required(self) -> None:
        """`commonTest` holds tests; the inventory maps production code."""
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn(':core-base / commonTest', result.stdout)

    def test_a_jvm_module_is_judged_by_its_own_source_sets(self) -> None:
        """A Kotlin/JVM module: `main` is production and `test` is not."""
        self.fixture.model.append(':cli\tcli\tmain\tyes\tcli/src/main/kotlin')
        self.fixture.model.append(':cli\tcli\ttest\tno\tcli/src/test/kotlin')
        self.fixture.make_dir('cli/src/main/kotlin')
        self.fixture.make_dir('cli/src/test/kotlin')
        self.fixture.roots.append(':cli\tmain\tcli/src/main\t-')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_the_test_source_set_of_a_jvm_module_is_not_production(self) -> None:
        """`test` holds tests, and the inventory does not map it."""
        self.fixture.model.append(':cli\tcli\tmain\tyes\tcli/src/main/kotlin')
        self.fixture.model.append(':cli\tcli\ttest\tno\tcli/src/test/kotlin')
        self.fixture.make_dir('cli/src/main/kotlin')
        self.fixture.make_dir('cli/src/test/kotlin')
        self.fixture.roots.append(':cli\tmain\tcli/src/main\t-')
        self.fixture.roots.append(':cli\ttest\tcli/src/test\t-')
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn(':cli / test', result.stdout)
        # The refusal is the BUILD's answer: the model says the source set
        # is not production, and the judge says so. The name of the source
        # set is not read — the loader does not guess what production code is.
        self.assertIn('does not compile it into production code', result.stdout)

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
        self.fixture.excluded.append(
            ':extra\tnot mapped by decision\tthe module is not application code',
        )
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


    def test_an_exclusion_with_the_unfinished_category_is_invalid(self) -> None:
        """'not mapped yet' is not an exclusion: it is work that is not done."""
        self.fixture.model.append(':extra\textra\tmain\tyes\textra/src/main/kotlin')
        self.fixture.source_dir('extra', 'main')
        self.fixture.excluded.append(
            ':extra\tnot mapped yet\tthe module is not application code',
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn(':extra (not mapped yet)', result.stdout)
        self.assertIn('it is work that is not done', result.stdout)

    def test_an_exclusion_that_claims_no_production_code_is_checked(self) -> None:
        """The build compiles the module into production code, so the claim is false."""
        self.fixture.model.append(':extra\textra\tmain\tyes\textra/src/main/kotlin')
        self.fixture.source_dir('extra', 'main')
        self.fixture.excluded.append(
            ':extra\tno production code\tthe module holds no application code',
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn(':extra (no production code)', result.stdout)
        self.assertIn('so the module holds some', result.stdout)

    def test_a_module_left_out_by_decision_is_named_in_the_verdict(self) -> None:
        """A green gate still says which production code the selector does not map."""
        self.fixture.model.append(':extra\textra\tmain\tyes\textra/src/main/kotlin')
        self.fixture.source_dir('extra', 'main')
        self.fixture.excluded.append(
            ':extra\tnot mapped by decision\ta command line tool',
        )
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('modules the selector does not map, on purpose', result.stdout)
        self.assertIn(':extra (not mapped by decision) - a command line tool', result.stdout)

    def test_an_exclusion_for_a_module_behind_a_flag_is_not_stale(self) -> None:
        """A module this build does not have is judged by the build that has it."""
        self.fixture.make_dir('flagged')
        self.fixture.excluded.append(
            ':flagged\tnot mapped by decision\tthe module is behind a flag',
        )
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn('Stale:', result.stdout)

    def test_an_exclusion_for_a_module_the_build_lacks_is_stale(self) -> None:
        """An exclusion of a module nobody has is a leftover."""
        self.fixture.excluded.append(
            ':ghost\tnot mapped by decision\tthe module is not there',
        )
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Stale:', result.stdout)
        self.assertIn(':ghost', result.stdout)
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

    def test_a_root_that_lies_inside_the_code_of_another_source_set_is_invalid(self) -> None:
        """The other way round: the root reaches INTO the code of another set.

        The root is not a parent of the code of another source set — it is
        inside it, and it maps that code as well.
        """
        self.fixture.model.append(':core-base\tcore-base\tlegacy\tno\tcore-base/src/commonMain')
        self.fixture.roots = [
            ':core-base\tcommonMain\tcore-base/src/commonMain/kotlin\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('lies inside the code of', result.stdout)
        self.assertIn('legacy', result.stdout)

    def test_a_root_of_another_module_is_invalid(self) -> None:
        self.fixture.roots = [
            ':core-base\tcommonMain\tapp/src/main\tcommonMain',
        ]
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn('Invalid:', result.stdout)
        self.assertIn('belongs to another module', result.stdout)

    def test_the_ownership_of_a_root_is_the_directory_the_build_names(self) -> None:
        """The model carries the directory of the module, and the judge uses it.

        The directory of a module is the build's fact and not a name spelled
        out of the module path: a module whose project directory is not the
        one its name spells out holds its code where the build says.
        """
        self.fixture.model = [
            ':core-base\telsewhere\tmain\tyes\telsewhere/src/main/kotlin',
        ]
        self.fixture.roots = [':core-base\tmain\telsewhere/src/main\t-']
        self.fixture.make_dir('elsewhere/src/main/kotlin')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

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

    def test_a_model_that_declares_one_source_set_twice_is_unreadable(self) -> None:
        """Two answers to one question: the last one silently won."""
        self.fixture.model.append(
            ':core-base\tcore-base\tcommonMain\tyes\tcore-base/src/commonMain/kotlin'
        )
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('is declared twice', result.stderr)

    def test_a_model_with_two_directories_for_one_module_is_unreadable(self) -> None:
        """A module has one directory, and the model may not say two."""
        self.fixture.model.append(
            ':core-base\telsewhere\tcommonMain\tyes\tcore-base/src/commonMain/kotlin'
        )
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('a module has one directory', result.stderr)

    def test_a_model_row_without_a_source_set_that_names_a_flag_is_unreadable(self) -> None:
        """A module with no source set has no production flag either."""
        self.fixture.model.append(':core-base\tcore-base\t-\tyes\t-')
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('has no production flag either', result.stderr)

    def test_a_model_that_gives_a_module_source_sets_and_a_row_without_one_is_unreadable(self) -> None:
        """A module either has source sets or has none."""
        self.fixture.model.append(':core-base\tcore-base\t-\t-\t-')
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn('declared both with source sets and with a row without one', result.stderr)


if __name__ == '__main__':
    unittest.main()
