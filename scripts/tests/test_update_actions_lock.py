"""The behaviour of the action-lock updater.

`scripts/update-actions-lock.py` writes the commit of a third-party action
into `.github/pkl/actions.lock.yml`, the one registry the generated workflows
are projected from. Two things about it are worth a test of their own:

  - **which** tag it resolves. An action that lives in a subdirectory of a
    repository is tagged in one of two ways (`setup-gradle@v5` and `v5`),
    and the preferred tag has to win even when the fallback tag is the one
    that carries a peeled commit.
  - **what** it writes. A registry that a resolution failure leaves half
    written is a registry nobody can trust.

The tests drive the real `resolve()` and the real `write_entry()`. The only
thing that is faked is the external process — `git ls-remote` — because the
network is not a test fixture. No test here reaches the network.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "update-actions-lock.py"

# Commits, as `git ls-remote` prints them.
PREFERRED_SHA = "1" * 40
FALLBACK_SHA = "2" * 40
OTHER_SHA = "3" * 40


def load_updater():
    """The updater module, imported as a module rather than run."""
    spec = importlib.util.spec_from_file_location("update_actions_lock", MODULE_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["update_actions_lock"] = module
    spec.loader.exec_module(module)
    return module


class FakeLsRemote:
    """The external process: `git ls-remote --tags` and nothing else."""

    def __init__(self, stdout: str = "", returncode: int = 0, stderr: str = ""):
        self.stdout = stdout
        self.returncode = returncode
        self.stderr = stderr
        self.commands: list[list[str]] = []

    def run(self, command, **_kwargs):
        self.commands.append(list(command))
        return subprocess.CompletedProcess(
            command, self.returncode, self.stdout, self.stderr
        )

    def install(self, module) -> None:
        """Put the fake in the place of the process the updater calls."""
        self.previous = module.subprocess
        module.subprocess = type("Subprocess", (), {"run": self.run})()

    def restore(self, module) -> None:
        module.subprocess = self.previous


def refs(*lines: tuple[str, str]) -> str:
    """The output of `git ls-remote`: a commit and a ref per line."""
    return "".join(f"{sha}\t{ref}\n" for sha, ref in lines)


class ResolveTest(unittest.TestCase):
    """Which commit the updater picks for a version."""

    def setUp(self) -> None:
        self.module = load_updater()
        self.git = FakeLsRemote()
        self.git.install(self.module)
        self.addCleanup(self.git.restore, self.module)

    def test_a_lightweight_tag_resolves_to_its_commit(self) -> None:
        self.git.stdout = refs((PREFERRED_SHA, "refs/tags/v7"))
        self.assertEqual(PREFERRED_SHA, self.module.resolve("actions/checkout", "v7"))

    def test_an_annotated_tag_resolves_to_the_commit_it_was_peeled_to(self) -> None:
        """The commit of the tag object is not a commit: the peeled one is."""
        self.git.stdout = refs(
            (OTHER_SHA, "refs/tags/v7^{}"),
            (PREFERRED_SHA, "refs/tags/v7"),
        )
        self.assertEqual(OTHER_SHA, self.module.resolve("actions/checkout", "v7"))

    def test_the_preferred_tag_wins_over_the_fallback_tag(self) -> None:
        """The preferred tag is the one the operator asked for.

        `gradle/actions/setup-gradle` is tagged `setup-gradle@v5` and `v5`.
        The preferred tag is a lightweight tag and the fallback is an
        annotated one, so the fallback carries a peeled commit. A resolver
        that ranks every peeled tag above every direct tag answers with the
        commit of the *fallback* — the release nobody asked for.
        """
        self.git.stdout = refs(
            (PREFERRED_SHA, "refs/tags/setup-gradle@v5"),
            (FALLBACK_SHA, "refs/tags/v5^{}"),
            (OTHER_SHA, "refs/tags/v5"),
        )
        self.assertEqual(
            PREFERRED_SHA,
            self.module.resolve("gradle/actions/setup-gradle", "v5"),
        )

    def test_the_preferred_tag_wins_when_both_candidates_carry_a_commit(self) -> None:
        self.git.stdout = refs(
            (PREFERRED_SHA, "refs/tags/setup-gradle@v5"),
            (FALLBACK_SHA, "refs/tags/v5"),
        )
        self.assertEqual(
            PREFERRED_SHA,
            self.module.resolve("gradle/actions/setup-gradle", "v5"),
        )

    def test_an_annotated_preferred_tag_wins_over_a_lightweight_fallback(self) -> None:
        """The order of the candidates does not depend on the kind of a tag.

        The preferred tag is annotated, so it carries a peeled commit, and
        the fallback is a lightweight one. The preferred tag is still the
        one that answers.
        """
        self.git.stdout = refs(
            (PREFERRED_SHA, "refs/tags/setup-gradle@v5^{}"),
            (OTHER_SHA, "refs/tags/setup-gradle@v5"),
            (FALLBACK_SHA, "refs/tags/v5"),
        )
        self.assertEqual(
            PREFERRED_SHA,
            self.module.resolve("gradle/actions/setup-gradle", "v5"),
        )

    def test_the_fallback_tag_is_used_when_the_preferred_one_does_not_exist(self) -> None:
        self.git.stdout = refs((FALLBACK_SHA, "refs/tags/v5"))
        self.assertEqual(
            FALLBACK_SHA,
            self.module.resolve("gradle/actions/setup-gradle", "v5"),
        )

    def test_no_tag_at_all_is_an_error(self) -> None:
        self.git.stdout = refs((OTHER_SHA, "refs/tags/v6"))
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7")

    def test_a_failing_ls_remote_is_an_error(self) -> None:
        self.git.returncode = 128
        self.git.stderr = "fatal: could not read from remote repository"
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7")

    def test_a_commit_that_is_not_a_commit_is_an_error(self) -> None:
        self.git.stdout = refs(("not-a-commit", "refs/tags/v7"))
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7")

    def test_a_peeled_commit_that_is_not_a_commit_is_an_error(self) -> None:
        """The peeled commit is checked like the direct one."""
        self.git.stdout = refs(
            ("not-a-commit", "refs/tags/v7^{}"),
            (PREFERRED_SHA, "refs/tags/v7"),
        )
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7")

    def test_an_uppercase_commit_is_not_a_commit(self) -> None:
        """A commit SHA is lower case: the registry has one spelling."""
        self.git.stdout = refs(("A" * 40, "refs/tags/v7"))
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7")

    def test_the_upstream_repository_is_the_one_of_the_action(self) -> None:
        self.git.stdout = refs((PREFERRED_SHA, "refs/tags/v5"))
        self.module.resolve("gradle/actions/setup-gradle", "v5")
        self.assertEqual(
            ["git", "ls-remote", "--tags", "https://github.com/gradle/actions.git"],
            self.git.commands[0],
        )


class WriteEntryTest(unittest.TestCase):
    """What the updater writes into the registry."""

    def setUp(self) -> None:
        self.module = load_updater()
        self.lock = (
            "# The registry of the pinned actions.\n"
            "jobs:\n"
            "  build:\n"
            "    steps:\n"
            "      - uses: actions/checkout@1111111111111111111111111111111111111111 # v7\n"
            "      - uses: actions/setup-python@2222222222222222222222222222222222222222 # v5\n"
        )

    def test_an_existing_entry_is_updated_in_place(self) -> None:
        text = self.module.write_entry(self.lock, "actions/checkout", OTHER_SHA, "v8")
        self.assertIn(f"      - uses: actions/checkout@{OTHER_SHA} # v8", text)
        self.assertNotIn("actions/checkout@1111111111111111111111111111111111111111", text)

    def test_a_new_entry_is_added(self) -> None:
        text = self.module.write_entry(self.lock, "actions/cache", OTHER_SHA, "v4")
        self.assertIn(f"      - uses: actions/cache@{OTHER_SHA} # v4", text)

    def test_the_other_entries_and_the_comments_survive(self) -> None:
        text = self.module.write_entry(self.lock, "actions/cache", OTHER_SHA, "v4")
        self.assertIn("# The registry of the pinned actions.", text)
        self.assertIn("jobs:\n", text)
        self.assertIn("  build:\n", text)
        self.assertIn(
            "      - uses: actions/checkout@1111111111111111111111111111111111111111 # v7",
            text,
        )
        self.assertIn(
            "      - uses: actions/setup-python@2222222222222222222222222222222222222222 # v5",
            text,
        )

    def test_adding_the_same_action_twice_does_not_duplicate_it(self) -> None:
        once = self.module.write_entry(self.lock, "actions/cache", OTHER_SHA, "v4")
        twice = self.module.write_entry(once, "actions/cache", OTHER_SHA, "v4")
        self.assertEqual(once, twice)
        self.assertEqual(1, twice.count("actions/cache@"))

    def test_the_entry_is_replaced_rather_than_appended(self) -> None:
        text = self.module.write_entry(self.lock, "actions/checkout", OTHER_SHA, "v8")
        self.assertEqual(1, text.count("actions/checkout@"))

    def test_a_sha_that_is_not_a_commit_is_refused(self) -> None:
        for sha in ("not-a-sha", "abc", PREFERRED_SHA + "0", PREFERRED_SHA[:-1]):
            with self.subTest(sha=sha):
                with self.assertRaises(self.module.LockError):
                    self.module.write_entry(self.lock, "actions/checkout", sha, "v8")


class MainTest(unittest.TestCase):
    """The command as the operator runs it."""

    def setUp(self) -> None:
        self.module = load_updater()
        self.git = FakeLsRemote()
        self.git.install(self.module)
        self.addCleanup(self.git.restore, self.module)
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.lock = pathlib.Path(self.temporary.name) / "actions.lock.yml"
        self.lock.write_text(
            "jobs:\n"
            "  build:\n"
            "    steps:\n"
            "      - uses: actions/checkout@1111111111111111111111111111111111111111 # v7\n",
            encoding="utf-8",
        )
        self.previous_lock = self.module.LOCK_FILE
        self.module.LOCK_FILE = self.lock
        self.addCleanup(self._restore_lock)

    def _restore_lock(self) -> None:
        self.module.LOCK_FILE = self.previous_lock

    def run_main(self, argument: str) -> int:
        """The command as it runs, with its output kept out of the report."""
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(
            io.StringIO()
        ):
            return self.module.main([argument])

    def test_a_new_action_is_added_to_the_registry(self) -> None:
        self.git.stdout = refs((OTHER_SHA, "refs/tags/v4"))
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        self.assertIn(f"actions/cache@{OTHER_SHA} # v4", self.lock.read_text(encoding="utf-8"))

    def test_a_failed_resolution_leaves_the_registry_untouched(self) -> None:
        before = self.lock.read_text(encoding="utf-8")
        self.git.returncode = 128
        self.git.stderr = "fatal: could not read from remote repository"
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_a_missing_tag_leaves_the_registry_untouched(self) -> None:
        before = self.lock.read_text(encoding="utf-8")
        self.git.stdout = refs((OTHER_SHA, "refs/tags/v3"))
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_running_the_updater_twice_is_idempotent(self) -> None:
        self.git.stdout = refs((OTHER_SHA, "refs/tags/v4"))
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        once = self.lock.read_text(encoding="utf-8")
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        self.assertEqual(once, self.lock.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
