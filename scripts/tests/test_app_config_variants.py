#!/usr/bin/env python3
"""The build-time configuration is ONE contract, and every variant reads its OWN half.

Issue #3668 asks that a release build never inherit a debug-only Supabase
fallback. Issue #3850 asks for the other half of the same requirement: a
release build that talks to the PRODUCTION project, and a debug build that
talks to the development one. The question behind both is a question about
the BUILD, not about a flag: where do the values of the configuration come
from, and can a variant decide on its own what they are?

The answers the repository gives are these:

* the generated configuration is registered on the COMMON source set — one
  directory, one contract, compiled by the Android application and by the
  desktop one, in every variant of both. A variant that wanted its own
  values would need its own generated source, and the Kotlin Multiplatform
  plugin has no build-type-specific source set to put it in;
* no Android build type declares a Supabase or a Google value of its own —
  there is no debug-only value that a release build could inherit, because
  there is no variant-specific value at all. What a variant declares is its
  PROFILE, and the profile names a pair of the one contract: the debug
  manifest names the development pair and the release manifest names the
  production one;
* the release build stops when it names a development project and no
  production one — the gate of the release build reads the evaluated
  configuration and says which values to supply.

The assertions read the two build scripts and the manifests of the two
variants and say what they must contain. The FACT that the variants read
their own half is proven by real builds — the debug and the release assembly
of the Android application — and the outcome of those builds is reported with
the change.
"""

import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SHARED_BUILD = ROOT / "shared" / "build.gradle.kts"
ANDROID_BUILD = ROOT / "androidApp" / "build.gradle.kts"
DEBUG_MANIFEST = ROOT / "androidApp" / "src" / "debug" / "AndroidManifest.xml"
RELEASE_MANIFEST = ROOT / "androidApp" / "src" / "release" / "AndroidManifest.xml"
RELEASE_WORKFLOW = ROOT / ".github" / "workflows" / "release.yml"

#: The attribute the manifest of a variant declares its profile with.
PROFILE_ATTRIBUTE = "com.singularity.todo.buildProfile"


def _block(text: str, opening: str) -> str | None:
    """The body of the block that starts with `opening`, braces included.

    The body is read by counting the braces and not by a pattern: the block
    holds other blocks, and a pattern that stops at the first `}` of them
    reads half of what it means to read.
    """

    start = text.find(opening)
    if start < 0:
        return None
    depth = 0
    for index in range(start, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start : index + 1]
    return None


class TheGeneratedConfigurationTest(unittest.TestCase):
    """One generated contract, for every platform and every variant."""

    def setUp(self):
        self.text = SHARED_BUILD.read_text(encoding="utf-8")

    def test_the_generated_configuration_is_registered_on_the_common_source_set(self):
        block = _block(self.text, "pklCodegens {")

        self.assertIsNotNone(block, "the build declares no pklCodegens block")
        self.assertIn(
            'sourceSets.add("commonMain")',
            block,
            "the generated configuration is not registered on the common source set - a "
            "platform or a variant that registers its own copy compiles a configuration "
            "of its own",
        )

    def test_the_registration_happens_in_one_place(self):
        """The plugin registers the generated Kotlin, and nobody else does.

        The registration is the plugin's: the DSL of the module declares the
        source sets, and the plugin puts the generated directories into them.
        A second registration in the build script is a second contract.

        The check names the tree of the APPLICATION CONFIGURATION and not every
        generated tree: the Wire plugin registers a generated directory of its
        own in the same build script, and that one is a different contract.

        The plugin is EXTERNAL since #4102, and its source is not in this
        repository. What this repository CAN prove is the half it owns: the
        build script registers no generated directory of its own, and the
        registration is the plugin's — the plugin is applied by its id, and the
        in-repository implementation is not applied any more.
        """

        self.assertEqual(
            re.findall(r"kotlin\.srcDir\([^)]*(?:appConfig|app-config|pkl|generated[\"')])", self.text),
            [],
            "the build script registers the generated configuration of the application "
            "of its own - the "
            "registration belongs to the plugin, and a second one is a second contract",
        )
        self.assertIn(
            'id("dev.gazon1.pkl-kmp")',
            self.text,
            "the build does not apply the external Pkl plugin - the registration of the "
            "generated tree belongs to it, and nothing else registers it",
        )
        self.assertNotIn(
            'id("singularity.pkl")',
            self.text,
            "the build still applies the in-repository plugin - two implementations of one "
            "integration are two answers to the question 'what may this read'",
        )


class TheAndroidVariantsTest(unittest.TestCase):
    """No variant declares a value of its own.

    The migration moved the Supabase and the Google values out of
    `BuildConfig`. A field that a build type declares is a field that a
    release build can carry and a debug build can differ from — and the
    requirement of #3668 is that there is no such field.
    """

    def setUp(self):
        self.text = ANDROID_BUILD.read_text(encoding="utf-8")

    def test_no_build_type_declares_a_supabase_value(self):
        declarations = re.findall(
            r"buildConfigField\([^)]*\"(?:SUPABASE_URL|SUPABASE_ANON_KEY)\"",
            self.text,
        )

        self.assertEqual(
            declarations,
            [],
            "a build type declares a Supabase value — a value that a variant can differ on "
            "is a value a release build can inherit from a debug build",
        )

    def test_no_build_type_declares_a_google_client_id(self):
        declarations = re.findall(
            r"buildConfigField\([^)]*\"GOOGLE_CLIENT_ID\"",
            self.text,
        )

        self.assertEqual(
            declarations,
            [],
            "a build type declares a Google client id — the id of the configuration belongs "
            "to the generated contract and not to a variant",
        )


class TheVariantProfileTest(unittest.TestCase):
    """The variant declares its PROFILE, and the profile names a pair (#3850).

    The manifest of a variant is the one place a variant says what it is, and
    the merged manifest of the APK is what the application reads. A build field
    would put the answer of the debug build into every copy of the application.
    """

    def test_the_debug_manifest_declares_the_development_profile(self):
        self.assertTrue(
            DEBUG_MANIFEST.is_file(),
            "the debug manifest of the Android application does not exist",
        )
        text = DEBUG_MANIFEST.read_text(encoding="utf-8")

        self.assertIn(PROFILE_ATTRIBUTE, text, "the debug manifest declares no profile")
        self.assertIn('android:value="development"', text)

    def test_the_release_manifest_declares_the_production_profile(self):
        self.assertTrue(
            RELEASE_MANIFEST.is_file(),
            "the release manifest of the Android application does not exist — a release build "
            "would fall back to what the build is, and the two would not be told apart",
        )
        text = RELEASE_MANIFEST.read_text(encoding="utf-8")

        self.assertIn(PROFILE_ATTRIBUTE, text, "the release manifest declares no profile")
        self.assertIn('android:value="production"', text)

    def test_the_release_build_depends_on_the_gate_of_the_production_project(self):
        text = ANDROID_BUILD.read_text(encoding="utf-8")

        self.assertIn(
            ":shared:checkProductionAppConfig",
            text,
            "the release build does not consult the gate — a release that names a development "
            "project and no production one would ship without saying anything",
        )


class TheReleasePipelineTest(unittest.TestCase):
    """The release pipeline feeds the PRODUCTION pair to the release build (#3850).

    Without this wiring the production pair is a pair nobody can supply: the
    pipeline names no Supabase value at all, so every released APK ships an
    application that asks the user for a project — the state the release
    variant is supposed to have left behind.

    The pair is read from the repository VARIABLES and not from the secrets:
    the anon key is publishable and ships inside the APK on purpose, and a
    value that is not a secret should not be stored as one.
    """

    def setUp(self):
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_both_android_release_jobs_write_the_production_pair(self):
        self.assertEqual(
            self.text.count("supabase.production.url="),
            2,
            "the release pipeline does not write the production URL into local.properties in "
            "both of its Android jobs — the signed one and the dry-run one",
        )
        self.assertEqual(
            self.text.count("supabase.production.anonKey="),
            2,
            "the release pipeline does not write the production anon key into "
            "local.properties in both of its Android jobs",
        )

    def test_the_pair_comes_from_the_repository_variables(self):
        self.assertIn("vars.SUPABASE_PRODUCTION_URL", self.text)
        self.assertIn("vars.SUPABASE_PRODUCTION_ANON_KEY", self.text)

    def test_the_publishable_pair_is_not_stored_as_a_secret(self):
        self.assertNotIn(
            "secrets.SUPABASE_PRODUCTION",
            self.text,
            "the production pair is read from the secrets — the anon key is publishable and "
            "ships inside the APK on purpose, so storing it as a secret protects nothing",
        )

    def test_both_android_release_jobs_write_the_production_client_id(self):
        """The release signs in with the client id of the release certificate.

        An OAuth client id of an installed application is bound to the SIGNING
        CERTIFICATE of that application, and the release is signed with another
        one than the debug build. The release variant declares the production
        profile and reads the production client id, so the pipeline has to
        write the production key — the development one would leave the release
        with no client id at all.
        """

        self.assertEqual(
            self.text.count("google.production.clientId="),
            2,
            "the release pipeline does not write the production Google client id into "
            "local.properties in both of its Android jobs — the signed one and the "
            "dry-run one",
        )
        self.assertNotIn(
            "google.client.id=",
            self.text,
            "the release pipeline writes the DEVELOPMENT client id — the release reads "
            "the production one, and the development id belongs to another certificate",
        )


if __name__ == "__main__":
    unittest.main()
