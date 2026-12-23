#!/usr/bin/env python3
"""Tests about the model of the build — what Gradle says it has.

The model (`build/source-roots/model.tsv`) is written by the Gradle task
`writeSourceRootsModel`. It is the build's own answer about the modules, the
source sets and the directories they are compiled from — and the facts that
ONLY the build can answer are checked against it here: which source sets
hold production code, and where that code lives.

These tests need the model, so they skip when it is not there and say where
to get it: `./gw writeSourceRootsModel`. The CI job that runs the gate runs
them right after it, with the model at hand — and that step says the model
HAS to be there (`SOURCE_ROOTS_MODEL_REQUIRED=1`), so a skipped test in CI
is a broken pipeline and not a green test that checked nothing.
"""

import importlib.util
import os
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
if str(SCRIPTS / 'src') not in sys.path:
    sys.path.insert(0, str(SCRIPTS / 'src'))

import source_roots  # noqa: E402

ROOT = SCRIPTS.parent


def _judge():
    """The judge, as a module: it is the one that reads the model."""
    script = SCRIPTS / 'check-source-roots.py'
    spec = importlib.util.spec_from_file_location('check_source_roots', script)
    module = importlib.util.module_from_spec(spec)
    # The dataclasses of the model look their own module up in
    # sys.modules, so it has to be there before the code runs.
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


JUDGE = _judge()
MODEL_PATH = ROOT / JUDGE.MODEL_FILE


def _model() -> JUDGE.BuildModel:
    """The model of the build, or the reason the test cannot run."""
    if not MODEL_PATH.is_file():
        message = (
            f'no model of the build: `./gw writeSourceRootsModel` writes '
            f'{JUDGE.MODEL_FILE}'
        )
        # A step that says the model has to be there gets an error and not a
        # skip: a skipped test is a green test that checked nothing.
        if os.environ.get('SOURCE_ROOTS_MODEL_REQUIRED'):
            raise AssertionError(message)
        raise unittest.SkipTest(message)
    return JUDGE.read_model(MODEL_PATH)


class BuildModelTest(unittest.TestCase):
    """What the build says about its own source sets."""

    def setUp(self) -> None:
        self.model = _model()
        self.inventory = source_roots.load(ROOT)
        self.known = {root.key for root in self.inventory.roots}

    def _source_set(self, module: str, name: str) -> JUDGE.BuildSourceSet:
        """The source set of that module, or a failure that says why."""
        build_module = self.model.module(module)
        self.assertIsNotNone(build_module, f'the build has no module {module}')
        build_set = build_module.source_set(name)
        self.assertIsNotNone(build_set, f'{module} has no source set {name}')
        return build_set

    def test_a_multiplatform_module_calls_its_common_code_production(self) -> None:
        """`:shared` is a Kotlin Multiplatform module."""
        self.assertTrue(self._source_set(':shared', 'commonMain').production)

    def test_a_multiplatform_module_calls_its_platform_code_production(self) -> None:
        """The platform source sets are production code as well."""
        for name in ('androidMain', 'jvmMain'):
            self.assertTrue(self._source_set(':shared', name).production, name)

    def test_a_source_set_attached_to_the_production_compilation_is_production(self) -> None:
        """`jvmAndroidMain` is production because the build compiles it so.

        The name of a source set does not decide this: the source set is
        production because it belongs to the compilation the build calls
        `main`.
        """
        self.assertTrue(self._source_set(':shared', 'jvmAndroidMain').production)

    def test_a_test_source_set_is_not_production(self) -> None:
        """The test source sets hold tests, and the inventory does not map them."""
        for name in ('commonTest', 'jvmTest', 'androidHostTest'):
            self.assertFalse(self._source_set(':shared', name).production, name)

    def test_a_source_set_outside_the_production_compilation_is_not_production(self) -> None:
        """`jvmDev` is a source set of the build that holds no production code."""
        self.assertFalse(self._source_set(':shared', 'jvmDev').production)

    def test_a_jvm_module_calls_only_its_main_source_set_production(self) -> None:
        """A Kotlin/JVM module: `main` is production and `test` is not."""
        self.assertTrue(self._source_set(':adr-cli', 'main').production)
        self.assertFalse(self._source_set(':adr-cli', 'test').production)

    def test_an_android_module_calls_its_shipped_source_sets_production(self) -> None:
        """An Android module: the base one and the variant ones are production.

        A VARIANT is what the build ships: `debug` and `release` are compiled
        into the variants of the application, so the code in them is
        production code - and a change in `androidApp/src/debug` has to select
        the tests that can break because of it.

        The TEST source sets are not: a variant never compiles from them.
        """
        for name in ('main', 'debug', 'release'):
            self.assertTrue(self._source_set(':androidApp', name).production, name)
        for name in (
            'androidTest',
            'androidTestDebug',
            'test',
            'testDebug',
            'testFixtures',
        ):
            self.assertFalse(self._source_set(':androidApp', name).production, name)

    def test_the_model_names_the_directory_of_every_module(self) -> None:
        """The directory of a module is a fact of the build, and it is there."""
        for module in self.model.modules:
            self.assertTrue(module.directory, f'{module.path} names no directory')
            self.assertTrue(
                (ROOT / module.directory).is_dir(),
                f'{module.path} names the directory {module.directory}, which is not there',
            )

    def test_no_production_source_set_of_a_mapped_module_is_missing(self) -> None:
        """A platform root that drops out of the inventory is a silent hole.

        Which source sets hold production code is the BUILD's answer, and the
        build reports it in the model the Gradle task writes. The check is
        against that model and not against a rule in Python — so the test
        needs the model, and says where to get it when there is none.
        """
        mapped = {root.module for root in self.inventory.roots}
        for module in self.model.modules:
            if module.path not in mapped:
                continue
            for build_set in module.production_source_sets():
                if not build_set.has_code(ROOT):
                    continue
                self.assertIn(
                    (module.path, build_set.name),
                    self.known,
                    f'{module.path} / {build_set.name} holds production code '
                    'and is not in the inventory',
                )

    def test_a_production_source_set_that_holds_no_code_is_not_in_the_inventory(self) -> None:
        """The absence of a root has to be a fact, and the build says so.

        `:mvi` declares `androidMain` and `jvmMain`, and the directories are
        not there: there is no code to map, and the inventory leaves them out.
        """
        for name in ('androidMain', 'jvmMain'):
            build_set = self._source_set(':mvi', name)
            self.assertTrue(build_set.production, name)
            self.assertTrue(build_set.directories, name)
            self.assertFalse(build_set.has_code(ROOT), name)
            self.assertNotIn((':mvi', name), self.known, name)

    def test_every_root_belongs_to_the_module_the_build_names(self) -> None:
        """The root of a source set lives inside the module it names.

        The ownership is decided by the directory the BUILD reports, and not
        by a name spelled out of the module path.
        """
        for source_root in self.inventory.roots:
            module = self.model.module(source_root.module)
            self.assertIsNotNone(module, source_root.label)
            self.assertTrue(
                source_roots.root_belongs_to_directory(module.directory, source_root.path),
                f'{source_root.label} names a root that belongs to another module',
            )


class ModelContractTest(unittest.TestCase):
    """The rules the model file holds, whatever the build says.

    These tests do not need the model of the build: they check the CONTRACT
    of the file the build writes, so they run everywhere — including the lane
    that has no Gradle home.
    """

    def _read(self, text: str) -> JUDGE.BuildModel:
        """The model of a text, read the way the judge reads it."""
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / 'model.tsv'
            path.write_text(text, encoding='utf-8')
            return JUDGE.read_model(path)

    def test_a_module_without_source_sets_is_declared_once(self) -> None:
        """A module with no source sets of its own is ONE row."""
        with self.assertRaises(source_roots.InventoryError) as caught:
            self._read(':tools\ttools\t-\t-\t-\n:tools\ttools\t-\t-\t-\n')
        self.assertIn('declared twice without a source set', str(caught.exception))

    def test_a_module_without_source_sets_is_not_declared_with_one(self) -> None:
        """A module is either a module with source sets or a module without."""
        with self.assertRaises(source_roots.InventoryError) as caught:
            self._read(':tools\ttools\t-\t-\t-\n:tools\ttools\tmain\tyes\ttools/src/main\n')
        self.assertIn(
            'declared both with source sets and with a row without one',
            str(caught.exception),
        )

    def test_a_module_without_source_sets_is_readable(self) -> None:
        """The row of a module without source sets is a row, not a hole."""
        model = self._read(':tools\ttools\t-\t-\t-\n')
        self.assertEqual([module.path for module in model.modules], [':tools'])
        self.assertEqual(model.module(':tools').source_sets, ())


if __name__ == '__main__':
    unittest.main()
