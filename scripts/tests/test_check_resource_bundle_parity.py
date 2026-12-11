#!/usr/bin/env python3
"""Tests for check-resource-bundle-parity.py.

The gate answers one question per key — is it in the locale bundle? — and the
question has to be able to go wrong in both directions: a key missing from a
locale bundle has to fail the gate and be named, and a key that is deliberately
exempt must not.
"""

import importlib.util
import pathlib
import tempfile
import unittest

from click.testing import CliRunner

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "check-resource-bundle-parity.py"

_spec = importlib.util.spec_from_file_location("check_resource_bundle_parity", SCRIPT)
parity = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(parity)


def write_bundle(directory: pathlib.Path, locale: str, keys: list[str]) -> pathlib.Path:
    """Write a bundle with the given keys, and return its directory."""
    target = directory / locale
    target.mkdir(parents=True, exist_ok=True)
    body = "\n".join(f'    <string name="{key}">value</string>' for key in keys)
    (target / "strings.xml").write_text(
        f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n{body}\n</resources>\n',
        encoding="utf-8",
    )
    return target


class TestBundleKeys(unittest.TestCase):
    def test_a_plural_is_a_key_too(self):
        with tempfile.TemporaryDirectory() as temporary:
            bundle = pathlib.Path(temporary) / "strings.xml"
            bundle.write_text(
                '<?xml version="1.0" encoding="utf-8"?>\n'
                "<resources>\n"
                '    <string name="error">Error</string>\n'
                '    <plurals name="date_count">\n'
                '        <item quantity="one">one day</item>\n'
                "    </plurals>\n"
                "</resources>\n",
                encoding="utf-8",
            )
            self.assertEqual(parity.bundle_keys(bundle), {"error", "date_count"})


class TestMissingKeys(unittest.TestCase):
    def test_a_key_absent_from_the_locale_is_missing(self):
        self.assertEqual(
            parity.missing_keys({"error", "save"}, {"error"}),
            ["save"],
        )

    def test_an_exempt_key_is_not_missing(self):
        self.assertEqual(
            parity.missing_keys({"error", "save"}, {"error"}, {"save"}),
            [],
        )


class TestGate(unittest.TestCase):
    """The gate itself, on trees built for the test."""

    def run_gate(self, bundles: pathlib.Path, untranslated: pathlib.Path | None):
        original = (
            parity.BUNDLES,
            parity.DEFAULT_BUNDLE,
            parity.RUSSIAN_BUNDLE,
            parity.UNTRANSLATED,
        )
        parity.BUNDLES = bundles
        parity.DEFAULT_BUNDLE = bundles / "values" / "strings.xml"
        parity.RUSSIAN_BUNDLE = bundles / "values-ru" / "strings.xml"
        if untranslated is not None:
            parity.UNTRANSLATED = untranslated
        try:
            result = CliRunner().invoke(parity.cli, [])
        finally:
            (
                parity.BUNDLES,
                parity.DEFAULT_BUNDLE,
                parity.RUSSIAN_BUNDLE,
                parity.UNTRANSLATED,
            ) = original
        return result

    def test_a_missing_key_fails_and_is_named(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            bundles = root / "composeResources"
            write_bundle(bundles, "values", ["error", "save"])
            write_bundle(bundles, "values-ru", ["error"])
            result = self.run_gate(bundles, None)
            self.assertEqual(result.exit_code, parity.VALIDATION_FAILURE)
            self.assertIn("save", result.output)
            self.assertIn("values-ru", result.output)

    def test_a_complete_locale_bundle_passes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            bundles = root / "composeResources"
            write_bundle(bundles, "values", ["error", "save"])
            write_bundle(bundles, "values-ru", ["error", "save"])
            result = self.run_gate(bundles, None)
            self.assertEqual(result.exit_code, parity.CLEAN)

    def test_a_deliberately_untranslated_key_does_not_fail(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            bundles = root / "composeResources"
            write_bundle(bundles, "values", ["error", "brand"])
            write_bundle(bundles, "values-ru", ["error"])
            untranslated = root / "untranslated-keys.txt"
            untranslated.write_text("values-ru:brand\n", encoding="utf-8")
            result = self.run_gate(bundles, untranslated)
            self.assertEqual(result.exit_code, parity.CLEAN)

    def test_a_missing_russian_bundle_is_an_error(self):
        # The bundle is looked up by search, a deleted one is simply not found,
        # and the gate reports success on a tree it never checked.
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            bundles = root / "composeResources"
            write_bundle(bundles, "values", ["error"])
            (bundles / "values-ru").mkdir(parents=True)
            result = self.run_gate(bundles, None)
            self.assertEqual(result.exit_code, parity.IO_ERROR)
            self.assertIn("values-ru", result.output)

    def test_a_missing_russian_directory_is_an_error(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            bundles = root / "composeResources"
            write_bundle(bundles, "values", ["error"])
            result = self.run_gate(bundles, None)
            self.assertEqual(result.exit_code, parity.IO_ERROR)
            self.assertIn("values-ru", result.output)


class TestCommittedTree(unittest.TestCase):
    """The tree as committed: every locale bundle has every key."""

    def test_the_committed_bundles_are_in_parity(self):
        default_keys = parity.bundle_keys(parity.DEFAULT_BUNDLE)
        exempt = parity.untranslated_keys(parity.UNTRANSLATED)
        for bundle in parity.locale_bundles(parity.BUNDLES):
            locale = bundle.name
            missing = parity.missing_keys(
                default_keys,
                parity.bundle_keys(bundle / "strings.xml"),
                exempt.get(locale),
            )
            self.assertEqual(missing, [], f"{locale} is missing {missing}")


if __name__ == "__main__":
    unittest.main()
