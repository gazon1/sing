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

The tests drive the real `resolve()` and the real `write_entry()`. The
external process boundary is used only where the test proves how a Git
failure is reported; the object-type checks use real local Git repositories,
so the tests prove the actual Git object type rather than string matching.
No test here reaches the network.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "update-actions-lock.py"


def load_updater():
    """The updater module, imported as a module rather than run."""
    spec = importlib.util.spec_from_file_location("update_actions_lock", MODULE_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["update_actions_lock"] = module
    spec.loader.exec_module(module)
    return module


def git(repo: pathlib.Path, *args: str, env: dict[str, str] | None = None) -> str:
    result = subprocess.run(
        ["git", *args],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
        env=env,
    )
    if result.returncode != 0:
        raise AssertionError(
            f"git {' '.join(args)} failed ({result.returncode}):\n{result.stdout}\n{result.stderr}"
        )
    return result.stdout.strip()


def make_remote_repo(root: pathlib.Path) -> pathlib.Path:
    """A real local repository that acts as the upstream action repo."""
    repo = root / "origin"
    repo.mkdir()
    git(repo, "init", "-q")
    git(repo, "config", "user.email", "t@example.com")
    git(repo, "config", "user.name", "Test")
    (repo / "f").write_text("hello\n", encoding="utf-8")
    git(repo, "add", "f")
    git(repo, "commit", "-q", "-m", "init")
    return repo


def commit_sha(repo: pathlib.Path, ref: str = "HEAD") -> str:
    return git(repo, "rev-parse", ref)


def make_blob(repo: pathlib.Path, content: str = "blob content\n") -> str:
    result = subprocess.run(
        ["git", "hash-object", "-w", "--stdin"],
        cwd=repo,
        input=content,
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return result.stdout.strip()


def make_tree(repo: pathlib.Path, ref: str = "HEAD") -> str:
    return git(repo, "rev-parse", f"{ref}^{{tree}}")


def tag_lightweight(repo: pathlib.Path, name: str, obj: str) -> None:
    git(repo, "tag", name, obj)


def tag_annotated(repo: pathlib.Path, name: str, obj: str, message: str = "ann") -> str:
    git(repo, "tag", "-a", name, "-m", message, obj)
    return git(repo, "rev-parse", name)


class FakeLsRemote:
    """The external process: `git ls-remote --tags` and nothing else.

    Only `git ls-remote` is faked. Other git commands (used by the real object
    verification) are delegated to the real subprocess so tests can prove actual
    Git object-type behavior.
    """

    def __init__(self, stdout: str = "", returncode: int = 0, stderr: str = ""):
        self.stdout = stdout
        self.returncode = returncode
        self.stderr = stderr
        self.commands: list[list[str]] = []
        self.real_run = subprocess.run

    def run(self, command, **kwargs):
        self.commands.append(list(command))
        if list(command[:3]) == ["git", "ls-remote", "--tags"]:
            return subprocess.CompletedProcess(command, self.returncode, self.stdout, self.stderr)
        return self.real_run(command, **kwargs)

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
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.repo = make_remote_repo(self.root)
        self.commit = commit_sha(self.repo)

    def test_a_lightweight_tag_resolves_to_its_commit(self) -> None:
        tag_lightweight(self.repo, "v7", self.commit)
        resolved = self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertEqual(self.commit, resolved)
        self.assertIsInstance(resolved, self.module.VerifiedCommit)

    def test_an_annotated_tag_resolves_to_the_commit_it_was_peeled_to(self) -> None:
        """The commit of the tag object is not a commit: the peeled one is."""
        tag_obj = tag_annotated(self.repo, "v7", self.commit)
        self.assertNotEqual(self.commit, tag_obj)
        resolved = self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertEqual(self.commit, resolved)

    def test_the_preferred_tag_wins_over_the_fallback_tag(self) -> None:
        """The preferred tag is the one the operator asked for.

        `gradle/actions/setup-gradle` is tagged `setup-gradle@v5` and `v5`.
        The preferred tag is a lightweight tag and the fallback is an
        annotated one, so the fallback carries a peeled commit. A resolver
        that ranks every peeled tag above every direct tag answers with the
        commit of the *fallback* — the release nobody asked for.
        """
        preferred_commit = self.commit
        # Make a different commit for the fallback so the answer is unambiguous.
        (self.repo / "f").write_text("v5\n", encoding="utf-8")
        git(self.repo, "add", "f")
        git(self.repo, "commit", "-q", "-m", "v5")
        fallback_commit = commit_sha(self.repo)

        tag_lightweight(self.repo, "setup-gradle@v5", preferred_commit)
        tag_annotated(self.repo, "v5", fallback_commit)

        resolved = self.module.resolve(
            "gradle/actions/setup-gradle", "v5", repository_url=str(self.repo)
        )
        self.assertEqual(preferred_commit, resolved)

    def test_the_preferred_tag_wins_when_both_candidates_carry_a_commit(self) -> None:
        preferred_commit = self.commit
        (self.repo / "f").write_text("v5\n", encoding="utf-8")
        git(self.repo, "add", "f")
        git(self.repo, "commit", "-q", "-m", "v5")
        fallback_commit = commit_sha(self.repo)

        tag_lightweight(self.repo, "setup-gradle@v5", preferred_commit)
        tag_lightweight(self.repo, "v5", fallback_commit)

        resolved = self.module.resolve(
            "gradle/actions/setup-gradle", "v5", repository_url=str(self.repo)
        )
        self.assertEqual(preferred_commit, resolved)

    def test_an_annotated_preferred_tag_wins_over_a_lightweight_fallback(self) -> None:
        """The order of the candidates does not depend on the kind of a tag.

        The preferred tag is annotated, so it carries a peeled commit, and
        the fallback is a lightweight one. The preferred tag is still the
        one that answers.
        """
        preferred_commit = self.commit
        (self.repo / "f").write_text("v5\n", encoding="utf-8")
        git(self.repo, "add", "f")
        git(self.repo, "commit", "-q", "-m", "v5")
        fallback_commit = commit_sha(self.repo)

        tag_annotated(self.repo, "setup-gradle@v5", preferred_commit)
        tag_lightweight(self.repo, "v5", fallback_commit)

        resolved = self.module.resolve(
            "gradle/actions/setup-gradle", "v5", repository_url=str(self.repo)
        )
        self.assertEqual(preferred_commit, resolved)

    def test_the_fallback_tag_is_used_when_the_preferred_one_does_not_exist(self) -> None:
        (self.repo / "f").write_text("v5\n", encoding="utf-8")
        git(self.repo, "add", "f")
        git(self.repo, "commit", "-q", "-m", "v5")
        fallback_commit = commit_sha(self.repo)
        tag_lightweight(self.repo, "v5", fallback_commit)

        resolved = self.module.resolve(
            "gradle/actions/setup-gradle", "v5", repository_url=str(self.repo)
        )
        self.assertEqual(fallback_commit, resolved)

    def test_no_tag_at_all_is_an_error(self) -> None:
        tag_lightweight(self.repo, "v6", self.commit)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertIn("v7", str(err.exception))

    def test_a_failing_ls_remote_is_an_error(self) -> None:
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve(
                "actions/checkout",
                "v7",
                repository_url=str(self.root / "missing-repo"),
            )
        self.assertIn("Could not read the tags", str(err.exception))

    def test_a_lightweight_tag_pointing_at_a_tree_is_rejected(self) -> None:
        tree = make_tree(self.repo)
        tag_lightweight(self.repo, "v7", tree)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        message = str(err.exception)
        self.assertIn(tree, message)
        self.assertIn("tree", message)
        self.assertIn("not a commit", message)

    def test_a_lightweight_tag_pointing_at_a_blob_is_rejected(self) -> None:
        blob = make_blob(self.repo)
        tag_lightweight(self.repo, "v7", blob)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        message = str(err.exception)
        self.assertIn(blob, message)
        self.assertIn("blob", message)
        self.assertIn("not a commit", message)

    def test_an_annotated_tag_pointing_at_a_non_commit_is_rejected(self) -> None:
        """An annotated tag can point at any object; only commits are valid pins."""
        tree = make_tree(self.repo)
        tag_annotated(self.repo, "v7", tree)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        message = str(err.exception)
        self.assertIn(tree, message)
        self.assertIn("tree", message)
        self.assertIn("not a commit", message)

    def test_an_annotated_tag_object_sha_without_peeled_ref_is_rejected(self) -> None:
        """A tag object SHA is not a commit, even when it points at a commit."""
        tag_obj = tag_annotated(self.repo, "v7", self.commit)
        # Simulate ls-remote returning only the tag object ref (no peeled ^{}).
        git_ls = FakeLsRemote(stdout=refs((tag_obj, "refs/tags/v7")))
        git_ls.install(self.module)
        self.addCleanup(git_ls.restore, self.module)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        message = str(err.exception)
        self.assertIn(tag_obj, message)
        self.assertIn("tag", message)
        self.assertIn("not a commit", message)

    def test_a_commit_that_is_not_a_commit_is_an_error(self) -> None:
        # Preserve the old malformed-SHA case name/intent: bad format is rejected.
        git_ls = FakeLsRemote(stdout=refs(("not-a-commit", "refs/tags/v7")))
        git_ls.install(self.module)
        self.addCleanup(git_ls.restore, self.module)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertIn("not a valid commit SHA", str(err.exception))

    def test_a_peeled_commit_that_is_not_a_commit_is_an_error(self) -> None:
        """The peeled commit is checked like the direct one."""
        git_ls = FakeLsRemote(
            stdout=refs(("not-a-commit", "refs/tags/v7^{}"), ("0" * 40, "refs/tags/v7"))
        )
        git_ls.install(self.module)
        self.addCleanup(git_ls.restore, self.module)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertIn("not a valid commit SHA", str(err.exception))

    def test_an_uppercase_commit_is_not_a_commit(self) -> None:
        """A commit SHA is lower case: the registry has one spelling."""
        git_ls = FakeLsRemote(stdout=refs(("A" * 40, "refs/tags/v7")))
        git_ls.install(self.module)
        self.addCleanup(git_ls.restore, self.module)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertIn("not a valid commit SHA", str(err.exception))

    def test_the_upstream_repository_is_the_one_of_the_action(self) -> None:
        tag_lightweight(self.repo, "v5", self.commit)
        commands: list[list[str]] = []
        real_run = subprocess.run

        def recording_run(command, **kwargs):
            cmd = list(command)
            commands.append(cmd)
            # ls-remote: answer from the local repo but record the requested URL.
            if cmd[:3] == ["git", "ls-remote", "--tags"]:
                return real_run(
                    ["git", "ls-remote", "--tags", str(self.repo)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
            # fetch: redirect the upstream URL to the local fixture repo so the
            # verification runs for real without network access.
            if cmd[:3] == ["git", "fetch", "--depth=1"]:
                rewritten = list(cmd)
                rewritten[4] = str(self.repo)  # url arg
                return real_run(rewritten, **kwargs)
            return real_run(cmd, **kwargs)

        fake = type("Subprocess", (), {})()
        fake.run = recording_run
        previous = self.module.subprocess
        self.module.subprocess = fake
        self.addCleanup(lambda: setattr(self.module, "subprocess", previous))

        resolved = self.module.resolve("gradle/actions/setup-gradle", "v5")
        self.assertEqual(self.commit, resolved)
        self.assertEqual(
            ["git", "ls-remote", "--tags", "https://github.com/gradle/actions.git"],
            commands[0],
        )
        fetch_commands = [c for c in commands if c[:2] == ["git", "fetch"]]
        self.assertEqual(1, len(fetch_commands))
        self.assertEqual(
            "https://github.com/gradle/actions.git",
            fetch_commands[0][4],
        )

    def test_a_fetch_failure_is_an_error(self) -> None:
        """If the object cannot be obtained for verification, resolution fails."""
        # Tag exists in ls-remote output but points at an object not fetchable
        # from this repo (a SHA that does not exist locally).
        missing = "4" * 40
        git_ls = FakeLsRemote(stdout=refs((missing, "refs/tags/v7")))
        git_ls.install(self.module)
        self.addCleanup(git_ls.restore, self.module)
        with self.assertRaises(self.module.LockError) as err:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        self.assertIn("Could not fetch", str(err.exception))

    def test_temporary_verification_repo_is_cleaned_up_on_success(self) -> None:
        tag_lightweight(self.repo, "v7", self.commit)
        tmpdir = self.root / "tmp"
        tmpdir.mkdir()
        previous = os.environ.get("TMPDIR")
        os.environ["TMPDIR"] = str(tmpdir)
        self.addCleanup(lambda: (os.environ.__setitem__("TMPDIR", previous) if previous is not None else os.environ.pop("TMPDIR", None)))
        self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        leftovers = list(tmpdir.glob("actions-lock-verify-*"))
        self.assertEqual([], leftovers)

    def test_temporary_verification_repo_is_cleaned_up_on_failure(self) -> None:
        blob = make_blob(self.repo)
        tag_lightweight(self.repo, "v7", blob)
        tmpdir = self.root / "tmp"
        tmpdir.mkdir()
        previous = os.environ.get("TMPDIR")
        os.environ["TMPDIR"] = str(tmpdir)
        self.addCleanup(lambda: (os.environ.__setitem__("TMPDIR", previous) if previous is not None else os.environ.pop("TMPDIR", None)))
        with self.assertRaises(self.module.LockError):
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        leftovers = list(tmpdir.glob("actions-lock-verify-*"))
        self.assertEqual([], leftovers)

    def test_verification_does_not_mutate_the_callers_working_repository(self) -> None:
        """Verification runs in an isolated temp repo, not the caller's cwd/repo."""
        tag_lightweight(self.repo, "v7", self.commit)
        caller_repo = self.root / "caller"
        caller_repo.mkdir()
        git(caller_repo, "init", "-q")
        git(caller_repo, "config", "user.email", "t@example.com")
        git(caller_repo, "config", "user.name", "Test")
        (caller_repo / "tracked").write_text("original\n", encoding="utf-8")
        git(caller_repo, "add", "tracked")
        git(caller_repo, "commit", "-q", "-m", "init")
        before = git(caller_repo, "status", "--porcelain")
        head_before = git(caller_repo, "rev-parse", "HEAD")

        cwd_before = os.getcwd()
        os.chdir(caller_repo)
        self.addCleanup(lambda: os.chdir(cwd_before))
        try:
            self.module.resolve("actions/checkout", "v7", repository_url=str(self.repo))
        finally:
            os.chdir(cwd_before)

        self.assertEqual(before, git(caller_repo, "status", "--porcelain"))
        self.assertEqual(head_before, git(caller_repo, "rev-parse", "HEAD"))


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
        # A syntactically-valid commit SHA that has been verified as a commit.
        self.verified = self.module.VerifiedCommit(
            "3" * 40,
            base="actions/cache",
            version="v4",
            tag="v4",
            _token=self.module._VERIFICATION_TOKEN,
        )

    def test_an_existing_entry_is_updated_in_place(self) -> None:
        verified = self.module.VerifiedCommit(
            "3" * 40,
            base="actions/checkout",
            version="v8",
            tag="v8",
            _token=self.module._VERIFICATION_TOKEN,
        )
        text = self.module.write_entry(self.lock, "actions/checkout", verified, "v8")
        self.assertIn(f"      - uses: actions/checkout@{verified} # v8", text)
        self.assertNotIn("actions/checkout@1111111111111111111111111111111111111111", text)

    def test_a_new_entry_is_added(self) -> None:
        text = self.module.write_entry(self.lock, "actions/cache", self.verified, "v4")
        self.assertIn(f"      - uses: actions/cache@{self.verified} # v4", text)

    def test_the_other_entries_and_the_comments_survive(self) -> None:
        text = self.module.write_entry(self.lock, "actions/cache", self.verified, "v4")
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
        once = self.module.write_entry(self.lock, "actions/cache", self.verified, "v4")
        twice = self.module.write_entry(once, "actions/cache", self.verified, "v4")
        self.assertEqual(once, twice)
        self.assertEqual(1, twice.count("actions/cache@"))

    def test_the_entry_is_replaced_rather_than_appended(self) -> None:
        verified = self.module.VerifiedCommit(
            "3" * 40,
            base="actions/checkout",
            version="v8",
            tag="v8",
            _token=self.module._VERIFICATION_TOKEN,
        )
        text = self.module.write_entry(self.lock, "actions/checkout", verified, "v8")
        self.assertEqual(1, text.count("actions/checkout@"))

    def test_an_unverified_sha_string_is_refused(self) -> None:
        """A bare 40-hex string is not proof of a commit object."""
        with self.assertRaises(self.module.LockError) as err:
            self.module.write_entry(self.lock, "actions/checkout", "a" * 40, "v8")
        self.assertIn("unverified", str(err.exception).lower())

    def test_a_sha_that_is_not_a_commit_is_refused(self) -> None:
        for sha in ("not-a-sha", "abc", "1" * 41, "1" * 39):
            with self.subTest(sha=sha):
                with self.assertRaises(self.module.LockError):
                    self.module.write_entry(self.lock, "actions/checkout", sha, "v8")


class MainTest(unittest.TestCase):
    """The command as the operator runs it."""

    def setUp(self) -> None:
        self.module = load_updater()
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.repo = make_remote_repo(self.root)
        self.commit = commit_sha(self.repo)

        # Keep main() interface unchanged but make resolution use the local repo.
        real_resolve = self.module.resolve

        def resolve_local(base: str, version: str, *, repository_url: str | None = None):
            return real_resolve(base, version, repository_url=repository_url or str(self.repo))

        self.module.resolve = resolve_local
        self.addCleanup(lambda: setattr(self.module, "resolve", real_resolve))

        self.lock = self.root / "actions.lock.yml"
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
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return self.module.main([argument])

    def test_a_new_action_is_added_to_the_registry(self) -> None:
        tag_lightweight(self.repo, "v4", self.commit)
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        self.assertIn(f"actions/cache@{self.commit} # v4", self.lock.read_text(encoding="utf-8"))

    def test_a_failed_resolution_leaves_the_registry_untouched(self) -> None:
        before = self.lock.read_text(encoding="utf-8")
        # No v4 tag exists, so resolution fails.
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_a_missing_tag_leaves_the_registry_untouched(self) -> None:
        before = self.lock.read_text(encoding="utf-8")
        tag_lightweight(self.repo, "v3", self.commit)
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_a_non_commit_object_leaves_the_registry_untouched(self) -> None:
        before = self.lock.read_text(encoding="utf-8")
        blob = make_blob(self.repo)
        tag_lightweight(self.repo, "v4", blob)
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_a_fetch_error_leaves_the_registry_untouched(self) -> None:
        """Object verification failure must not partially write the lock file."""
        before = self.lock.read_text(encoding="utf-8")
        tag_lightweight(self.repo, "v4", self.commit)
        # Point resolution at a missing repo so fetch/verification fails.
        underlying = self.module.resolve
        self.module.resolve = lambda base, version, *, repository_url=None: underlying(
            base, version, repository_url=str(self.root / "missing-repo")
        )
        self.assertEqual(1, self.run_main("actions/cache@v4"))
        self.assertEqual(before, self.lock.read_text(encoding="utf-8"))

    def test_running_the_updater_twice_is_idempotent(self) -> None:
        tag_lightweight(self.repo, "v4", self.commit)
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        once = self.lock.read_text(encoding="utf-8")
        self.assertEqual(0, self.run_main("actions/cache@v4"))
        self.assertEqual(once, self.lock.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
