#!/usr/bin/env python3
"""Tests for the Gradle inputs of the application-configuration tasks.

The environment allowlist is only a contract if the values of the approved
variables are an INPUT of the tasks that evaluate the configuration: a value
read at configuration time is captured by the configuration cache, and a build
that reused the entry would keep the value of the build before it.

The assertions read `shared/build.gradle.kts` and say what it must contain.
A declaration that is removed fails here, with the name of the property.
"""

import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
BUILD_SCRIPT = ROOT / "shared" / "build.gradle.kts"


class AppConfigTaskInputsTest(unittest.TestCase):
    """The environment map is a declared input of the tasks."""

    def setUp(self):
        self.text = BUILD_SCRIPT.read_text(encoding="utf-8")

    def test_the_environment_map_is_a_declared_input(self):
        declaration = re.search(
            r"@get:Input\s+abstract val appConfigEnv\s*:\s*MapProperty<String,\s*String>",
            self.text,
        )

        self.assertIsNotNone(
            declaration,
            "appConfigEnv is not declared as a task input — a value read at configuration "
            "time is captured by the configuration cache",
        )

    def test_the_environment_values_are_read_lazily(self):
        setting = re.search(
            r"appConfigEnv\.set\(\s*providers\.provider\s*\{\s*appConfigEnvValues\("
            r".*?\)\s*\}\s*\)",
            self.text,
        )

        self.assertIsNotNone(
            setting,
            "appConfigEnv is not set from a provider — the values are read when the task's "
            "inputs are snapshotted, and not when the build script is evaluated",
        )

    def test_the_allowlist_is_read_through_a_provider(self):
        reading = re.search(
            r"providers\.fileContents\(appConfigAllowlist\)\.asText",
            self.text,
        )

        self.assertIsNotNone(
            reading,
            "the allowlist is not read through a provider — the names that were read "
            "while the build script was evaluated are captured by the configuration "
            "cache, and a variable that the change approved stays invisible",
        )

    def test_the_values_are_read_from_the_environment_of_the_build(self):
        reader = re.search(
            r"providers\.environmentVariable\(name\)",
            self.text,
        )

        self.assertIsNotNone(
            reader,
            "the approved variables are not read from the environment of the build",
        )

    def test_every_pkl_task_declares_the_environment(self):
        tasks = re.findall(
            r"tasks\.register<Pkl(?:KotlinCodegen|Evaluation)>\(\"(\w+)\"\)",
            self.text,
        )

        self.assertEqual(
            sorted(tasks),
            ["evaluateAppConfig", "generateAppConfig"],
            "the tasks that evaluate the configuration are not the ones that were registered",
        )
        for name in tasks:
            body = self.text[self.text.index(f'"{name}"') :]
            body = body[: body.index("\n    }") if "\n    }" in body else len(body)]
            self.assertIn(
                "appConfigEnv",
                body,
                f"the task {name} does not declare the environment as an input",
            )


if __name__ == "__main__":
    unittest.main()
