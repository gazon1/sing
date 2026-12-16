"""Tests for the workflow that decides what a release is.

`.github/workflows/semantic-release.yml` is the only thing in this repository
that turns a commit history into a version, a tag and a draft release. The
file IS the program: nothing else calls it, GitHub Actions runs it. A unit
test of a helper cannot say whether the workflow releases the commit CI
passed, or a commit CI never saw — so this module reads the workflow and pins
the properties that make it safe to run unattended.

What is pinned, and why each of them matters:

* **only `main` starts a release** — a release from a feature branch, a pull
  request or a manual run would publish a version nobody released;
* **the commit is contained in `main` AND is `main`'s tip** — `main` may have
  advanced since the commit was pushed, and a commit that `main` has not
  reached, or that `main` has already moved past, is not a release;
* **CI has spoken about THIS commit** — the run is looked up by `head_sha`,
  on the `main` branch, with the `CI` workflow's name. A green run of the
  branch tip is not a green run of this commit;
* **the CURRENT CI run decides** — among the runs of that commit, the one
  with the greatest id is the current one. A failing current run fails the
  release, an old failure does not end the wait while the current run is
  still going, and an old success is not the outcome of a current failure;
* **a failing CI fails the release** — the wait is bounded, and a failed,
  cancelled or timed-out run stops the job instead of waiting for a green
  one to arrive;
* **an API that cannot answer is not a green run** — the proof has to be read,
  and a failed read ends the release;
* **the tag is pushed with the App token** — a tag pushed with `GITHUB_TOKEN`
  does not trigger a workflow, so the release would never build itself;
* **a retry does not release twice** — the concurrency group serialises the
  runs on the branch, and a retry of the same commit finds the tag the first
  run pushed;
* **the dry run writes nothing** — it analyses the same commits and prints
  the same version, and it asks for no token that could write.

Every assertion is about the file as it is, in this repository. A test that
asserts a synthetic workflow proves that the parser reads what it claims to
read, and nothing about the workflow this repository runs.
"""

from __future__ import annotations

import json
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

import yaml

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, git, git_output, sandbox_env  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/semantic-release.yml"

#: The one job of the workflow.
JOB = "release"

#: The gate that decides whether a release may happen at all.
GATE_STEP = "The commit must be the tip of main and have a green CI run"

#: The gate that is repeated right before the tag is pushed.
FRESHNESS_STEP = "main must still be at this commit"


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


def _job() -> dict:
    jobs = _workflow().get("jobs") or {}
    return jobs.get(JOB) or {}


def _steps() -> list[dict]:
    return _job().get("steps") or []


def _step_named(name: str) -> dict:
    for step in _steps():
        if step.get("name") == name:
            return step
    raise AssertionError(f"no step named {name!r}")


def _run() -> str:
    """Every shell line of the job, joined — the text the steps execute."""
    return "\n".join(str(step.get("run", "")) for step in _steps())


class SemanticReleaseWorkflowTest(unittest.TestCase):
    """The properties that make an unattended release safe."""

    maxDiff = None

    def _triggers(self) -> dict:
        # YAML 1.1 reads the key `on` as the boolean True; both spellings are
        # accepted here so the test does not depend on the parser's taste.
        workflow = _workflow()
        return workflow.get("on", workflow.get(True)) or {}

    def test_only_main_starts_a_release(self) -> None:
        triggers = self._triggers()
        self.assertEqual(triggers["push"]["branches"], ["main"])
        # The manual path exists, and it is the dry run: it must not be able
        # to publish a version from a branch that `main` never saw.
        self.assertIn("workflow_dispatch", triggers)

    def test_the_commit_must_be_contained_in_main(self) -> None:
        run = _run()
        self.assertIn('git merge-base --is-ancestor "$SHA" origin/main', run)
        # The direction matters: `main` has to have reached the commit, not the
        # other way round, and a commit `main` has not reached is refused.
        self.assertIn("is not contained in main", run)

    def test_the_commit_must_also_be_the_tip_of_main(self) -> None:
        run = _step_named(GATE_STEP)["run"]
        # Membership is not freshness: `main` can advance while this workflow
        # waits for CI, and a commit that is no longer `main`'s tip must not be
        # released. The tip is read from the remote, freshly fetched.
        self.assertIn("git fetch --prune --force origin +refs/heads/main:refs/remotes/origin/main", run)
        self.assertIn('tip=$(git rev-parse origin/main)', run)
        self.assertIn('[ "$tip" = "$SHA" ]', run)
        self.assertIn("would publish a stale version", run)

    def test_the_freshness_is_checked_again_right_before_the_tag_is_pushed(self) -> None:
        step = _step_named(FRESHNESS_STEP)
        self.assertEqual(step.get("if"), "github.event_name == 'push'")
        self.assertIn('tip=$(git rev-parse origin/main)', step["run"])
        self.assertIn('[ "$tip" = "$SHA" ]', step["run"])
        # The re-check has to come AFTER the CI wait and BEFORE the release is
        # created: that is the only order in which it shortens the window.
        names = [step.get("name") for step in _steps()]
        self.assertLess(names.index(GATE_STEP), names.index(FRESHNESS_STEP))
        self.assertLess(names.index(FRESHNESS_STEP), names.index("Create the release"))

    def test_the_release_waits_for_a_green_ci_run_of_that_exact_commit(self) -> None:
        run = _step_named(GATE_STEP)["run"]
        # The run is looked up by the SHA, not by the branch: a green run of
        # the branch tip says nothing about this commit.
        self.assertIn("head_sha=$SHA", run)
        self.assertIn('.name == "CI"', run)
        self.assertIn('.head_branch == "main"', run)
        # Only the runs the push to main started count: a nightly or a manually
        # dispatched run of the same commit is a different check.
        self.assertIn('.event == "push"', run)

    def test_the_current_ci_run_decides_and_the_others_are_ignored(self) -> None:
        run = _step_named(GATE_STEP)["run"]
        # The current run is the one with the greatest id: the runs are sorted
        # by id and the last one is the one the decision is made from.
        self.assertIn("sort_by(.id)", run)
        self.assertIn('while IFS= read -r line; do current="$line"; done <<< "$runs"', run)
        # The decision reads the CURRENT run only — no `grep` over all of them,
        # which is what made an old success pass for a newer failure.
        self.assertNotIn("grep -q ' success$'", run)
        self.assertNotIn("grep -Eq", run)

    def test_an_api_that_cannot_answer_is_not_a_green_run(self) -> None:
        run = _step_named(GATE_STEP)["run"]
        # The failed read has to end the release, not pass it.
        self.assertIn("if ! runs=$(gh api", run)
        self.assertIn("the GitHub API did not answer with the CI runs of $SHA", run)
        self.assertIn("no release is created", run)

    def test_a_failing_ci_run_stops_the_release(self) -> None:
        run = _step_named(GATE_STEP)["run"]
        for conclusion in ("failure", "cancelled", "timed_out", "action_required"):
            self.assertIn(conclusion, run)
        # The wait is bounded: a release is not decided by waiting forever.
        # The bound is 55 minutes, and it is not raised: the override exists so
        # that the test can shorten it, not so that the wait can grow.
        self.assertIn("deadline=$((SECONDS + ${CI_WAIT_SECONDS:-3300}))", run)
        self.assertNotIn("CI_WAIT_SECONDS:-3301", run)
        self.assertIn("no release is created", run)

    def test_the_checked_out_commit_is_the_one_that_is_released(self) -> None:
        checkout = next(step for step in _steps() if str(step.get("uses", "")).startswith("actions/checkout"))
        # The whole history: the version is calculated from the commits since
        # the previous tag.
        self.assertEqual(checkout.get("with", {}).get("fetch-depth"), 0)
        # No `ref:` — the checkout is the triggering commit, not a branch tip
        # that may have moved on by the time the workflow runs.
        self.assertNotIn("ref", checkout.get("with", {}))

    def test_the_tag_is_pushed_with_the_app_token(self) -> None:
        app_step = next(
            (step for step in _steps() if str(step.get("uses", "")).startswith("actions/create-github-app-token")),
            None,
        )
        self.assertIsNotNone(app_step, "the tag is pushed with no App token")
        self.assertEqual(app_step.get("id"), "app-token")
        self.assertIn("vars.RELEASE_APP_ID", str(app_step.get("with")))
        self.assertIn("secrets.RELEASE_APP_PRIVATE_KEY", str(app_step.get("with")))

        release = _step_named("Create the release")
        # The App token, not `github.token`: a tag pushed with `GITHUB_TOKEN`
        # does not trigger the workflow that builds the release.
        self.assertIn("steps.app-token.outputs.token", str(release.get("env")))
        self.assertNotIn("github.token", str(release.get("env")))

    def test_the_app_token_exists_only_for_a_push(self) -> None:
        app_step = next(
            step for step in _steps()
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        self.assertEqual(app_step.get("if"), "github.event_name == 'push'")

    def test_a_retry_of_the_same_commit_does_not_release_twice(self) -> None:
        concurrency = _workflow().get("concurrency") or {}
        # Serialised on the branch: two runs must not calculate a version for
        # the same commits at the same time.
        self.assertEqual(concurrency.get("group"), "semantic-release-${{ github.ref }}")
        # A run in flight is not cancelled: it is the run that owns the tag.
        self.assertFalse(concurrency.get("cancel-in-progress"))

    def test_the_dry_run_publishes_nothing(self) -> None:
        dry = _step_named("Validate the release without publishing it")
        self.assertEqual(dry.get("if"), "github.event_name != 'push'")
        self.assertIn("--dry-run", dry["run"])
        self.assertIn("--no-ci", dry["run"])
        # The read-only token: a dry run has nothing to publish with.
        self.assertIn("github.token", str(dry.get("env")))

    def test_the_workflow_asks_for_no_write_permission(self) -> None:
        self.assertEqual(_workflow().get("permissions"), {"contents": "read"})
        self.assertEqual(_job().get("permissions"), {"actions": "read", "contents": "read"})
        # The only write in the file is the token of the App, which is not a
        # permission of the workflow.
        self.assertNotIn("write", str(_workflow().get("permissions")))

    def test_the_release_step_is_the_only_thing_that_publishes(self) -> None:
        publishing = [
            step for step in _steps()
            if "semantic-release" in str(step.get("run", ""))
            and "--dry-run" not in str(step.get("run", ""))
        ]
        self.assertEqual(len(publishing), 1, "more than one step publishes a release")
        self.assertEqual(publishing[0].get("if"), "github.event_name == 'push'")


def _gate_script() -> str:
    """The shell of the gate step, read from the workflow that runs it."""
    return _step_named(GATE_STEP)["run"]


def _freshness_script() -> str:
    """The shell of the freshness re-check, read from the workflow."""
    return _step_named(FRESHNESS_STEP)["run"]


#: A fake `gh` for the gate test. It answers the runs query with the payload
#: the test prepared and applies the jq filter the workflow asks for — the
#: filter is part of the rule, so the fake does not reimplement it.
FAKE_GH = '''#!/usr/bin/env python3
import os
import pathlib
import subprocess
import sys

directory = pathlib.Path(os.environ["FAKE_GH_DIR"])
counter = directory / "calls"
number = int(counter.read_text()) if counter.exists() else 0
counter.write_text(str(number + 1))
if (directory / "fail").exists():
    sys.exit(1)
payloads = sorted(directory.glob("payload-*.json"))
if not payloads:
    sys.exit(1)
payload = payloads[min(number, len(payloads) - 1)]
filter_text = sys.argv[sys.argv.index("--jq") + 1]
result = subprocess.run(
    ["jq", "-r", filter_text],
    input=payload.read_text(encoding="utf-8"),
    capture_output=True,
    text=True,
)
sys.stdout.write(result.stdout)
sys.exit(result.returncode)
'''


def _ci_run(run_id: int, conclusion: str | None, *, name: str = "CI", branch: str = "main",
         event: str = "push") -> dict:
    """One CI run as the GitHub API reports it."""
    return {
        "id": run_id,
        "name": name,
        "head_branch": branch,
        "event": event,
        "head_sha": "sha",
        "status": "completed" if conclusion else "in_progress",
        "conclusion": conclusion,
    }


class SemanticReleaseGateTest(unittest.TestCase):
    """The gate step of the release workflow, run for real.

    The gate is what decides whether a release happens at all, so the test
    runs the step itself: a real git repository with a real `origin`, a real
    `main`, real commits — and a `gh` that answers with the runs the test
    prepared. Nothing here is a stand-in for the thing being tested.

    The properties under test are the ones a release depends on:

    * a commit that is no longer `main`'s tip is not released;
    * the CURRENT CI run decides — an old failure does not end the wait while
      the current run is still going, and an old success is not the outcome of
      a current failure;
    * a failed API call is not a green run.
    """

    maxDiff = None

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        self.origin = self.root / "origin.git"
        self.repo = self.root / "repo"
        self.env = sandbox_env(self.repo)
        git("init", "-q", "--bare", str(self.origin), cwd=self.root, env=self.env)
        self.repo.mkdir()
        git("init", "-q", "-b", "main", cwd=self.repo, env=self.env)
        git("config", "user.email", "release@example.invalid", cwd=self.repo, env=self.env)
        git("config", "user.name", "Release", cwd=self.repo, env=self.env)
        git("remote", "add", "origin", str(self.origin), cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)
        self.addCleanup(self.tmp.cleanup)

    def commit(self, message: str) -> str:
        (self.repo / "file.txt").write_text(message, encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "-q", "-m", message, cwd=self.repo, env=self.env)
        sha = git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)
        git("push", "-q", "origin", "main", cwd=self.repo, env=self.env)
        return sha

    def fake_gh(self, payloads: list[list[dict]], *, fail: bool = False) -> pathlib.Path:
        """Install the fake `gh` and the payloads it answers with."""
        binary = self.root / "bin"
        binary.mkdir(exist_ok=True)
        gh = binary / "gh"
        gh.write_text(FAKE_GH, encoding="utf-8")
        gh.chmod(0o755)
        directory = self.root / "gh"
        directory.mkdir(exist_ok=True)
        for index, runs in enumerate(payloads):
            payload = {"workflow_runs": runs}
            (directory / f"payload-{index:03d}.json").write_text(json.dumps(payload), encoding="utf-8")
        if fail:
            (directory / "fail").write_text("yes", encoding="utf-8")
        return directory

    def run_gate(self, sha: str, payloads: list[list[dict]], *, fail: bool = False,
                 poll: str = "0", wait: str = "5") -> subprocess.CompletedProcess:
        directory = self.fake_gh(payloads, fail=fail)
        environment = dict(self.env)
        environment["PATH"] = f"{self.root / 'bin'}:{environment['PATH']}"
        environment["SHA"] = sha
        environment["GITHUB_REPOSITORY"] = "gazon1/sing"
        environment["CI_POLL_INTERVAL"] = poll
        environment["CI_WAIT_SECONDS"] = wait
        environment["FAKE_GH_DIR"] = str(directory)
        return subprocess.run(
            ["bash", "-e", "-c", _gate_script()],
            cwd=str(self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def calls(self, directory: pathlib.Path) -> int:
        counter = directory / "calls"
        return int(counter.read_text()) if counter.exists() else 0

    def test_a_commit_that_is_still_the_tip_of_main_is_released(self) -> None:
        sha = self.commit("feat: one")
        result = self.run_gate(sha, [[_ci_run(10, "success")]])
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("CI passed for", result.stdout)

    def test_a_commit_that_main_has_moved_past_is_not_released(self) -> None:
        first = self.commit("feat: one")
        self.commit("feat: two")
        # The commit is contained in main — it was main's tip — but main has
        # moved on while this workflow was waiting for CI.
        result = self.run_gate(first, [[_ci_run(10, "success")]])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("would publish a stale version", result.stdout + result.stderr)
        self.assertNotIn("CI passed for", result.stdout)

    def test_a_commit_that_main_never_reached_is_not_released(self) -> None:
        self.commit("feat: one")
        other = self.root / "other"
        other.mkdir()
        env = sandbox_env(other)
        git("init", "-q", "-b", "main", cwd=other, env=env)
        git("config", "user.email", "release@example.invalid", cwd=other, env=env)
        git("config", "user.name", "Release", cwd=other, env=env)
        (other / "file.txt").write_text("elsewhere", encoding="utf-8")
        git("add", "file.txt", cwd=other, env=env)
        git("commit", "-q", "-m", "feat: elsewhere", cwd=other, env=env)
        sha = git_output("rev-parse", "HEAD", cwd=other, env=env)
        result = self.run_gate(sha, [[_ci_run(10, "success")]])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("is not contained in main", result.stdout + result.stderr)

    def test_the_current_run_is_the_one_that_decides(self) -> None:
        sha = self.commit("feat: one")
        # An old failure, and a newer run that is still going: the old failure
        # must not end the wait, and the newer run's success is what releases.
        directory = self.root / "gh"
        result = self.run_gate(
            sha,
            [[_ci_run(10, "failure"), _ci_run(11, None)], [_ci_run(10, "failure"), _ci_run(11, "success")]],
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertGreaterEqual(self.calls(directory), 2, "the gate gave up before the current run concluded")

    def test_an_old_success_does_not_prove_a_newer_failure(self) -> None:
        sha = self.commit("feat: one")
        result = self.run_gate(sha, [[_ci_run(10, "success"), _ci_run(11, "failure")]])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("did not succeed", result.stdout + result.stderr)

    def test_a_failing_current_run_stops_the_release(self) -> None:
        sha = self.commit("feat: one")
        result = self.run_gate(sha, [[_ci_run(11, "failure")]])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("no release is created", result.stdout + result.stderr)

    def test_a_run_of_another_workflow_does_not_release(self) -> None:
        sha = self.commit("feat: one")
        # Not the CI workflow: it says nothing about this commit, and the wait
        # ends without a release rather than with one.
        result = self.run_gate(sha, [[_ci_run(11, "success", name="Something else")]], poll="1", wait="2")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("no successful CI run for", result.stdout + result.stderr)

    def test_a_run_of_another_branch_does_not_release(self) -> None:
        sha = self.commit("feat: one")
        result = self.run_gate(sha, [[_ci_run(11, "success", branch="dev")]], poll="1", wait="2")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("no successful CI run for", result.stdout + result.stderr)

    def test_an_api_that_cannot_answer_does_not_release(self) -> None:
        sha = self.commit("feat: one")
        result = self.run_gate(sha, [[_ci_run(11, "success")]], fail=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("the GitHub API did not answer", result.stdout + result.stderr)

    def test_the_freshness_is_checked_again_before_the_tag_is_pushed(self) -> None:
        first = self.commit("feat: one")
        self.commit("feat: two")
        environment = dict(self.env)
        environment["SHA"] = first
        stale = subprocess.run(
            ["bash", "-e", "-c", _freshness_script()],
            cwd=str(self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )
        self.assertNotEqual(0, stale.returncode)
        self.assertIn("main moved to", stale.stdout + stale.stderr)

        tip = git_output("rev-parse", "origin/main", cwd=self.repo, env=self.env)
        environment["SHA"] = tip
        current = subprocess.run(
            ["bash", "-e", "-c", _freshness_script()],
            cwd=str(self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )
        self.assertEqual(0, current.returncode, current.stdout + current.stderr)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
