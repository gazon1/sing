"""Tests for `scripts/evaluate-app-config.py` — the policy of the Pkl evaluation.

The evaluation is the one place where the build touches the outside world, and
the policy is what keeps that touch small. The properties asserted here are:

* the APPROVED variables are the ones the repository declares, and a name
  that is not declared is not readable — not by the policy, and not by the
  evaluation, which runs with a sanitized environment;
* a value classified as a secret is refused outright: a secret has no
  business in a generated source file, in a build cache entry or in a build
  scan;
* an unknown classification is refused too — a value nobody classified is not
  a public value until somebody says it is;
* the evaluation reads no module and no resource from outside the
  configuration directory, and no package and no network module;
* the `prop:` scheme is closed, with the one exception Pkl's own renderer
  needs;
* a diagnostic never prints the value of an approved variable.
"""

import importlib.util
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent

_spec = importlib.util.spec_from_file_location(
    "evaluate_app_config", SCRIPTS / "evaluate-app-config.py"
)
policy = importlib.util.module_from_spec(_spec)
sys.modules["evaluate_app_config"] = policy
_spec.loader.exec_module(policy)


class AllowlistTest(unittest.TestCase):
    """What the repository declares, and what is refused."""

    def _write(self, text: str) -> pathlib.Path:
        directory = tempfile.mkdtemp()
        path = pathlib.Path(directory) / "approved-environment.tsv"
        path.write_text(text, encoding="utf-8")
        return path

    def test_the_approved_variables_are_read(self):
        path = self._write(
            "# a comment\n"
            "\n"
            "SUPABASE_URL\tpublic-identifier\tthe project url\n"
            "GOOGLE_CLIENT_ID\tpublic-identifier\tthe OAuth client\n"
        )

        approved = policy.read_allowlist(path)

        self.assertEqual(
            [variable.name for variable in approved],
            ["SUPABASE_URL", "GOOGLE_CLIENT_ID"],
        )

    def test_a_secret_is_refused(self):
        path = self._write("SERVICE_ROLE_KEY\tsecret\tthe server key\n")

        with self.assertRaises(policy.PolicyError) as failure:
            policy.read_allowlist(path)

        self.assertIn("SERVICE_ROLE_KEY", str(failure.exception))
        self.assertIn("secret", str(failure.exception))

    def test_an_unknown_classification_is_refused(self):
        path = self._write("SOMETHING\tprobably-fine\twho knows\n")

        with self.assertRaises(policy.PolicyError) as failure:
            policy.read_allowlist(path)

        self.assertIn("SOMETHING", str(failure.exception))

    def test_a_variable_approved_twice_is_refused(self):
        path = self._write(
            "NAME\tpublic-identifier\tone\nNAME\tpublic-identifier\ttwo\n"
        )

        with self.assertRaises(policy.PolicyError) as failure:
            policy.read_allowlist(path)

        self.assertIn("NAME", str(failure.exception))

    def test_a_line_without_a_classification_is_refused(self):
        path = self._write("NAME\n")

        with self.assertRaises(policy.PolicyError):
            policy.read_allowlist(path)

    def test_the_production_allowlist_declares_exactly_the_build_time_configuration(self):
        path = (
            pathlib.Path(__file__).resolve().parent.parent.parent
            / "config"
            / "app-config"
            / "approved-environment.tsv"
        )

        approved = policy.read_allowlist(path)

        self.assertEqual(
            [variable.name for variable in approved],
            [
                "SUPABASE_URL",
                "SUPABASE_ANON_KEY",
                "SUPABASE_PRODUCTION_URL",
                "SUPABASE_PRODUCTION_ANON_KEY",
                "GOOGLE_CLIENT_ID",
            ],
            "the approved environment is the build-time configuration of the application, "
            "and nothing else — the two Supabase pairs are the build-time configuration of "
            "the two variants (#3850)",
        )

    def test_the_production_allowlist_declares_no_secret(self):
        path = (
            pathlib.Path(__file__).resolve().parent.parent.parent
            / "config"
            / "app-config"
            / "approved-environment.tsv"
        )

        approved = policy.read_allowlist(path)

        self.assertEqual(
            [variable.name for variable in approved if variable.classification == "secret"],
            [],
            "a secret never reaches a generated source file, a build cache entry or a "
            "build scan",
        )


class EnvironmentTest(unittest.TestCase):
    """What the evaluation may read, and what it may not."""

    def test_only_the_approved_variables_are_collected(self):
        approved = [
            policy.ApprovedVariable(name="APPROVED", classification="public-identifier")
        ]
        environment = {"APPROVED": "yes", "OTHER": "no"}

        values = policy.collect_values(approved, environment)

        self.assertEqual(values, {"APPROVED": "yes"})

    def test_an_approved_variable_that_is_not_set_is_empty(self):
        approved = [
            policy.ApprovedVariable(name="APPROVED", classification="public-identifier")
        ]

        # The value is empty and not absent: Pkl's `read("env:NAME")` is a
        # FAILING read when the variable is not there, and a module cannot catch
        # a failure — so the empty value is what lets a module declare an
        # OPTIONAL value.
        self.assertEqual(policy.collect_values(approved, {}), {"APPROVED": ""})

    def test_an_approved_variable_that_is_set_to_nothing_is_empty(self):
        approved = [
            policy.ApprovedVariable(name="APPROVED", classification="public-identifier")
        ]

        # A variable that is set to nothing says nothing, and the value the
        # evaluator reads is the empty one — the same value an absent variable
        # has. The build drops such a value before the evaluation (the
        # channel falls back to the checkout's own file), and the policy
        # treats it as what it is: no value at all, and not a finding.
        values = policy.collect_values(approved, {"APPROVED": ""})

        self.assertEqual(values, {"APPROVED": ""})
        self.assertEqual(policy.find_secret_values(values), [])


class CommandTest(unittest.TestCase):
    """The command the evaluation runs."""

    def test_the_flags_refuse_everything_the_policy_forbids(self):
        command = policy.build_command(
            mode="eval",
            java="/usr/bin/java",
            pkl_classpath="/tmp/pkl-tools.jar",
            root_dir="/checkout/config/app-config",
            module="/checkout/config/app-config/AppConfig.pkl",
            output="/checkout/build/AppConfig.json",
        )

        self.assertIn("--no-project", command)
        self.assertIn("--allowed-modules=file:", command)
        self.assertIn("--allowed-resources=env:,prop:pkl.outputFormat", command)
        self.assertIn("--root-dir", command)
        self.assertNotIn("--allowed-modules=package:", command)


class RedactionTest(unittest.TestCase):
    """A diagnostic never prints a value."""

    def test_a_value_in_a_diagnostic_is_replaced(self):
        text = "the value https://example.supabase.co is not acceptable"

        redacted = policy.redact(text, {"SUPABASE_URL": "https://example.supabase.co"})

        self.assertNotIn("https://example.supabase.co", redacted)
        self.assertIn("<redacted>", redacted)

    def test_a_diagnostic_without_a_value_is_left_alone(self):
        text = "Refusing to read resource `prop:user.name`"

        self.assertEqual(policy.redact(text, {"NAME": "value"}), text)


class SecretShapeTest(unittest.TestCase):
    """A declaration that looks like a secret is refused.

    The shape is the evidence: a NAME that says "secret" and a VALUE that
    has the shape of a key are both refused, and a public identifier — a
    client id, a project id — is neither and stays.
    """

    def _write(self, text: str) -> pathlib.Path:
        directory = tempfile.mkdtemp()
        path = pathlib.Path(directory) / "Module.pkl"
        path.write_text(text, encoding="utf-8")
        return path

    def test_a_property_named_like_a_secret_is_found(self):
        path = self._write('apiKey: String = "a-value-that-looks-public"\n')

        findings = policy.find_secret_declarations(path)

        self.assertEqual(len(findings), 1)
        self.assertIn("apiKey", findings[0])

    def test_a_property_holding_a_secret_shape_is_found(self):
        path = self._write('defaultModelId: String = "sk-0123456789abcdef0123"\n')

        findings = policy.find_secret_declarations(path)

        self.assertEqual(len(findings), 1)
        self.assertIn("defaultModelId", findings[0])

    def test_a_public_identifier_is_not_a_secret(self):
        path = self._write('supabaseProjectId: String = "abcdefghijklmnopqrst"\n')

        findings = policy.find_secret_declarations(path)

        self.assertEqual(findings, [])

    def test_a_commented_declaration_is_not_a_declaration(self):
        path = self._write('// apiKey: String = "sk-0123456789abcdef0123"\n')

        findings = policy.find_secret_declarations(path)

        self.assertEqual(findings, [])

    def test_a_module_without_a_value_is_scanned_for_its_name(self):
        path = self._write("password: String\n")

        findings = policy.find_secret_declarations(path)

        self.assertEqual(len(findings), 1)
        self.assertIn("password", findings[0])


class SecretShapeOfTheEnvironmentTest(unittest.TestCase):
    """The value of an approved variable is checked like a declaration.

    The classification says what a variable is FOR. It does not make a
    key-shaped value a public identifier — and a value that has the shape of
    a secret has no business in the output, in the diagnostics or in the
    build cache.
    """

    def test_a_public_identifier_passes(self):
        findings = policy.find_secret_values(
            {"SUPABASE_URL": "https://example.supabase.co"}
        )

        self.assertEqual(findings, [])

    def test_an_openai_style_secret_is_refused(self):
        findings = policy.find_secret_values(
            {"PUBLIC_TOKEN": "sk-0123456789abcdef01234567"}
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("PUBLIC_TOKEN", findings[0])
        self.assertIn("OpenAI-style", findings[0])

    def test_a_github_token_is_refused(self):
        findings = policy.find_secret_values(
            {"PUBLIC_TOKEN": "ghp_0123456789abcdefghijklmnop"}
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("PUBLIC_TOKEN", findings[0])
        self.assertIn("GitHub", findings[0])

    def test_the_value_is_not_in_the_diagnostic(self):
        secret = "sk-0123456789abcdef01234567"

        findings = policy.find_secret_values({"PUBLIC_TOKEN": secret})

        self.assertNotIn(secret, "\n".join(findings))

    def test_an_absent_variable_is_empty_and_is_not_a_finding(self):
        values = policy.collect_values(
            [policy.ApprovedVariable(name="APPROVED", classification="public-identifier")],
            {},
        )

        self.assertEqual(values, {"APPROVED": ""})
        self.assertEqual(policy.find_secret_values(values), [])

    def test_an_unapproved_variable_never_reaches_the_evaluator(self):
        values = policy.collect_values(
            [policy.ApprovedVariable(name="APPROVED", classification="public-identifier")],
            {"APPROVED": "yes", "SERVICE_ROLE_KEY": "sk-0123456789abcdef01234567"},
        )

        self.assertEqual(values, {"APPROVED": "yes"})
        self.assertEqual(policy.find_secret_values(values), [])


class PublishableKeyTest(unittest.TestCase):
    """A publishable key is the one value the shape scan lets through.

    The anon key of a Supabase project and the service-role key of the same
    project are both JSON web tokens, so the shape alone cannot tell them
    apart. The payload can: the publishable one claims the `anon` role, and
    the other one claims `service_role`.

    So a token is allowed exactly when it claims the publishable role, and a
    token that claims any other role — or none — is refused, whatever the
    classification says.
    """

    #: A token that claims the publishable role of a Supabase project.
    ANON_TOKEN = (
        "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
        "eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6InBsYWNlaG9sZGVyIiwicm9sZSI6ImFub24iLCJpYXQiOjE2NDAxMDEwMDAwLCJleHAiOjE5NTU2NzUwMDAwfQ."
        "placeholder"
    )

    #: The same token, claiming the role of the server key.
    SERVICE_ROLE_TOKEN = (
        "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
        "eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6InBsYWNlaG9sZGVyIiwicm9sZSI6InNlcnZpY2Vfcm9sZSIsImlhdCI6MTY0MDEwMTAwMDAsImV4cCI6MTk1NTY3NTAwMDB9."
        "placeholder"
    )

    def _token_with_role(self, role: str) -> str:
        import base64
        import json

        payload = base64.urlsafe_b64encode(
            json.dumps({"iss": "supabase", "role": role}).encode()
        ).decode().rstrip("=")
        return "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9." + payload + ".placeholder"

    def test_the_publishable_key_is_read_as_a_publishable_key(self):
        self.assertTrue(policy.is_publishable_token(self.ANON_TOKEN))

    def test_the_service_role_key_is_not_a_publishable_key(self):
        self.assertFalse(policy.is_publishable_token(self.SERVICE_ROLE_TOKEN))

    def test_a_token_that_claims_no_role_is_not_a_publishable_key(self):
        self.assertFalse(policy.is_publishable_token(self._token_with_role("")))

    def test_a_value_that_is_not_a_token_is_not_a_publishable_key(self):
        self.assertFalse(policy.is_publishable_token("sb_publishable_not-a-token"))

    def test_the_publishable_key_is_not_a_finding(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.ANON_TOKEN},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(findings, [])

    def test_the_service_role_key_is_a_finding_even_when_it_is_classified_as_publishable(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.SERVICE_ROLE_TOKEN},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("SUPABASE_ANON_KEY", findings[0])

    def test_a_token_without_the_publishable_classification_is_a_finding(self):
        findings = policy.find_secret_values(
            {"SOME_ID": self.ANON_TOKEN},
            {"SOME_ID": "public-identifier"},
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("SOME_ID", findings[0])

    def test_the_google_oauth_client_secret_is_refused(self):
        findings = policy.find_secret_values(
            {"GOOGLE_CLIENT_ID": "GOCSPX-0123456789abcdefghij"},
            {"GOOGLE_CLIENT_ID": "public-identifier"},
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("GOOGLE_CLIENT_ID", findings[0])
        self.assertIn("client secret", findings[0])


class SupabaseKeyFormatTest(unittest.TestCase):
    """The keys of a Supabase project, in the format they come in.

    A Supabase project has two kinds of key, and the NEW format says which
    is which in the shape of the key itself: `sb_publishable_...` is the key
    that ships in every copy of the application, and `sb_secret_...` is the
    key that never may.

    The OLD format says it in the payload of a JSON web token, and the scan
    reads the payload: the anon key claims the `anon` role and ships, the
    service-role key claims `service_role` and never does.

    So the policy has to know both formats, and it has to know them at EVERY
    boundary: a new-format secret key that the shape scan does not recognize
    is a secret that reaches the generated source file, the build cache
    entry and the build scan with it.
    """

    #: The publishable key of the NEW format. It ships, and it stays.
    PUBLISHABLE_KEY = (
        "sb_publishable_abcdefghijklmnopqrst_"
        "1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0"
    )

    #: The secret key of the NEW format. It never ships, and it never ships
    #: by accident either.
    SECRET_KEY = (
        "sb_secret_abcdefghijklmnopqrst_"
        "1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0"
    )

    #: A token whose payload cannot be read: not a base64url payload, not a
    #: JSON document, and therefore a key nobody may classify.
    BROKEN_TOKEN = "eyJhbGciOiJIUzI1NiJ9.bm90LWEtcGF5bG9hZA.placeholder"

    def _token_with_role(self, role: str) -> str:
        import base64
        import json

        payload = base64.urlsafe_b64encode(
            json.dumps({"iss": "supabase", "role": role}).encode()
        ).decode().rstrip("=")
        return "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9." + payload + ".placeholder"

    def test_the_publishable_key_of_the_new_format_is_not_a_finding(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.PUBLISHABLE_KEY},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(findings, [])

    def test_the_secret_key_of_the_new_format_is_a_finding(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.SECRET_KEY},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)
        self.assertIn("SUPABASE_ANON_KEY", findings[0])

    def test_the_finding_does_not_name_the_value(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.SECRET_KEY},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)
        self.assertNotIn(self.SECRET_KEY, findings[0])

    def test_the_publishable_classification_does_not_excuse_the_secret_key(self):
        """The classification says what a variable is FOR.

        It does not turn a key-shaped value into a public identifier — and a
        variable that holds the SECRET key of a project is exactly the case
        where the classification lies: the variable is classified as the
        publishable key, and it carries the other one.
        """

        for classification in (
            policy.PUBLISHABLE_CLASSIFICATION,
            "public-identifier",
            "",
        ):
            with self.subTest(classification=classification):
                findings = policy.find_secret_values(
                    {"SUPABASE_ANON_KEY": self.SECRET_KEY},
                    {"SUPABASE_ANON_KEY": classification},
                )

                self.assertEqual(len(findings), 1)

    def test_the_secret_key_of_the_new_format_is_a_finding_in_the_evaluated_output(self):
        findings = policy.find_secret_values_in_data(
            {"supabase": {"endpoints": {"anonKey": self.SECRET_KEY}}}
        )

        self.assertEqual(len(findings), 1)
        self.assertNotIn(self.SECRET_KEY, findings[0])

    def test_the_publishable_key_of_the_new_format_is_not_a_finding_in_the_output(self):
        findings = policy.find_secret_values_in_data(
            {"supabase": {"endpoints": {"anonKey": self.PUBLISHABLE_KEY}}}
        )

        self.assertEqual(findings, [])

    def test_a_declaration_that_holds_the_secret_key_is_a_finding(self):
        path = pathlib.Path(tempfile.mkdtemp()) / "Module.pkl"
        path.write_text(
            "module com.example.Module\n\nkey: String = \"" + self.SECRET_KEY + "\"\n",
            encoding="utf-8",
        )

        findings = policy.find_secret_declarations(path)

        self.assertEqual(len(findings), 1)
        self.assertNotIn(self.SECRET_KEY, findings[0])

    def test_the_legacy_publishable_key_is_not_a_finding(self):
        token = self._token_with_role("anon")

        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": token},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(findings, [])

    def test_the_legacy_service_role_key_is_a_finding(self):
        token = self._token_with_role("service_role")

        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": token},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)

    def test_a_legacy_token_with_an_unknown_role_is_a_finding(self):
        token = self._token_with_role("authenticated")

        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": token},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)

    def test_a_legacy_token_with_a_broken_payload_is_a_finding(self):
        findings = policy.find_secret_values(
            {"SUPABASE_ANON_KEY": self.BROKEN_TOKEN},
            {"SUPABASE_ANON_KEY": policy.PUBLISHABLE_CLASSIFICATION},
        )

        self.assertEqual(len(findings), 1)

    def test_the_secret_key_never_starts_the_evaluator(self):
        """The check is BEFORE the subprocess, and not inside it.

        The moment the evaluator reads a secret, it is in the output, in the
        diagnostics and in the build cache.
        """

        directory = pathlib.Path(tempfile.mkdtemp())
        modules = directory / "app-config"
        modules.mkdir()
        (modules / "AppConfig.pkl").write_text(
            "module com.example.AppConfig\n", encoding="utf-8"
        )
        allowlist = directory / "approved-environment.tsv"
        allowlist.write_text(
            "SUPABASE_ANON_KEY\tpublishable-client-config\tthe anon key\n",
            encoding="utf-8",
        )
        calls = []
        original = policy.run
        policy.run = lambda *args, **kwargs: calls.append(args) or 0
        self.addCleanup(setattr, policy, "run", original)

        with self.assertRaises(policy.PolicyError) as failure:
            policy.evaluate(
                mode="eval",
                pkl_classpath="/tmp/pkl-tools.jar",
                modules_dir=modules,
                root_module="AppConfig.pkl",
                root_dir=str(modules),
                allowlist=allowlist,
                output=modules / "AppConfig.json",
                output_dir=None,
                java="/usr/bin/java",
                working_dir=str(modules),
                environment={"SUPABASE_ANON_KEY": self.SECRET_KEY},
            )

        self.assertEqual(calls, [], "the evaluator ran before the values were checked")
        self.assertIn("SUPABASE_ANON_KEY", str(failure.exception))
        self.assertNotIn(self.SECRET_KEY, str(failure.exception))


class TheCheckRunsBeforeTheEvaluatorTest(unittest.TestCase):
    """A refused value never reaches the evaluator.

    The check is before the subprocess and not inside it: a value that has
    the shape of a secret is refused before the evaluation reads it, because
    the moment the evaluator reads it, it is in the output, in the
    diagnostics and in the build cache.
    """

    def _checkout(self) -> tuple[pathlib.Path, pathlib.Path]:
        directory = pathlib.Path(tempfile.mkdtemp())
        modules = directory / "app-config"
        modules.mkdir()
        (modules / "AppConfig.pkl").write_text(
            "module com.example.AppConfig\n", encoding="utf-8"
        )
        allowlist = directory / "approved-environment.tsv"
        allowlist.write_text(
            "PUBLIC_TOKEN\tpublic-identifier\tthe public token\n", encoding="utf-8"
        )
        return modules, allowlist

    def test_a_refused_value_never_starts_the_evaluator(self):
        modules, allowlist = self._checkout()
        calls = []
        original = policy.run
        policy.run = lambda *args, **kwargs: calls.append(args) or 0
        self.addCleanup(setattr, policy, "run", original)

        with self.assertRaises(policy.PolicyError) as failure:
            policy.evaluate(
                mode="eval",
                pkl_classpath="/tmp/pkl-tools.jar",
                modules_dir=modules,
                root_module="AppConfig.pkl",
                root_dir=str(modules),
                allowlist=allowlist,
                output=modules / "AppConfig.json",
                output_dir=None,
                java="/usr/bin/java",
                working_dir=str(modules),
                environment={"PUBLIC_TOKEN": "sk-0123456789abcdef01234567"},
            )

        self.assertEqual(calls, [], "the evaluator ran before the values were checked")
        self.assertIn("PUBLIC_TOKEN", str(failure.exception))
        self.assertNotIn("sk-0123456789abcdef01234567", str(failure.exception))

    def test_the_evaluator_sees_the_approved_variables_and_nothing_else(self):
        modules, allowlist = self._checkout()
        seen = []
        original = policy.run

        def record(command, environment, values, working_dir):
            seen.append(dict(environment))
            return 0

        policy.run = record
        self.addCleanup(setattr, policy, "run", original)

        policy.evaluate(
            mode="eval",
            pkl_classpath="/tmp/pkl-tools.jar",
            modules_dir=modules,
            root_module="AppConfig.pkl",
            root_dir=str(modules),
            allowlist=allowlist,
            output=modules / "AppConfig.json",
            output_dir=None,
            java="/usr/bin/java",
            working_dir=str(modules),
            environment={
                "PUBLIC_TOKEN": "a-public-token",
                "SERVICE_ROLE_KEY": "a-value-nobody-approved",
            },
        )

        self.assertEqual(seen, [{"PUBLIC_TOKEN": "a-public-token"}])


class GeneratedTreeTest(unittest.TestCase):
    """The generated tree holds exactly what the modules declare.

    A declaration that was removed leaves its generated Kotlin behind, and
    stale Kotlin that still compiles is a value the application can still
    use — so the tree is emptied before the generator writes into it.
    """

    def test_the_stale_file_is_gone_and_the_tree_is_recreated(self):
        directory = pathlib.Path(tempfile.mkdtemp()) / "generated"
        directory.mkdir()
        stale = directory / "Removed.kt"
        stale.write_text("class Removed", encoding="utf-8")

        policy.clean_output_dir(directory)

        self.assertFalse(stale.exists())
        self.assertTrue(directory.is_dir())
        self.assertEqual(list(directory.iterdir()), [])

    def test_a_tree_that_does_not_exist_yet_is_created(self):
        directory = pathlib.Path(tempfile.mkdtemp()) / "generated"

        policy.clean_output_dir(directory)

        self.assertTrue(directory.is_dir())

    def test_a_cleanup_that_fails_is_a_failure(self):
        directory = pathlib.Path(tempfile.mkdtemp()) / "generated"
        directory.mkdir()
        # A file where the tree is expected: the cleanup cannot remove it,
        # and a cleanup that fails is a failure, not a warning.
        blocker = directory / "blocker"
        blocker.write_text("not a directory", encoding="utf-8")
        target = blocker / "generated"

        with self.assertRaises(policy.PolicyError):
            policy.clean_output_dir(target)


if __name__ == "__main__":
    unittest.main()
