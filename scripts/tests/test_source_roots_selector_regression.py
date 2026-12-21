#!/usr/bin/env python3
"""The regression test of #3381: a change in a production root selects tests.

The affected-test selector reads the production roots from ONE inventory
(config/source-roots.tsv), and the Gradle task checks that inventory against
the build. Those are two halves of a promise, and this test is the promise
itself:

    a change in androidApp/src/debug/Foo.kt
        -> the production root is found
        -> the selector gets the root
        -> the tests that the change can break are selected

Before the inventory carried the Android source sets, a change in
androidApp/src/debug selected NOTHING. That is the failure mode of a hole in
the map: not a red build, but a SMALLER selection — the change looks
harmless, and the gate that would have said otherwise never runs.

The test runs against THIS repository and not against a synthetic tree: the
roots it reads are the roots the build has, and the tests it selects are the
tests this repository has.
"""

import importlib.util
import pathlib
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS / 'src'))
sys.path.insert(0, str(SCRIPTS))

import source_roots  # noqa: E402 — the path entry above is the reason for the late import

_spec = importlib.util.spec_from_file_location(
    'test_impact_map', SCRIPTS / 'test-impact-map.py'
)
impact = importlib.util.module_from_spec(_spec)
sys.modules['test_impact_map'] = impact
_spec.loader.exec_module(impact)

#: The root the scenario is about: the debug source set of the Android
#: application. It is a production root — AGP compiles the debug variant from
#: it — and a change in it can break the gates that read the tree.
DEBUG_ROOT = 'androidApp/src/debug'

#: A file in that root. The name does not matter: what matters is the root
#: it is in.
DEBUG_FILE = f'{DEBUG_ROOT}/kotlin/com/singularity/todo/Foo.kt'


class DebugRootSelectionTest(unittest.TestCase):
    """The scenario, end to end: a change in the debug root selects tests."""

    def test_the_inventory_carries_the_debug_root(self) -> None:
        """The root is written down, and it is a root that holds code."""
        entries = [
            source_root
            for source_root in impact.INVENTORY.roots
            if source_root.path == DEBUG_ROOT
        ]
        self.assertEqual(
            len(entries),
            1,
            f'the inventory does not carry {DEBUG_ROOT}',
        )
        self.assertEqual(entries[0].module, ':androidApp')
        self.assertEqual(entries[0].source_set, 'debug')
        self.assertTrue(
            (ROOT / DEBUG_ROOT).is_dir(),
            f'{DEBUG_ROOT} is not a directory of this checkout',
        )

    def test_the_selector_gets_the_root(self) -> None:
        """A file in the root is production code of the repository."""
        self.assertIn(f'{DEBUG_ROOT}/', impact.PRODUCTION_SOURCE_DIRS)
        self.assertTrue(impact._is_production(DEBUG_FILE))

    def test_a_change_in_the_root_selects_tests(self) -> None:
        """The change selects the tests it can break."""
        selected, reasons = impact.map_tests([DEBUG_FILE], impact.test_classes())
        self.assertTrue(
            selected,
            f'a change in {DEBUG_FILE} selects no test class — the map is '
            f'narrow in the direction that hides a broken change',
        )
        # The reasons name the class first and the change after it:
        # '<class> — <changed file> — <why>'.
        self.assertTrue(
            any(DEBUG_FILE in reason for reason in reasons),
            f'no reason names the changed file: {reasons}',
        )

    def test_a_path_that_only_looks_like_the_root_is_not_production(self) -> None:
        """A root that is a PREFIX of another path does not make it production."""
        lookalike = 'androidApp/src/maintenance/kotlin/com/singularity/todo/Foo.kt'
        self.assertFalse(impact._is_production(lookalike))
        selected, _ = impact.map_tests([lookalike], impact.test_classes())
        self.assertEqual(selected, [])


#: The scenarios of the selector, end to end: a change in a production root,
#: and the ACTUAL list of the tests it selects.
#:
#: The expected list is NOT hardcoded. It is computed from the repository's own
#: test classes, so the assertion says what the rule is — "a change in this
#: root selects the tree-wide gates and the tests of its scope" — and not what
#: the repository happens to contain today. A hardcoded list has to be edited
#: every time a test class is added, and an edited list stops being a check.
SCENARIOS: tuple[tuple[str, str], ...] = (
    (
        'the desktop application',
        'desktopApp/src/main/kotlin/com/singularity/todo/core/refresh/Foo.kt',
    ),
    (
        'a KMP module',
        'core-base/src/commonMain/kotlin/com/singularity/todo/core/base/Foo.kt',
    ),
    (
        'a build type source set',
        'androidApp/src/debug/kotlin/com/singularity/todo/Foo.kt',
    ),
    (
        'the Android application',
        'androidApp/src/main/kotlin/com/singularity/todo/core/refresh/Foo.kt',
    ),
    (
        'the MCP server',
        'mcp-server/src/main/kotlin/com/singularity/todo/Foo.kt',
    ),
)

#: A production file that no tree of the map reads: the manifest of the
#: Android application. It is production code of the repository, and it is in
#: no tree — the tree of the Android resources is `androidApp/src/main/res`,
#: and the manifest is beside it.
MANIFEST_FILE = 'androidApp/src/main/AndroidManifest.xml'

#: A Java file in a production root: production code that the Kotlin rules
#: cannot read. The file itself does not exist in this repository — there is
#: no Java in it — but the ROOT does, and the root is what the promise is
#: about: a Java file added to it tomorrow has to select the same tests.
JAVA_FILE = 'shared/src/jvmMain/java/com/singularity/todo/core/auth/oauth/SomeService.java'

#: A resource in a production root — a real file of this repository, and one
#: that changes what the application shows.
RESOURCE_FILE = 'shared/src/commonMain/composeResources/values/strings.xml'

#: A build file: the tree of the build files is its own tree, and the gates
#: that read it are the ones that have to run.
BUILD_FILE = 'shared/build.gradle.kts'


def expected_for(path: str, tests: list) -> set[str]:
    """The tests a change in this production file selects, by the rule.

    The rule of a production source file: the tree-wide gates — the gates that
    read a whole tree — and the tests of the scope the file belongs to.
    """
    tree_wide = {test.qualified_name for test in tests if impact._is_tree_wide(test)}
    scope = impact._scope_from_tail(path.split('/src/', 1)[-1])
    scoped = {test.qualified_name for test in tests if scope and test.scope == scope}
    return tree_wide | scoped


def expected_fallback_for(path: str, tests: list) -> set[str]:
    """The tests a change in a production file the selector cannot read selects.

    The rule of a production file that is not Kotlin: the tests of the module
    that owns it and of the modules that compile against it, plus the gates
    that read a whole tree.
    """
    module = impact.INVENTORY.module_of(path)
    reach = impact._reach_of(module) if module else set()
    return {
        test.qualified_name
        for test in tests
        if test.module in reach or impact._is_tree_wide(test)
    }


class ProductionRootScenariosTest(unittest.TestCase):
    """The scenarios of #3381: a change in a production root selects tests.

    The assertion is about the ACTUAL list, not about the fact that the list
    is not empty: a selection that is not empty but is the wrong one is just
    as wrong as an empty one, and only the list says which.
    """

    @classmethod
    def setUpClass(cls) -> None:
        cls.tests = impact.test_classes()

    def test_every_scenario_selects_the_tests_the_rule_names(self) -> None:
        """Each production root selects the tree-wide gates and its scope."""
        for name, path in SCENARIOS:
            with self.subTest(scenario=name):
                self.assertTrue(
                    impact._is_production(path),
                    f'{path} is not production code of the repository — the '
                    f'inventory does not carry its root',
                )
                selected, reasons = impact.map_tests([path], self.tests)
                self.assertEqual(
                    selected,
                    sorted(expected_for(path, self.tests)),
                    f'a change in {path} selects a different list of tests',
                )
                self.assertTrue(
                    any(path in reason for reason in reasons),
                    f'no reason names the changed file: {reasons}',
                )

    def test_a_production_file_that_no_tree_claims_is_not_silently_empty(self) -> None:
        """Production code in no tree falls back to the tree-wide gates.

        The manifest of the Android application is production code, and no
        tree of the map reads it. An empty selection would say "this change
        breaks nothing" — and the change is in the manifest of the shipped
        application. So the fallback is the widest selection the map knows for
        production code: every tree-wide gate, plus the tests of the module
        that owns the file and of the modules that compile against it.

        The expectation is computed by the rule
        ([expected_fallback_for]), not written down: the module that owns the
        manifest has a JVM unit-test source set of its own, and those tests
        are part of the fallback — a hardcoded list would have to be edited
        every time a module gains a test, and an edited list stops being a
        check.
        """
        selected, reasons = impact.map_tests([MANIFEST_FILE], self.tests)
        self.assertEqual(selected, sorted(expected_fallback_for(MANIFEST_FILE, self.tests)))
        self.assertTrue(
            any('the conservative fallback' in reason for reason in reasons),
            f'the fallback is not reported: {reasons}',
        )

    def test_a_build_file_selects_the_gates_that_read_the_build(self) -> None:
        """A change in a build file selects the gates that read the build."""
        selected, _ = impact.map_tests([BUILD_FILE], self.tests)
        expected = sorted(
            test.qualified_name
            for test in self.tests
            if impact._is_tree_wide(test)
            and impact._reads_roots(test, {'buildFiles'})
        )
        self.assertEqual(selected, expected)
        self.assertTrue(expected, 'no gate reads the build files')

    def test_a_production_file_the_selector_cannot_read_selects_the_module(self) -> None:
        """A Java file and a resource select the tests of their module.

        The Kotlin rules name the classes a file declares and the scope it
        belongs to. Neither is available for a Java file or for a resource —
        and the answer must not be "the gates of a tree": the test that knows
        the class is the one that has to run, and a selection that leaves it
        out is the false empty this whole work exists to kill.
        """
        for path in (JAVA_FILE, RESOURCE_FILE):
            with self.subTest(path=path):
                self.assertTrue(
                    impact._is_production(path),
                    f'{path} is not production code of the repository — the '
                    f'inventory does not carry its root',
                )
                selected, reasons = impact.map_tests([path], self.tests)
                self.assertEqual(
                    selected,
                    sorted(expected_fallback_for(path, self.tests)),
                    f'a change in {path} selects a different list of tests',
                )
                self.assertTrue(
                    any('the conservative fallback' in reason for reason in reasons),
                    f'the fallback is not reported: {reasons}',
                )
                # The selection is NOT the gates alone: the tests of the
                # module that owns the file are in it as well.
                module_tests = [
                    test.qualified_name
                    for test in self.tests
                    if test.module == 'shared' and not impact._is_tree_wide(test)
                ]
                self.assertTrue(
                    module_tests,
                    'the repository has no ordinary test of the shared module',
                )
                self.assertTrue(
                    set(module_tests) <= set(selected),
                    f'a change in {path} leaves the tests of its own module out',
                )

    def test_a_production_file_the_selector_cannot_read_leaves_the_other_modules_out(self) -> None:
        """The fallback is the reach of the module, and not the whole suite.

        A change in `shared` reaches the modules that compile against it —
        and not the library `shared` itself compiles against: a test of that
        library cannot break because of a Java file of `shared`.
        """
        upstream = [
            test.qualified_name
            for test in self.tests
            if test.module == 'mvi'
        ]
        self.assertTrue(upstream, 'the repository has no test of the mvi module')
        selected, _ = impact.map_tests([JAVA_FILE], self.tests)
        self.assertFalse(
            set(upstream) & set(selected),
            f'a change in {JAVA_FILE} selects the tests of a module it does '
            f'reach: {sorted(set(upstream) & set(selected))}',
        )

    def test_every_production_root_selects_at_least_one_test(self) -> None:
        """Every root of the inventory leads to a test, or to the fallback.

        The acceptance criterion of the inventory: a change in a production
        root selects at least one test, or falls back to the documented
        conservative selection. A root that selects NOTHING is a hole in the
        map, and the map has to be the place where the hole shows.
        """
        for root in impact.INVENTORY.roots:
            with self.subTest(root=root.label):
                path = f'{root.path}/kotlin/Foo.kt'
                selected, _ = impact.map_tests([path], self.tests)
                self.assertTrue(
                    selected,
                    f'a change in {path} selects no test class — the root is '
                    f'production code, and a change in it can break a test',
                )


if __name__ == '__main__':
    unittest.main()
