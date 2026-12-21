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
        block = _block(self.text, "commonMain {")

        self.assertIsNotNone(block, "the build declares no common source set")
        self.assertIn(
            "kotlin.srcDir(appConfigValues)",
            block,
            "the generated values are not registered on the common source set — a platform "
            "or a variant that registers its own copy compiles a configuration of its own",
        )

    def test_no_platform_source_set_registers_the_configuration_of_its_own(self):
        registrations = re.findall(
            r"kotlin\.srcDir\(\s*appConfig(?:Types|Values)",
            self.text,
        )

        self.assertEqual(
            len(registrations),
            2,
            "the generated configuration is registered more than the two registrations of the "
            "common source set — a second registration is a second contract",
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


if __name__ == "__main__":
    unittest.main()
