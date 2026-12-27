"""The schema of the application configuration, proven by a REAL evaluation.

The suite of the Pkl codegen plugin (`dev.gazon1.pkl-kmp`) proves the POLICY of
the evaluation: what it may read, what it refuses, and what it never prints.
This file proves the SCHEMA — the constraints the Pkl modules declare — and
it proves it the only way a constraint can be proven: by evaluating the real
modules with the real Pkl tools.

A constraint that is only read by a regular expression is a constraint
nobody runs. The URL of a Supabase project is the one value of the
configuration that a developer types by hand, and the rule that refuses a
malformed one has to hold at the moment the build evaluates the schema — not
at the moment the application makes its first request.

The check needs the Pkl tools and a JVM. A lane that has neither SKIPS it,
and a lane that says it wants the check (`APP_CONFIG_SCHEMA_PKL=1`) FAILS
without them: a check that cannot run must not read as a check that passed.
"""

from __future__ import annotations

import json
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
REPO = SCRIPTS.parent
CONFIG = REPO / "config" / "app-config"
ALLOWLIST = CONFIG / "approved-environment.tsv"


#: The publishable key of the NEW format. It ships, and it stays.
PUBLISHABLE_KEY = (
    "sb_publishable_abcdefghijklmnopqrst_1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0"
)

#: The secret key of the NEW format. It never ships.
SECRET_KEY = (
    "sb_secret_abcdefghijklmnopqrst_1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0"
)


def declared_pkl_version() -> str:
    """The version of the Pkl tools the build declares."""

    text = (REPO / "gradle" / "libs.versions.toml").read_text(encoding="utf-8")
    match = re.search(r'^\s*pkl\s*=\s*"([^"]+)"', text, re.MULTILINE)
    if match is None:
        raise RuntimeError("the version of the Pkl tools is not declared")
    return match.group(1)


def find_pkl_jar() -> pathlib.Path | None:
    """The jar of the Pkl tools, as the build resolved it.

    The jar is a build-time dependency of `:shared`, so it lives in the
    Gradle cache. The version is the one the repository declares, so a check
    never runs against tools the build does not use.
    """

    override = os.environ.get("APP_CONFIG_PKL_CLASSPATH")
    if override:
        candidate = pathlib.Path(override)
        return candidate if candidate.is_file() else None

    version = declared_pkl_version()
    roots = []
    gradle_home = os.environ.get("GRADLE_USER_HOME")
    if gradle_home:
        roots.append(pathlib.Path(gradle_home))
    roots.append(pathlib.Path.home() / ".gradle")
    for root in roots:
        base = root / "caches" / "modules-2" / "files-2.1" / "org.pkl-lang" / "pkl-tools"
        if not base.is_dir():
            continue
        for candidate in sorted(base.glob(f"{version}/*/pkl-tools-*.jar")):
            if candidate.is_file():
                return candidate
    return None


def find_java() -> str | None:
    """The JVM the evaluation runs with.

    The build runs the Pkl tools with the JVM that runs the build itself, and
    so does this check: the `JAVA_HOME` of the lane is the JVM the lane has,
    and a shim that needs a version of its own is not a JVM.
    """

    override = os.environ.get("APP_CONFIG_JAVA")
    if override:
        return override if pathlib.Path(override).is_file() else None

    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = pathlib.Path(java_home) / "bin" / "java"
        if candidate.is_file():
            return str(candidate)
    return shutil.which("java")


#: The Gradle wrapper this checkout runs: the private one locally (every
#: worktree has a Gradle home of its own), the plain one in CI.
WRAPPER = "./gradlew" if os.environ.get("CI") else "./gw"

#: How long a Gradle run may take. The build of this repository is not
#: small, and a timeout that is too short fails the test for the wrong
#: reason.
GRADLE_TIMEOUT = 900


def evaluate_with_the_build(values: dict[str, str]) -> subprocess.CompletedProcess:
    """Evaluate the configuration with the REAL build, and return what it said.

    The build owns the policy of the evaluation, and the policy is what
    refuses a secret: the check runs the build, and not a copy of the rules.

    The build reads the checkout's own file, and the check points the channel
    at a file that is not there: a check never reads the configuration of the
    checkout of the developer who runs it.
    """

    build_dir = REPO / "shared" / "build"
    build_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="app-config-schema-", dir=build_dir) as temporary:
        workspace = pathlib.Path(temporary)
        return subprocess.run(
            [
                WRAPPER,
                ":shared:evaluateAppConfig",
                "-PappConfig.outputDir=" + str(workspace / "out"),
                "-PappConfig.localProperties=" + str(workspace / "there-is-no-such-file"),
                "--console=plain",
            ],
            cwd=REPO,
            env={**os.environ, **values},
            capture_output=True,
            text=True,
            timeout=GRADLE_TIMEOUT,
            check=False,
        )


def approved_names() -> list[str]:
    """The variables the allowlist approves.

    They are the only ones the evaluation may see: the environment of the
    evaluator is REPLACED by the approved variables and nothing else, and a
    variable that the allowlist does not name is not readable by a module.
    """

    names = []
    for line in ALLOWLIST.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        names.append(stripped.split(chr(9))[0].strip())
    return names


def evaluate(values: dict[str, str]) -> tuple[int, str, dict | None]:
    """Evaluate the production schema with the given values.

    The evaluation runs with the SANITIZED environment of the build: the
    approved variables and nothing else. A variable that no channel carries
    is passed as an empty value, and an empty value is what lets a module
    declare an optional one.
    """

    jar = find_pkl_jar()
    if jar is None:
        raise unittest.SkipTest("the Pkl tools are not in the Gradle cache")
    java = find_java()
    if java is None:
        raise unittest.SkipTest("no java executable was found")

    output = pathlib.Path(tempfile.mkdtemp()) / "AppConfig.json"
    environment = {name: values.get(name, "") for name in approved_names()}
    result = subprocess.run(
        [
            java,
            "-cp",
            str(jar),
            "org.pkl.cli.Main",
            "eval",
            "--format",
            "json",
            "--no-project",
            "--allowed-modules=file:",
            "--allowed-resources=env:,prop:pkl.outputFormat",
            "--root-dir",
            str(CONFIG),
            "--output-path",
            str(output),
            str(CONFIG / "AppConfig.pkl"),
        ],
        env=environment,
        capture_output=True,
        text=True,
        timeout=600,
        check=False,
    )
    diagnostics = result.stdout + result.stderr
    evaluated = None
    if result.returncode == 0 and output.is_file():
        evaluated = json.loads(output.read_text(encoding="utf-8"))
    return result.returncode, diagnostics, evaluated


class TheToolsAreThereTest(unittest.TestCase):
    """The check itself has to be honest about what it ran."""

    def test_the_tools_are_there_when_the_lane_says_it_wants_the_check(self):
        if os.environ.get("APP_CONFIG_SCHEMA_PKL") != "1":
            self.skipTest("the lane does not ask for the schema check")

        self.assertIsNotNone(find_pkl_jar(), "the Pkl tools are not in the Gradle cache")
        self.assertIsNotNone(find_java(), "no java executable was found")


class SupabaseUrlTest(unittest.TestCase):
    """The URL of a Supabase project, as the schema accepts it.

    The value is the one of the configuration a developer types by hand, and
    the schema is where the rule about it belongs: a local stack speaks plain
    HTTP on a port, a hosted project speaks HTTPS on a domain, and anything
    that is neither is refused before the application makes a request.
    """

    def _accepts(self, url: str) -> None:
        code, diagnostics, evaluated = evaluate(
            {"SUPABASE_URL": url, "SUPABASE_ANON_KEY": PUBLISHABLE_KEY}
        )

        self.assertEqual(code, 0, f"{url!r} was refused: {diagnostics}")
        self.assertIsNotNone(evaluated)
        self.assertEqual(evaluated["supabase"]["development"]["url"], url)

    def _refuses(self, url: str) -> None:
        code, diagnostics, _ = evaluate(
            {"SUPABASE_URL": url, "SUPABASE_ANON_KEY": PUBLISHABLE_KEY}
        )

        self.assertNotEqual(code, 0, f"{url!r} was accepted")
        self.assertIn("url", diagnostics)

    def test_a_https_endpoint_is_accepted(self):
        self._accepts("https://example.supabase.co")

    def test_a_local_http_endpoint_is_accepted(self):
        self._accepts("http://localhost:54321")

    def test_an_ip_endpoint_with_a_port_is_accepted(self):
        self._accepts("http://127.0.0.1:54321")

    def test_an_endpoint_with_a_path_is_accepted(self):
        self._accepts("https://example.supabase.co/rest/v1")

    def test_an_ipv6_endpoint_is_accepted(self):
        self._accepts("http://[::1]:8000")

    def test_a_url_without_a_scheme_is_refused(self):
        self._refuses("example.supabase.co")

    def test_a_url_without_an_authority_is_refused(self):
        self._refuses("https://")

    def test_a_url_with_a_space_in_the_authority_is_refused(self):
        self._refuses("https://exa mple.supabase.co")

    def test_a_url_with_junk_after_the_scheme_is_refused(self):
        self._refuses("https://%%%")


class SupabaseKeyTest(unittest.TestCase):
    """The keys of a Supabase project, through the real schema."""

    def test_the_publishable_key_of_the_new_format_reaches_the_configuration(self):
        code, diagnostics, evaluated = evaluate(
            {
                "SUPABASE_URL": "https://example.supabase.co",
                "SUPABASE_ANON_KEY": PUBLISHABLE_KEY,
            }
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertEqual(
            evaluated["supabase"]["development"]["anonKey"], PUBLISHABLE_KEY
        )

    @unittest.skipUnless(
        os.environ.get("APP_CONFIG_SCHEMA_PKL") == "1",
        "the Gradle-backed policy runs in the schema verification lane",
    )
    def test_the_secret_key_of_the_new_format_never_reaches_the_evaluator(self):
        """The build refuses the key BEFORE the evaluator starts.

        The policy is the plugin's, and the plugin checks the values before
        it runs anything: a secret that reached the evaluator has already
        reached the output, the diagnostics and the build cache.
        """

        result = evaluate_with_the_build(
            {
                "SUPABASE_URL": "https://example.supabase.co",
                "SUPABASE_ANON_KEY": SECRET_KEY,
            }
        )

        self.assertNotEqual(
            result.returncode,
            0,
            "the build accepted the secret key of the new format - a secret never "
            "reaches a generated source file, a build cache entry or a build scan",
        )
        diagnostics = result.stdout + result.stderr
        self.assertIn("SUPABASE_ANON_KEY", diagnostics)
        self.assertNotIn(SECRET_KEY, diagnostics)


class TheTwoPairsTest(unittest.TestCase):
    """The development pair and the production pair are two values (#3850).

    A release build talks to the production project and a debug build talks to
    the development one, and the two are never the same. The schema declares
    them as two PAIRS, so a build that names one of them names the other one
    not at all — and a half pair is no pair, in either of them.
    """

    DEVELOPMENT_URL = "https://development.supabase.co"
    PRODUCTION_URL = "https://production.supabase.co"

    def test_the_development_pair_and_the_production_pair_are_independent(self):
        code, diagnostics, evaluated = evaluate(
            {
                "SUPABASE_URL": self.DEVELOPMENT_URL,
                "SUPABASE_ANON_KEY": PUBLISHABLE_KEY,
                "SUPABASE_PRODUCTION_URL": self.PRODUCTION_URL,
                "SUPABASE_PRODUCTION_ANON_KEY": PUBLISHABLE_KEY,
            }
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertEqual(
            evaluated["supabase"]["development"]["url"], self.DEVELOPMENT_URL
        )
        self.assertEqual(
            evaluated["supabase"]["production"]["url"], self.PRODUCTION_URL
        )

    def test_the_production_pair_alone_is_a_configuration(self):
        code, diagnostics, evaluated = evaluate(
            {
                "SUPABASE_PRODUCTION_URL": self.PRODUCTION_URL,
                "SUPABASE_PRODUCTION_ANON_KEY": PUBLISHABLE_KEY,
            }
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertIsNone(evaluated["supabase"].get("development"))
        self.assertEqual(
            evaluated["supabase"]["production"]["url"], self.PRODUCTION_URL
        )

    def test_a_half_production_pair_is_no_pair(self):
        code, diagnostics, evaluated = evaluate(
            {"SUPABASE_PRODUCTION_URL": self.PRODUCTION_URL}
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertIsNone(evaluated["supabase"].get("production"))

    def test_the_production_url_is_held_to_the_same_rule(self):
        code, diagnostics, _ = evaluate(
            {
                "SUPABASE_PRODUCTION_URL": "https://exa mple.supabase.co",
                "SUPABASE_PRODUCTION_ANON_KEY": PUBLISHABLE_KEY,
            }
        )

        self.assertNotEqual(code, 0, "a malformed production URL was accepted")
        self.assertIn("url", diagnostics)

    @unittest.skipUnless(
        os.environ.get("APP_CONFIG_SCHEMA_PKL") == "1",
        "the Gradle-backed policy runs in the schema verification lane",
    )
    def test_the_secret_key_of_the_new_format_never_reaches_the_production_pair(self):
        result = evaluate_with_the_build(
            {
                "SUPABASE_PRODUCTION_URL": self.PRODUCTION_URL,
                "SUPABASE_PRODUCTION_ANON_KEY": SECRET_KEY,
            }
        )

        self.assertNotEqual(result.returncode, 0, "the build accepted the secret key")
        diagnostics = result.stdout + result.stderr
        self.assertIn("SUPABASE_PRODUCTION_ANON_KEY", diagnostics)
        self.assertNotIn(SECRET_KEY, diagnostics)


class TheGoogleClientIdsTest(unittest.TestCase):
    """The Google client ids of the two projects are two values (#3850).

    An OAuth client id of an installed application is bound to the SIGNING
    CERTIFICATE of that application, and a debug build and a release build are
    signed with different certificates: one client id cannot serve both, and
    the schema declares the two of them the way it declares the two Supabase
    pairs.
    """

    DEVELOPMENT_CLIENT_ID = "111111-dev.apps.googleusercontent.com"
    PRODUCTION_CLIENT_ID = "222222-prod.apps.googleusercontent.com"

    def test_the_development_id_and_the_production_id_are_independent(self):
        code, diagnostics, evaluated = evaluate(
            {
                "GOOGLE_CLIENT_ID": self.DEVELOPMENT_CLIENT_ID,
                "GOOGLE_PRODUCTION_CLIENT_ID": self.PRODUCTION_CLIENT_ID,
            }
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertEqual(
            evaluated["google"]["development"]["value"], self.DEVELOPMENT_CLIENT_ID
        )
        self.assertEqual(
            evaluated["google"]["production"]["value"], self.PRODUCTION_CLIENT_ID
        )

    def test_the_production_id_alone_is_a_client_id(self):
        code, diagnostics, evaluated = evaluate(
            {"GOOGLE_PRODUCTION_CLIENT_ID": self.PRODUCTION_CLIENT_ID}
        )

        self.assertEqual(code, 0, diagnostics)
        self.assertIsNone(evaluated["google"].get("development"))
        self.assertEqual(
            evaluated["google"]["production"]["value"], self.PRODUCTION_CLIENT_ID
        )

    def test_a_build_that_names_no_client_id_has_none(self):
        code, diagnostics, evaluated = evaluate({})

        self.assertEqual(code, 0, diagnostics)
        self.assertIsNone(evaluated["google"].get("development"))
        self.assertIsNone(evaluated["google"].get("production"))

    def test_a_client_id_that_is_not_one_is_refused(self):
        code, diagnostics, _ = evaluate(
            {"GOOGLE_PRODUCTION_CLIENT_ID": "not-a-client-id"}
        )

        self.assertNotEqual(code, 0, "a client id that is not one was accepted")
        self.assertIn("value", diagnostics)


if __name__ == "__main__":
    unittest.main()
