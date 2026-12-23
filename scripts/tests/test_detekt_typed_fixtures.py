#!/usr/bin/env python3
"""Tests about the FIXTURES of the typed detekt wiring.

The wiring reads the Kotlin model of a module and finds the detekt task of
every compilation. The names of those tasks are the plugin's convention and
not an API, so a new version of the plugin can rename them — and the wiring
would point at tasks that do not exist.

This build has the three shapes the wiring has to work on, so a wiring that
breaks on one of them breaks HERE. What the tests below say:

* the three shapes configure, and every compilation of them has its typed
  task — the JVM one, the multiplatform one (whose tasks carry the target in
  their name), and the Android one (whose tasks are named after the variant);
* the coverage of every compilation passes — the task reads every source root
  the model names, including the roots several compilations share;
* a task that reads LESS than the compilation is caught by name — the root
  that is not read is named in the failure;
* a target the detekt plugin analyses no such task for — a native one — is
  refused by name instead of being skipped in silence.

They need Gradle, so they skip when it is not there and say how to turn them
on: DETEKT_TYPED_FIXTURES_GRADLE=1. The step that runs them sets it — and a
step that says the fixtures HAVE to be there gets an error and not a skip: a
skipped test is a green test that checked nothing.
"""

import os
import pathlib
import subprocess
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent

#: The switch that says Gradle is there and the fixtures have to hold.
GRADLE_ENV = 'DETEKT_TYPED_FIXTURES_GRADLE'

#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI, where the
#: workflow sets the Gradle home up itself.
WRAPPER = './gradlew' if os.environ.get('CI') else './gw'

#: The flag that puts the fixtures into the build.
FIXTURE_FLAG = '-PdetektTypedFixtures=true'

#: How long a Gradle run may take. The build of this repository is not small,
#: and a timeout that is too short fails the gate for the wrong reason.
GRADLE_TIMEOUT = 900

#: The typed tasks every fixture has to have, and the module they live in.
#:
#: The names are the plugin's convention — the compilation, and the target it
#: belongs to — and the list is what says that the convention holds for every
#: shape of the build.
EXPECTED_TASKS = {
    ':scripts:detekt-typed-fixtures:jvm': (
        'detektMain',
        'detektTest',
        'detektBaselineMain',
        'detektBaselineTest',
    ),
    ':scripts:detekt-typed-fixtures:kmp': (
        'detektMainJvm',
        'detektTestJvm',
        'detektDevJvm',
        'detektBaselineMainJvm',
        'detektBaselineTestJvm',
        'detektBaselineDevJvm',
    ),
    ':scripts:detekt-typed-fixtures:android': (
        'detektDebug',
        'detektRelease',
        'detektDebugUnitTest',
        'detektDebugAndroidTest',
        'detektBaselineDebug',
        'detektBaselineRelease',
        'detektBaselineDebugUnitTest',
        'detektBaselineDebugAndroidTest',
    ),
}

#: The coverage task of every compilation of every fixture. The task is the
#: check itself: it fails when the analysis reads less than the compilation.
COVERAGE_TASKS = (
    ':scripts:detekt-typed-fixtures:jvm:detektTypedSourceCoverageMain',
    ':scripts:detekt-typed-fixtures:jvm:detektTypedSourceCoverageTest',
    ':scripts:detekt-typed-fixtures:kmp:detektTypedSourceCoverageMainJvm',
    ':scripts:detekt-typed-fixtures:kmp:detektTypedSourceCoverageTestJvm',
    ':scripts:detekt-typed-fixtures:kmp:detektTypedSourceCoverageDevJvm',
    ':scripts:detekt-typed-fixtures:android:detektTypedSourceCoverageDebug',
    ':scripts:detekt-typed-fixtures:android:detektTypedSourceCoverageRelease',
    ':scripts:detekt-typed-fixtures:android:detektTypedSourceCoverageDebugUnitTest',
    ':scripts:detekt-typed-fixtures:android:detektTypedSourceCoverageDebugAndroidTest',
)


def _gradle(*arguments: str) -> subprocess.CompletedProcess[str]:
    """A Gradle run of this checkout, with its output captured."""
    return subprocess.run(
        [WRAPPER, *arguments, '--console=plain'],
        cwd=ROOT,
        capture_output=True,
        text=True,
        timeout=GRADLE_TIMEOUT,
    )


def _task_names(output: str) -> set[str]:
    """The names of the tasks a `tasks --all` run printed."""
    names = set()
    for line in output.splitlines():
        name, separator, _ = line.partition(' - ')
        if separator and name and ' ' not in name:
            names.add(name)
    return names


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == '1',
    f'set {GRADLE_ENV}=1 to run the Gradle-backed fixture checks',
)
class DetektTypedFixturesTest(unittest.TestCase):
    """The fixtures of the typed detekt wiring, and the builds it must refuse."""

    def test_every_shape_has_a_typed_task_for_every_compilation(self) -> None:
        """The plugin's naming convention holds for the three shapes."""
        for module, expected in EXPECTED_TASKS.items():
            with self.subTest(module=module):
                result = _gradle(f'{module}:tasks', '--all', FIXTURE_FLAG)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                names = _task_names(result.stdout)
                missing = [name for name in expected if name not in names]
                self.assertEqual(
                    missing,
                    [],
                    f'{module} has no typed task for {missing}',
                )

    def test_every_compilation_is_covered(self) -> None:
        """The analysis of every compilation reads every source root of it."""
        result = _gradle(*COVERAGE_TASKS, FIXTURE_FLAG)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_a_source_root_the_analysis_does_not_read_is_caught_by_name(self) -> None:
        """A root the analysis skips is named in the failure, not passed over."""
        result = _gradle(
            ':scripts:detekt-typed-fixtures:jvm:detektTypedSourceCoverageMain',
            '-PdetektTypedFixtures=uncovered',
        )
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        output = result.stdout + result.stderr
        self.assertIn('does not analyse every source root', output)
        self.assertIn('src/main/extra/kotlin', output)

    def test_a_target_the_plugin_analyses_no_task_for_is_refused(self) -> None:
        """A native target is refused by name instead of skipped in silence."""
        result = _gradle('help', '-PdetektTypedFixtures=native')
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        output = result.stdout + result.stderr
        self.assertIn('is a native target', output)
        self.assertIn('linuxX64', output)


if __name__ == '__main__':
    unittest.main()
