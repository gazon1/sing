#!/usr/bin/env python3
"""Tests for check-shell-inventory.py.

The gate answers one question: does every tracked shell entrypoint have a
disposition? The test builds a throwaway git repository, because "tracked" is
the word that carries the answer — an untracked shell file is a scratch file,
and a scratch file does not need a disposition.
"""

import pathlib
import subprocess
import sys
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "check-shell-inventory.py"


class InventoryFixture:
    """A throwaway git repository the gate can run over."""

    def __init__(self, root: pathlib.Path) -> None:
        self.root = root
        self.run("git", "init", "-q")
        self.run("git", "config", "user.email", "gate@example.invalid")
        self.run("git", "config", "user.name", "gate")
        (root / "docs" / "architecture").mkdir(parents=True, exist_ok=True)
        (root / "docs" / "architecture" / "shell-inventory.md").write_text(
            "# Shell inventory\n", encoding="utf-8"
        )

    def run(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            args,
            capture_output=True,
            text=True,
            cwd=self.root,
            check=False,
        )

    def add(self, path: str, content: str = "#!/usr/bin/env bash\ntrue\n") -> None:
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        self.run("git", "add", path)

    def check(self) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(self.root)],
            capture_output=True,
            text=True,
            cwd=self.root,
            check=False,
        )


class ShellEntrypoints(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.fixture = InventoryFixture(pathlib.Path(self._tmp.name))

    def test_a_shell_file_without_a_disposition_fails(self):
        self.fixture.add("scripts/thing.sh")

        result = self.fixture.check()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("scripts/thing.sh", result.stdout)

    def test_a_shell_file_with_a_disposition_passes(self):
        self.fixture.add("scripts/thing.sh")
        inventory = self.fixture.root / "docs" / "architecture" / "shell-inventory.md"
        inventory.write_text("# Shell inventory\nscripts/thing.sh\n", encoding="utf-8")

        result = self.fixture.check()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_a_suffixless_shell_entrypoint_counts(self):
        self.fixture.add("gw")

        result = self.fixture.check()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("gw", result.stdout)

    def test_a_suffixless_python_entrypoint_does_not_count(self):
        self.fixture.add("scripts/tool.py", "#!/usr/bin/env python3\n")

        result = self.fixture.check()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_a_directory_group_covers_the_files_in_it(self):
        self.fixture.add("vendor/bash/tool.sh")
        inventory = self.fixture.root / "docs" / "architecture" / "shell-inventory.md"
        inventory.write_text("# Shell inventory\nvendor/bash/*.sh\n", encoding="utf-8")

        result = self.fixture.check()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
