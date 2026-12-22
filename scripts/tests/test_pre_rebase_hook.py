"""Tests for `.githooks/pre-rebase` — the guards between a rebase and a lost commit.

Two kinds of test live here.

The unit tests ask the hook's questions directly: what does it answer when
the local `main` is behind its origin, when the checked-out branch has
commits nobody pushed, when a ref does not resolve. They are pure — no
repository, no network — and a failure in one names the rule that broke.

The end-to-end tests build a throwaway repository and run the hook file in
it, because a guard that exists only as a unit test is a guard nobody runs.
The repository carries a remote-tracking ref and a tracking configuration
built by hand: nothing is fetched, and nothing outside the fixture's own
directory is touched.
"""

from __future__ import annotations

import importlib.util
import pathlib
import subprocess
import sys
import tempfile
import unittest
from importlib.machinery import SourceFileLoader

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO_ROOT / "scripts" / "tests"))

from git_sandbox import assert_own_repository, git, git_output, sandbox_env  # noqa: E402

#: The hook file git runs. It has no `.py` suffix, so it is loaded by path.
HOOK = REPO_ROOT / ".githooks" / "pre-rebase"


def load_hook():
    """The hook module, loaded from the file git runs.

    @return the module, with its decisions as plain functions.
    """
    loader = SourceFileLoader("pre_rebase_hook", str(HOOK))
    spec = importlib.util.spec_from_loader("pre_rebase_hook", loader)
    module = importlib.util.module_from_spec(spec)
    sys.modules["pre_rebase_hook"] = module
    loader.exec_module(module)
    return module


HOOK_MODULE = load_hook()


class CountReadingTest(unittest.TestCase):
    """The two numbers of `git rev-list --left-right --count A...B`."""

    def test_the_first_number_is_what_the_local_ref_is_ahead_by(self):
        divergence = HOOK_MODULE.parse_divergence("2\t0")
        self.assertEqual(2, divergence.ahead)
        self.assertEqual(0, divergence.behind)

    def test_the_second_number_is_what_the_local_ref_is_behind_by(self):
        divergence = HOOK_MODULE.parse_divergence("0\t3")
        self.assertEqual(0, divergence.ahead)
        self.assertEqual(3, divergence.behind)

    def test_the_counts_are_read_whatever_separates_them(self):
        divergence = HOOK_MODULE.parse_divergence("1 1")
        self.assertEqual(1, divergence.ahead)
        self.assertEqual(1, divergence.behind)

    def test_output_that_is_not_two_numbers_is_refused(self):
        with self.assertRaises(ValueError):
            HOOK_MODULE.parse_divergence("not a count")

    def test_output_with_one_number_is_refused(self):
        with self.assertRaises(ValueError):
            HOOK_MODULE.parse_divergence("7")


class StaleMainVerdictTest(unittest.TestCase):
    """A rebase onto a local main that is behind its origin."""

    def test_a_main_behind_its_origin_blocks_the_rebase(self):
        verdict = HOOK_MODULE.stale_main_verdict("main", HOOK_MODULE.Divergence(behind=1, ahead=0))
        self.assertEqual(1, verdict.exit_code)
        self.assertIn(
            "pre-rebase: WARNING — local 'main' is behind its origin.",
            verdict.lines,
        )
        self.assertIn("pre-rebase: ABORTED.", verdict.lines)

    def test_master_is_a_main_too(self):
        verdict = HOOK_MODULE.stale_main_verdict(
            "master", HOOK_MODULE.Divergence(behind=2, ahead=0)
        )
        self.assertEqual(1, verdict.exit_code)
        self.assertIn(
            "pre-rebase: WARNING — local 'master' is behind its origin.",
            verdict.lines,
        )

    def test_a_main_that_is_ahead_of_its_origin_is_not_stale(self):
        verdict = HOOK_MODULE.stale_main_verdict("main", HOOK_MODULE.Divergence(behind=0, ahead=2))
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual((), verdict.lines)

    def test_a_branch_that_is_not_main_is_not_checked(self):
        verdict = HOOK_MODULE.stale_main_verdict(
            "feature", HOOK_MODULE.Divergence(behind=1, ahead=0)
        )
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual((), verdict.lines)

    def test_a_main_without_a_tracking_ref_is_not_checked(self):
        verdict = HOOK_MODULE.stale_main_verdict("main", None)
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual((), verdict.lines)


class StaleRemoteTrackingVerdictTest(unittest.TestCase):
    """A rebase onto a remote-tracking ref that is ahead of its local branch."""

    def test_a_local_branch_behind_the_remote_ref_blocks_the_rebase(self):
        verdict = HOOK_MODULE.stale_remote_tracking_verdict(
            "origin/main",
            "main",
            HOOK_MODULE.Divergence(behind=1, ahead=0),
        )
        self.assertEqual(1, verdict.exit_code)
        self.assertIn(
            "pre-rebase: WARNING — local 'main' is behind origin/main.",
            verdict.lines,
        )
        self.assertIn(
            "    git rebase origin/main  # after updating local main",
            verdict.lines,
        )

    def test_a_local_branch_that_is_ahead_is_not_stale(self):
        verdict = HOOK_MODULE.stale_remote_tracking_verdict(
            "origin/main",
            "main",
            HOOK_MODULE.Divergence(behind=0, ahead=1),
        )
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual((), verdict.lines)

    def test_a_branch_without_a_tracking_ref_is_not_checked(self):
        verdict = HOOK_MODULE.stale_remote_tracking_verdict("origin/main", "main", None)
        self.assertEqual(0, verdict.exit_code)
        self.assertEqual((), verdict.lines)


class UnpushedVerdictTest(unittest.TestCase):
    """Commits on the checked-out branch that nobody pushed."""

    def test_commits_that_are_only_local_are_warned_about(self):
        verdict = HOOK_MODULE.unpushed_verdict(
            "feature",
            "origin/feature",
            HOOK_MODULE.Divergence(behind=0, ahead=2),
        )
        self.assertEqual(0, verdict.exit_code)
        self.assertIn(
            "pre-rebase: NOTE — 'feature' has 2 commit(s) not pushed to origin/feature.",
            verdict.lines,
        )
        self.assertIn("pre-rebase: continuing (this is a warning, not a block).", verdict.lines)

    def test_a_branch_that_is_level_with_its_tracking_ref_is_quiet(self):
        verdict = HOOK_MODULE.unpushed_verdict(
            "feature",
            "origin/feature",
            HOOK_MODULE.Divergence(behind=0, ahead=0),
        )
        self.assertEqual((), verdict.lines)

    def test_a_branch_that_is_behind_its_tracking_ref_is_quiet(self):
        verdict = HOOK_MODULE.unpushed_verdict(
            "feature",
            "origin/feature",
            HOOK_MODULE.Divergence(behind=3, ahead=0),
        )
        self.assertEqual((), verdict.lines)


class RemoteTrackingNameTest(unittest.TestCase):
    """The local branch a remote-tracking ref corresponds to."""

    def test_origin_slash_main_is_main(self):
        self.assertEqual("main", HOOK_MODULE.local_counterpart("origin/main"))

    def test_the_full_ref_is_main_too(self):
        self.assertEqual("main", HOOK_MODULE.local_counterpart("refs/remotes/origin/main"))

    def test_a_nested_branch_keeps_its_path(self):
        self.assertEqual("feature/x", HOOK_MODULE.local_counterpart("origin/feature/x"))

    def test_a_local_branch_is_not_a_remote_tracking_ref(self):
        self.assertIsNone(HOOK_MODULE.local_counterpart("main"))

    def test_another_remote_is_not_this_repository_origin(self):
        self.assertIsNone(HOOK_MODULE.local_counterpart("upstream/main"))


class NoVerifyTest(unittest.TestCase):
    """The flag that says the hook must not run."""

    def test_the_environment_that_asks_for_no_verify_is_recognised(self):
        self.assertTrue(HOOK_MODULE.no_verify_requested({"GIT_OPTS": "--no-verify"}))

    def test_the_upper_case_spelling_is_recognised_too(self):
        self.assertTrue(HOOK_MODULE.no_verify_requested({"GIT_OPTS": "--NO_VERIFY"}))

    def test_an_ordinary_environment_asks_for_nothing(self):
        self.assertFalse(HOOK_MODULE.no_verify_requested({"GIT_OPTS": "--quiet"}))

    def test_an_empty_environment_asks_for_nothing(self):
        self.assertFalse(HOOK_MODULE.no_verify_requested({}))


class HookRunTest(unittest.TestCase):
    """The hook file, run in a throwaway repository."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = pathlib.Path(self._tmp.name) / "repo"
        self.repo.mkdir()
        self.env = sandbox_env(self.repo)
        git("init", "-q", "-b", "main", cwd=self.repo, env=self.env)
        git("config", "user.email", "fixture@example.com", cwd=self.repo, env=self.env)
        git("config", "user.name", "Fixture", cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)

    def tearDown(self):
        self._tmp.cleanup()

    def commit(self, message: str) -> str:
        """A commit on the current branch.

        @param message the commit message.
        @return the commit the commit landed on.
        """
        (self.repo / "file.txt").write_text(message, encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "-q", "-m", message, cwd=self.repo, env=self.env)
        return git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)

    def set_remote_ref(self, name: str, sha: str) -> None:
        """Point a remote-tracking ref at a commit.

        @param name the branch name on the remote.
        @param sha the commit it points at.
        """
        git("update-ref", f"refs/remotes/origin/{name}", sha, cwd=self.repo, env=self.env)

    def track(self, branch: str) -> None:
        """Make a local branch track its remote-tracking ref.

        @param branch the local branch.
        """
        git(
            "config",
            "remote.origin.fetch",
            "+refs/heads/*:refs/remotes/origin/*",
            cwd=self.repo,
            env=self.env,
        )
        git("config", f"branch.{branch}.remote", "origin", cwd=self.repo, env=self.env)
        git("config", f"branch.{branch}.merge", f"refs/heads/{branch}", cwd=self.repo, env=self.env)

    def run_hook(
        self, *args: str, env: dict[str, str] | None = None
    ) -> subprocess.CompletedProcess:
        """Run the hook file in the fixture repository.

        @param args the arguments git would pass.
        @param env extra environment for this run.
        @return the finished process.
        """
        environment = dict(self.env)
        if env:
            environment.update(env)
        return subprocess.run(
            [str(HOOK), *args],
            cwd=self.repo,
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_a_local_main_behind_origin_main_blocks_the_rebase(self):
        first = self.commit("one")
        second = self.commit("two")
        self.set_remote_ref("main", second)
        self.track("main")
        git("reset", "--hard", first, cwd=self.repo, env=self.env)

        result = self.run_hook("main")

        self.assertEqual(1, result.returncode)
        self.assertIn(
            "pre-rebase: WARNING — local 'main' is behind its origin.",
            result.stderr,
        )
        self.assertIn("pre-rebase: ABORTED.", result.stderr)

    def test_a_local_main_ahead_of_origin_main_is_not_stale(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")
        self.commit("two")

        result = self.run_hook("main")

        self.assertEqual(0, result.returncode)
        self.assertNotIn("WARNING", result.stderr)
        self.assertNotIn("ABORTED", result.stderr)

    def test_a_remote_tracking_ref_ahead_of_the_local_main_blocks_the_rebase(self):
        first = self.commit("one")
        second = self.commit("two")
        self.set_remote_ref("main", second)
        self.track("main")
        git("reset", "--hard", first, cwd=self.repo, env=self.env)

        result = self.run_hook("origin/main")

        self.assertEqual(1, result.returncode)
        self.assertIn(
            "pre-rebase: WARNING — local 'main' is behind origin/main.",
            result.stderr,
        )
        self.assertIn("pre-rebase: ABORTED.", result.stderr)

    def test_commits_nobody_pushed_are_warned_about_but_not_blocked(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")
        git("checkout", "-q", "-b", "feature", cwd=self.repo, env=self.env)
        self.commit("two")
        self.commit("three")
        self.set_remote_ref("feature", first)
        self.track("feature")

        result = self.run_hook("main")

        self.assertEqual(0, result.returncode)
        self.assertIn(
            "pre-rebase: NOTE — 'feature' has 2 commit(s) not pushed to origin/feature.",
            result.stderr,
        )
        self.assertIn("pre-rebase: continuing (this is a warning, not a block).", result.stderr)

    def test_a_branch_without_a_tracking_ref_is_quiet(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")
        git("checkout", "-q", "-b", "lonely", cwd=self.repo, env=self.env)
        self.commit("two")

        result = self.run_hook("main")

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_a_detached_head_is_quiet(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")
        git("checkout", "-q", "--detach", "HEAD", cwd=self.repo, env=self.env)

        result = self.run_hook("main")

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_no_verify_skips_the_hook_even_on_a_stale_main(self):
        first = self.commit("one")
        second = self.commit("two")
        self.set_remote_ref("main", second)
        self.track("main")
        git("reset", "--hard", first, cwd=self.repo, env=self.env)

        result = self.run_hook("main", env={"GIT_OPTS": "--no-verify"})

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_a_repository_in_order_says_nothing(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")

        result = self.run_hook("main")

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_a_raw_commit_as_the_upstream_is_quiet(self):
        first = self.commit("one")
        self.set_remote_ref("main", first)
        self.track("main")

        result = self.run_hook(first)

        self.assertEqual(0, result.returncode)
        self.assertEqual("", result.stderr)

    def test_a_foreign_git_environment_cannot_redirect_the_hook(self):
        """The hook judges the repository it was started in.

        The names git exports to a hook name the repository the hook is
        about. A hook that inherits them answers about that repository
        instead of its own, and the answer is wrong in the direction that
        matters here: a stale `main` looks like an ordinary one, and the
        rebase goes through.
        """
        outer = pathlib.Path(self._tmp.name) / "outer"
        outer.mkdir()
        git("init", "-q", "-b", "main", cwd=outer, env=self.env)
        first = self.commit("one")
        second = self.commit("two")
        self.set_remote_ref("main", second)
        self.track("main")
        git("reset", "--hard", first, cwd=self.repo, env=self.env)

        result = self.run_hook(
            "main",
            env={
                "GIT_DIR": str(outer / ".git"),
                "GIT_WORK_TREE": str(outer),
                "GIT_INDEX_FILE": str(outer / ".git" / "index"),
                "GIT_COMMON_DIR": str(outer / ".git"),
            },
        )

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn(
            "pre-rebase: WARNING — local 'main' is behind its origin.",
            result.stderr,
        )
        self.assertIn("pre-rebase: ABORTED.", result.stderr)


if __name__ == "__main__":
    unittest.main()
