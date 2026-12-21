#!/usr/bin/env python3
"""The gate of the release build: the release names a production project.

Issue #3850 asks that a release build fail with a clear, actionable
diagnostic when the production Supabase configuration is missing, and that a
release never silently fall back to the development one.

The gate is a TASK of the build — `checkProductionAppConfig» — and it is
Kotlin: the Pkl pipeline of this repository runs no Python, and a gate that
is a script is a gate that needs an interpreter the build does not control.
The task reads the EVALUATED configuration — the same JSON the value channel
turns into Kotlin — and not the environment: the evaluated configuration is
what the build decided, after the policy and the schema have had their say
about it.

The test runs the REAL task against a fixture configuration: the gate is a
build step, and what a build step does is what its exit code says. The
fixture is a configuration of its own, and the checkout's own
`local.properties» is never read — the check points the channel at a file
that is not there, so a check never reads the configuration of the checkout
of the developer who runs it.

The test needs Gradle, and it skips unless it is armed
(`APP_CONFIG_PRODUCTION_GRADLE=1»).
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The switch that says Gradle is there and the gate has to hold.
GRADLE_ENV = "APP_CONFIG_PRODUCTION_GRADLE"

#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI, where the
#: workflow sets the Gradle home up itself.
WRAPPER = "./gradlew" if os.environ.get("CI") else "./gw"

#: How long a Gradle run may take. The build of this repository is not small,
#: and a timeout that is too short fails the test for the wrong reason.
GRADLE_TIMEOUT = 900

DEVELOPMENT_URL = "https://development.supabase.co"
PRODUCTION_URL = "https://production.supabase.co"
PUBLISHABLE_KEY = "a-publishable-anon-key"

#: The configuration of the fixture: the two pairs of the real schema, and
#: nothing else. A fixture of the real shape is what the gate is judged by.
FIXTURE_MODULE = """module com.singularity.todo.core.config.AppConfig

/// The pair of a project.
class Endpoints {
  url: String
  anonKey: String
}

/// The pairs of the configuration.
class Supabase {
  development: Endpoints? =
    if (read("env:SUPABASE_URL").isEmpty || read("env:SUPABASE_ANON_KEY").isEmpty)
      null
    else
      new Endpoints {
        url = read("env:SUPABASE_URL")
        anonKey = read("env:SUPABASE_ANON_KEY")
      }

  production: Endpoints? =
    if (read("env:SUPABASE_PRODUCTION_URL").isEmpty || read("env:SUPABASE_PRODUCTION_ANON_KEY").isEmpty)
      null
    else
      new Endpoints {
        url = read("env:SUPABASE_PRODUCTION_URL")
        anonKey = read("env:SUPABASE_PRODUCTION_ANON_KEY")
      }
}

supabase: Supabase = new Supabase {}
"""

#: The allowlist of the fixture: the four variables of the two pairs.
FIXTURE_ALLOWLIST = (
    "SUPABASE_URL" + chr(9) + "publishable-client-config" + chr(9) + "the development url" + chr(9) + "supabase.url" + chr(10)
    + "SUPABASE_ANON_KEY" + chr(9) + "publishable-client-config" + chr(9) + "the development key" + chr(9) + "supabase.anonKey" + chr(10)
    + "SUPABASE_PRODUCTION_URL" + chr(9) + "publishable-client-config" + chr(9) + "the production url" + chr(9) + "supabase.production.url" + chr(10)
    + "SUPABASE_PRODUCTION_ANON_KEY" + chr(9) + "publishable-client-config" + chr(9) + "the production key" + chr(9) + "supabase.production.anonKey" + chr(10)
)


def development_pair() -> dict[str, str]:
    """The environment of a build that names the development project."""

    return {
        "SUPABASE_URL": DEVELOPMENT_URL,
        "SUPABASE_ANON_KEY": PUBLISHABLE_KEY,
        "SUPABASE_PRODUCTION_URL": "",
        "SUPABASE_PRODUCTION_ANON_KEY": "",
    }


def production_pair() -> dict[str, str]:
    """The environment of a build that names the production project."""

    return {
        "SUPABASE_URL": "",
        "SUPABASE_ANON_KEY": "",
        "SUPABASE_PRODUCTION_URL": PRODUCTION_URL,
        "SUPABASE_PRODUCTION_ANON_KEY": PUBLISHABLE_KEY,
    }


def no_pair() -> dict[str, str]:
    """The environment of a build that names no project at all."""

    return {
        "SUPABASE_URL": "",
        "SUPABASE_ANON_KEY": "",
        "SUPABASE_PRODUCTION_URL": "",
        "SUPABASE_PRODUCTION_ANON_KEY": "",
    }


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == "1",
    f"set {GRADLE_ENV}=1 to run the Gradle-backed gate check",
)
class TheGateTest(unittest.TestCase):
    """What the gate refuses, and what it allows."""

    @classmethod
    def setUpClass(cls):
        cls.workspace = pathlib.Path(tempfile.mkdtemp(prefix="app-config-production-"))
        config = cls.workspace / "config"
        config.mkdir()
        (config / "AppConfig.pkl").write_text(FIXTURE_MODULE, encoding="utf-8")
        cls.allowlist = cls.workspace / "approved-environment.tsv"
        cls.allowlist.write_text(FIXTURE_ALLOWLIST, encoding="utf-8")
        cls.output = cls.workspace / "out"
        cls.missing = cls.workspace / "there-is-no-such-file"

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.workspace, True)

    def _gate(self, environment: dict[str, str], *properties: str) -> subprocess.CompletedProcess:
        """Run the gate of the build, and return what it said."""

        return subprocess.run(
            [
                WRAPPER,
                ":shared:checkProductionAppConfig",
                "-PappConfig.configDir=" + str(self.workspace / "config"),
                "-PappConfig.allowlist=" + str(self.allowlist),
                "-PappConfig.outputDir=" + str(self.output),
                "-PappConfig.localProperties=" + str(self.missing),
                *properties,
                "--console=plain",
            ],
            cwd=ROOT,
            env={**os.environ, **environment},
            capture_output=True,
            text=True,
            timeout=GRADLE_TIMEOUT,
            check=False,
        )

    def test_a_release_that_names_a_production_project_passes(self):
        result = self._gate(production_pair())

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_a_release_that_names_only_a_development_project_fails(self):
        result = self._gate(development_pair())

        self.assertNotEqual(
            result.returncode,
            0,
            "the release was allowed - it would ship a build-time configuration of "
            "no project at all",
        )
        diagnostics = result.stdout + result.stderr
        self.assertIn("SUPABASE_PRODUCTION_URL", diagnostics)
        self.assertIn("SUPABASE_PRODUCTION_ANON_KEY", diagnostics)
        self.assertIn("supabase.production.url", diagnostics)
        self.assertIn("supabase.production.anonKey", diagnostics)

    def test_a_release_that_names_no_project_at_all_is_allowed(self):
        result = self._gate(no_pair())

        self.assertEqual(
            result.returncode,
            0,
            "a checkout without a project is a supported checkout - the application "
            "asks the user for one",
        )

    def test_a_release_that_names_no_project_at_all_stops_when_the_packager_asks(self):
        result = self._gate(no_pair(), "-PappConfig.requireProductionSupabase=true")

        self.assertNotEqual(
            result.returncode,
            0,
            "the packager asked for a release that names a project, and the build "
            "allowed a release that names none",
        )
        diagnostics = result.stdout + result.stderr
        self.assertIn("SUPABASE_PRODUCTION_URL", diagnostics)
        self.assertIn("supabase.production.url", diagnostics)


if __name__ == "__main__":
    unittest.main()
