"""Tests for `scripts/release/promote.py` — the promotion of `dev` into `main`.

What is under test
------------------
The promotion is the one move in this repository that rewrites the shape of
the release history, so the properties that make it safe are checked here:

1. **The merge command is the one the contract names.** A merge commit, with
   the fixed subject, and never `--squash`, `--rebase` or `--delete-branch`.
2. **Only the promotion pull request is merged.** A pull request with another
   head, another base, another repository or another state is refused.
3. **The merge waits for the checks the branch demands.** The contexts are
   read from the branch protection, so a check the branch added and the
   script does not know about is still waited for.
4. **The merge is confirmed.** An irreversible step is not taken silently,
   and `--yes` is the only way to take it unattended.
5. **The promotion refuses an ambiguous state.** A dirty working tree, a
   missing branch, a `main` that carries commits `dev` does not, an
   unexpected pull request into `main` — each of them stops the recipe.
6. **The dry runs publish nothing and the status reads nothing.** The calls
   the commands make are read from the recorded invocations, so a command
   that mutated something cannot pass this suite.

The two-promotion property — that the second promotion carries only what was
added to `dev` after the first — is proved against real git in
`PromotionTopologyTest` below.

The calls to `gh` and `git` are injected, so the suite asks GitHub nothing
and merges nothing.
"""

from __future__ import annotations

import importlib.util
import io
import pathlib
import subprocess
import sys
import tempfile
import unittest

_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
_SCRIPT = _ROOT / "scripts" / "release" / "promote.py"

_spec = importlib.util.spec_from_file_location("release_promote", _SCRIPT)
_promote = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = _promote
_spec.loader.exec_module(_promote)

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from git_sandbox import assert_own_repository, git, git_output, sandbox_env  # noqa: E402


class FakeRunner:
    """A stand-in for `gh` and `git`.

    The answers are given as (prefix, result): the first prefix that matches
    the command answers it. Every command that was asked for is recorded, so
    a test can read what the script did and not only what it said.
    """

    def __init__(self, answers: list[tuple[tuple[str, ...], _promote.Result]] | None = None):
        self.answers = answers or []
        self.calls: list[list[str]] = []

    def __call__(self, argv) -> _promote.Result:
        command = tuple(argv)
        self.calls.append(list(command))
        for prefix, result in self.answers:
            if command[: len(prefix)] == prefix:
                return result
        return _promote.Result(1, "", f"unexpected command: {' '.join(command)}")

    def commands(self) -> list[str]:
        return [" ".join(call) for call in self.calls]

    def ran(self, needle: str) -> bool:
        return any(needle in command for command in self.commands())


def _ok(stdout: str = "") -> _promote.Result:
    return _promote.Result(0, stdout, "")


def _fail(stderr: str) -> _promote.Result:
    return _promote.Result(1, "", stderr)


#: The protection of `main` as the API reports it.
PROTECTION = _ok(
    '{"required_status_checks": {"contexts": ["CI gate", "easement", "Migrations"]}}'
)

#: A pull request as `gh pr view` reports it.
PULL_REQUEST = {
    "number": 42,
    "state": "OPEN",
    "title": "chore(release): promote dev to main",
    "url": "https://github.com/gazon1/sing/pull/42",
    "headRefName": "dev",
    "baseRefName": "main",
    "isCrossRepository": False,
    "mergeable": "MERGEABLE",
    "statusCheckRollup": [
        {"__typename": "CheckRun", "name": "CI gate", "status": "COMPLETED", "conclusion": "SUCCESS"},
        {"__typename__": "CheckRun", "name": "easement", "status": "COMPLETED", "conclusion": "SUCCESS"},
        {"__typename__": "CheckRun", "name": "Migrations", "status": "COMPLETED", "conclusion": "SUCCESS"},
    ],
}


class PromotionTest(unittest.TestCase):
    """The steps of the promotion, each one refusing before it acts."""

    maxDiff = None

    def setUp(self) -> None:
        self.out = io.StringIO()

    def _promoter(self, runner: FakeRunner) -> _promote.Promoter:
        return _promote.Promoter(run=runner, out=self.out)

    def _promoter_without_sleeping(self, runner: FakeRunner) -> _promote.Promoter:
        """A promoter whose waiting for GitHub costs the test nothing."""
        return _promote.Promoter(run=runner, out=self.out, sleep=lambda _seconds: None)

    def _merge_answers(self, pull_request: dict | None = None) -> list:
        import json

        return [
            (("gh", "auth", "status"), _ok()),
            (("gh", "pr", "view"), _ok(json.dumps(pull_request or PULL_REQUEST))),
            (("gh", "api"), PROTECTION),
            (("gh", "pr", "merge"), _ok("merged")),
        ]

    # -- the merge ---------------------------------------------------------

    def test_the_merge_uses_a_merge_commit_and_the_fixed_subject(self) -> None:
        runner = FakeRunner(self._merge_answers())
        code = self._promoter(runner).merge(42, assume_yes=True)
        self.assertEqual(code, 0)
        merge = [command for command in runner.commands() if command.startswith("gh pr merge")]
        self.assertEqual(len(merge), 1, runner.commands())
        self.assertIn("--merge", merge[0])
        self.assertIn(_promote.MERGE_SUBJECT, merge[0])

    def test_the_merge_never_squashes_rebases_or_deletes_a_branch(self) -> None:
        runner = FakeRunner(self._merge_answers())
        self._promoter(runner).merge(42, assume_yes=True)
        merge = next(command for command in runner.commands() if command.startswith("gh pr merge"))
        for forbidden in ("--squash", "--rebase", "--delete-branch", "--auto"):
            self.assertNotIn(forbidden, merge)

    def test_the_merge_refuses_a_pull_request_with_another_head(self) -> None:
        pull_request = dict(PULL_REQUEST, headRefName="feature")
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("head", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_a_pull_request_with_another_base(self) -> None:
        pull_request = dict(PULL_REQUEST, baseRefName="dev")
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("base", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_a_closed_pull_request(self) -> None:
        pull_request = dict(PULL_REQUEST, state="MERGED")
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal):
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_a_pull_request_from_another_repository(self) -> None:
        pull_request = dict(PULL_REQUEST, isCrossRepository=True)
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal):
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_when_a_required_check_did_not_run(self) -> None:
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = [
            entry for entry in PULL_REQUEST["statusCheckRollup"] if entry["name"] != "Migrations"
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("Migrations", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_when_a_required_check_failed(self) -> None:
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = [
            dict(entry, conclusion="FAILURE") if entry["name"] == "CI gate" else entry
            for entry in PULL_REQUEST["statusCheckRollup"]
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("CI gate", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_asks_before_it_merges(self) -> None:
        runner = FakeRunner(self._merge_answers())
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42)
        self.assertIn("confirmation", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    # -- every check, not only the required ones --------------------------

    def test_the_merge_refuses_when_a_check_outside_the_branch_list_failed(self) -> None:
        """A red job in a lane without a verdict is a red run."""
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = list(PULL_REQUEST["statusCheckRollup"]) + [
            {
                "__typename": "CheckRun",
                "name": "osv",
                "status": "COMPLETED",
                "conclusion": "FAILURE",
            }
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("osv", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_refuses_while_a_check_is_still_running(self) -> None:
        """An unfinished check is not a green check."""
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = list(PULL_REQUEST["statusCheckRollup"]) + [
            {
                "__typename": "CheckRun",
                "name": "JVM tests",
                "status": "IN_PROGRESS",
                "conclusion": "",
            }
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("JVM tests", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    def test_the_merge_accepts_a_skipped_check(self) -> None:
        """A job the event made inapplicable is not a failure."""
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = list(PULL_REQUEST["statusCheckRollup"]) + [
            {
                "__typename": "CheckRun",
                "name": "Toolchain build",
                "status": "COMPLETED",
                "conclusion": "SKIPPED",
            }
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        self._promoter(runner).merge(42, assume_yes=True)
        self.assertTrue(runner.ran("gh pr merge"))

    def test_the_merge_reads_the_e2e_shards_through_their_verdict(self) -> None:
        """A red shard is accepted debt when the lane's verdict is green."""
        import json

        protection = _ok(
            json.dumps(
                {
                    "required_status_checks": {
                        "contexts": ["CI gate", "easement", "Migrations", "maestro-results"]
                    }
                }
            )
        )
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = list(PULL_REQUEST["statusCheckRollup"]) + [
            {
                "__typename": "CheckRun",
                "name": "maestro-results",
                "status": "COMPLETED",
                "conclusion": "SUCCESS",
            },
            {
                "__typename": "CheckRun",
                "name": "e2e (smoke, shard 3)",
                "status": "COMPLETED",
                "conclusion": "FAILURE",
            },
        ]
        answers = self._merge_answers(pull_request)
        answers = [
            (prefix, protection) if prefix == ("gh", "api") else (prefix, result)
            for prefix, result in answers
        ]
        runner = FakeRunner(answers)
        self._promoter(runner).merge(42, assume_yes=True)
        self.assertTrue(runner.ran("gh pr merge"))

    def test_the_merge_refuses_a_red_shard_when_the_verdict_is_not_required(self) -> None:
        """Without a required verdict the shard is the verdict, and it is red."""
        pull_request = dict(PULL_REQUEST)
        pull_request["statusCheckRollup"] = list(PULL_REQUEST["statusCheckRollup"]) + [
            {
                "__typename": "CheckRun",
                "name": "e2e (smoke, shard 3)",
                "status": "COMPLETED",
                "conclusion": "FAILURE",
            },
        ]
        runner = FakeRunner(self._merge_answers(pull_request))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).merge(42, assume_yes=True)
        self.assertIn("e2e (smoke, shard 3)", str(raised.exception))
        self.assertFalse(runner.ran("gh pr merge"))

    # -- the promotion pull request ----------------------------------------

    def _promote_answers(self, pull_requests: list[dict]) -> list:
        import json

        return [
            (("gh", "auth", "status"), _ok()),
            (("git", "status"), _ok("")),
            (("git", "fetch"), _ok()),
            (("git", "rev-parse"), _ok("deadbeef" * 5)),
            (("git", "merge-base"), _ok()),
            (("gh", "pr", "list"), _ok(json.dumps(pull_requests))),
            (("gh", "pr", "create"), _ok("https://github.com/gazon1/sing/pull/42")),
        ]

    def test_the_promotion_creates_the_pull_request_from_dev_into_main(self) -> None:
        runner = FakeRunner(self._promote_answers([]))
        code = self._promoter(runner).promote()
        self.assertEqual(code, 0)
        create = next(
            command for command in runner.commands() if command.startswith("gh pr create")
        )
        self.assertIn("--head dev", create)
        self.assertIn("--base main", create)
        self.assertIn(_promote.PR_TITLE, create)

    def test_the_promotion_shows_the_pull_request_that_is_already_open(self) -> None:
        open_pr = {"number": 42, "headRefName": "dev", "baseRefName": "main", "url": "u"}
        runner = FakeRunner(self._promote_answers([open_pr]))
        code = self._promoter(runner).promote()
        self.assertEqual(code, 0)
        self.assertFalse(runner.ran("gh pr create"))
        self.assertIn("#42", self.out.getvalue())

    def test_the_promotion_refuses_while_another_pull_request_is_open(self) -> None:
        open_pr = {"number": 7, "headRefName": "hotfix", "baseRefName": "main", "url": "u"}
        runner = FakeRunner(self._promote_answers([open_pr]))
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).promote()
        self.assertIn("#7", str(raised.exception))
        self.assertFalse(runner.ran("gh pr create"))

    def test_the_promotion_refuses_a_dirty_working_tree(self) -> None:
        answers = self._promote_answers([])
        answers[1] = (("git", "status"), _ok(" M file.txt"))
        runner = FakeRunner(answers)
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).promote()
        self.assertIn("working tree", str(raised.exception))
        self.assertFalse(runner.ran("gh pr create"))

    def test_the_promotion_refuses_when_main_carries_commits_dev_does_not(self) -> None:
        answers = self._promote_answers([])
        answers[4] = (("git", "merge-base"), _fail("not an ancestor"))
        runner = FakeRunner(answers)
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).promote()
        self.assertIn("ancestor", str(raised.exception))
        self.assertFalse(runner.ran("gh pr create"))

    def test_the_promotion_refuses_an_unauthenticated_gh(self) -> None:
        answers = self._promote_answers([])
        answers[0] = (("gh", "auth", "status"), _fail("not logged in"))
        runner = FakeRunner(answers)
        with self.assertRaises(_promote.Refusal) as raised:
            self._promoter(runner).promote()
        self.assertIn("authenticated", str(raised.exception))
        self.assertFalse(runner.ran("gh pr create"))

    # -- the dry runs, the status and the watch ----------------------------

    def test_the_release_dry_run_dispatches_the_dry_run_path(self) -> None:
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "workflow", "run"), _ok()),
            (
                ("gh", "run", "list", "--workflow", "semantic-release.yml",
                 "--event", "workflow_dispatch", "--limit", "50"),
                _ok("[]"),
            ),
            (
                ("gh", "run", "list", "--workflow", "semantic-release.yml",
                 "--event", "workflow_dispatch", "--limit", "10"),
                _ok('[{"databaseId": 5, "url": "u", "status": "queued"}]'),
            ),
        ])
        code = self._promoter(runner).dry_run()
        self.assertEqual(code, 0)
        dispatch = next(
            command for command in runner.commands() if command.startswith("gh workflow run")
        )
        self.assertIn("semantic-release.yml", dispatch)
        self.assertIn("run 5", self.out.getvalue())

    def test_the_build_dry_run_refuses_a_version_that_is_not_a_version(self) -> None:
        runner = FakeRunner([])
        with self.assertRaises(_promote.UsageError):
            self._promoter(runner).build_dry_run("latest")
        self.assertFalse(runner.ran("gh workflow run"))

    def test_the_build_dry_run_passes_the_version_and_publishes_nothing(self) -> None:
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "workflow", "run"), _ok()),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "50"),
                _ok("[]"),
            ),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "10"),
                _ok('[{"databaseId": 6, "url": "u", "status": "queued"}]'),
            ),
        ])
        code = self._promoter(runner).build_dry_run("1.2.3")
        self.assertEqual(code, 0)
        dispatch = next(
            command for command in runner.commands() if command.startswith("gh workflow run")
        )
        self.assertIn("release.yml", dispatch)
        self.assertIn("version=1.2.3", dispatch)
        for command in runner.commands():
            self.assertNotIn("gh release create", command)
            self.assertNotIn("gh tag", command)

    def test_the_dry_run_reports_the_run_it_started_and_not_the_previous_one(self) -> None:
        # GitHub lists a run a moment after the dispatch that started it, so
        # the newest run of the workflow is the *previous* one for a while.
        # Reporting it sends the operator to watch a run that has nothing to
        # do with the dry run.
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "workflow", "run"), _ok()),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "50"),
                _ok('[{"databaseId": 6, "url": "u6", "status": "completed"}]'),
            ),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "10"),
                _ok(
                    '[{"databaseId": 7, "url": "u7", "status": "queued"},'
                    ' {"databaseId": 6, "url": "u6", "status": "completed"}]'
                ),
            ),
        ])
        code = self._promoter(runner).build_dry_run("1.2.3")
        self.assertEqual(code, 0)
        spoken = self.out.getvalue()
        self.assertIn("run 7", spoken)
        self.assertNotIn("run 6", spoken)

    def test_the_dry_run_says_so_when_the_run_it_started_is_not_listed_yet(self) -> None:
        # The wrong run id is worse than none: it looks like an answer. So the
        # tool waits, and then it says that the run is not listed — it never
        # reports a run that existed before the dispatch.
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "workflow", "run"), _ok()),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "50"),
                _ok('[{"databaseId": 6, "url": "u6", "status": "completed"}]'),
            ),
            (
                ("gh", "run", "list", "--workflow", "release.yml",
                 "--event", "workflow_dispatch", "--limit", "10"),
                _ok('[{"databaseId": 6, "url": "u6", "status": "completed"}]'),
            ),
        ])
        code = self._promoter_without_sleeping(runner).build_dry_run("1.2.3")
        self.assertEqual(code, 0)
        spoken = self.out.getvalue()
        self.assertNotIn("run 6", spoken)
        self.assertIn("not listed yet", spoken)

    def test_the_status_reads_and_writes_nothing(self) -> None:
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "run", "list"), _ok("[]")),
            (("gh", "release", "list"), _ok("[]")),
            (("gh", "api"), _ok('["v0.1.0"]')),
        ])
        code = self._promoter(runner).status()
        self.assertEqual(code, 0)
        for command in runner.commands():
            for forbidden in ("create", "merge", "delete", "push", "workflow run"):
                self.assertNotIn(f"gh {forbidden}", command)

    def test_the_watch_follows_the_run(self) -> None:
        runner = FakeRunner([
            (("gh", "auth", "status"), _ok()),
            (("gh", "run", "watch"), _ok()),
        ])
        code = self._promoter(runner).watch("12345")
        self.assertEqual(code, 0)
        self.assertTrue(runner.ran("gh run watch 12345"))

    # -- the command line ---------------------------------------------------

    def test_a_pull_request_number_that_is_not_a_number_is_a_usage_error(self) -> None:
        with self.assertRaises(_promote.UsageError):
            _promote._parse_number("forty-two", "the pull request number")


class PromotionTopologyTest(unittest.TestCase):
    """Two promotions in a throwaway repository — the property they exist for.

    The first promotion merges `dev` into `main` with a merge commit. The
    second one must carry only what was added to `dev` after the first, and
    `dev` must still be there, at the same commit, with nothing rewritten.
    """

    maxDiff = None

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="release-promotion-")
        self.addCleanup(self._tmp.cleanup)
        self.repo = pathlib.Path(self._tmp.name) / "repo"
        self.repo.mkdir()
        self.env = sandbox_env(self.repo)
        git("init", "-q", "-b", "main", cwd=self.repo, env=self.env)
        git("config", "user.email", "promotion@example.invalid", cwd=self.repo, env=self.env)
        git("config", "user.name", "Promotion", cwd=self.repo, env=self.env)
        (self.repo / "file.txt").write_text("one\n")
        git("add", "-A", cwd=self.repo, env=self.env)
        git("commit", "-q", "-m", "chore: the first commit", cwd=self.repo, env=self.env)
        git("branch", "dev", cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)

    def _commit(self, branch: str, message: str) -> str:
        git("checkout", "-q", branch, cwd=self.repo, env=self.env)
        (self.repo / "file.txt").write_text(f"{message}\n")
        git("commit", "-q", "-am", message, cwd=self.repo, env=self.env)
        return git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)

    def _promote(self) -> str:
        """Merge `dev` into `main` the way the recipe does."""
        git("checkout", "-q", "main", cwd=self.repo, env=self.env)
        git(
            "merge",
            "--no-ff",
            "-m",
            _promote.MERGE_SUBJECT,
            "dev",
            cwd=self.repo,
            env=self.env,
        )
        return git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)

    def test_the_first_promotion_keeps_the_dev_tip_an_ancestor_of_main(self) -> None:
        dev_tip = self._commit("dev", "feat(notes): add the thing")
        merge_commit = self._promote()
        self.assertEqual(
            0,
            subprocess.run(
                ["git", "merge-base", "--is-ancestor", dev_tip, merge_commit],
                cwd=self.repo,
                env=self.env,
                capture_output=True,
            ).returncode,
            "the dev tip is not an ancestor of main after the promotion",
        )
        parents = git_output("rev-list", "--parents", "-n", "1", merge_commit, cwd=self.repo, env=self.env)
        self.assertIn(dev_tip, parents.split())

    def test_the_promotion_does_not_move_or_delete_the_dev_branch(self) -> None:
        dev_tip = self._commit("dev", "feat(notes): add the thing")
        self._promote()
        self.assertEqual(
            dev_tip,
            git_output("rev-parse", "dev", cwd=self.repo, env=self.env),
            "the promotion moved the dev branch",
        )
        branches = git_output("branch", "--list", cwd=self.repo, env=self.env)
        self.assertIn("dev", branches)
        self.assertIn("main", branches)

    def test_the_second_promotion_carries_only_what_was_added_after_the_first(self) -> None:
        self._commit("dev", "feat(notes): add the thing")
        first_merge = self._promote()
        self._commit("dev", "fix(notes): repair the thing")

        # What the second pull request would show: the commits of dev that
        # main does not have yet.
        pending = git_output(
            "log", "--format=%s", "main..dev", cwd=self.repo, env=self.env
        ).splitlines()
        self.assertEqual(["fix(notes): repair the thing"], pending)

        second_merge = self._promote()
        self.assertNotEqual(first_merge, second_merge)
        # Nothing is left to promote, and the first promotion is still there.
        self.assertEqual("", git_output("log", "--format=%s", "main..dev", cwd=self.repo, env=self.env))
        self.assertEqual(
            0,
            subprocess.run(
                ["git", "merge-base", "--is-ancestor", first_merge, second_merge],
                cwd=self.repo,
                env=self.env,
                capture_output=True,
            ).returncode,
            "the first promotion is not in the history of the second",
        )

    def test_a_squash_would_have_lost_the_ancestry_and_re_presented_the_work(self) -> None:
        # The property the merge commit exists for, stated as its opposite.
        #
        # GitHub's squash merge puts ONE new commit on main and leaves the
        # commits of dev outside it: the tree of main is the tree of dev, but
        # the history is not. The fixture reproduces that exactly — the
        # change is applied to main and committed with a new identity.
        dev_tip = self._commit("dev", "feat(notes): add the thing")
        base = git_output("rev-parse", "main", cwd=self.repo, env=self.env)
        git("checkout", "-q", "main", cwd=self.repo, env=self.env)
        git("reset", "--hard", "-q", base, cwd=self.repo, env=self.env)
        git("cherry-pick", "--no-commit", dev_tip, cwd=self.repo, env=self.env)
        # GitHub writes the pull request title and its number into the subject
        # of a squash merge, and that subject is what the release notes read.
        git(
            "commit",
            "-q",
            "-m",
            "feat(notes): add the thing (#42)",
            cwd=self.repo,
            env=self.env,
        )

        # The ancestry is gone: the commit of dev is not in main.
        self.assertNotEqual(
            0,
            subprocess.run(
                ["git", "merge-base", "--is-ancestor", dev_tip, "main"],
                cwd=self.repo,
                env=self.env,
                capture_output=True,
            ).returncode,
            "the squash merge kept the ancestry — the fixture does not imitate GitHub",
        )
        # And the next promotion presents the same work again.
        pending = git_output(
            "log", "--format=%s", "main..dev", cwd=self.repo, env=self.env
        ).splitlines()
        self.assertEqual(["feat(notes): add the thing"], pending)


class RunbookDriftTest(unittest.TestCase):
    """The runbook and the recipes must not drift away from the script.

    The promotion contract lives in one place — `scripts/release/promote.py`.
    The runbook and the `just` recipes are the two ways a person reaches it,
    so a change of the merge subject, of the branch names or of the recipe
    names has to be visible in both. This test is what makes the claim
    "one source of truth" a checked property instead of a comment.
    """

    RUNBOOK = _ROOT / "docs" / "how-to" / "release.md"
    JUSTFILE = _ROOT / "justfile"
    ADR = (
        _ROOT
        / "docs"
        / "decisions"
        / "2026-12-24-the-promotion-of-dev-into-main-is-a-merge-commit.md"
    )

    RECIPES = {
        "release-promote": "promote",
        "release-promote-merge": "merge",
        "release-dry-run": "dry-run",
        "release-build-dry-run": "build-dry-run",
        "release-status": "status",
        "release-watch": "watch",
    }

    def setUp(self) -> None:
        self.runbook = self.RUNBOOK.read_text(encoding="utf-8")
        self.justfile = self.JUSTFILE.read_text(encoding="utf-8")

    def test_the_runbook_names_the_merge_subject_the_script_uses(self) -> None:
        self.assertIn(_promote.MERGE_SUBJECT, self.runbook)

    def test_the_runbook_names_the_branches_the_script_uses(self) -> None:
        self.assertIn(_promote.HEAD_BRANCH, self.runbook)
        self.assertIn(_promote.BASE_BRANCH, self.runbook)

    def test_the_runbook_names_the_pull_request_title_the_script_uses(self) -> None:
        self.assertIn(_promote.PR_TITLE, self.runbook)

    def test_every_recipe_calls_the_script_with_its_subcommand(self) -> None:
        for recipe, subcommand in self.RECIPES.items():
            self.assertRegex(self.justfile, rf"(?m)^{recipe}\b")
            self.assertIn(
                f"scripts/release/promote.py {subcommand}",
                self.justfile,
                f"the recipe {recipe} does not call promote.py {subcommand}",
            )

    def test_the_runbook_names_every_recipe(self) -> None:
        for recipe in self.RECIPES:
            self.assertIn(recipe, self.runbook)

    def test_the_decision_records_the_merge_commit_policy(self) -> None:
        adr = self.ADR.read_text(encoding="utf-8")
        self.assertIn(_promote.MERGE_SUBJECT, adr)
