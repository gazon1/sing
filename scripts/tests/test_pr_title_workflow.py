"""Tests for the pull request title check.

A squash merge takes its commit subject from the pull request title, so the
title is the text the release policy later reads. A malformed title does not
fail at the merge — it fails silently in the release notes, as a commit that
never bumps a version.

The check is `.github/workflows/pr-title.yml`, and the file IS the program:
nothing calls it, GitHub Actions runs it. So this module does two things.

It pins the properties of the file — the events it runs on, the permissions
it asks for (read-only, so a pull request from a fork can run it), the fact
that it reads no secret, and the fact that it lints the title and nothing
else.

And it runs the linter itself, on the examples the acceptance criteria name:
`feat`, `fix`, `perf`, a documentation commit, a chore, a breaking change —
all of them must pass — and a title that is not a Conventional Commit must
fail with a message that says what is wrong. The linter is the one
`package-lock.json` names, so the test cannot pass against a different
grammar than the release uses.
"""

from __future__ import annotations

import pathlib
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/pr-title.yml"
COMMITLINT = ROOT / "node_modules" / ".bin" / "commitlint"

#: The one job of the workflow.
JOB = "conventional-commit"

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


def _job() -> dict:
    jobs = _workflow().get("jobs") or {}
    return jobs.get(JOB) or {}


def _steps() -> list[dict]:
    return _job().get("steps") or []


def _lint_step() -> dict:
    for step in _steps():
        if "commitlint" in str(step.get("run", "")):
            return step
    raise AssertionError("no step runs commitlint")


class PrTitleWorkflowTest(unittest.TestCase):
    """The properties of the check itself."""

    maxDiff = None

    def _triggers(self) -> dict:
        workflow = _workflow()
        return workflow.get("on", workflow.get(True)) or {}

    def test_it_runs_on_every_pull_request_that_can_change_the_title(self) -> None:
        types = self._triggers()["pull_request"]["types"]
        for event in ("opened", "edited", "synchronize", "reopened"):
            self.assertIn(event, types)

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
        # check must not need one.
        self.assertNotIn("secrets.", WORKFLOW.read_text(encoding="utf-8"))

    def test_it_writes_nothing(self) -> None:
        # The check must not modify the pull request, the commits, the labels
        # or the tags.
        for step in _steps():
            run = str(step.get("run", ""))
            for forbidden in ("gh pr edit", "gh pr merge", "git push", "gh release", "gh pr create"):
                self.assertNotIn(forbidden, run)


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

    The workflow installs the lockfile of a pull request that may come from a
    fork. The install must therefore run without lifecycle scripts — and the
    linter must still work afterwards, otherwise the check would either be
    broken or would have to run the scripts it forbids.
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
