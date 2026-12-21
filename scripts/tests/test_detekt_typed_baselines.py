#!/usr/bin/env python3
"""The typed baseline workflow measures a FRESH run.

A create-baseline task whose compilation has no source is SKIPPED by Gradle —
its source is `@SkipWhenEmpty` — and a skipped task does not run its action.
So the file it wrote the last time stays on the disk, and the merge reads that
file as the result of THIS run: a finding of a source set that no longer
exists keeps suppressing itself in the committed baseline, and the check
accepts the stale result as fresh.

So the build REMOVES the outputs of the create-baseline tasks before every run
of the workflow — a task of its own, which the create-baseline tasks depend
on, because a removal inside their own action would not run either.

The tests below are the proof:

* the fixture compiles a finding, and the merged baseline holds it;
* the sources of the fixture are taken away, and the workflow runs again — the
  finding is GONE from the merged baseline, because the output of the skipped
  task was removed and not read;
* the check compares the result of the SECOND run: with the sources back, the
  check says the committed baseline does not cover the finding, because the
  second run found it again.

They need Gradle, so they skip when it is not there and say how to turn them
on: DETEKT_TYPED_FIXTURES_GRADLE=1. The step that runs them sets it — and a
step that says the fixtures HAVE to be there gets an error and not a skip: a
skipped test is a green test that checked nothing.
"""

import os
import pathlib
import shutil
import subprocess
import unittest
import xml.etree.ElementTree as ET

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

#: The fixture the workflow runs on: a JVM module, because it is the smallest
#: shape that has a compilation with a classpath.
FIXTURE_MODULE = ':scripts:detekt-typed-fixtures:jvm'
FIXTURE_DIR = ROOT / 'scripts' / 'detekt-typed-fixtures' / 'jvm'

#: The sources of the fixture. They are taken away for the run that has
#: nothing to compile.
FIXTURE_SOURCES = FIXTURE_DIR / 'src'

#: The merged baseline of the fixture. A fixture writes it into its build
#: directory: a committed baseline of a fixture would be debt nobody signed
#: for.
MERGED_BASELINE = FIXTURE_DIR / 'build' / 'detekt-baselines' / 'jvm' / 'merged-typed-baseline.xml'


def _gradle(*arguments: str) -> subprocess.CompletedProcess[str]:
    """A Gradle run of this checkout, with its output captured."""
    return subprocess.run(
        [WRAPPER, *arguments, '--console=plain'],
        cwd=ROOT,
        capture_output=True,
        text=True,
        timeout=GRADLE_TIMEOUT,
    )


def _entries(path: pathlib.Path) -> list[str]:
    """The findings of a detekt baseline file."""
    root = ET.parse(path).getroot()
    return [element.text or '' for element in root.iter('ID')]


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == '1',
    f'set {GRADLE_ENV}=1 to run the Gradle-backed baseline checks',
)
class DetektTypedBaselinesTest(unittest.TestCase):
    """The workflow of the typed baselines measures a fresh run."""

    def test_the_outputs_are_removed_before_every_run(self) -> None:
        """The removal runs BEFORE the create-baseline tasks, not after."""
        result = _gradle(f'{FIXTURE_MODULE}:mergeDetektTypedBaselines', FIXTURE_FLAG)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        output = result.stdout + result.stderr
        clean = output.find('cleanDetektBaselineOutputs')
        baseline = output.find('detektBaselineMain')
        self.assertNotEqual(clean, -1, 'the outputs were not removed at all')
        self.assertNotEqual(baseline, -1, 'the create-baseline task did not run')
        self.assertLess(
            clean,
            baseline,
            'the outputs have to be removed BEFORE the task that writes them',
        )

    def test_a_finding_of_a_source_set_that_is_gone_is_gone(self) -> None:
        """A skipped task leaves no finding behind for the merge to read."""
        first = _gradle(f'{FIXTURE_MODULE}:mergeDetektTypedBaselines', FIXTURE_FLAG)
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertTrue(_entries(MERGED_BASELINE), 'the fixture has no finding to lose')

        # The sources go away: the compilation has nothing to compile, so the
        # create-baseline task is SKIPPED and writes nothing.
        moved = FIXTURE_DIR / 'src-moved-by-the-test'
        shutil.move(FIXTURE_SOURCES, moved)
        try:
            second = _gradle(f'{FIXTURE_MODULE}:mergeDetektTypedBaselines', FIXTURE_FLAG)
            self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
            self.assertEqual(
                _entries(MERGED_BASELINE),
                [],
                'the finding of the source set that is gone is still in the baseline',
            )

            # The check compares the result of THIS run: both are empty.
            check = _gradle(f'{FIXTURE_MODULE}:checkDetektTypedBaselines', FIXTURE_FLAG)
            self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
        finally:
            shutil.move(moved, FIXTURE_SOURCES)

        # And with the sources back, the check says the committed baseline
        # does not cover the finding — it compares a fresh run with the file,
        # and the fresh run found the finding again.
        stale = _gradle(f'{FIXTURE_MODULE}:checkDetektTypedBaselines', FIXTURE_FLAG)
        self.assertNotEqual(stale.returncode, 0, stale.stdout + stale.stderr)
        self.assertIn('not in', stale.stdout + stale.stderr)


if __name__ == '__main__':
    unittest.main()
