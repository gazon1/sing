#!/usr/bin/env python3
"""Tests for check-detekt-registrations.py's `ignoreFailures = true` invariant.

The invariant is the one that used to be proved by the gate-wiring harness:
it mutated a build file and watched a Gradle task report success. The check
now reads the build files instead, so its own proof has to be a test that
plants the assignment and asserts the check still sees it.

The check runs over the tree it is given, so each test builds a small fixture
tree, copies the script into it (the script takes its root from its own
location) and runs it there. The fixture is minimal but valid: one provider,
one rule-set block, one module — enough for the other invariants of the script
to pass, so the only finding a test sees is the one it planted.
"""

import pathlib
import shutil
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "check-detekt-registrations.py"

PROVIDER = """package com.example

import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

class FakeProvider : RuleSetProvider {
    override val ruleSetId: RuleSetId = RuleSetId("fake-rule")
}
"""

DETEKT_YML = """fake-rule:
  active: true
"""

SERVICE = "com.example.FakeProvider\n"

MODULE_GRADLE = """tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    ignoreFailures = %s
}
"""


class DetektRegistrationFixture:
    """A throwaway tree the gate script can run over."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        scripts = root / "scripts"
        scripts.mkdir(parents=True, exist_ok=True)
        shutil.copy(SCRIPT, scripts / SCRIPT.name)
        yml = root / "config" / "detekt"
        yml.mkdir(parents=True, exist_ok=True)
        (yml / "detekt.yml").write_text(DETEKT_YML, encoding="utf-8")
        service = (
            root
            / "detekt-rules"
            / "src"
            / "main"
            / "resources"
            / "META-INF"
            / "services"
            / "dev.detekt.api.RuleSetProvider"
        )
        service.parent.mkdir(parents=True, exist_ok=True)
        service.write_text(SERVICE, encoding="utf-8")
        source = root / "detekt-rules" / "src" / "main" / "kotlin"
        source.mkdir(parents=True, exist_ok=True)
        (source / "FakeProvider.kt").write_text(PROVIDER, encoding="utf-8")

    def add_module(self, name: str, ignore_failures: str) -> None:
        module = self.root / name
        module.mkdir(parents=True, exist_ok=True)
        (module / "build.gradle.kts").write_text(MODULE_GRADLE % ignore_failures, encoding="utf-8")

    def run(self) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["python3", str(self.root / "scripts" / SCRIPT.name)],
            capture_output=True,
            text=True,
            cwd=self.root,
        )


class IgnoreFailuresInvariant(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.fixture = DetektRegistrationFixture(pathlib.Path(self._tmp.name))

    def test_a_module_that_disables_detekt_failures_is_reported(self):
        self.fixture.add_module("broken-module", "true")

        result = self.fixture.run()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("broken-module/build.gradle.kts", result.stdout)
        self.assertIn("ignoreFailures = true", result.stdout)

    def test_a_module_that_keeps_detekt_failures_passes(self):
        self.fixture.add_module("sound-module", "false")

        result = self.fixture.run()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("OK", result.stdout)

    def test_a_prose_mention_of_the_flag_is_not_a_declaration(self):
        module = self.fixture.root / "commenting-module"
        module.mkdir(parents=True, exist_ok=True)
        (module / "build.gradle.kts").write_text(
            "// detekt is configured with ignoreFailures = true elsewhere\n",
            encoding="utf-8",
        )

        result = self.fixture.run()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_the_fixture_itself_is_clean(self):
        """The fixture must not trip an invariant the test does not plant."""

        result = self.fixture.run()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
