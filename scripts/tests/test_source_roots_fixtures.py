#!/usr/bin/env python3
"""Tests about the FIXTURES of the source roots collector.

The collector decides what production code is by reading the source model of
the build, and a collector that only ever runs against THIS build proves
little: the Android variants, the flavor source sets and the custom Kotlin
compilations are cases the build happens to have, and a change in the
collector that broke one of them would stay unnoticed until a real build had
that shape.

So the build has modules that ARE those cases — behind a flag
(-PsourceRootsFixtures=true) — and these tests are what says they behave.

Three kinds of checks live here:

* what the build says about the fixtures, judged against the expectations
  in config/source-roots-fixtures.tsv;
* the builds that are supposed to FAIL — a custom compilation nobody
  classified, a source set only the metadata target compiles, a source set
  classified twice over, and a Java source set the Kotlin model does not
  have — because a collector that accepts them is a collector that guesses;
* the fixtures themselves: every source set that is checked holds a file,
  so a check cannot pass on an empty directory.

They need Gradle, so they skip when it is not there and say how to turn them
on: SOURCE_ROOTS_FIXTURES_GRADLE=1. The step that runs them sets it — and a
step that says the fixtures HAVE to be there gets an error and not a skip:
a skipped test is a green test that checked nothing.
"""

import importlib.util
import os
import pathlib
import subprocess
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent

#: The switch that says Gradle is there and the fixtures have to hold.
GRADLE_ENV = 'SOURCE_ROOTS_FIXTURES_GRADLE'

#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI, where the
#: workflow sets the Gradle home up itself.
WRAPPER = './gradlew' if os.environ.get('CI') else './gw'

#: The flag that puts the fixtures into the build.
FIXTURE_FLAG = '-PsourceRootsFixtures=true'

#: How long a Gradle run may take. The build of this repository is not small,
#: and a timeout that is too short fails the gate for the wrong reason.
GRADLE_TIMEOUT = 900


def _judge():
    """The judge of the fixtures, as a module: it reads the model."""
    script = SCRIPTS / 'check-source-roots-fixtures.py'
    spec = importlib.util.spec_from_file_location('check_source_roots_fixtures', script)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


JUDGE = _judge()
MODEL_PATH = ROOT / JUDGE.MODEL_FILE


def _gradle(*arguments: str) -> subprocess.CompletedProcess[str]:
    """A Gradle run of this checkout, with its output captured."""
    return subprocess.run(
        [WRAPPER, *arguments, '--console=plain'],
        cwd=ROOT,
        capture_output=True,
        text=True,
        timeout=GRADLE_TIMEOUT,
    )


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == '1',
    f'set {GRADLE_ENV}=1 to run the Gradle-backed fixture checks',
)
class SourceRootsFixturesTest(unittest.TestCase):
    """The fixtures of the collector, and the builds that must refuse."""

    def test_the_build_says_what_the_fixtures_expect(self) -> None:
        """The model of the fixtures matches the expectations of the file."""
        result = _gradle('writeSourceRootsModel', FIXTURE_FLAG)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(
            MODEL_PATH.is_file(),
            f'the model of the fixtures is not there: {MODEL_PATH}',
        )

        judged = subprocess.run(
            [
                sys.executable,
                str(SCRIPTS / 'check-source-roots-fixtures.py'),
                '--model',
                str(MODEL_PATH),
            ],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        self.assertEqual(judged.returncode, 0, judged.stdout + judged.stderr)

    def test_a_custom_compilation_nobody_classified_fails_the_build(self) -> None:
        """A compilation whose role is not written down is refused by name."""
        result = _gradle('writeSourceRootsModel', '-PsourceRootsFixtures=undeclared')
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(
            'a custom compilation nobody classified',
            result.stdout + result.stderr,
        )
        self.assertIn('undeclared', result.stdout + result.stderr)

    def test_a_source_set_only_the_metadata_target_compiles_fails_the_build(self) -> None:
        """The metadata target does not classify a source set by itself."""
        result = _gradle('writeSourceRootsModel', '-PsourceRootsFixtures=metadata')
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(
            'the metadata target compiles',
            result.stdout + result.stderr,
        )

    def test_a_source_set_classified_twice_fails_the_build(self) -> None:
        """A source set that is production AND test is refused by name.

        The classification of a source set is what the whole inventory rests
        on: a source set that is both would be silently production, and the
        inventory would say something the build does not say.
        """
        result = _gradle('writeSourceRootsModel', '-PsourceRootsFixtures=ambiguous')
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(
            'classified twice over',
            result.stdout + result.stderr,
        )
        self.assertIn('jvmAmbiguous', result.stdout + result.stderr)

    def test_a_java_source_set_the_kotlin_model_does_not_have_fails_the_build(self) -> None:
        """A Java-only source set is a hole in the model, and the build says so.

        A source set of the Java plugin that the Kotlin model does not have is
        a source set of ANOTHER model: it is not merged into anything, and the
        model does not name it. When it holds sources, the build compiles code
        the inventory does not carry — and the failure of that is a SMALLER
        selection, not a red build. So the collector refuses it by name.
        """
        result = _gradle('writeSourceRootsModel', '-PsourceRootsFixtures=javasonly')
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(
            'a Java source set the Kotlin model does not have',
            result.stdout + result.stderr,
        )
        self.assertIn('integrationTest', result.stdout + result.stderr)
        self.assertIn('javasonly', result.stdout + result.stderr)

    def test_every_checked_source_set_holds_a_file(self) -> None:
        """A source set that holds no file proves nothing about the collector."""
        expectations = JUDGE.read_expectations(ROOT / JUDGE.EXPECTATIONS_FILE)[0]
        checked = [
            expectation
            for expectation in expectations
            if expectation.kind == 'code' and expectation.expected
        ]
        self.assertTrue(checked, 'the expectations name no source set to check')
        for expectation in checked:
            directory = (
                ROOT
                / expectation.module.lstrip(':').replace(':', '/')
                / 'src'
                / expectation.subject
            )
            files = [path for path in directory.rglob('*') if path.is_file()]
            self.assertTrue(
                files,
                f'{expectation.label} holds no file — a check on an empty '
                f'directory proves nothing',
            )


if __name__ == '__main__':
    unittest.main()
