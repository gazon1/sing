"""The environment inputs of the AppConfig generation are an EXPLICIT contract.

The application configuration reads the environment, and the environment is
the one input of the configuration that a build does not carry in its
checkout. What the configuration may read is therefore a contract, and the
contract is a DECLARATION: the names are written down in the build script,
the plugin reads the declared names and nothing else, and a name that is not
declared is not readable by a module.

The repository used to carry a second contract beside it — an allowlist file
with a classification per variable — and the two answers to the question
"what may this read" were a pipeline with two rules. The allowlist is gone,
and what is left is checked here:

* the declaration names the six variables of the configuration, and the
  checkout's own file carries the key of each of them;
* the build reads no environment and no system property beyond the declared
  names — a build that reads the whole environment reads the whole
  environment;
* the release gate, the second reader of the names, names the same variables
  and the same keys;
* nothing of the removed policy is left: no file, no build property, no
  classification and no parser of one.
"""

from __future__ import annotations

import pathlib
import unittest

from app_config_environment import BUILD_SCRIPT, declared_inputs, gate_variables

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The environment inputs of the configuration, and the key of the checkout's
#: own file each of them falls back to.
EXPECTED_INPUTS = {
    "SUPABASE_URL": "supabase.url",
    "SUPABASE_ANON_KEY": "supabase.anonKey",
    "SUPABASE_PRODUCTION_URL": "supabase.production.url",
    "SUPABASE_PRODUCTION_ANON_KEY": "supabase.production.anonKey",
    "GOOGLE_CLIENT_ID": "google.client.id",
    "GOOGLE_PRODUCTION_CLIENT_ID": "google.production.clientId",
}


class TheDeclarationTest(unittest.TestCase):
    """What the build declares, and what it does not read besides."""

    def setUp(self):
        self.text = BUILD_SCRIPT.read_text(encoding="utf-8")

    def test_the_declaration_names_the_variables_of_the_configuration(self):
        self.assertEqual(declared_inputs(), EXPECTED_INPUTS)

    def test_the_build_reads_no_environment_beyond_the_declared_names(self):
        """A build that reads the whole environment reads the whole environment."""
        code = code_of_the_build_script()
        for marker in ("System.getenv", "System.getProperties", "System.getProperty"):
            with self.subTest(marker=marker):
                self.assertTrue(
                    marker not in code,
                    f"the build reads '{marker}' — the declaration is the boundary of "
                    "what the configuration may read",
                )

    def test_the_declaration_is_not_a_build_property(self):
        """A declaration in a property is a declaration nobody reviews."""
        self.assertNotIn(
            "appConfig.environment",
            self.text,
            "the environment inputs are declared in a build property — a name nobody "
            "read is a name nobody declared",
        )


class TheReleaseGateTest(unittest.TestCase):
    """The gate names the same variables as the declaration."""

    def setUp(self):
        self.inputs = declared_inputs()
        self.gate = gate_variables()

    def test_every_variable_of_the_gate_is_declared(self):
        for name in (
            "productionVariables",
            "googleProductionVariables",
            "developmentVariables",
        ):
            for variable in self.gate[name]:
                with self.subTest(variable=variable):
                    self.assertIn(
                        variable,
                        self.inputs,
                        "the release gate names a variable the generation does not "
                        "declare — the gate would tell the release to supply a value "
                        "that nothing reads",
                    )

    def test_every_key_of_the_gate_is_the_key_of_a_declared_variable(self):
        keys = dict(self.inputs)
        for name in (
            "productionLocalKeys",
            "googleProductionLocalKeys",
            "developmentLocalKeys",
        ):
            for key in self.gate[name]:
                with self.subTest(key=key):
                    self.assertIn(
                        key,
                        keys.values(),
                        "the release gate names a key of the checkout's own file that "
                        "no declared variable falls back to",
                    )

    def test_the_gate_and_the_declaration_cover_the_same_variables(self):
        named = {
            variable
            for name in (
                "productionVariables",
                "googleProductionVariables",
                "developmentVariables",
            )
            for variable in self.gate[name]
        }
        self.assertEqual(named, set(self.inputs))


class TheRemovedPolicyTest(unittest.TestCase):
    """Nothing of the removed policy is left behind."""

    def test_the_allowlist_file_is_gone(self):
        self.assertFalse(
            (ROOT / "config" / "app-config" / "approved-environment.tsv").exists(),
            "the allowlist of the approved environment is still there — the declaration "
            "in the build script is the contract, and a second one beside it is a "
            "second answer to the question 'what may this read'",
        )

    def test_the_build_property_of_the_allowlist_is_gone(self):
        text = BUILD_SCRIPT.read_text(encoding="utf-8")
        self.assertNotIn("appConfig.allowlist", text)

    def test_the_parser_of_the_allowlist_is_gone(self):
        text = BUILD_SCRIPT.read_text(encoding="utf-8")
        self.assertNotIn("approvedEnvironment", text)

    def test_the_classifications_of_the_allowlist_are_gone(self):
        for marker in ("public-identifier", "publishable-client-config"):
            with self.subTest(marker=marker):
                self.assertTrue(
                    marker not in text_of_the_application(),
                    f"the classification '{marker}' is still in the application — the "
                    "safety of the inputs comes from the explicit contract, and not from "
                    "a classification of the variables",
                )


def code_of_the_build_script() -> str:
    """The build script without its comments.

    A comment that NAMES a read is not a read: the comments of the build
    script talk about the tools that read their own properties, and a check
    that cannot tell a comment from a call is a check that fires on the
    wrong thing.
    """

    return "\n".join(
        line
        for line in BUILD_SCRIPT.read_text(encoding="utf-8").splitlines()
        if not line.strip().startswith("//")
    )


def text_of_the_application() -> str:
    """The text of the files that could carry a classification.

    The search is narrow on purpose: the build script of the shared module and
    the scripts of the repository — not the decisions, which are the record
    of what was decided and are not rewritten. A classification is a policy
    of the application, and the application is what those files are.
    """

    parts = [BUILD_SCRIPT.read_text(encoding="utf-8")]
    for path in sorted((ROOT / "scripts").rglob("*.py")):
        if "tests" in path.relative_to(ROOT / "scripts").parts:
            continue
        parts.append(path.read_text(encoding="utf-8"))
    return "\n".join(parts)


if __name__ == "__main__":
    unittest.main()
