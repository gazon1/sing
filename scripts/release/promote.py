#!/usr/bin/env python3
"""promote.py — the operator path that promotes `dev` to `main`.

Why this exists
---------------
The repository has two long-lived branches: `dev` is the integration branch
and the default branch, `main` is the production/release branch. The move
between them is a reviewed pull request with head `dev` and base `main`, and
that pull request is merged with a **merge commit** — never with a squash and
never with a rebase.

The reason is ancestry. A squash merge puts one new commit on `main` and
leaves the branch's own commits outside it; a rebase merge rewrites them. A
merge commit keeps the `dev` tip as a parent, so:

- the next promotion carries only what was added to `dev` after this one,
  instead of re-presenting everything that was promoted before;
- the release notes of the next release mention the new work once, not twice;
- `dev` is never reset, rebased, force-pushed, recreated or deleted.

The merge method is a property of the *promotion*, not of the repository:
ordinary feature pull requests into `dev` keep the repository's own policy,
and this script never touches them.

What this script is
-------------------
The operator's path, and the single source of truth for the promotion
contract:

- `promote`       — preflight the state, then create or show the `dev` -> `main`
                    pull request. It never merges anything.
- `merge`         — verify the pull request (open, head `dev`, base `main`,
                    every check green) and merge it with a merge commit and
                    the subject/body below. It never deletes a branch, never
                    squashes and never rebases.
- `dry-run`       — dispatch the semantic-release dry run. It publishes nothing.
- `build-dry-run` — dispatch the publisher's dry run for a version. It
                    publishes nothing.
- `status`        — read-only: the recent runs, the latest release and tag.
- `watch`         — follow one workflow run to the end.

There is deliberately **no** command that publishes, tags or creates a release
by hand: the version belongs to semantic-release, the tag belongs to the
publisher, and a person who can allocate a version by hand can also publish
one that nobody planned.

The merge subject is `chore: merge dev into main`, and it is a chore on
purpose. It is read by the pinned `@semantic-release/commit-analyzer`: a chore
releases nothing and adds no entry to the release notes, so a promotion never
shows up in the notes of the release it produced. The subject is fixed here
rather than taken from the pull request title, because the title of a
promotion is a label for a human and the subject of the merge is an input of
the release policy.

Usage:
    python3 scripts/release/promote.py promote
    python3 scripts/release/promote.py merge <pr-number> [--yes]
    python3 scripts/release/promote.py dry-run
    python3 scripts/release/promote.py build-dry-run <version>
    python3 scripts/release/promote.py status
    python3 scripts/release/promote.py watch <run-id>

Exit codes:
    0 = the action was taken (or the state was shown)
    1 = a refusal: the state is not what the action needs
    2 = a usage error

Tests:
    scripts/tests/test_release_promote.py — the calls to `gh` and `git` are
    injected, so the suite asks GitHub nothing and merges nothing.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass
from typing import Callable, Sequence

#: The repository the promotion belongs to. The name is written down here so
#: that a promotion never happens in a fork by accident.
REPO = "gazon1/sing"

#: The branch that is promoted, and the branch it is promoted into.
HEAD_BRANCH = "dev"
BASE_BRANCH = "main"

#: The conclusions a check run may have and still count as green.
#:
#: `SKIPPED` is a job that did not apply to this event — the policy of the
#: event says so, and the job says it out loud. `NEUTRAL` is a job that ran
#: and had nothing to say. Neither is a failure, and neither is a pass that
#: can be missed: a job that was skipped because the event made it
#: inapplicable is the lane saying "this does not concern me". Everything
#: else — a failure, a cancellation, a timeout, a job that is still running —
#: is a red run.
GREEN_CONCLUSIONS = frozenset({"SUCCESS", "SKIPPED", "NEUTRAL"})

#: The verdict of the E2E lane, and the prefix of the jobs that are inside it.
#:
#: The verdict is the job that measures the lane (the debt floor and the
#: cause registry); the shards are the jobs that run the flows. A shard is
#: red whenever a flow failed, and a flow that failed inside the accepted
#: debt floor is not a broken build — so the shards are read through their
#: verdict, and only when that verdict is required and green.
E2E_VERDICT_CONTEXT = "maestro-results"
E2E_JOB_PREFIX = "e2e ("

#: The subject of the promotion merge commit.
#:
#: It is the one place the subject is written down, and it is a chore on
#: purpose: the pinned commit-analyzer reads it as "this commit releases
#: nothing", and the release notes generator leaves it out. A promotion
#: therefore adds no entry to the notes of the release it produced, and the
#: notes of the *next* release mention the promoted work exactly once.
MERGE_SUBJECT = "chore: merge dev into main"

#: The body of the promotion merge commit. It says what the merge is, so that
#: a reader of `git log` on `main` does not have to guess which pull request
#: the commit belongs to.
MERGE_BODY = (
    "Promotes dev into main.\n"
    "\n"
    "The dev tip is a parent of this commit, so the next promotion carries only\n"
    "what was added to dev after this one. The subject is a chore on purpose:\n"
    "the promotion releases nothing and adds no entry to the release notes.\n"
)

#: The title of the promotion pull request. It is a Conventional Commit so that
#: the `Conventional Commit title` job of CI is satisfied by the pull request
#: the recipe creates. It is not a release input: the release reads the
#: commits of `dev`, and the merge subject above is fixed.
PR_TITLE = "chore(release): promote dev to main"

#: The body of the promotion pull request.
PR_BODY = (
    "Promotes the current `dev` into `main`.\n"
    "\n"
    "The pull request is merged with a **merge commit** "
    "(`gh pr merge --merge`), so\n"
    "the `dev` tip becomes an ancestor of `main` and the next promotion carries only\n"
    "what was added to `dev` after this one.\n"
    "\n"
    "Merge it with:\n"
    "\n"
    "```\n"
    "just release-promote-merge <this pull request number>\n"
    "```\n"
)

#: A released version, as the publisher's dry run names it: `1.2.3` or
#: `1.2.3-rc.1`. The dry run builds an unsigned artifact for it; it publishes
#: nothing.
VERSION_PATTERN = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$")

#: How often the tool looks for the run it has just dispatched, and how long
#: it waits between the looks. GitHub lists a workflow run a moment after the
#: dispatch that started it, so a single look is too early to be an answer.
RUN_LOOKUP_ATTEMPTS = 6
RUN_LOOKUP_INTERVAL_SECONDS = 5


class Refusal(Exception):
    """The state is not what the action needs, and the action did not happen."""


class UsageError(Exception):
    """The arguments do not describe an action."""


@dataclass(frozen=True)
class Result:
    """What a command said."""

    returncode: int
    stdout: str
    stderr: str


#: A command runner. The tests inject their own, so the suite never asks
#: GitHub anything and never touches the repository.
Runner = Callable[[Sequence[str]], Result]


def _subprocess_runner(argv: Sequence[str]) -> Result:
    """Run a command for real."""
    completed = subprocess.run(
        list(argv),
        capture_output=True,
        text=True,
        check=False,
    )
    return Result(completed.returncode, completed.stdout, completed.stderr)


def _require_tool(name: str) -> None:
    """Refuse when the tool the action needs is not installed."""
    if shutil.which(name) is None:
        raise Refusal(f"{name} is not installed — the action cannot be taken")


class Promoter:
    """The promotion, as a set of steps that each refuse before they act."""

    def __init__(
        self,
        run: Runner | None = None,
        repo: str = REPO,
        out=None,
        sleep=time.sleep,
    ) -> None:
        self._run = run or _subprocess_runner
        self._repo = repo
        self._out = out if out is not None else sys.stdout
        self._sleep = sleep

    # -- the plumbing ------------------------------------------------------

    def _say(self, message: str) -> None:
        print(message, file=self._out)

    def _gh(self, *args: str) -> Result:
        return self._run(["gh", *args])

    def _git(self, *args: str) -> Result:
        return self._run(["git", *args])

    def _gh_json(self, *args: str) -> object:
        """Run a `gh` command that answers with JSON, and read the answer."""
        result = self._gh(*args)
        if result.returncode != 0:
            raise Refusal(
                f"gh {' '.join(args)} failed: {result.stderr.strip() or result.stdout.strip()}"
            )
        try:
            return json.loads(result.stdout or "null")
        except json.JSONDecodeError as error:
            raise Refusal(f"gh {' '.join(args)} did not answer with JSON: {error}") from error

    def _require_authenticated(self) -> None:
        """Refuse when GitHub does not know who is asking.

        A promotion is an action on the repository. An unauthenticated `gh`
        answers every question with an error, and an error that is read as an
        answer is how a recipe merges the wrong pull request.
        """
        _require_tool("gh")
        result = self._gh("auth", "status")
        if result.returncode != 0:
            raise Refusal(
                "gh is not authenticated — run `gh auth login` before a promotion\n"
                f"{result.stderr.strip()}"
            )

    def _required_contexts(self, branch: str) -> list[str]:
        """The status contexts the branch itself demands.

        The list is read from the branch protection of the branch, not written
        down here: the protection is the authority, and a list written down
        in a script is a second opinion that can drift from it (see #3879).
        """
        result = self._gh("api", f"repos/{self._repo}/branches/{branch}/protection")
        if result.returncode != 0:
            raise Refusal(
                f"the branch protection of {branch} could not be read: "
                f"{result.stderr.strip() or result.stdout.strip()}"
            )
        try:
            protection = json.loads(result.stdout or "null")
        except json.JSONDecodeError as error:
            raise Refusal(f"the branch protection of {branch} is not JSON: {error}") from error
        checks = (protection or {}).get("required_status_checks") or {}
        contexts = [str(context) for context in (checks.get("contexts") or [])]
        if not contexts:
            raise Refusal(
                f"{branch} demands no status context — the promotion cannot prove "
                "that the merge is reviewed"
            )
        return contexts

    # -- promote ------------------------------------------------------------

    def promote(self) -> int:
        """Preflight the state, then create or show the promotion pull request."""
        self._require_authenticated()
        _require_tool("git")
        self._preflight()

        open_prs = self._open_pull_requests()
        promotions = [pr for pr in open_prs if pr.get("headRefName") == HEAD_BRANCH]
        others = [pr for pr in open_prs if pr not in promotions]

        if promotions:
            pull_request = promotions[0]
            number = pull_request.get("number")
            url = pull_request.get("url", "")
            self._say(f"the promotion pull request is already open: #{number} {url}".rstrip())
            self._say(f"merge it with: just release-promote-merge {number}")
            return 0

        if others:
            unexpected = others[0]
            raise Refusal(
                f"an unexpected pull request into {BASE_BRANCH} is open: "
                f"#{unexpected.get('number')} (head {unexpected.get('headRefName')}) — "
                "the promotion is not created while it is open"
            )

        self._say(
            f"creating the promotion pull request: {HEAD_BRANCH} -> {BASE_BRANCH} "
            f"with the title {PR_TITLE!r}"
        )
        result = self._gh(
            "pr",
            "create",
            "--base",
            BASE_BRANCH,
            "--head",
            HEAD_BRANCH,
            "--title",
            PR_TITLE,
            "--body",
            PR_BODY,
        )
        if result.returncode != 0:
            raise Refusal(
                "the promotion pull request was not created: "
                f"{result.stderr.strip() or result.stdout.strip()}"
            )
        url = result.stdout.strip().splitlines()[-1] if result.stdout.strip() else ""
        self._say(f"the promotion pull request is open: {url}")
        self._say("merge it with: just release-promote-merge <number>")
        return 0

    def _preflight(self) -> None:
        """Refuse when the local state does not describe one unambiguous promotion."""
        status = self._git("status", "--porcelain")
        if status.returncode != 0:
            raise Refusal(f"git status failed: {status.stderr.strip()}")
        if status.stdout.strip():
            raise Refusal(
                "the working tree has uncommitted changes — the promotion is refused "
                "while the checkout is ambiguous (commit, stash or discard them first)"
            )

        fetch = self._git("fetch", "--prune", "origin")
        if fetch.returncode != 0:
            raise Refusal(f"git fetch failed: {fetch.stderr.strip()}")

        for branch in (HEAD_BRANCH, BASE_BRANCH):
            exists = self._git("rev-parse", "--verify", f"origin/{branch}")
            if exists.returncode != 0:
                raise Refusal(f"origin/{branch} does not exist — there is nothing to promote")

        ancestor = self._git(
            "merge-base", "--is-ancestor", f"origin/{BASE_BRANCH}", f"origin/{HEAD_BRANCH}"
        )
        if ancestor.returncode != 0:
            raise Refusal(
                f"origin/{BASE_BRANCH} is not an ancestor of origin/{HEAD_BRANCH} — "
                f"{BASE_BRANCH} carries commits that {HEAD_BRANCH} does not, and the "
                "promotion would drop them"
            )

    def _open_pull_requests(self) -> list[dict]:
        payload = self._gh_json(
            "pr",
            "list",
            "--base",
            BASE_BRANCH,
            "--state",
            "open",
            "--json",
            "number,headRefName,baseRefName,title,url,isCrossRepository",
            "--limit",
            "50",
        )
        if not isinstance(payload, list):
            raise Refusal("the open pull requests could not be listed")
        return [pr for pr in payload if isinstance(pr, dict)]

    # -- merge --------------------------------------------------------------

    def merge(self, number: int, assume_yes: bool = False) -> int:
        """Merge the promotion pull request — with a merge commit, and nothing else."""
        self._require_authenticated()
        pull_request = self._pull_request(number)
        self._require_promotion_shape(pull_request)
        self._require_green_checks(pull_request)
        self._confirm(number, assume_yes)

        self._say(
            f"merging #{number} with a merge commit: "
            f"gh pr merge {number} --merge --subject {MERGE_SUBJECT!r}"
        )
        result = self._gh(
            "pr",
            "merge",
            str(number),
            "--merge",
            "--subject",
            MERGE_SUBJECT,
            "--body",
            MERGE_BODY,
        )
        if result.returncode != 0:
            raise Refusal(
                f"the promotion was not merged: {result.stderr.strip() or result.stdout.strip()}"
            )
        self._say(f"#{number} is merged — the push to {BASE_BRANCH} runs the release gate")
        self._say("watch it with: just release-watch <run id> (or: just release-status)")
        return 0

    def _pull_request(self, number: int) -> dict:
        payload = self._gh_json(
            "pr",
            "view",
            str(number),
            "--json",
            "number,state,title,url,headRefName,baseRefName,isCrossRepository,mergeable,"
            "statusCheckRollup",
        )
        if not isinstance(payload, dict):
            raise Refusal(f"#{number} could not be read")
        return payload

    def _require_promotion_shape(self, pull_request: dict) -> None:
        """Refuse anything that is not the promotion pull request.

        Four properties, each of them a reason to refuse: the pull request is
        open, its head is exactly `dev`, its base is exactly `main`, and it
        comes from this repository (a fork can have a branch called `dev`).
        """
        number = pull_request.get("number")
        if pull_request.get("state") != "OPEN":
            raise Refusal(f"#{number} is {pull_request.get('state')}, not open")
        head = pull_request.get("headRefName")
        if head != HEAD_BRANCH:
            raise Refusal(f"#{number} has the head {head!r}, not {HEAD_BRANCH!r}")
        base = pull_request.get("baseRefName")
        if base != BASE_BRANCH:
            raise Refusal(f"#{number} has the base {base!r}, not {BASE_BRANCH!r}")
        if pull_request.get("isCrossRepository"):
            raise Refusal(f"#{number} comes from another repository — it is not the promotion")
        mergeable = pull_request.get("mergeable")
        if mergeable == "CONFLICTING":
            raise Refusal(f"#{number} has conflicts — the promotion cannot be merged")

    def _require_green_checks(self, pull_request: dict) -> None:
        """Refuse unless every check of this pull request is green.

        Two rules, and both of them have to hold.

        The first is the branch's own list: every context the branch protection
        demands has to be reported and successful. The contexts are read from
        the branch protection, and the verdicts from the pull request's own
        check runs. A context that is missing is not a green context: an
        unanswered check is an open door, not a pass.

        The second is the whole run: every check run of the head commit has to
        be green as well. The branch protection names the VERDICT of each lane
        (ADR `2026-12-17-the-ci-gate-is-the-only-verdict.md`), and a lane's
        verdict is the job that judges it — the jobs inside the lane are its
        internals, and GitHub has no way to make an internal job blocking. A
        lane that is not in the branch's list has no verdict, so its jobs are
        the verdict: they all have to be green.

        The one lane whose internals are tolerated is the E2E lane. A Maestro
        shard is red whenever a flow failed, and the lane's verdict
        (`maestro-results`) is the one that says whether that failure is
        inside the accepted debt floor (`config/docs/maestro-failure-floor.txt`)
        or is a regression. So the shards are read through their verdict, and
        the verdict has to be green — and required — for the exemption to
        apply. Without that verdict a red shard blocks the promotion, because
        a lane nobody judges is a lane nobody may trust.
        """
        required = self._required_contexts(BASE_BRANCH)
        rollup = pull_request.get("statusCheckRollup") or []
        verdicts: dict[str, list[str]] = {}
        for entry in rollup:
            if not isinstance(entry, dict):
                continue
            name = entry.get("name") or entry.get("context")
            if not name:
                continue
            if entry.get("__typename") == "StatusContext":
                verdicts.setdefault(str(name), []).append(str(entry.get("state") or ""))
            else:
                verdicts.setdefault(str(name), []).append(
                    str(entry.get("conclusion") or entry.get("status") or "")
                )

        missing = [context for context in required if context not in verdicts]
        not_green = [
            context
            for context in required
            if context in verdicts
            and not any(state.upper() == "SUCCESS" for state in verdicts[context])
        ]
        if missing or not_green:
            details = []
            if missing:
                details.append(f"not reported: {', '.join(missing)}")
            if not_green:
                details.append(f"not successful: {', '.join(not_green)}")
            raise Refusal(
                f"the required checks of #{pull_request.get('number')} are not all "
                f"green ({'; '.join(details)}) — the promotion is not merged"
            )

        # The E2E lane is read through its verdict, and only through it when
        # that verdict is required and green.
        e2e_verdict = E2E_VERDICT_CONTEXT
        e2e_read_through_verdict = e2e_verdict in required and not any(
            state.upper() != "SUCCESS" for state in verdicts.get(e2e_verdict, [])
        )

        blocking: list[str] = []
        for name, states in sorted(verdicts.items()):
            if name in required:
                continue
            if e2e_read_through_verdict and name.startswith(E2E_JOB_PREFIX):
                continue
            for state in states:
                verdict = state.upper()
                if verdict not in GREEN_CONCLUSIONS:
                    blocking.append(f"{name}: {verdict or 'NO VERDICT'}")
        if blocking:
            raise Refusal(
                f"the checks of #{pull_request.get('number')} are not all green "
                f"({'; '.join(blocking)}) — the promotion is not merged"
            )

    def _confirm(self, number: int, assume_yes: bool) -> None:
        """Ask before the irreversible step, unless the answer was given up front."""
        if assume_yes:
            self._say("--yes was given: the merge is not confirmed interactively")
            return
        if not sys.stdin.isatty():
            raise Refusal(
                f"the merge of #{number} is irreversible and no confirmation was given — "
                "run it from a terminal, or pass --yes"
            )
        print(
            f"merge #{number} into {BASE_BRANCH} with a merge commit? "
            "type the number to confirm: ",
            end="",
        )
        answer = sys.stdin.readline().strip()
        if answer != str(number):
            raise Refusal("the confirmation did not match the pull request — nothing was merged")

    # -- the dry runs, the status and the watch -----------------------------

    def dry_run(self) -> int:
        """Run the release policy without publishing it."""
        self._say("dispatching the semantic-release dry run (it creates no tag and no release)")
        return self._dispatch("semantic-release.yml", "--ref", BASE_BRANCH)

    def build_dry_run(self, version: str) -> int:
        """Build the packages for a version without publishing them."""
        if not VERSION_PATTERN.match(version):
            raise UsageError(
                f"{version!r} is not a version — the dry run takes 1.2.3 or 1.2.3-rc.1"
            )
        self._say(
            f"dispatching the publisher dry run for {version} "
            "(unsigned artifacts, no release, no tag)"
        )
        return self._dispatch(
            "release.yml", "--ref", BASE_BRANCH, "-f", f"version={version}"
        )

    def _dispatch(self, workflow: str, *arguments: str) -> int:
        """Dispatch a workflow and show the run **this** dispatch started.

        The run of the dispatch is not the newest run of the workflow: GitHub
        lists a run a moment after the dispatch that started it, so the newest
        run at that moment is the *previous* one. Reporting it would send the
        operator to watch a run that has nothing to do with the dry run — the
        wrong run id is worse than no run id, because it looks like an answer.

        So the runs that existed before the dispatch are remembered, and the
        run that is reported is the one that was not there before.
        """
        self._require_authenticated()
        known = self._run_ids(workflow, limit=50)
        result = self._gh("workflow", "run", workflow, *arguments)
        if result.returncode != 0:
            raise Refusal(
                f"the workflow was not dispatched: {result.stderr.strip() or result.stdout.strip()}"
            )
        self._show_run(workflow, known)
        return 0

    def _run_ids(self, workflow: str, limit: int) -> set[str]:
        """The ids of the runs of a workflow, as the API lists them."""
        payload = self._gh_json(
            "run",
            "list",
            "--workflow",
            workflow,
            "--event",
            "workflow_dispatch",
            "--limit",
            str(limit),
            "--json",
            "databaseId,url,status,conclusion,createdAt",
        )
        runs = payload if isinstance(payload, list) else []
        return {str(run.get("databaseId")) for run in runs if isinstance(run, dict)}

    def _show_run(self, workflow: str, known: set[str]) -> None:
        """Show the run the dispatch started — and only that one."""
        for attempt in range(RUN_LOOKUP_ATTEMPTS):
            payload = self._gh_json(
                "run",
                "list",
                "--workflow",
                workflow,
                "--event",
                "workflow_dispatch",
                "--limit",
                "10",
                "--json",
                "databaseId,url,status,conclusion,createdAt",
            )
            runs = [run for run in payload if isinstance(run, dict)] if isinstance(payload, list) else []
            fresh = [run for run in runs if str(run.get("databaseId")) not in known]
            if fresh:
                run = fresh[0]
                self._say(
                    f"run {run.get('databaseId')}: {run.get('url')} "
                    f"({run.get('status')}/{run.get('conclusion')})"
                )
                self._say(f"follow it with: just release-watch {run.get('databaseId')}")
                return
            if attempt + 1 < RUN_LOOKUP_ATTEMPTS:
                self._sleep(RUN_LOOKUP_INTERVAL_SECONDS)
        self._say(
            "the run is not listed yet — GitHub lists it a moment after the dispatch; "
            "look for it with: just release-status"
        )

    def status(self) -> int:
        """Show the state of the release pipeline. It reads; it never writes."""
        self._require_authenticated()
        runs = self._gh_json(
            "run",
            "list",
            "--branch",
            BASE_BRANCH,
            "--limit",
            "15",
            "--json",
            "databaseId,workflowName,status,conclusion,event,createdAt,url",
        )
        self._say(f"the recent runs on {BASE_BRANCH}:")
        for run in runs if isinstance(runs, list) else []:
            self._say(
                f"  {run.get('workflowName')}: {run.get('status')}/{run.get('conclusion')} "
                f"({run.get('event')}) — {run.get('url')}"
            )

        releases = self._gh_json(
            "release",
            "list",
            "--limit",
            "5",
            "--json",
            # `gh release list` knows no `url` field: asking for one fails the
            # whole command with an unknown-field error, and the status of a
            # release is then never read at all. The tag is the identity of a
            # release, so the tag is what the line prints.
            "tagName,isDraft,isPrerelease,publishedAt",
        )
        self._say("the latest releases:")
        for release in releases if isinstance(releases, list) else []:
            state = "draft" if release.get("isDraft") else "published"
            if release.get("isPrerelease"):
                state += ", prerelease"
            self._say(f"  {release.get('tagName')} ({state})")

        # `gh api --jq` prints a stream of values, not JSON, so the reader of
        # JSON never gets one. The names are read from the answer itself.
        tags = self._gh_json("api", f"repos/{self._repo}/tags")
        names = (
            [tag.get("name") for tag in tags if isinstance(tag, dict)] if isinstance(tags, list) else []
        )
        if names:
            self._say(f"the latest tags: {', '.join(str(name) for name in names[:5])}")
        return 0

    def watch(self, run_id: str) -> int:
        """Follow one run to the end."""
        self._require_authenticated()
        result = self._gh("run", "watch", run_id)
        if result.returncode != 0:
            raise Refusal(
                f"the run {run_id} could not be watched: "
                f"{result.stderr.strip() or result.stdout.strip()}"
            )
        return 0


def _parse_number(value: str, what: str) -> int:
    """Read a number, and refuse anything that is not one."""
    if not re.fullmatch(r"[0-9]+", value or ""):
        raise UsageError(f"{what} is {value!r}, not a number")
    return int(value)


def main(argv: Sequence[str] | None = None) -> int:
    """The command line."""
    parser = argparse.ArgumentParser(
        prog="promote.py",
        description="Promote dev to main, and watch what the promotion starts.",
    )
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("promote", help="create or show the dev -> main pull request")
    merge = commands.add_parser("merge", help="merge the promotion pull request")
    merge.add_argument("number", help="the number of the promotion pull request")
    merge.add_argument(
        "--yes",
        action="store_true",
        help="do not ask for the confirmation (for an unattended run)",
    )
    commands.add_parser("dry-run", help="dispatch the semantic-release dry run")
    build = commands.add_parser("build-dry-run", help="dispatch the publisher dry run")
    build.add_argument("version", help="the version the dry run builds, e.g. 1.2.3")
    commands.add_parser("status", help="show the state of the release pipeline")
    watch = commands.add_parser("watch", help="follow one workflow run")
    watch.add_argument("run_id", help="the number of the workflow run")

    arguments = parser.parse_args(list(argv) if argv is not None else None)
    promoter = Promoter()
    try:
        if arguments.command == "promote":
            return promoter.promote()
        if arguments.command == "merge":
            return promoter.merge(
                _parse_number(arguments.number, "the pull request number"), arguments.yes
            )
        if arguments.command == "dry-run":
            return promoter.dry_run()
        if arguments.command == "build-dry-run":
            return promoter.build_dry_run(arguments.version)
        if arguments.command == "status":
            return promoter.status()
        if arguments.command == "watch":
            return promoter.watch(arguments.run_id)
    except UsageError as error:
        print(f"promote.py: {error}", file=sys.stderr)
        return 2
    except Refusal as error:
        print(f"promote.py: {error}", file=sys.stderr)
        return 1
    parser.error("the command is not known")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
