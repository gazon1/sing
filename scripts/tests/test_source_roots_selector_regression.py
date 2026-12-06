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


if __name__ == '__main__':
    unittest.main()
