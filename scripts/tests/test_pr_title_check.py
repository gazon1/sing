"""Tests for the pull request title check.

A squash merge takes its commit subject from the pull request title, so the
title is the text the release policy later reads. A malformed title does not
fail at the merge — it fails silently in the release notes, as a commit that
never bumps a version.

The check is the `pr-title` job of `.github/workflows/ci.yml`, and the file IS
the program: nothing calls it, GitHub Actions runs it. So this module does
two things.

It pins the properties of the job — the event it runs on, the permissions it
asks for (read-only, so a pull request from a fork can run it), the fact that
it reads no secret, the fact that it lints the title and nothing else — and,
above all, the properties that make it MERGE-BLOCKING: the job is one of the
jobs the aggregate verdict waits for, and the policy of the gate never lists
it among the skips a pull request is allowed. A check that is not a job the
gate waits for blocks nothing, whatever its result is.

And it runs the linter itself, on the examples the acceptance criteria name:
`feat`, `fix`, `perf`, a documentation commit, a chore, a breaking change —
all of them must pass — and a title that is not a Conventional Commit must
fail with a message that says what is wrong. The linter is the one
`package-lock.json` names, so the test cannot pass against a different
grammar than the release uses.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/ci.yml"
COMMITLINT = ROOT / "node_modules" / ".bin" / "commitlint"

#: The job of the workflow that lints the title.
JOB = "pr-title"

#: The job whose verdict is the verdict of the merge.
GATE_JOB = "ci-gate"

#: The action that aggregates the leaves of the gate.
AGGREGATOR = "re-actors/alls-green"

#: Titles that are Conventional Commits and must pass the check.
VALID = (
    "feat(release): the version belongs to semantic-release",
    "fix(backup): the restore does not lose the draft",
    "perf(sync): the merge does less work",
    "docs(architecture): the seam is written down",
    "chore(deps): bump the toolchain",
    "refactor(core): the helper moves to where it belongs",
    "feat!: the format changed and everybody has to know",
    "feat(api): the shape changed\n\nBREAKING CHANGE: the shape changed",
)

#: Titles that are not, and must fail with a message that says why.
INVALID = (
    "update stuff",
    "feat",
    "Fix: the capital letter is not a type",
    "feat(scope)no colon",
)


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


def _job(name: str = JOB) -> dict:
    jobs = _workflow().get("jobs") or {}
    return jobs.get(name) or {}


def _steps() -> list[dict]:
    return list(_job().get("steps") or [])


def _lint_step() -> dict:
    for step in _steps():
        if "commitlint" in str(step.get("run", "")):
            return step
    raise AssertionError("no step runs commitlint")


def _gate_steps() -> list[dict]:
    return list(_job(GATE_JOB).get("steps") or [])


def _gate_step(step_id: str) -> dict:
    for step in _gate_steps():
        if step.get("id") == step_id:
            return step
    raise AssertionError(f"the gate has no step with the id {step_id!r}")


def _aggregation_step() -> dict:
    for step in _gate_steps():
        if str(step.get("uses") or "").startswith(f"{AGGREGATOR}@"):
            return step
    raise AssertionError(f"the gate does not aggregate with {AGGREGATOR}")


def _policy_run() -> str:
    return str(_gate_step("policy").get("run") or "")


def _run_policy(
    *,
    event: str = "pull_request",
    base: str = "dev",
    ref: str = "refs/pull/1/merge",
    build: str = "false",
) -> tuple[subprocess.CompletedProcess, str]:
    """Run the policy step of the gate and read the skips it allows.

    The policy is a shell script inside the gate, and it is the script that
    decides which jobs the event may leave out. It is executed here with the
    event it reads, because a script that answers the wrong question is a gate
    that accepts a commit it should not.
    """
    environment = {
        key: value
        for key, value in os.environ.items()
        if key not in ("EVENT", "BASE", "REF", "BUILD", "GITHUB_OUTPUT")
    }
    environment["EVENT"] = event
    environment["BASE"] = base
    environment["REF"] = ref
    environment["BUILD"] = build
    with tempfile.TemporaryDirectory() as directory:
        output = pathlib.Path(directory) / "output"
        output.write_text("", encoding="utf-8")
        environment["GITHUB_OUTPUT"] = str(output)
        result = subprocess.run(
            ["bash", "-c", _policy_run()],
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )
        skips = ""
        for line in output.read_text(encoding="utf-8").splitlines():
            if line.startswith("allowed_skips="):
                skips = line.split("=", 1)[1].strip()
    return result, skips


def _triggers() -> dict:
    workflow = _workflow()
    return workflow.get("on", workflow.get(True)) or {}


class PrTitleCheckTest(unittest.TestCase):
    """The properties of the check itself."""

    maxDiff = None

    def test_it_runs_on_every_pull_request_that_can_change_the_title(self) -> None:
        # `edited` is the event that matters: the title can be fixed — or
        # broken — without a push, and the verdict of a commit is what the
        # branch protection reads.
        types = (_triggers().get("pull_request") or {}).get("types") or []
        for event in ("opened", "edited", "synchronize", "reopened"):
            self.assertIn(event, types)

    def test_it_runs_only_for_a_pull_request(self) -> None:
        # There is no title outside a pull request, and the job says so
        # instead of failing on an event that has no title to lint.
        condition = str(_job().get("if") or "")
        self.assertIn("pull_request", condition)

    def test_it_asks_for_no_write_permission(self) -> None:
        # A pull request from a fork can only run a check that writes nothing.
        self.assertEqual(_workflow().get("permissions"), {"contents": "read"})
        # And it asks for nothing it does not read: the title comes out of
        # the event payload, not out of the GitHub API.
        self.assertEqual(_job().get("permissions"), {"contents": "read"})

    def test_the_checkout_keeps_no_credentials(self) -> None:
        # The pull request comes from an untrusted author. The credentials of
        # the checkout are not needed — the title is in the event payload and
        # the linter comes from the lockfile — and a credential that outlives
        # the step is a credential a later step can use.
        checkout = next(
            step for step in _steps()
            if str(step.get("uses", "")).startswith("actions/checkout")
        )
        self.assertIs(checkout.get("with", {}).get("persist-credentials"), False)

    def test_the_install_runs_no_lifecycle_scripts(self) -> None:
        # A postinstall of a dependency is code that runs in a workflow a
        # fork can start. The lockfile is installed without lifecycle scripts.
        install = next(
            step for step in _steps()
            if "npm ci" in str(step.get("run", ""))
        )
        run = str(install.get("run"))
        self.assertIn("--ignore-scripts", run)
        self.assertIn("--no-audit", run)
        self.assertIn("--no-fund", run)

    def test_it_lints_the_title_and_not_the_commits(self) -> None:
        step = _lint_step()
        self.assertIn("github.event.pull_request.title", str(step.get("env")))
        self.assertIn("commitlint", step["run"])
        # The title goes in on stdin: the branch's own commits are
        # deliberately not constrained.
        self.assertIn("PR_TITLE", step["run"])
        # And no range of commits is linted: a feature branch may carry any
        # history it likes, only the squashed subject ships.
        self.assertNotIn("--from", step["run"])
        self.assertNotIn("--to", step["run"])

    def test_it_reads_no_secret(self) -> None:
        # A secret is not available to a pull request from a fork, and the
        # check must not need one. The scope is the job: other jobs of the
        # workflow hold secrets of their own, and they are not this check's.
        job = yaml.safe_dump(_job(), allow_unicode=True)
        self.assertNotIn("secrets.", job)

    def test_it_writes_nothing(self) -> None:
        # The check must not modify the pull request, the commits, the labels
        # or the tags.
        for step in _steps():
            run = str(step.get("run", ""))
            for forbidden in ("gh pr edit", "gh pr merge", "git push", "gh release", "gh pr create"):
                self.assertNotIn(forbidden, run)

    def test_it_may_not_fail_without_a_verdict(self) -> None:
        # `continue-on-error` would turn a failed title into a successful job
        # in the `needs` context of the gate — a green verdict for a title
        # that is not a Conventional Commit.
        self.assertNotIn("continue-on-error", _job())

    def test_the_title_is_linted_in_one_place_only(self) -> None:
        # One owner for the check: a second workflow that lints the title is
        # a second verdict, and the two can disagree about which title is the
        # current one.
        self.assertFalse((ROOT / ".github/workflows/pr-title.yml").exists())
        owners = []
        for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
            if "commitlint" in path.read_text(encoding="utf-8"):
                owners.append(path.name)
        self.assertEqual(["ci.yml"], owners)


class TheTitleIsPartOfTheMergeVerdictTest(unittest.TestCase):
    """The title check blocks the merge.

    The branch protection of `dev` and `main` requires `CI gate` and
    `easement`. A check that is a workflow of its own is neither of them, so
    a green title check next to a red merge says nothing — the merge reads
    the gate, and the gate has to wait for the title.
    """

    maxDiff = None

    def test_the_gate_waits_for_the_title_check(self) -> None:
        needs = list(_job(GATE_JOB).get("needs") or [])
        self.assertIn(JOB, needs)

    def test_the_gate_is_handed_every_job_it_waits_for(self) -> None:
        # The aggregation action judges the jobs it is given. A job the gate
        # waits for and does not hand over is a job nobody judges.
        with_ = (_aggregation_step().get("with") or {})
        self.assertEqual("$" + "{{ toJSON(needs) }}", str(with_.get("jobs") or ""))

    def test_the_aggregation_forbids_no_failure(self) -> None:
        # `allowed-failures` would name the jobs whose failure is accepted —
        # the title check may not be one of them.
        with_ = (_aggregation_step().get("with") or {})
        self.assertNotIn("allowed-failures", with_)

    def test_the_policy_never_forgives_a_skipped_title_check_on_a_pull_request(self) -> None:
        # The policy is the list of jobs the event may leave out. The title
        # check runs for every pull request, so it is never in that list: a
        # skipped title check is a failed title check, not a neutral one.
        for base in ("dev", "main"):
            with self.subTest(base=base):
                result, skips = _run_policy(event="pull_request", base=base)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertNotIn(JOB, set(skips.split(",")) - {""})

    def test_the_policy_forgives_the_title_check_where_there_is_no_pull_request(self) -> None:
        # A push, a schedule and a manual dispatch have no title. The lane is
        # skipped there, and the gate has to be told that this skip is one it
        # accepts — otherwise the gate would be red on every push.
        for event, ref in (
            ("push", "refs/heads/dev"),
            ("push", "refs/heads/main"),
            ("schedule", "refs/heads/main"),
            ("workflow_dispatch", "refs/heads/main"),
        ):
            with self.subTest(event=event, ref=ref):
                result, skips = _run_policy(event=event, base="", ref=ref)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertIn(JOB, set(skips.split(",")) - {""})

    def test_a_pull_request_that_changes_the_build_still_may_not_skip_the_title(self) -> None:
        # The build lane has its own rule about being skippable. The title
        # check has none: it is judged on every pull request.
        result, skips = _run_policy(event="pull_request", base="dev", build="true")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotIn(JOB, set(skips.split(",")) - {""})

    def test_the_gate_runs_even_when_the_title_check_failed(self) -> None:
        # A gate that is skipped when a leaf fails reads as neutral, and a
        # neutral verdict is not a red one: the merge is not blocked.
        condition = str(_job(GATE_JOB).get("if") or "")
        self.assertIn("always()", condition)

    def test_the_gate_reads_the_skips_the_policy_found(self) -> None:
        with_ = (_aggregation_step().get("with") or {})
        self.assertEqual(
            "$" + "{{ steps.policy.outputs.allowed_skips }}",
            str(with_.get("allowed-skips") or ""),
        )


@unittest.skipUnless(COMMITLINT.exists(), "the release toolchain is not installed (npm ci)")
class CommitlintTest(unittest.TestCase):
    """The linter itself, on the examples the convention names."""

    maxDiff = None

    def _lint(self, title: str) -> subprocess.CompletedProcess:
        # The repository's own configuration: `package.json` names the
        # Conventional Commits grammar, so the test cannot pass against a
        # different one than the release uses.
        return subprocess.run(
            [str(COMMITLINT), "--verbose"],
            cwd=ROOT,
            input=f"{title}\n",
            capture_output=True,
            text=True,
        )

    def test_the_valid_titles_pass(self) -> None:
        for title in VALID:
            with self.subTest(title=title):
                completed = self._lint(title)
                self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)

    def test_the_invalid_titles_fail_with_a_message_that_says_why(self) -> None:
        for title in INVALID:
            with self.subTest(title=title):
                completed = self._lint(title)
                self.assertNotEqual(completed.returncode, 0, f"{title!r} was accepted")
                output = completed.stdout + completed.stderr
                # The message names the problem, not just the failure.
                self.assertIn("problems", output)


@unittest.skipUnless(COMMITLINT.exists(), "the release toolchain is not installed (npm ci)")
class CommitlintAfterALockfileInstallTest(unittest.TestCase):
    """The linter works after an install that ran no lifecycle scripts.

    The job installs the lockfile of a pull request that may come from a fork.
    The install must therefore run without lifecycle scripts — and the linter
    must still work afterwards, otherwise the check would either be broken or
    would have to run the scripts it forbids.
    """

    maxDiff = None

    def test_the_linter_works_after_an_install_without_lifecycle_scripts(self) -> None:
        tmp = tempfile.TemporaryDirectory(prefix="pr-title-install-")
        self.addCleanup(tmp.cleanup)
        directory = pathlib.Path(tmp.name)
        for name in ("package.json", "package-lock.json"):
            (directory / name).write_text(
                (ROOT / name).read_text(encoding="utf-8"), encoding="utf-8"
            )
        installed = subprocess.run(
            ["npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund"],
            cwd=directory,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, installed.returncode, installed.stdout + installed.stderr)
        linter = directory / "node_modules" / ".bin" / "commitlint"
        self.assertTrue(linter.exists(), "the linter was not installed")

        # The linter of the repository's own configuration accepts what the
        # convention accepts...
        accepted = subprocess.run(
            [str(linter), "--verbose"],
            cwd=directory,
            input="feat(release): the version belongs to semantic-release" + chr(10),
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, accepted.returncode, accepted.stdout + accepted.stderr)

        # ...and rejects what the convention rejects.
        refused = subprocess.run(
            [str(linter), "--verbose"],
            cwd=directory,
            input="update stuff" + chr(10),
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(0, refused.returncode)
        self.assertIn("problems", refused.stdout + refused.stderr)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
