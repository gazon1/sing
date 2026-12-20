#!/usr/bin/env python3
"""Tests for the channel that reads the checkout's own `local.properties`.

`local.properties` is the file the ecosystem reads with
`java.util.Properties`: the Android plugin reads it that way, and so does
every other tool that has to read it. The channel that fills the build-time
configuration used to parse the file BY HAND — one line at a time, split on
`=` — and that parser read a SUBSET of the format: `key: value`, `key value`,
the escaped characters and the continued lines were all dropped, and a
dropped value is a build that runs with a configuration its author did not
write.

The tests come in three kinds, and each kind answers a question the others
cannot:

* the SOURCE tests say what the BUILD SCRIPT does — the standard parser,
  the provider, the order of the channels. They fail when the hand-written
  parser comes back, because the hand-written parser is what they forbid.
* the FORMAT tests say what the parser READS. The parser IS
  `java.util.Properties`, so the expectations are the JDK's, and they are run
  against the JDK rather than restated from memory: a format whose reading
  changed, or an expectation that was written from the wrong idea of the
  format, fails here.
* the CHANNEL test says what the BUILD does with the file — that a value in
  the file reaches the evaluated configuration, that every form of the
  format is read, and that the environment wins over the file. Only a build
  can answer that one, so the test skips unless it is armed:
  `APP_CONFIG_LOCAL_PROPERTIES_GRADLE=1`.

The channel test does NOT use the checkout's own `local.properties`: it points
the channel at a fixture with `-PappConfig.localProperties`, so a check never
writes to the file of the developer who runs it.
"""

import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
BUILD_SCRIPT = ROOT / "shared" / "build.gradle.kts"

#: The switch that says Gradle is there and the channel has to hold.
GRADLE_ENV = "APP_CONFIG_LOCAL_PROPERTIES_GRADLE"

#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI, where the
#: workflow sets the Gradle home up itself.
WRAPPER = "./gradlew" if os.environ.get("CI") else "./gw"

#: How long a Gradle run may take. The build of this repository is not small,
#: and a timeout that is too short fails the test for the wrong reason.
GRADLE_TIMEOUT = 900


def _block(text: str, marker: str) -> str:
    """The declaration that starts with the marker, up to the next top-level one.

    A top-level declaration in a Kotlin script starts at the first column, so
    the block ends at the next line that does not.
    """
    lines = text.splitlines()
    start = next(index for index, line in enumerate(lines) if line.startswith(marker))
    for index in range(start + 1, len(lines)):
        line = lines[index]
        if line and not line[0].isspace():
            return "\n".join(lines[start:index])
    return "\n".join(lines[start:])


class LocalPropertiesParserTest(unittest.TestCase):
    """What the build script does with the checkout's own file."""

    def setUp(self):
        self.text = BUILD_SCRIPT.read_text(encoding="utf-8")

    def test_the_file_is_read_with_the_standard_properties_parser(self):
        block = _block(self.text, "fun appConfigEnvValues")

        self.assertIn(
            "Properties()",
            block,
            "the checkout's file is not read with java.util.Properties — the standard "
            "parser reads every form of the format, and a hand-written parser reads "
            "a subset of it",
        )
        self.assertRegex(
            block,
            r"load\(\s*StringReader\(",
            "the contents of the file are not loaded into java.util.Properties",
        )

    def test_the_hand_written_line_parser_is_gone(self):
        block = _block(self.text, "fun appConfigEnvValues")

        self.assertNotIn(
            "indexOf('=')",
            block,
            "the checkout's file is parsed by hand again — a parser that knows `=` and "
            "nothing else drops every other form of the format, and it drops them "
            "silently",
        )
        self.assertNotIn(
            "lineSequence()",
            block,
            "the checkout's file is read line by line again — the format is not a list "
            "of lines, it is a list of entries with a continuation",
        )

    def test_the_file_is_read_through_a_provider(self):
        block = _block(self.text, "val appConfigLocalProperties:")

        self.assertIn(
            "fileContents(",
            block,
            "the contents of the file are not read through a provider — a value read "
            "while the build script was evaluated is captured by the configuration cache",
        )
        self.assertIn(".asText", block, "the contents of the file are not read as text")

    def test_a_missing_file_is_an_empty_set_of_values(self):
        block = _block(self.text, "val appConfigLocalProperties:")

        self.assertIn(
            '.orElse("")',
            block,
            "a checkout without the file is not a supported checkout anymore — the file "
            "is optional, and a missing file is an empty set of values",
        )

    def test_the_environment_wins_over_the_file(self):
        block = _block(self.text, "fun appConfigEnvValues")

        self.assertRegex(
            block,
            r"providers\.environmentVariable\(name\)\.orNull\s*\?:",
            "the environment does not win over the checkout's file anymore — a build "
            "that says what it wants says it louder than a file that says what it "
            "usually wants",
        )

    def test_an_empty_value_is_not_a_value(self):
        block = _block(self.text, "fun appConfigEnvValues")

        self.assertIn(
            "value.isNullOrEmpty()",
            block,
            "an empty value is a value again — an empty value is not a configuration",
        )

    def test_only_the_approved_names_are_read(self):
        block = _block(self.text, "fun appConfigEnvValues")

        self.assertIn(
            "appConfigEnvVariables(text)",
            block,
            "the channel reads names the allowlist does not approve — a variable nobody "
            "reviewed is not a variable the configuration may carry",
        )


#: The program that reads a properties file and prints what it read. The
#: parser of the build IS `java.util.Properties`, so the expectations of the
#: format are the JDK's, and they are run against the JDK rather than
#: restated from memory.
JAVA_DUMP = """\
import java.io.FileReader;
import java.io.IOException;
import java.util.Properties;

public class PropertiesDump {
    public static void main(String[] args) throws IOException {
        Properties properties = new Properties();
        // An empty path is what a missing file is to the build: the provider
        // of the file yields no contents, and the parser reads those.
        if (args.length > 0 && !args[0].isEmpty()) {
            try (FileReader reader = new FileReader(args[0])) {
                properties.load(reader);
            }
        }
        properties.stringPropertyNames().stream().sorted().forEach(
            name -> System.out.println(name + "=" + properties.getProperty(name))
        );
    }
}
"""


@unittest.skipUnless(shutil.which("java"), "no java executable — the format is the JDK's")
class PropertiesFormatTest(unittest.TestCase):
    """What the standard parser reads out of a properties file."""

    def _read(self, text: str) -> dict[str, str]:
        with tempfile.TemporaryDirectory(prefix="app-config-properties-") as temporary:
            workspace = pathlib.Path(temporary)
            program = workspace / "PropertiesDump.java"
            program.write_text(JAVA_DUMP, encoding="utf-8")
            properties = workspace / "local.properties"
            properties.write_text(text, encoding="utf-8")
            result = subprocess.run(
                ["java", str(program), str(properties)],
                capture_output=True,
                text=True,
                timeout=300,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        values = {}
        for line in result.stdout.splitlines():
            name, _, value = line.partition("=")
            values[name] = value
        return values

    def test_a_pair_of_a_key_and_a_value_is_read(self):
        self.assertEqual(self._read("key=value\n"), {"key": "value"})

    def test_a_colon_separates_a_key_and_a_value(self):
        self.assertEqual(self._read("key: value\n"), {"key": "value"})

    def test_a_space_separates_a_key_and_a_value(self):
        self.assertEqual(self._read("key value\n"), {"key": "value"})

    def test_the_whitespace_around_a_separator_is_not_a_value(self):
        self.assertEqual(self._read("key  =  value\n"), {"key": "value"})

    def test_an_escaped_character_is_read_as_itself(self):
        self.assertEqual(self._read("key=first\\:second\n"), {"key": "first:second"})

    def test_an_escaped_backslash_is_read_as_a_backslash(self):
        self.assertEqual(self._read("key=C\\:\\\\path\n"), {"key": "C:\\path"})

    def test_a_continued_line_is_read_as_one_value(self):
        self.assertEqual(self._read("key=one \\\n    two\n"), {"key": "one two"})

    def test_a_comment_is_ignored(self):
        self.assertEqual(self._read("# a comment\n! another comment\nkey=value\n"), {"key": "value"})

    def test_a_key_without_a_value_is_an_empty_value(self):
        self.assertEqual(self._read("key=\n"), {"key": ""})

    def test_a_missing_file_is_no_values(self):
        self.assertEqual(self._read(""), {})


#: The variables the fixture declares, and the key of the checkout's file
#: each of them falls back to.
FIXTURE_VARIABLES = (
    ("FIXTURE_EQUALS", "the value the fixture reads with an equals sign", "fixture.equals"),
    ("FIXTURE_COLON", "the value the fixture reads with a colon", "fixture.colon"),
    ("FIXTURE_SPACE", "the value the fixture reads with a space", "fixture.space"),
    ("FIXTURE_ESCAPED", "the value the fixture reads with an escaped character", "fixture.escaped"),
    ("FIXTURE_CONTINUED", "the value the fixture reads with a continued line", "fixture.continued"),
    ("FIXTURE_COMMENTED", "the value the fixture reads below a comment", "fixture.commented"),
    ("FIXTURE_ENVIRONMENT", "the value the environment overrides", "fixture.environment"),
)

#: The module the fixture evaluates: the root module of the configuration,
#: so the whole pipeline runs — the evaluation and the policy — and not only
#: the first half of it.
FIXTURE_MODULE = """module com.singularity.todo.core.config.AppConfig

/// The value the fixture reads with an equals sign.
valueEquals: String = read("env:FIXTURE_EQUALS")

/// The value the fixture reads with a colon.
valueColon: String = read("env:FIXTURE_COLON")

/// The value the fixture reads with a space.
valueSpace: String = read("env:FIXTURE_SPACE")

/// The value the fixture reads with an escaped character.
valueEscaped: String = read("env:FIXTURE_ESCAPED")

/// The value the fixture reads with a continued line.
valueContinued: String = read("env:FIXTURE_CONTINUED")

/// The value the fixture reads below a comment.
valueCommented: String = read("env:FIXTURE_COMMENTED")

/// The value the environment overrides.
valueEnvironment: String = read("env:FIXTURE_ENVIRONMENT")
"""

#: The checkout's file of the fixture: every form of the format in one file,
#: and a comment that must be ignored.
FIXTURE_PROPERTIES = (
    "fixture.equals=from-the-file\n"
    "fixture.colon: from-the-file\n"
    "fixture.space from-the-file\n"
    "fixture.escaped=first\\:second\n"
    "fixture.continued=one \\\n"
    "    two\n"
    "# a comment the channel must ignore\n"
    "fixture.commented=from-the-file\n"
    "fixture.environment=from-the-file\n"
)

#: What the environment says about the one variable the file also carries.
ENVIRONMENT_VALUE = "from-the-environment"


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == "1",
    f"set {GRADLE_ENV}=1 to run the Gradle-backed channel check",
)
class LocalPropertiesChannelTest(unittest.TestCase):
    """What the build does with the checkout's own file."""

    def setUp(self):
        self.workspace = pathlib.Path(tempfile.mkdtemp(prefix="app-config-channel-"))
        self.addCleanup(shutil.rmtree, self.workspace, True)
        config = self.workspace / "config"
        config.mkdir()
        (config / "AppConfig.pkl").write_text(FIXTURE_MODULE, encoding="utf-8")
        allowlist = self.workspace / "approved-environment.tsv"
        allowlist.write_text(
            "".join(
                f"{name}\tpublic-identifier\t{what}\t{key}\n"
                for name, what, key in FIXTURE_VARIABLES
            ),
            encoding="utf-8",
        )
        self.properties = self.workspace / "local.properties"
        self.properties.write_text(FIXTURE_PROPERTIES, encoding="utf-8")

    def _evaluate(self, properties: pathlib.Path, output: str, environment: dict[str, str]):
        """Evaluate the fixture, and return what the evaluation carried."""
        result = subprocess.run(
            [
                WRAPPER,
                ":shared:evaluateAppConfig",
                f"-PappConfig.configDir={self.workspace / 'config'}",
                f"-PappConfig.allowlist={self.workspace / 'approved-environment.tsv'}",
                f"-PappConfig.outputDir={self.workspace / output}",
                f"-PappConfig.localProperties={properties}",
                "--console=plain",
            ],
            cwd=ROOT,
            env={**os.environ, **environment},
            capture_output=True,
            text=True,
            timeout=GRADLE_TIMEOUT,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        evaluated = self.workspace / output / "AppConfig.json"
        self.assertTrue(evaluated.is_file(), f"the evaluation wrote nothing: {result.stdout}")
        return json.loads(evaluated.read_text(encoding="utf-8"))

    def test_the_file_reaches_the_evaluated_configuration(self):
        evaluated = self._evaluate(
            self.properties,
            "out",
            {"FIXTURE_ENVIRONMENT": ENVIRONMENT_VALUE},
        )

        self.assertEqual(evaluated.get("valueEquals"), "from-the-file")
        self.assertEqual(evaluated.get("valueColon"), "from-the-file")
        self.assertEqual(evaluated.get("valueSpace"), "from-the-file")
        self.assertEqual(evaluated.get("valueEscaped"), "first:second")
        self.assertEqual(evaluated.get("valueContinued"), "one two")
        self.assertEqual(evaluated.get("valueCommented"), "from-the-file")

    def test_the_environment_wins_over_the_file(self):
        evaluated = self._evaluate(
            self.properties,
            "out-environment",
            {"FIXTURE_ENVIRONMENT": ENVIRONMENT_VALUE},
        )

        self.assertEqual(
            evaluated.get("valueEnvironment"),
            ENVIRONMENT_VALUE,
            "the environment did not win over the checkout's file",
        )

    def test_a_missing_file_is_an_empty_configuration(self):
        evaluated = self._evaluate(
            self.workspace / "there-is-no-such-file",
            "out-missing",
            {"FIXTURE_ENVIRONMENT": ENVIRONMENT_VALUE},
        )

        self.assertEqual(evaluated.get("valueEquals"), "")
        self.assertEqual(evaluated.get("valueColon"), "")


if __name__ == "__main__":
    unittest.main()
