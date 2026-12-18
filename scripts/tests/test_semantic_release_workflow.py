"""Tests for the workflows of the release pipeline.

The release pipeline is three files, and each of them IS the program: nothing
calls them, GitHub Actions runs them.

* `.github/workflows/semantic-release.yml` decides what a release is called.
  It is a REUSABLE workflow: production runs of it are started by the CI
  workflow, in a job that runs only after the CI gate has succeeded. The
  release workflow therefore never asks GitHub whether CI passed — it does
  not poll, it does not sort workflow runs by id, and it does not keep a
  second opinion that could disagree with the CI gate.
* `.github/workflows/ci.yml` owns the verdict. Its aggregate job is the
  `CI gate` check, and the production release job waits for it.
* `.github/workflows/release.yml` publishes what was built. Before it
  publishes anything it proves, itself, that the CI gate of the tagged
  commit was green — through the Checks API, for that exact commit.

What is pinned, and why each of them matters:

* **CI is the only verdict** — the release workflow contains no polling of
  its own, and the only production path into it is a job that needs the
  CI gate;
* **the released SHA is the verified SHA** — the release workflow is called
  for the SHA of the calling run and checks out that commit, not the branch
  tip;
* **main's tip is checked, and checked again** — a commit main has
  moved past is not released, and the check is repeated right before the tag
  is pushed;
* **the manual path publishes nothing** — a manual run analyses the commits
  and writes nothing: no tag, no release, no App token;
* **the publisher proves the verdict** — an old success next to a newer
  failure, a missing check, an unfinished check and an API that cannot
  answer all stop the publication;
* **the gate allows only the skips the event allows** — `changes` is never
  allowed to be skipped, and the post-merge gate on `main` requires the
  four release-critical lanes.

Every assertion is about the files as they are, in this repository. A test
that asserts a synthetic workflow proves that the parser reads what it
claims to read, and nothing about the workflow this repository runs.
"""

from __future__ import annotations

import json
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SEMANTIC_WORKFLOW = ROOT / ".github" / "workflows" / "semantic-release.yml"
CI_WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"
RELEASE_WORKFLOW = ROOT / ".github" / "workflows" / "release.yml"

#: The one job of the reusable release workflow.
JOB = "release"

#: The aggregate job of the CI workflow, and the check it publishes.
GATE_JOB = "ci-gate"
GATE_CHECK = "CI gate"

#: The job of the CI workflow that starts the production release.
RELEASE_JOB = "release"

#: The step that decides which jobs the event may leave out.
POLICY_STEP = "The jobs this event may leave out"

#: The step of the publisher that proves the CI verdict.
VERDICT_STEP = "The CI gate of this exact commit must be green"

#: The step of the release workflow that re-checks the freshness of main.
FRESHNESS_STEP = "main must still be at this commit"


def _load(path: pathlib.Path) -> dict:
    return yaml.safe_load(path.read_text(encoding="utf-8")) or {}


def _triggers(workflow: dict) -> dict:
    # YAML 1.1 reads the key `on` as the boolean True; both spellings are
    # accepted here so the test does not depend on the parser's taste.
    return workflow.get("on", workflow.get(True)) or {}


def _steps(job: dict) -> list[dict]:
    return job.get("steps") or []


def _step_named(job: dict, name: str) -> dict:
    for step in _steps(job):
        if step.get("name") == name:
            return step
    raise AssertionError(f"no step named {name!r}")


#: A filter pattern of this repository may use the glob wildcard and the
#: characters a tag is made of. Everything else — the vocabulary of a
#: regular expression — is refused: a pattern that reads like a regular
#: expression is a pattern whose meaning cannot be checked by reading it.
FILTER_PATTERN = re.compile(r"^[A-Za-z0-9._*-]*$")


def _matches_filter(pattern: str, name: str) -> bool:
    """Does a GitHub filter pattern match a name?

    GitHub matches the `tags:` of a push trigger with filter patterns, not
    with regular expressions: `*` is a wildcard and `+` has no meaning in
    the middle of a pattern the way it has in a regular expression. This
    matcher is therefore deliberately limited to the patterns this
    repository allows (see FILTER_PATTERN): the wildcard and literal
    characters. It is exact for them, and a pattern outside that vocabulary
    is refused rather than guessed at.
    """
    if not FILTER_PATTERN.match(pattern):
        raise AssertionError(
            f"the filter pattern {pattern!r} is not one this repository allows: "
            "it uses characters that are not a glob"
        )
    expression = "".join(
        ".*" if character == "*" else re.escape(character) for character in pattern
    )
    return re.fullmatch(expression, name) is not None


class SemanticReleaseWorkflowTest(unittest.TestCase):
    """The reusable workflow that decides what a release is."""

    maxDiff = None

    def setUp(self) -> None:
        self.workflow = _load(SEMANTIC_WORKFLOW)
        self.job = (self.workflow.get("jobs") or {}).get(JOB) or {}

    def _triggers(self) -> dict:
        return _triggers(self.workflow)

    def _run(self) -> str:
        return os.linesep.join(str(step.get("run", "")) for step in _steps(self.job))

    def test_it_is_reusable_and_it_can_be_dispatched_by_hand(self) -> None:
        triggers = self._triggers()
        self.assertIn("workflow_call", triggers)
        self.assertIn("workflow_dispatch", triggers)

    def test_it_has_no_push_trigger_of_its_own(self) -> None:
        # The production trigger used to be a push to main in this file.
        # It is not here any more: the CI workflow starts the release, after
        # its own gate has passed, and a release that decides for itself
        # whether CI passed is a release with two opinions about CI.
        self.assertNotIn("push", self._triggers())

    def test_the_caller_decides_whether_the_release_is_published(self) -> None:
        call = self._triggers()["workflow_call"]
        self.assertIn("publish", call["inputs"])
        self.assertEqual(call["inputs"]["publish"]["type"], "boolean")
        # The default is the safe one: a caller that says nothing publishes
        # nothing.
        self.assertIs(call["inputs"]["publish"]["default"], False)
        # The App key is the one credential the workflow needs, and it is
        # declared, so that a caller cannot hand over the whole repository.
        self.assertIn("RELEASE_APP_PRIVATE_KEY", call["secrets"])

    def test_there_is_no_custom_ci_polling_in_the_release_workflow(self) -> None:
        run = self._run()
        # No query for workflow runs, no sorting of runs by id, no waiting for
        # a run to conclude: the CI gate of the calling workflow is the
        # verdict, and this workflow does not look for another one.
        self.assertNotIn("gh api", run)
        self.assertNotIn("actions/runs", run)
        self.assertNotIn("sort_by(.id)", run)
        self.assertNotIn("run_id", run)
        self.assertNotIn("databaseId", run)
        self.assertNotIn("CI_WAIT_SECONDS", run)
        self.assertNotIn("sleep ", run)

    def test_the_workflow_asks_for_no_permission_to_read_workflow_runs(self) -> None:
        self.assertEqual(self.workflow.get("permissions"), {"contents": "read"})
        self.assertEqual(self.job.get("permissions"), {"contents": "read"})
        self.assertNotIn("actions", str(self.job.get("permissions")))

    def test_the_released_commit_is_the_commit_that_was_verified(self) -> None:
        # github.sha of a called workflow is the SHA of the CALLING run, so
        # the release is computed from the commit the CI gate verified.
        # The SHA is taken from the context of the calling run: it is the
        # commit the CI gate verified, and it is what the steps below read.
        sha = [str(step.get("env", {})) for step in _steps(self.job)]
        self.assertTrue(any("github.sha" in item for item in sha))
        checkout = next(
            step for step in _steps(self.job)
            if str(step.get("uses", "")).startswith("actions/checkout")
        )
        # The whole history: the version is calculated from the commits since
        # the previous tag.
        self.assertEqual(checkout.get("with", {}).get("fetch-depth"), 0)
        # No ref: the checkout is the verified commit, not a branch tip that
        # may have moved on by the time the workflow runs.
        self.assertNotIn("ref", checkout.get("with", {}))

    def test_the_commit_must_be_contained_in_main(self) -> None:
        run = self._run()
        self.assertIn('git merge-base --is-ancestor "$SHA" origin/main', run)
        # The direction matters: main has to have reached the commit, not the
        # other way round, and a commit main has not reached is refused.
        self.assertIn("is not contained in main", run)

    def test_the_commit_must_also_be_the_tip_of_main(self) -> None:
        run = _step_named(self.job, "The commit must be the tip of main")["run"]
        # Membership is not freshness: main can advance while CI is running,
        # and a commit that is no longer main's tip must not be released.
        # The tip is read from the remote, freshly fetched.
        self.assertIn(
            "git fetch --prune --force origin +refs/heads/main:refs/remotes/origin/main",
            run,
        )
        self.assertIn('tip=$(git rev-parse origin/main)', run)
        self.assertIn('[ "$tip" = "$SHA" ]', run)
        self.assertIn("would publish a stale version", run)

    def test_the_freshness_is_checked_again_right_before_the_tag_is_pushed(self) -> None:
        step = _step_named(self.job, FRESHNESS_STEP)
        self.assertIn('tip=$(git rev-parse origin/main)', step["run"])
        self.assertIn('[ "$tip" = "$SHA" ]', step["run"])
        # The re-check has to come AFTER the tip check and BEFORE the release
        # is created: that is the only order in which it shortens the window.
        # It shortens it; it does not close it — see FreshnessGuardTest and
        # "The window that is left" in docs/how-to/release.md.
        names = [step.get("name") for step in _steps(self.job)]
        self.assertLess(names.index("The commit must be the tip of main"), names.index(FRESHNESS_STEP))
        self.assertLess(names.index(FRESHNESS_STEP), names.index("Create the release"))

    def test_the_token_is_minted_before_the_checks_and_not_after_them(self) -> None:
        # The credential is not the guarantee; the checks are. Minting the
        # token first makes the last check the last thing that happens before
        # the release starts, which is the smallest window this workflow can
        # offer. A run that fails a check throws the token away with the job.
        names = [step.get("name") for step in _steps(self.job)]
        token = next(
            index for index, step in enumerate(_steps(self.job))
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        self.assertLess(token, names.index("The commit must be the tip of main"))
        self.assertLess(token, names.index(FRESHNESS_STEP))

    def test_a_publication_may_only_come_from_a_push_to_main(self) -> None:
        step = _step_named(self.job, "Only a push to main may publish")
        # The step fails the run rather than quietly doing nothing: a release
        # that was asked for and did not happen is a failure.
        self.assertIn('= "push"', step["run"])
        self.assertIn("refs/heads/main", step["run"])
        self.assertIn("exit 1", step["run"])
        # And it runs whenever a publication was asked for.
        self.assertEqual(step.get("if"), "inputs.publish == true")

    def test_the_tag_is_pushed_with_the_app_token(self) -> None:
        app_step = next(
            (step for step in _steps(self.job)
             if str(step.get("uses", "")).startswith("actions/create-github-app-token")),
            None,
        )
        self.assertIsNotNone(app_step, "the tag is pushed with no App token")
        self.assertEqual(app_step.get("id"), "app-token")
        self.assertIn("vars.RELEASE_APP_ID", str(app_step.get("with")))
        self.assertIn("secrets.RELEASE_APP_PRIVATE_KEY", str(app_step.get("with")))
        # The App token exists only for a publication.
        self.assertEqual(app_step.get("if"), "inputs.publish == true")

        release = _step_named(self.job, "Create the release")
        # The App token, not github.token: a tag pushed with GITHUB_TOKEN
        # does not trigger the workflow that builds the release.
        self.assertIn("steps.app-token.outputs.token", str(release.get("env")))
        self.assertNotIn("github.token", str(release.get("env")))
        self.assertEqual(release.get("if"), "inputs.publish == true")

    def test_there_is_no_fallback_to_the_github_token(self) -> None:
        # A missing App credential fails the release. It never falls back to
        # GITHUB_TOKEN: a tag pushed with it does not trigger the release
        # workflow, so the fallback would publish a version whose artifacts
        # nobody ever builds.
        app_step = next(
            step for step in _steps(self.job)
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        self.assertNotIn("github.token", str(app_step.get("with")))
        self.assertNotIn("secrets.GITHUB_TOKEN", str(app_step.get("with")))
        self.assertNotIn("secrets.GITHUB_TOKEN", self._run())

    def test_the_app_id_is_read_from_either_storage(self) -> None:
        # The App id is a number, and where the operator keeps it is their
        # choice: a repository variable or a repository secret. The workflow
        # reads the variable first and the secret second, so an operator who
        # stored it either way gets a working App.
        app_step = next(
            step for step in _steps(self.job)
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        app_id = str((app_step.get("with") or {}).get("app-id"))
        self.assertIn("vars.RELEASE_APP_ID", app_id)
        self.assertIn("secrets.RELEASE_APP_ID", app_id)
        # The secret is declared to the reusable workflow, so the caller can
        # hand it over explicitly.
        call = self._triggers()["workflow_call"]
        self.assertIn("RELEASE_APP_ID", call["secrets"])
        # The key is a secret in both readings.
        self.assertIn("secrets.RELEASE_APP_PRIVATE_KEY", str(app_step.get("with")))

    def test_the_app_token_is_minted_before_the_checkout(self) -> None:
        # `actions/checkout` saves the credential it was given in the local
        # Git configuration, and semantic-release pushes the tag to the remote
        # of that checkout. The App token therefore has to exist BEFORE the
        # checkout runs: a checkout that happened first would leave the
        # credential of the workflow's own token behind, and that token has
        # `contents: read` — it cannot create a tag, and a tag pushed with it
        # does not trigger the release workflow.
        steps = _steps(self.job)
        token = next(
            index for index, step in enumerate(steps)
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        checkout = next(
            index for index, step in enumerate(steps)
            if str(step.get("uses", "")).startswith("actions/checkout")
        )
        self.assertLess(token, checkout, "the checkout happens before the App token exists")

    def test_the_checkout_pushes_with_the_app_token(self) -> None:
        checkout = next(
            step for step in _steps(self.job)
            if str(step.get("uses", "")).startswith("actions/checkout")
        )
        token = str(checkout["with"]["token"])
        # The App token for a publication...
        self.assertIn("steps.app-token.outputs.token", token)
        self.assertIn("inputs.publish == true", token)
        # ...and the read-only token of the workflow on the dry-run branch of
        # the same expression.
        self.assertIn("github.token", token)
        # The whole history: the release is calculated from the commits since
        # the previous tag.
        self.assertEqual(0, int(checkout["with"]["fetch-depth"]))

    def test_a_publication_without_the_app_token_stops_before_the_checkout(self) -> None:
        # The expression of the checkout falls back to `github.token` when the
        # App token is EMPTY — and a tag pushed with `github.token` is a tag
        # nobody ever builds. The step that refuses the empty token is
        # therefore part of the publication, and it runs before the checkout.
        steps = _steps(self.job)
        guard = next(
            index for index, step in enumerate(steps)
            if step.get("name") == "A publication holds no other credential"
        )
        checkout = next(
            index for index, step in enumerate(steps)
            if str(step.get("uses", "")).startswith("actions/checkout")
        )
        self.assertLess(guard, checkout, "the checkout happens before the empty token is refused")
        self.assertEqual(steps[guard].get("if"), "inputs.publish == true")

        # And it really refuses: the step is run here, with and without a
        # token. The answer is the answer the workflow gets.
        script = steps[guard]["run"]
        empty = subprocess.run(
            ["bash", "-c", script],
            capture_output=True,
            text=True,
            env={**os.environ, "APP_TOKEN": ""},
            check=False,
        )
        self.assertNotEqual(0, empty.returncode, "an empty App token does not stop the publication")
        self.assertIn("::error::", empty.stdout + empty.stderr)
        present = subprocess.run(
            ["bash", "-c", script],
            capture_output=True,
            text=True,
            env={**os.environ, "APP_TOKEN": "ghs_pretend"},
            check=False,
        )
        self.assertEqual(0, present.returncode, present.stdout + present.stderr)

    def test_the_dry_run_holds_no_write_credential(self) -> None:
        # The dry run reads the repository and writes nothing: the App token
        # is not even minted for it, and the checkout gets the workflow's own
        # read-only token.
        app_step = next(
            step for step in _steps(self.job)
            if str(step.get("uses", "")).startswith("actions/create-github-app-token")
        )
        self.assertEqual(app_step.get("if"), "inputs.publish == true")

    def test_a_retry_of_the_same_commit_does_not_release_twice(self) -> None:
        concurrency = self.workflow.get("concurrency") or {}
        # Serialised on the branch: two runs must not calculate a version for
        # the same commits at the same time.
        self.assertEqual(concurrency.get("group"), "semantic-release-" + "$" + "{{ github.ref }}")
        # A run in flight is not cancelled: it is the run that owns the tag.
        self.assertFalse(concurrency.get("cancel-in-progress"))

    def test_the_dry_run_publishes_nothing(self) -> None:
        dry = _step_named(self.job, "Validate the release without publishing it")
        self.assertEqual(dry.get("if"), "inputs.publish != true")
        self.assertIn("--dry-run", dry["run"])
        self.assertIn("--no-ci", dry["run"])
        # The read-only token: a dry run has nothing to publish with.
        self.assertIn("github.token", str(dry.get("env")))

    def test_the_manual_path_cannot_ask_for_a_publication(self) -> None:
        dispatch = self._triggers()["workflow_dispatch"] or {}
        # A manual run has no input that turns it into a release.
        self.assertNotIn("inputs", dispatch)
        self.assertEqual(dispatch, {})

    def test_the_release_step_is_the_only_thing_that_publishes(self) -> None:
        publishing = [
            step for step in _steps(self.job)
            if "semantic-release" in str(step.get("run", ""))
            and "--dry-run" not in str(step.get("run", ""))
        ]
        self.assertEqual(len(publishing), 1, "more than one step publishes a release")
        self.assertEqual(publishing[0].get("if"), "inputs.publish == true")


class FreshnessGuardTest(unittest.TestCase):
    """The two freshness checks, run for real against a repository with a
    moving `main`.

    The checks are shell, and this repository runs them: they are executed
    here, in a repository with a bare `origin`, so the answer is the answer
    the workflow gets — not a reading of the text of the step.

    What these checks are, and what they are not, is written down in the
    workflow and in `docs/how-to/release.md`: they prove that the commit was
    main's tip when they ran, and they cannot prove that it was still main's
    tip when semantic-release pushed the tag a few seconds later. The window
    between the two is real, and no test here closes it — the tests below say
    what the checks do, so that the residual limitation is written down as a
    fact about the code and not as a hope.
    """

    maxDiff = None

    def setUp(self) -> None:
        workflow = _load(SEMANTIC_WORKFLOW)
        job = workflow["jobs"][JOB]
        self.tip_check = _step_named(job, "The commit must be the tip of main")["run"]
        self.freshness_check = _step_named(job, FRESHNESS_STEP)["run"]

        tmp = tempfile.TemporaryDirectory(prefix="freshness-guard-")
        self.addCleanup(tmp.cleanup)
        root = pathlib.Path(tmp.name)
        self.origin = root / "origin.git"
        subprocess.run(["git", "init", "-q", "--bare", str(self.origin)], check=True)
        subprocess.run(
            ["git", "-C", str(self.origin), "symbolic-ref", "HEAD", "refs/heads/main"],
            check=True,
        )
        self.repo = root / "repo"
        self.repo.mkdir()
        self._git("init", "-q", "-b", "main")
        self._git("config", "user.email", "freshness@example.invalid")
        self._git("config", "user.name", "Freshness")
        self._git("remote", "add", "origin", f"file://{self.origin}")
        (self.repo / "file.txt").write_text("one\n", encoding="utf-8")
        self._git("add", "-A")
        self._git("commit", "-q", "-m", "chore: the first commit")
        self._git("push", "-q", "-u", "origin", "main")
        self.tip = self._head()

    def _git(self, *args: str) -> None:
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def _head(self) -> str:
        completed = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=self.repo, check=True, capture_output=True, text=True
        )
        return completed.stdout.strip()

    def _guard(self, script: str, sha: str) -> subprocess.CompletedProcess:
        environment = dict(os.environ)
        environment["SHA"] = sha
        return subprocess.run(
            ["bash", "-e", "-c", script],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def _advance_main(self) -> str:
        """Move main on, the way a merge into main moves it."""
        (self.repo / "file.txt").write_text("two\n", encoding="utf-8")
        self._git("commit", "-q", "-am", "fix: something landed on main")
        self._git("push", "-q", "origin", "main")
        return self._head()

    def test_the_tip_check_accepts_the_tip_of_main(self) -> None:
        completed = self._guard(self.tip_check, self.tip)
        self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)

    def test_the_tip_check_refuses_a_commit_that_main_has_moved_past(self) -> None:
        self._advance_main()
        completed = self._guard(self.tip_check, self.tip)
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("stale version", completed.stdout + completed.stderr)

    def test_the_tip_check_refuses_a_commit_that_main_has_not_reached(self) -> None:
        # A commit that was never pushed: main cannot have reached it.
        (self.repo / "file.txt").write_text("three\n", encoding="utf-8")
        self._git("commit", "-q", "-am", "feat: a commit that main does not have")
        stranger = self._head()
        completed = self._guard(self.tip_check, stranger)
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("not contained in main", completed.stdout + completed.stderr)

    def test_the_freshness_check_accepts_the_tip_of_main(self) -> None:
        completed = self._guard(self.freshness_check, self.tip)
        self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)

    def test_the_freshness_check_refuses_a_commit_that_main_has_moved_past(self) -> None:
        self._advance_main()
        completed = self._guard(self.freshness_check, self.tip)
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("main moved to", completed.stdout + completed.stderr)

    def test_the_freshness_check_reads_the_remote_and_not_the_local_branch(self) -> None:
        # The local branch is at the tip, and the remote is not: the check has
        # to see the remote, because main is the remote branch.
        self._advance_main()
        self._git("reset", "-q", "--hard", self.tip)
        completed = self._guard(self.freshness_check, self.tip)
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("main moved to", completed.stdout + completed.stderr)


class CiWorkflowTest(unittest.TestCase):
    """The CI workflow: the verdict, and the one caller of the release."""

    maxDiff = None

    def setUp(self) -> None:
        self.workflow = _load(CI_WORKFLOW)
        self.jobs = self.workflow.get("jobs") or {}

    def test_the_aggregate_job_is_the_ci_gate_check(self) -> None:
        gate = self.jobs.get(GATE_JOB) or {}
        # The identifier and the name of the check are both part of the
        # contract: the branch protection of dev and main requires them.
        self.assertEqual(gate.get("name"), GATE_CHECK)
        # The gate runs even when a job it needs failed — otherwise it would
        # be skipped and would say nothing.
        self.assertEqual(gate.get("if"), "$" + "{{ always() }}")

    def test_the_gate_aggregates_with_the_maintained_action(self) -> None:
        gate = self.jobs.get(GATE_JOB) or {}
        action = next(
            (step for step in _steps(gate) if "alls-green" in str(step.get("uses", ""))),
            None,
        )
        self.assertIsNotNone(action, "the gate aggregates the jobs on its own again")
        # The action is pinned to a COMMIT, not to a tag: a tag is a name
        # that can be moved, a commit cannot.
        reference = str(action.get("uses"))
        self.assertTrue(reference.startswith("re-actors/alls-green@"))
        sha = reference.split("@", 1)[1]
        self.assertRegex(sha, r"^[0-9a-f]{40}$")
        # The jobs are handed over as the needs context, and the action
        # judges them by the policy of the step above.
        self.assertEqual(action.get("with", {}).get("jobs"), "$" + "{{ toJSON(needs) }}")
        self.assertIn("allowed-skips", action.get("with", {}))

    def test_the_advisory_publication_is_not_part_of_the_verdict(self) -> None:
        gate = self.jobs.get(GATE_JOB) or {}
        # The Allure report is published for the readers of the run, not for
        # the gate: a report that could not be published must not fail the
        # build, and a build must not wait for it.
        self.assertNotIn("publish-allure", gate.get("needs") or [])

    def test_the_gate_knows_every_decision_job(self) -> None:
        gate = self.jobs.get(GATE_JOB) or {}
        needs = gate.get("needs") or []
        for job in ("static", "tests", "concurrency", "android", "changes", "quick", "detekt"):
            self.assertIn(job, needs)

    def test_the_release_waits_for_the_gate(self) -> None:
        job = self.jobs.get(RELEASE_JOB) or {}
        # The production release is a job of the CI workflow, and the CI gate
        # is what it waits for.
        self.assertEqual(job.get("needs"), [GATE_JOB])
        # The gate does not wait for the release: that would be a cycle.
        self.assertNotIn(RELEASE_JOB, (self.jobs.get(GATE_JOB) or {}).get("needs") or [])

    def test_the_release_runs_only_for_a_push_to_main(self) -> None:
        job = self.jobs.get(RELEASE_JOB) or {}
        condition = str(job.get("if"))
        self.assertIn("success()", condition)
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("github.ref == 'refs/heads/main'", condition)

    def test_the_release_calls_the_workflow_of_this_commit(self) -> None:
        job = self.jobs.get(RELEASE_JOB) or {}
        # The local path means the workflow of the caller's commit, never
        # the current main: a release must be computed from the code that
        # was verified.
        self.assertEqual(job.get("uses"), "./.github/workflows/semantic-release.yml")
        self.assertIs(job.get("with", {}).get("publish"), True)
        # The App key is handed over explicitly, not with secrets: inherit.
        self.assertIn("RELEASE_APP_PRIVATE_KEY", str(job.get("secrets")))
        self.assertNotIn("inherit", str(job.get("secrets")))

    def test_the_caller_hands_over_the_app_id_as_well(self) -> None:
        # The App id may live in a repository secret instead of a variable,
        # and a reusable workflow cannot read the caller's secrets on its
        # own: the caller has to hand the id over explicitly, the same way
        # it hands over the key.
        job = self.jobs.get(RELEASE_JOB) or {}
        self.assertIn("RELEASE_APP_ID", str(job.get("secrets")))
        self.assertNotIn("inherit", str(job.get("secrets")))

    def test_a_change_of_the_integration_runs_the_release_policy_tests(self) -> None:
        # The filter that selects the Node-backed policy tests has to name
        # the integration itself: a change of the CI workflow is a change of
        # the release policy.
        workflow = _load(CI_WORKFLOW)
        changes = workflow["jobs"]["changes"]
        filter_step = next(
            step for step in _steps(changes)
            if str(step.get("with", {}).get("filters", "")).find("release_policy") >= 0
        )
        filters = yaml.safe_load(filter_step["with"]["filters"])
        self.assertIn(".github/workflows/ci.yml", filters["release_policy"])


class CiGatePolicyTest(unittest.TestCase):
    """The rule of what the gate may accept, run for real.

    The gate decides with two things: the policy of the event — which jobs
    the event allows the gate to accept as skipped — and the aggregation
    action. The policy is the part this repository owns, so it is run here:
    the step is executed with the shape of an event, and the answer it
    writes is the answer the gate gets.
    """

    maxDiff = None

    def setUp(self) -> None:
        workflow = _load(CI_WORKFLOW)
        gate = workflow["jobs"][GATE_JOB]
        self.script = _step_named(gate, POLICY_STEP)["run"]

    def _policy(
        self,
        event: str,
        *,
        base: str = "",
        ref: str = "",
        build: str = "false",
    ) -> subprocess.CompletedProcess:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        output = pathlib.Path(tmp.name) / "output"
        output.write_text("", encoding="utf-8")
        environment = dict(os.environ)
        environment["GITHUB_OUTPUT"] = str(output)
        environment["EVENT"] = event
        environment["BASE"] = base
        environment["REF"] = ref
        environment["BUILD"] = build
        environment.pop("GITHUB_SHA", None)
        completed = subprocess.run(
            ["bash", "-e", "-c", self.script],
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )
        self.output = output.read_text(encoding="utf-8")
        return completed

    def _skips(self, event: str, *, base: str = "", ref: str = "", build: str = "false") -> list[str]:
        completed = self._policy(event, base=base, ref=ref, build=build)
        self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)
        match = re.search(r"^allowed_skips=(.*)$", self.output, re.MULTILINE)
        self.assertIsNotNone(match, self.output)
        return [item for item in match.group(1).split(",") if item]

    def test_the_post_merge_gate_on_main_requires_the_release_lanes(self) -> None:
        # The release-critical gate for the exact final SHA: none of the four
        # lanes may be skipped.
        skips = self._skips("push", ref="refs/heads/main")
        for job in ("static", "tests", "concurrency", "android", "changes"):
            self.assertNotIn(job, skips)

    def test_the_integration_push_requires_the_same_lanes(self) -> None:
        skips = self._skips("push", ref="refs/heads/dev")
        for job in ("static", "tests", "concurrency", "android", "changes"):
            self.assertNotIn(job, skips)

    def test_the_integration_pull_request_may_leave_the_slow_lanes_out(self) -> None:
        skips = self._skips("pull_request", base="dev")
        # The fast lane is the one an integration pull request proves.
        self.assertNotIn("quick", skips)
        for job in ("static", "tests", "concurrency", "android", "detekt"):
            self.assertIn(job, skips)

    def test_a_pull_request_that_changes_the_build_may_not_leave_the_toolchain_out(
        self,
    ) -> None:
        # The lane that compiles the build runs only where the build changed,
        # and where it runs the gate waits for it.
        skips = self._skips("pull_request", base="dev", build="true")
        self.assertNotIn("toolchain", skips)

    def test_the_release_pull_request_may_only_leave_the_fast_lane_out(self) -> None:
        skips = self._skips("pull_request", base="main")
        # The toolchain lane runs only on a pull request to `dev`, so it is a
        # skip this event allows.
        self.assertEqual(skips, ["quick", "toolchain"])
        for job in ("static", "tests", "concurrency", "android", "detekt", "changes"):
            self.assertNotIn(job, skips)

    def test_the_nightly_run_may_only_leave_the_fast_lane_out(self) -> None:
        # The title lane is skipped too: a schedule and a manual dispatch
        # have no pull request, and therefore no title to lint.
        self.assertEqual(self._skips("schedule"), ["quick", "toolchain", "pr-title"])
        self.assertEqual(
            self._skips("workflow_dispatch"), ["quick", "toolchain", "pr-title"]
        )

    def test_the_decision_job_is_never_allowed_to_be_skipped(self) -> None:
        # changes decides which lanes are applicable. A gate that could not
        # read it could not say whether the other jobs should have run.
        for event, kwargs in (
            ("push", {"ref": "refs/heads/main"}),
            ("push", {"ref": "refs/heads/dev"}),
            ("pull_request", {"base": "dev"}),
            ("pull_request", {"base": "main"}),
            ("schedule", {}),
            ("workflow_dispatch", {}),
        ):
            with self.subTest(event=event, **kwargs):
                self.assertNotIn("changes", self._skips(event, **kwargs))

    def test_an_event_the_gate_does_not_know_fails_the_gate(self) -> None:
        completed = self._policy("pull_request", base="nowhere")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("unexpected pull_request base", completed.stdout + completed.stderr)

    def test_an_unknown_event_fails_the_gate(self) -> None:
        completed = self._policy("whatever")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("unsupported event", completed.stdout + completed.stderr)

    def test_an_unknown_push_ref_fails_the_gate(self) -> None:
        completed = self._policy("push", ref="refs/heads/somewhere")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("unexpected push ref", completed.stdout + completed.stderr)


#: A fake gh that answers the Checks API of one commit. The payload is the
#: list of check runs the test prepared; filter=latest is applied the way the
#: API applies it — the most recent attempt of each check name — so the test
#: controls what the API answers without imitating the decision the workflow
#: makes.
FAKE_GH = '''#!/usr/bin/env python3
import json
import os
import pathlib
import sys

directory = pathlib.Path(os.environ["FAKE_GH_DIR"])
with (directory / "requests").open("a", encoding="utf-8") as requests:
    requests.write(" ".join(sys.argv[1:]) + chr(10))
if (directory / "fail").exists():
    sys.exit(1)
payload = json.loads((directory / "payload.json").read_text(encoding="utf-8"))
latest = {}
for run in payload.get("check_runs", []):
    name = run.get("name")
    known = latest.get(name)
    if known is None or run.get("id", 0) > known.get("id", 0):
        latest[name] = run
sys.stdout.write(json.dumps({"total_count": len(latest), "check_runs": list(latest.values())}))
'''


def _check_run(
    identifier: int,
    *,
    name: str = "CI gate",
    status: str = "completed",
    conclusion: str | None = "success",
    head_sha: str | None = None,
    slug: str = "github-actions",
) -> dict:
    """One check run, as the Checks API reports it."""
    return {
        "id": identifier,
        "name": name,
        "status": status,
        "conclusion": conclusion,
        "head_sha": head_sha,
        "app": {"slug": slug},
    }


class PublisherVerdictTest(unittest.TestCase):
    """The publisher's own proof that the CI gate of the commit was green.

    The publisher does not take the release pipeline's word for it: it reads
    the check runs of the tagged commit and decides for itself. The step is
    run here, with a gh that answers with the check runs the test prepared,
    because the decision is the thing that must not be wrong.
    """

    maxDiff = None

    SHA = "1f0c3a9e5d2b4a6c8e0f2a4b6c8e0f2a4b6c8e0"

    def setUp(self) -> None:
        workflow = _load(RELEASE_WORKFLOW)
        meta = workflow["jobs"]["meta"]
        self.script = _step_named(meta, VERDICT_STEP)["run"]

        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.directory = self.root / "gh"
        self.directory.mkdir()
        binary = self.root / "bin"
        binary.mkdir()
        gh = binary / "gh"
        gh.write_text(FAKE_GH, encoding="utf-8")
        gh.chmod(0o755)

    def _publish(self, runs: list[dict], *, fail: bool = False) -> subprocess.CompletedProcess:
        # A check run belongs to a commit: the check of another commit is not
        # the check of this one, and the publisher must not accept it.
        prepared = [
            dict(run, head_sha=self.SHA if run.get("head_sha") is None else run["head_sha"])
            for run in runs
        ]
        (self.directory / "payload.json").write_text(
            json.dumps({"check_runs": prepared}), encoding="utf-8"
        )
        if fail:
            (self.directory / "fail").write_text("yes", encoding="utf-8")
        environment = dict(os.environ)
        environment["PATH"] = f"{self.root / 'bin'}:{environment['PATH']}"
        environment["GH_TOKEN"] = "token"
        environment["GITHUB_REPOSITORY"] = "gazon1/sing"
        environment["GITHUB_SHA"] = self.SHA
        environment["FAKE_GH_DIR"] = str(self.directory)
        environment.pop("GITHUB_OUTPUT", None)
        return subprocess.run(
            ["bash", "-e", "-c", self.script],
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def _requests(self) -> str:
        return (self.directory / "requests").read_text(encoding="utf-8")

    def test_a_green_ci_gate_of_this_commit_lets_the_publication_continue(self) -> None:
        result = self._publish([_check_run(1)])
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("is green", result.stdout)

    def test_the_verdict_is_read_for_the_exact_commit_and_the_latest_attempt(self) -> None:
        self._publish([_check_run(1)])
        request = self._requests()
        # The endpoint names the commit, so the verdict can only be the
        # verdict of that commit.
        self.assertIn("commits/" + self.SHA + "/check-runs", request)
        # The latest attempt is the one that counts: a rerun replaces the
        # verdict of the check instead of adding a second verdict to choose
        # from.
        self.assertIn("filter=latest", request)

    def test_an_old_success_does_not_pass_a_newer_failure(self) -> None:
        # The old query asked for a successful run and limited the list
        # afterwards, so the success of an earlier run could satisfy a query
        # that the newer failure had already invalidated.
        result = self._publish([
            _check_run(1, conclusion="success"),
            _check_run(2, conclusion="failure"),
        ])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_a_missing_ci_gate_stops_the_publication(self) -> None:
        result = self._publish([_check_run(1, name="Static gates")])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_an_unfinished_check_stops_the_publication(self) -> None:
        result = self._publish([_check_run(1, status="in_progress", conclusion=None)])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_a_check_that_ended_badly_stops_the_publication(self) -> None:
        for conclusion in ("failure", "cancelled", "timed_out", "action_required"):
            with self.subTest(conclusion=conclusion):
                result = self._publish([_check_run(1, conclusion=conclusion)])
                self.assertNotEqual(0, result.returncode)
                self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_an_api_that_cannot_answer_stops_the_publication(self) -> None:
        result = self._publish([_check_run(1)], fail=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("did not answer", result.stdout + result.stderr)

    def test_a_green_check_of_another_commit_is_not_accepted(self) -> None:
        result = self._publish([_check_run(1, head_sha="0" * 40)])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_a_check_of_another_source_is_not_accepted(self) -> None:
        result = self._publish([_check_run(1, slug="some-app")])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)

    def test_two_checks_with_the_same_name_stop_the_publication(self) -> None:
        result = self._publish([
            _check_run(1, slug="github-actions"),
            _check_run(2, slug="some-app"),
        ])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nothing is published", result.stdout + result.stderr)


class PublisherWorkflowTest(unittest.TestCase):
    """The publisher asks for the permission it needs, and no more."""

    maxDiff = None

    def setUp(self) -> None:
        self.workflow = _load(RELEASE_WORKFLOW)
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_the_publisher_reads_check_runs_and_nothing_else(self) -> None:
        permissions = self.workflow["jobs"]["meta"].get("permissions") or {}
        self.assertEqual(permissions, {"checks": "read", "contents": "read"})
        # The old query needed the permission to list workflow runs. It is
        # gone, and so is the permission.
        self.assertNotIn("gh run list", self.text)
        self.assertNotIn("actions: read", str(permissions))

    def test_the_publisher_never_creates_the_draft(self) -> None:
        # The draft belongs to semantic-release: the publisher attaches its
        # artifacts to THAT draft and publishes it. It never creates a
        # release of its own for the tag, and it never deletes one.
        creates = 'gh release create "' + '$' + '{GITHUB_REF_NAME}'
        deletes = 'gh release delete "' + '$' + '{GITHUB_REF_NAME}'
        self.assertFalse(creates in self.text, "the publisher creates a release of its own")
        self.assertFalse(deletes in self.text, "the publisher deletes the draft")
        # What it does do is publish the draft semantic-release created.
        publishes = 'gh release edit "$GITHUB_REF_NAME" --draft=false'
        self.assertTrue(publishes in self.text, "the publisher does not publish the draft")


class PublisherTagTriggerTest(unittest.TestCase):
    """The tag that starts the publisher — the contract of the trigger.

    GitHub Actions matches the `tags:` of a push trigger with FILTER
    PATTERNS, not with regular expressions. The pattern that used to be here
    was written as if it were a regular expression
    (`v[0-9]+.[0-9]+.[0-9]+*`), and a pattern that reads like a regular
    expression is a pattern whose meaning cannot be checked by reading it:
    GitHub gives `+` a meaning of its own, and nobody has to guess which
    one it is.

    The pattern is therefore a wide glob, and the shape of the version is
    decided by the one script that owns it: `scripts/release/release-versions.sh`
    refuses anything that is not a strict SemVer 2.0.0 version, and it does
    so in the `meta` job — the job every build and every publication needs.
    A tag that is not a version stops the run before a build starts.
    """

    maxDiff = None

    def setUp(self) -> None:
        self.workflow = _load(RELEASE_WORKFLOW)
        self.triggers = _triggers(self.workflow)
        self.patterns = list((self.triggers.get("push") or {}).get("tags") or [])

    def test_a_pushed_tag_starts_the_publisher(self) -> None:
        self.assertIn("push", self.triggers)
        self.assertTrue(self.patterns, "the publisher has no tag trigger")

    def test_the_pattern_covers_every_tag_semantic_release_creates(self) -> None:
        # The tags of the pipeline are the tags of the release configuration:
        # there is no second place where a version is spelled.
        config = json.loads((ROOT / ".releaserc.json").read_text(encoding="utf-8"))
        self.assertEqual(config["tagFormat"], "v${version}")
        for version in ("1.2.3", "1.2.3-rc.1", "10.0.0", "0.2.3-rc.7"):
            tag = "v" + version
            for pattern in self.patterns:
                self.assertTrue(
                    _matches_filter(pattern, tag),
                    f"the tag trigger {pattern!r} does not cover {tag!r}",
                )

    def test_the_pattern_is_a_glob_and_not_a_regular_expression(self) -> None:
        for pattern in self.patterns:
            self.assertIsNotNone(
                FILTER_PATTERN.match(pattern),
                f"the tag trigger {pattern!r} is not a glob of the allowed shape",
            )

    def test_the_pattern_that_used_to_be_here_is_refused(self) -> None:
        # The regression this test exists for: the old pattern spelled a
        # regular expression, and the rule that refuses it is the rule the
        # trigger obeys.
        old = "v[0-9]+.[0-9]+.[0-9]+*"
        self.assertIsNone(FILTER_PATTERN.match(old))
        for pattern in self.patterns:
            self.assertNotEqual(pattern, old)

    def _version_step(self) -> dict:
        meta = self.workflow["jobs"]["meta"]
        for step in _steps(meta):
            if "release-versions.sh" in str(step.get("run", "")):
                return step
        raise AssertionError("the meta job does not ask the version script")

    def test_a_tag_that_is_not_a_version_stops_the_run_before_a_build(self) -> None:
        step = self._version_step()
        script = str(step.get("run", ""))
        self.assertIn("scripts/release/release-versions.sh", script)

        # The script is the strict check, and it is run for real here.
        with tempfile.TemporaryDirectory() as directory:
            output = pathlib.Path(directory) / "output"

            def run(tag: str) -> subprocess.CompletedProcess:
                output.write_text("", encoding="utf-8")
                environment = dict(os.environ)
                environment["GITHUB_OUTPUT"] = str(output)
                return subprocess.run(
                    ["bash", "scripts/release/release-versions.sh", tag, "HEAD"],
                    cwd=ROOT,
                    capture_output=True,
                    text=True,
                    env=environment,
                    check=False,
                )

            for tag in ("v1.2.3", "v1.2.3-rc.1"):
                completed = run(tag)
                self.assertEqual(
                    0, completed.returncode, completed.stdout + completed.stderr
                )
            for tag in ("v1.2", "v1.2.3-", "v1.2.3+build", "vfoo", "v1.2.3.4"):
                completed = run(tag)
                self.assertNotEqual(
                    0,
                    completed.returncode,
                    f"the tag {tag} was accepted as a release version",
                )

    def test_every_build_and_publication_needs_the_version(self) -> None:
        jobs = self.workflow["jobs"]
        for name in ("android", "desktop"):
            needs = jobs[name].get("needs") or []
            self.assertIn("meta", needs, f"{name} does not need the version")
        publish_needs = jobs["publish"].get("needs") or []
        self.assertIn("meta", publish_needs)


class DraftWaitTest(unittest.TestCase):
    """The wait for the semantic-release draft, run for real.

    The wait is a script, and this repository runs it: it is executed here
    against a real git repository with a real tag, and against a `gh` that
    answers with the responses this test dictates. Nothing is fetched from
    the network and nothing sleeps — the deadline and the interval are
    arguments of the script, so the test says exactly what it means.

    What is proved here is the contract of the wait: it continues only for a
    DRAFT of THIS tag at THIS commit, and it refuses — rather than passes —
    when the draft does not come, when the API cannot answer, when the
    release is already published, when the release belongs to another tag and
    when the tag points at another commit.
    """

    maxDiff = None

    SCRIPT = ROOT / "scripts" / "release" / "wait-for-release-draft.sh"

    #: The stub answers with what STUB_MODE says, and counts its answers in
    #: STUB_COUNTER — the number of attempts is part of the contract.
    STUB = """#!/usr/bin/env bash
count=0
if [ -f "$STUB_COUNTER" ]; then count=$(cat "$STUB_COUNTER"); fi
count=$((count + 1))
printf '%s' "$count" > "$STUB_COUNTER"
case "$STUB_MODE" in
  present)
    printf '%s %s\\n' true "$STUB_TAG"
    ;;
  published)
    printf '%s %s\\n' false "$STUB_TAG"
    ;;
  other-tag)
    printf '%s %s\\n' true v9.9.9
    ;;
  error)
    echo "gh: API rate limit exceeded" >&2
    exit 1
    ;;
  missing)
    if [ "$count" -le "$STUB_MISSING_TIMES" ]; then
      echo "gh: Not Found (HTTP 404)" >&2
      exit 1
    fi
    printf '%s %s\\n' true "$STUB_TAG"
    ;;
  *)
    echo "the stub does not know the mode $STUB_MODE" >&2
    exit 1
    ;;
esac
"""

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory(prefix="draft-wait-")
        self.addCleanup(tmp.cleanup)
        self.root = pathlib.Path(tmp.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self._git("init", "-q", "-b", "main")
        self._git("config", "user.email", "draft@example.invalid")
        self._git("config", "user.name", "Draft")
        (self.repo / "file.txt").write_text("one\n", encoding="utf-8")
        self._git("add", "-A")
        self._git("commit", "-q", "-m", "chore: the first commit")
        # The tag of the release points at this commit...
        self.released = self._head()
        self._git("tag", "v1.2.3")
        # ...and this commit is not it.
        (self.repo / "file.txt").write_text("two\n", encoding="utf-8")
        self._git("commit", "-q", "-am", "fix: the second commit")
        self.other = self._head()

        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.stub = self.bin / "gh"
        self.stub.write_text(self.STUB, encoding="utf-8")
        self.stub.chmod(0o755)
        self.counter = self.root / "counter"

    def _git(self, *args: str) -> None:
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def _head(self) -> str:
        completed = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=self.repo, check=True, capture_output=True, text=True
        )
        return completed.stdout.strip()

    def _wait(
        self,
        *args: str,
        mode: str = "present",
        missing_times: int = 0,
        env: dict | None = None,
    ) -> subprocess.CompletedProcess:
        environment = dict(os.environ)
        environment["PATH"] = f"{self.bin}:{environment.get('PATH', '')}"
        environment["GH_REPO"] = "gazon1/sing"
        environment["GH_TOKEN"] = "ghs_stub"
        environment["STUB_MODE"] = mode
        environment["STUB_TAG"] = "v1.2.3"
        environment["STUB_COUNTER"] = str(self.counter)
        environment["STUB_MISSING_TIMES"] = str(missing_times)
        if env:
            environment.update(env)
        return subprocess.run(
            [str(self.SCRIPT), *args],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def test_the_draft_that_is_there_lets_the_publication_continue(self) -> None:
        completed = self._wait("v1.2.3", self.released)
        self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)
        self.assertIn("is ready", completed.stdout)

    def test_a_draft_that_appears_later_is_waited_for(self) -> None:
        # The tag push is what starts the workflow, so the workflow can arrive
        # before semantic-release has created the draft. The wait is the
        # answer to that — and it waits as long as it is told to.
        completed = self._wait("v1.2.3", self.released, "60", "0", mode="missing", missing_times=3)
        self.assertEqual(0, completed.returncode, completed.stdout + completed.stderr)
        self.assertIn("waiting for the semantic-release draft", completed.stdout)
        # Three refusals, and the fourth answer is the draft.
        self.assertEqual(4, int(self.counter.read_text(encoding="utf-8")))

    def test_a_draft_that_does_not_appear_stops_the_publication(self) -> None:
        completed = self._wait("v1.2.3", self.released, "0", "0", mode="missing", missing_times=1000)
        self.assertNotEqual(0, completed.returncode, "the publication continued without a draft")
        self.assertIn("no semantic-release draft appeared", completed.stdout + completed.stderr)

    def test_an_api_that_cannot_answer_stops_the_publication(self) -> None:
        # An API that could not answer is not an API that said "no draft": it
        # is a question that was not answered, and the publication refuses.
        completed = self._wait("v1.2.3", self.released, "60", "0", mode="error")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("could not answer", completed.stdout + completed.stderr)

    def test_a_published_release_stops_the_publication(self) -> None:
        completed = self._wait("v1.2.3", self.released, "60", "0", mode="published")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("published, not a draft", completed.stdout + completed.stderr)

    def test_a_release_of_another_tag_stops_the_publication(self) -> None:
        completed = self._wait("v1.2.3", self.released, "60", "0", mode="other-tag")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("carries the tag", completed.stdout + completed.stderr)

    def test_a_tag_that_points_at_another_commit_stops_the_publication(self) -> None:
        completed = self._wait("v1.2.3", self.other, "60", "0")
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("points at", completed.stdout + completed.stderr)

    def test_a_release_of_an_unknown_repository_stops_the_wait(self) -> None:
        completed = self._wait("v1.2.3", self.released, env={"GH_REPO": ""})
        self.assertNotEqual(0, completed.returncode)
        self.assertIn("GH_REPO", completed.stdout + completed.stderr)

    def test_the_check_answers_whether_the_draft_is_there(self) -> None:
        # The read-only job asks the same question once: the draft is there
        # (exit 0), it is not there (exit 3), and anything else is a refusal
        # (exit 1). It never waits, because a draft is invisible to a
        # read-only credential.
        there = self._wait("--check", "v1.2.3")
        self.assertEqual(0, there.returncode, there.stdout + there.stderr)
        absent = self._wait("--check", "v1.2.3", mode="missing", missing_times=1000)
        self.assertEqual(3, absent.returncode, absent.stdout + absent.stderr)
        published = self._wait("--check", "v1.2.3", mode="published")
        self.assertEqual(1, published.returncode, published.stdout + published.stderr)
        broken = self._wait("--check", "v1.2.3", mode="error")
        self.assertEqual(1, broken.returncode, broken.stdout + broken.stderr)

    def test_the_wait_never_creates_or_deletes_a_release(self) -> None:
        # The draft belongs to semantic-release: the wait reads it and waits
        # for it. It never creates a release of its own and never deletes one.
        text = self.SCRIPT.read_text(encoding="utf-8")
        self.assertNotIn("gh release create", text)
        self.assertNotIn("gh release delete", text)


class PublisherDraftWaitTest(unittest.TestCase):
    """The wait for the draft: one script, asked by the two jobs.

    The publisher holds `contents: write` and can see a draft; the read-only
    job cannot. The question — what is the release of this tag — therefore
    has ONE implementation, and the two jobs ask it in the two ways their
    credentials allow.
    """

    maxDiff = None

    def setUp(self) -> None:
        self.workflow = _load(RELEASE_WORKFLOW)
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        self.script = ROOT / "scripts" / "release" / "wait-for-release-draft.sh"

    def test_the_publisher_waits_for_the_draft_with_the_script(self) -> None:
        publish = self.workflow["jobs"]["publish"]
        step = _step_named(publish, "Attach the artifacts to the semantic-release draft")
        self.assertIn(str(self.script.name), step["run"])
        # The wait is the script's business: the step does not keep a loop of
        # its own, and it does not sleep on its own.
        self.assertNotIn("sleep ", step["run"])
        self.assertNotIn("deadline=", step["run"])
        # And the script is the one that checks the commit of the tag.
        self.assertIn('"$GITHUB_SHA"', step["run"])

    def test_the_read_only_job_asks_the_same_script(self) -> None:
        meta = self.workflow["jobs"]["meta"]
        step = _step_named(meta, "Tag must be the release main points at")
        self.assertIn(str(self.script.name), step["run"])
        self.assertIn("--check", step["run"])
        # A read-only job cannot see a draft, so it must not wait for one and
        # must not read the answer of the API as a verdict.
        self.assertNotIn("|| true", step["run"])
        self.assertNotIn("sleep ", step["run"])

    def test_the_draft_is_asked_of_one_implementation(self) -> None:
        # One script, two callers: a second copy of the rule would be a second
        # opinion about the same release.
        self.assertEqual(2, self.text.count("scripts/release/wait-for-release-draft.sh"))

    def test_the_publisher_still_never_creates_or_deletes_a_release(self) -> None:
        creates = 'gh release create "' + '$' + '{GITHUB_REF_NAME}'
        deletes = 'gh release delete "' + '$' + '{GITHUB_REF_NAME}'
        self.assertNotIn(creates, self.text)
        self.assertNotIn(deletes, self.text)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
