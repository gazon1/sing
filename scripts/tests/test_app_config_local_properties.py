#!/usr/bin/env python3
"""Tests for the channel that reads the checkout's own `local.properties`.

`local.properties` is the file the ecosystem reads with
`java.util.Properties`: the Android plugin reads it that way, and so does
every other tool that has to read it. The channel that fills the build-time
configuration reads it that way too — the channel lives in the Pkl codegen
plugin (`dev.gazon1.pkl-kmp`), and the plugin reads the file with
`java.util.Properties`: a hand-written parser that accepts `=` and nothing
else rejects the other forms of the format — `key: value`, `key value`, the
escaped characters and the continued lines — and rejects them silently,
which is the worst way to reject a file.

The tests come in two kinds, and each kind answers a question the other
cannot:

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

The rules of the channel itself — the environment first, the file second, the
trimming of the values and the refusal of an empty value — are proved by the
suite of the plugin that owns the channel, which lives in the external
repository (`gazon1/pkl-kotlin-gradle-plugin`), where they are functions and
not the lines of a build script.

The channel test does NOT use the checkout's own `local.properties`: it points
the channel at a fixture with `-PappConfig.localProperties`, so a check never
writes to the file of the developer who runs it.

The fixture reads the environment variables the application DECLARES — the
six names of `appConfigEnvironmentInputs` in `shared/build.gradle.kts`. The
declaration is the contract: the plugin reads the declared names and nothing
else, so a fixture that read any other name would read nothing at all. The
fixture is therefore a configuration of the real shape, and the forms of the
format are covered by as many variables as the declaration has.
"""


import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The switch that says Gradle is there and the channel has to hold.
GRADLE_ENV = "APP_CONFIG_LOCAL_PROPERTIES_GRADLE"

#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI, where the
#: workflow sets the Gradle home up itself.
WRAPPER = "./gradlew" if os.environ.get("CI") else "./gw"

#: The directory the evaluation publishes into.
#:
#: It is INSIDE the build directory of the project: the external Pkl plugin
#: owns the directory it publishes into, and it refuses an output directory
#: outside of it. The temporary workspace of the test holds the fixture and
#: the checkout's own file — the inputs — and not the output.
OUTPUT_PROPERTY = "app-config-local-properties"
OUTPUT_ROOT = ROOT / "shared" / "build" / OUTPUT_PROPERTY

#: How long a Gradle run may take. The build of this repository is not small,
#: and a timeout that is too short fails the test for the wrong reason.
GRADLE_TIMEOUT = 900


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


#: The variables the application declares, and the key of the checkout's file
#: each of them falls back to. These are the names of
#: `appConfigEnvironmentInputs` — the declaration is the ONE contract, and the
#: fixture reads what the real configuration reads.
FIXTURE_VARIABLES = (
    ("SUPABASE_URL", "the value the fixture reads with an equals sign", "supabase.url"),
    ("SUPABASE_ANON_KEY", "the value the fixture reads with a colon", "supabase.anonKey"),
    ("SUPABASE_PRODUCTION_URL", "the value the fixture reads with a space", "supabase.production.url"),
    (
        "SUPABASE_PRODUCTION_ANON_KEY",
        "the value the fixture reads with an escaped character",
        "supabase.production.anonKey",
    ),
    ("GOOGLE_CLIENT_ID", "the value the fixture reads with a continued line", "google.client.id"),
    (
        "GOOGLE_PRODUCTION_CLIENT_ID",
        "the value the fixture reads below a comment",
        "google.production.clientId",
    ),
)

#: The names of the variables, for the environment of a run.
VARIABLE_NAMES = tuple(name for name, _what, _key in FIXTURE_VARIABLES)

#: The module the fixture evaluates: the root module of the configuration,
#: so the whole pipeline runs — the evaluation and the policy — and not only
#: the first half of it.
FIXTURE_MODULE = """module com.singularity.todo.core.config.AppConfig

/// The value the fixture reads with an equals sign.
valueEquals: String = read("env:SUPABASE_URL")

/// The value the fixture reads with a colon.
valueColon: String = read("env:SUPABASE_ANON_KEY")

/// The value the fixture reads with a space.
valueSpace: String = read("env:SUPABASE_PRODUCTION_URL")

/// The value the fixture reads with an escaped character.
valueEscaped: String = read("env:SUPABASE_PRODUCTION_ANON_KEY")

/// The value the fixture reads with a continued line.
valueContinued: String = read("env:GOOGLE_CLIENT_ID")

/// The value the fixture reads below a comment.
valueCommented: String = read("env:GOOGLE_PRODUCTION_CLIENT_ID")

/// The value the fixture validates, before the validation.
hidden rawConstrained: String = read("env:GOOGLE_PRODUCTION_CLIENT_ID")

/// A value with a constraint. The constraint is strict on purpose: a value
/// with a space at the end of it is NOT the value it looks like, and the
/// evaluation has to say so.
class Constrained {
  value: String(matches(Regex("https://[a-z.]+")))
}

/// The validated value, or null when the build supplies none.
valueConstrained: Constrained? =
  if (rawConstrained.isEmpty) null
  else new Constrained { value = rawConstrained }
"""

#: The checkout's file of the fixture: every form of the format in one file,
#: and a comment that must be ignored.
FIXTURE_PROPERTIES = (
    "supabase.url=from-the-file\n"
    "supabase.anonKey: from-the-file\n"
    "supabase.production.url from-the-file\n"
    "supabase.production.anonKey=first\\:second\n"
    "google.client.id=one \\\n"
    "    two\n"
    "# a comment the channel must ignore\n"
    "google.production.clientId=https://example.supabase.co\n"
)

#: The checkout's file of the trimming: the values the channel has to trim,
#: and the value with a space at the end of it that has to reach the
#: validation as the value it is.
TRIMMED_PROPERTIES = (
    # A value that is VALIDATED, and that carries a space at the end of the
    # line: the validation has to see the value without it.
    "google.production.clientId=https://example.supabase.co \n"
    # A value with a space at the end of the line: the parser of the format
    # keeps it, and the channel is what removes it.
    "supabase.url=https://example.supabase.co \n"
    # A value that starts with a space: the space is escaped, because the
    # format would otherwise skip it.
    "supabase.anonKey=\\ leading-space\n"
    # A value that is nothing but a space.
    "supabase.production.url=\\ \n"
)

#: What the environment says about the one variable the file also carries.
ENVIRONMENT_VALUE = "from-the-environment"

#: The environment of the base evaluation: every variable is empty, and the
#: file of the checkout is the only channel that carries a value. An empty
#: variable says nothing, and it must not hide the value the file carries.
BASE_ENVIRONMENT = {name: "" for name in VARIABLE_NAMES}

#: The environment that overrides the value the file carries.
OVERRIDDEN_ENVIRONMENT = {"SUPABASE_URL": ENVIRONMENT_VALUE}


@unittest.skipUnless(
    os.environ.get(GRADLE_ENV) == "1",
    f"set {GRADLE_ENV}=1 to run the Gradle-backed channel check",
)
class LocalPropertiesChannelTest(unittest.TestCase):
    """What the build does with the checkout's own file."""

    #: The evaluations this class produced, by the question they answered.
    #: Two tests that ask the build the same thing ask it ONCE: the build is
    #: the expensive part, and a CI lane has a clock.
    _evaluations: dict = {}

    @classmethod
    def setUpClass(cls):
        cls.workspace = pathlib.Path(tempfile.mkdtemp(prefix="app-config-channel-"))
        cls._evaluations = {}
        config = cls.workspace / "config"
        config.mkdir()
        (config / "AppConfig.pkl").write_text(FIXTURE_MODULE, encoding="utf-8")
        cls.properties = cls.workspace / "local.properties"
        cls.properties.write_text(FIXTURE_PROPERTIES, encoding="utf-8")
        cls.trimmed = cls.workspace / "trimmed.properties"
        cls.trimmed.write_text(TRIMMED_PROPERTIES, encoding="utf-8")

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.workspace, True)
        cls._evaluations = {}

    def _evaluate(self, properties: pathlib.Path, output: str, environment: dict[str, str]):
        """Evaluate the fixture, and return what the evaluation carried.

        The evaluation is remembered: the questions that ask the same thing
        ask the build ONCE, and the build is what costs the time.
        """
        key = (str(properties), tuple(sorted(environment.items())))
        if key not in self._evaluations:
            result = self._run(properties, output, environment)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            evaluated = OUTPUT_ROOT / output / "AppConfig.json"
            self.assertTrue(evaluated.is_file(), f"the evaluation wrote nothing: {result.stdout}")
            self._evaluations[key] = json.loads(evaluated.read_text(encoding="utf-8"))
        return self._evaluations[key]

    def _run(self, properties: pathlib.Path, output: str, environment: dict[str, str]):
        """Evaluate the fixture, and return what the build said."""
        result = subprocess.run(
            [
                WRAPPER,
                ":shared:generateAppConfig",
                f"-PappConfig.configDir={self.workspace / 'config'}",
                f"-PappConfig.outputDir={OUTPUT_PROPERTY}/{output}",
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
        return result

    def test_the_file_reaches_the_evaluated_configuration(self):
        evaluated = self._evaluate(
            self.properties,
            "out",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(evaluated.get("valueEquals"), "from-the-file")
        self.assertEqual(evaluated.get("valueColon"), "from-the-file")
        self.assertEqual(evaluated.get("valueSpace"), "from-the-file")
        self.assertEqual(evaluated.get("valueEscaped"), "first:second")
        self.assertEqual(evaluated.get("valueContinued"), "one two")
        self.assertEqual(evaluated.get("valueCommented"), "https://example.supabase.co")

    def test_the_environment_wins_over_the_file(self):
        evaluated = self._evaluate(
            self.properties,
            "out-override",
            OVERRIDDEN_ENVIRONMENT,
        )

        self.assertEqual(
            evaluated.get("valueEquals"),
            ENVIRONMENT_VALUE,
            "the environment did not win over the checkout's file",
        )

    def test_a_missing_file_is_an_empty_configuration(self):
        evaluated = self._evaluate(
            self.workspace / "there-is-no-such-file",
            "out-missing",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(evaluated.get("valueEquals"), "")
        self.assertEqual(evaluated.get("valueColon"), "")

    def test_the_values_of_the_file_are_trimmed(self):
        evaluated = self._evaluate(
            self.trimmed,
            "out-trimmed",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(
            evaluated.get("valueEquals"),
            "https://example.supabase.co",
            "the value the file pads with a space at the end of the line kept the "
            "space — a value with a space at the end of it is not the value it looks "
            "like",
        )
        self.assertEqual(
            evaluated.get("valueColon"),
            "leading-space",
            "the value the file starts with a space kept the space",
        )
        self.assertEqual(
            evaluated.get("valueSpace"),
            "",
            "a value that is nothing but a space became a value — an empty value is "
            "not a configuration",
        )

    def test_an_empty_environment_variable_falls_back_to_the_file(self):
        evaluated = self._evaluate(
            self.properties,
            "out",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(
            evaluated.get("valueEquals"),
            "from-the-file",
            "an environment variable that is set to nothing hid the value the "
            "checkout carries — a variable that says nothing must not be the answer",
        )

    def test_a_value_the_environment_declares_is_not_masked_by_the_file(self):
        result = self._run(
            self.properties,
            "out-wrong-value",
            {"GOOGLE_PRODUCTION_CLIENT_ID": "not-a-url"},
        )

        self.assertNotEqual(
            result.returncode,
            0,
            "a value the environment declares was replaced by the value of the file — "
            "a wrong value has to fail the validation loudly, not to be masked by a "
            "fallback",
        )
        diagnostics = result.stdout + result.stderr
        self.assertTrue(
            any(marker in diagnostics for marker in ("valueConstrained", "Constrained", "onstraint")),
            "the build failed for a reason that has nothing to do with the value the "
            f"environment declared:\n{diagnostics}",
        )

    def test_a_value_with_a_space_at_the_end_of_it_passes_the_validation(self):
        evaluated = self._evaluate(
            self.trimmed,
            "out-trimmed",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(
            (evaluated.get("valueConstrained") or {}).get("value"),
            "https://example.supabase.co",
            "the value with a space at the end of it did not reach the validation as "
            "the value it is — the space has to go before the value is validated",
        )

    def test_a_key_that_neither_channel_carries_is_no_configuration(self):
        properties = self.workspace / "local-without-the-keys.properties"
        properties.write_text("supabase.url=from-the-file\n", encoding="utf-8")

        evaluated = self._evaluate(
            properties,
            "out-without-the-keys",
            BASE_ENVIRONMENT,
        )

        self.assertEqual(evaluated.get("valueColon"), "")
        self.assertIsNone(
            evaluated.get("valueConstrained"),
            "a value that neither channel carries became a configuration",
        )


if __name__ == "__main__":
    unittest.main()
