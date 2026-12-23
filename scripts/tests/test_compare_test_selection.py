#!/usr/bin/env python3
"""Tests about the script that compares the two selectors.

The comparison is the MEASUREMENT of the change: over every tracked path
the new selector has to select the same test classes as the old one, except
for the build files — which selected NOTHING before and now select the
build-file tree.

The part of that script that can be wrong without Gradle is the part that
decides what an EXPECTED difference is, and that is what is tested here.
"""

import importlib.util
import pathlib
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent
if str(SCRIPTS / 'src') not in sys.path:
    sys.path.insert(0, str(SCRIPTS / 'src'))


def _load(path: pathlib.Path, name: str):
    """A script with a dash in its name, as a module."""
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


COMPARE = _load(SCRIPTS / 'compare-test-selection.py', 'compare_test_selection')
SELECTOR = _load(SCRIPTS / 'test-impact-map.py', 'test_impact_map_current')


class BuildFileTest(unittest.TestCase):
    """Which paths are allowed to change the selection."""

    def test_a_build_file_is_an_expected_difference(self):
        self.assertTrue(COMPARE._is_build_file('build.gradle.kts', SELECTOR))
        self.assertTrue(COMPARE._is_build_file('shared/build.gradle.kts', SELECTOR))
        self.assertTrue(COMPARE._is_build_file('gradle/libs.versions.toml', SELECTOR))
        self.assertTrue(COMPARE._is_build_file('gradle.properties', SELECTOR))

    def test_a_source_file_is_not(self):
        self.assertFalse(
            COMPARE._is_build_file('shared/src/commonMain/kotlin/Foo.kt', SELECTOR)
        )
        self.assertFalse(COMPARE._is_build_file('README.md', SELECTOR))


class SplitTest(unittest.TestCase):
    """The split of the differences into the planned and the unplanned ones."""

    def test_only_the_build_files_are_expected(self):
        differences = [
            COMPARE.Difference('build.gradle.kts', (), ('A',)),
            COMPARE.Difference('shared/src/Foo.kt', ('B',), ('B', 'C')),
        ]
        expected, unexpected = COMPARE.split(differences, SELECTOR)
        self.assertEqual([d.path for d in expected], ['build.gradle.kts'])
        self.assertEqual([d.path for d in unexpected], ['shared/src/Foo.kt'])

    def test_no_difference_is_expected_and_unexpected_at_once(self):
        differences = [COMPARE.Difference('gradle.properties', (), ('A',))]
        expected, unexpected = COMPARE.split(differences, SELECTOR)
        self.assertEqual(len(expected) + len(unexpected), len(differences))

    def test_a_production_root_the_inventory_covers_is_expected(self):
        """It selected nothing before — the false empty the change kills."""
        difference = COMPARE.Difference(
            'desktopApp/src/main/kotlin/com/singularity/todo/main.kt',
            (),
            ('A', 'B'),
        )
        expected, unexpected = COMPARE.split([difference], SELECTOR)
        self.assertEqual([d.path for d in expected], [difference.path])
        self.assertEqual(unexpected, [])
        self.assertEqual(
            COMPARE.category(difference, SELECTOR),
            'a production root the inventory covers',
        )

    def test_the_conservative_fallback_is_its_own_kind(self):
        difference = COMPARE.Difference(
            'desktopApp/src/main/res/values/strings.xml',
            (),
            ('A',),
        )
        self.assertEqual(
            COMPARE.category(difference, SELECTOR),
            'the conservative fallback',
        )

    def test_a_production_file_the_selector_cannot_read_is_expected_to_widen(self):
        """A Java file or a resource: the fallback widened the selection.

        The old selector named the gates of the tree; the new one names those
        and the tests of the module that owns the file. The widening is the
        change this work was about, and it is in the safe direction.
        """
        difference = COMPARE.Difference(
            'shared/src/commonMain/composeResources/values/strings.xml',
            ('A',),
            ('A', 'B'),
        )
        expected, unexpected = COMPARE.split([difference], SELECTOR)
        self.assertEqual([d.path for d in expected], [difference.path])
        self.assertEqual(unexpected, [])
        self.assertEqual(
            COMPARE.category(difference, SELECTOR),
            'the fallback for a production file the selector cannot read',
        )

    def test_a_narrowing_on_a_production_file_is_unexpected(self):
        """A selection that lost a class is not a planned difference."""
        difference = COMPARE.Difference(
            'shared/src/commonMain/composeResources/values/strings.xml',
            ('A', 'B'),
            ('A',),
        )
        expected, unexpected = COMPARE.split([difference], SELECTOR)
        self.assertEqual(expected, [])
        self.assertEqual([d.path for d in unexpected], [difference.path])

    def test_a_production_path_that_lost_its_selection_is_unexpected(self):
        difference = COMPARE.Difference(
            'shared/src/commonMain/kotlin/Foo.kt',
            ('A',),
            (),
        )
        expected, unexpected = COMPARE.split([difference], SELECTOR)
        self.assertEqual(expected, [])
        self.assertEqual([d.path for d in unexpected], [difference.path])

    def test_a_change_outside_the_production_code_is_unexpected(self):
        difference = COMPARE.Difference('README.md', (), ('A',))
        expected, unexpected = COMPARE.split([difference], SELECTOR)
        self.assertEqual(expected, [])
        self.assertEqual([d.path for d in unexpected], ['README.md'])


if __name__ == '__main__':
    unittest.main()
