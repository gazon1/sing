"""Tests for `scripts/generate-hk-pkl.py` — the pin and the config agree.

The generator keeps one version in two files: `mise.toml` says which hk the
machine installs, `hk.pkl` says which hk the config amends. A config that
amends a different hk than the machine runs is checked by a different tool
than the one that will run the commit — and the file says nothing about it.

These tests drive the logic directly: the version is read out of a toolchain
file, the `amends` line is rewritten, and a file that does not hold exactly
one such line is refused instead of guessed at.
"""

import importlib.util
import pathlib
import sys
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
GENERATOR = REPO_ROOT / "scripts" / "generate-hk-pkl.py"

_spec = importlib.util.spec_from_file_location("generate_hk_pkl", GENERATOR)
assert _spec is not None and _spec.loader is not None
generate_hk_pkl = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(generate_hk_pkl)


class PinnedVersionTest(unittest.TestCase):
    """The version is read out of the toolchain file."""

    def test_the_pinned_version_is_read(self):
        import tempfile

        with tempfile.TemporaryDirectory(prefix="hk-pkl-") as tmp:
            mise = pathlib.Path(tmp) / "mise.toml"
            mise.write_text('[tools]\ndeno = "2.9.5"\nhk = "1.23.0"\n', encoding="utf-8")
            self.assertEqual("1.23.0", generate_hk_pkl.pinned_version(mise))

    def test_a_file_without_a_pin_is_refused(self):
        import tempfile

        with tempfile.TemporaryDirectory(prefix="hk-pkl-") as tmp:
            mise = pathlib.Path(tmp) / "mise.toml"
            mise.write_text('[tools]\ndeno = "2.9.5"\n', encoding="utf-8")
            with self.assertRaises(ValueError):
                generate_hk_pkl.pinned_version(mise)


class SyncTest(unittest.TestCase):
    """The `amends` line is rewritten, and only when there is exactly one."""

    def setUp(self):
        import tempfile

        self._tmp = tempfile.TemporaryDirectory(prefix="hk-pkl-")
        self.hk_pkl = pathlib.Path(self._tmp.name) / "hk.pkl"
        self.hk_pkl.write_text(
            'amends "package://github.com/jdx/hk/releases/download/v1.22.0/hk@1.22.0#/Config.pkl"\n',
            encoding="utf-8",
        )

    def tearDown(self):
        self._tmp.cleanup()

    def test_the_version_is_replaced(self):
        generate_hk_pkl.sync(self.hk_pkl, "1.23.0")
        text = self.hk_pkl.read_text(encoding="utf-8")
        self.assertIn("hk@1.23.0#/", text)
        self.assertNotIn("hk@1.22.0#/", text)

    def test_running_twice_changes_nothing(self):
        generate_hk_pkl.sync(self.hk_pkl, "1.23.0")
        once = self.hk_pkl.read_text(encoding="utf-8")
        generate_hk_pkl.sync(self.hk_pkl, "1.23.0")
        self.assertEqual(once, self.hk_pkl.read_text(encoding="utf-8"))

    def test_a_file_without_the_line_is_refused(self):
        self.hk_pkl.write_text("nothing to see here\n", encoding="utf-8")
        with self.assertRaises(ValueError):
            generate_hk_pkl.sync(self.hk_pkl, "1.23.0")

    def test_a_file_with_two_lines_is_refused(self):
        self.hk_pkl.write_text(
            generate_hk_pkl.amends_line("1.22.0")
            + "\n"
            + generate_hk_pkl.amends_line("1.21.0")
            + "\n",
            encoding="utf-8",
        )
        with self.assertRaises(ValueError):
            generate_hk_pkl.sync(self.hk_pkl, "1.23.0")


if __name__ == "__main__":
    unittest.main()
