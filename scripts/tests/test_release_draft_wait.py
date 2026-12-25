"""The wait for the semantic-release draft.

`scripts/release/wait-for-release-draft.sh` is the one place that decides
whether the release of a tag exists, is a DRAFT, belongs to THIS tag and
points at the commit CI verified. Everything the publisher does afterwards
depends on that answer, so the answer is proved here by running the script
against a fake `gh` and a real git repository — not by reading the script.

The fake `gh` is a shell script on the PATH. It answers with the state the
test puts in front of it and records every call it received, so the test can
also prove that a successful wait CREATED and MODIFIED nothing.

No network is touched: the fake answers everything locally, and the deadline
and the interval are passed to the script as arguments, so no test waits for
wall-clock time to pass.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, git, git_output, sandbox_env  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "release" / "wait-for-release-draft.sh"

#: The exit code that means "there is no such release" — an answer, not a
#: failure of the script.
EXIT_ABSENT = 3


FAKE_GH = r'''#!/usr/bin/env bash
# The fake GitHub client. It answers one question — what is the LIST of the
# releases of the repository — and it records every call so a test can prove
# that the script under test did not create, delete or edit anything.
#
# The list is what the script asks for: GitHub answers the endpoint of a
# single tag with the PUBLISHED releases only, so a draft is not there — the
# list is the one place where a draft is visible. The answer of the fake is
# therefore a list of lines, one per release: "<is it a draft> <its tag>".
set -uo pipefail
printf '%s\n' "$*" >> "$FAKE_GH_LOG"
mode=$(cat "$FAKE_GH_STATE")
# The tag the caller asked about. The query does not name it — the tag is a
# value, and the script picks the entry that carries it.
requested=${FAKE_GH_TAG:-v0.0.0}
case "$mode" in
  appear-after)
    count=$(cat "$FAKE_GH_COUNTER" 2>/dev/null || echo 0)
    count=$((count + 1))
    printf '%s' "$count" > "$FAKE_GH_COUNTER"
    if [ "$count" -lt "${FAKE_GH_AFTER:-2}" ]; then
      # The list without the release of the tag: it is not there yet.
      printf 'false v0.2.2\n'
      exit 0
    fi
    printf 'false v0.2.2\ntrue %s\n' "$requested"
    exit 0
    ;;
  draft)     printf 'false v0.2.2\ntrue %s\n' "$requested"; exit 0 ;;
  published) printf 'false v0.2.2\nfalse %s\n' "$requested"; exit 0 ;;
  other-tag) printf 'true %s\n' "${FAKE_GH_OTHER_TAG:-v9.9.9}"; exit 0 ;;
  not-found) printf 'false v0.2.2\n'; exit 0 ;;
  forbidden) echo "gh: Forbidden (HTTP 403)" >&2; exit 1 ;;
  server-error) echo "gh: Server Error (HTTP 500)" >&2; exit 1 ;;
  *) echo "gh: unknown fake state: $mode" >&2; exit 2 ;;
esac
'''


class DraftWaitCase(unittest.TestCase):
    """A fixture: a git repository with a tag, and a fake GitHub client."""

    def setUp(self) -> None:
        self._temp = tempfile.TemporaryDirectory()
        self.addCleanup(self._temp.cleanup)
        self.base = pathlib.Path(self._temp.name)

        self.repo = self.base / "repo"
        self.repo.mkdir()
        self.env = sandbox_env(self.repo)
        git("init", "--quiet", cwd=self.repo, env=self.env)
        (self.repo / "file.txt").write_text("release\n", encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "--quiet", "-m", "chore: fixture", cwd=self.repo, env=self.env)
        self.sha = git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)
        self.tag = "v1.2.3"
        git("tag", self.tag, cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)

        self.bin = self.base / "bin"
        self.bin.mkdir()
        self.fake_gh = self.bin / "gh"
        self.fake_gh.write_text(FAKE_GH, encoding="utf-8")
        self.fake_gh.chmod(0o755)

        self.state = self.base / "state"
        self.log = self.base / "gh.log"
        self.counter = self.base / "counter"
        self.state.write_text("draft", encoding="utf-8")

    def run_script(self, *args: str, repo: pathlib.Path | None = None, extra_env: dict | None = None):
        environment = dict(os.environ)
        environment.pop("GITHUB_SHA", None)
        environment["PATH"] = f"{self.bin}{os.pathsep}{environment['PATH']}"
        environment["GH_REPO"] = "gazon1/sing"
        environment["FAKE_GH_STATE"] = str(self.state)
        environment["FAKE_GH_LOG"] = str(self.log)
        environment["FAKE_GH_COUNTER"] = str(self.counter)
        # The tag the caller asks about is the one the fake answers about:
        # the query of the script does not name it — the tag is a value, and
        # the script picks the entry that carries it out of the list.
        environment["FAKE_GH_TAG"] = next((a for a in args if a != "--check"), self.tag)
        if extra_env:
            environment.update(extra_env)
        return subprocess.run(
            ["bash", str(SCRIPT), *args],
            cwd=str(repo or self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def calls(self) -> list[str]:
        if not self.log.exists():
            return []
        return [line for line in self.log.read_text(encoding="utf-8").splitlines() if line]


class DraftWaitTest(DraftWaitCase):
    """The draft exists and is right: the wait succeeds."""

    def test_a_draft_that_already_exists_is_accepted(self):
        result = self.run_script(self.tag, self.sha)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ready", result.stdout)

    def test_a_draft_that_appears_after_several_attempts_is_accepted(self):
        self.state.write_text("appear-after", encoding="utf-8")
        result = self.run_script(self.tag, self.sha, "60", "0", extra_env={"FAKE_GH_AFTER": "3"})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(self.calls()), 3, self.calls())

    def test_a_successful_wait_creates_and_changes_nothing(self):
        result = self.run_script(self.tag, self.sha)
        self.assertEqual(result.returncode, 0, result.stderr)
        for call in self.calls():
            self.assertTrue(call.startswith("api "), f"the wait called something else: {call}")
            for forbidden in ("release create", "release edit", "release delete", "release upload"):
                self.assertNotIn(forbidden, call)

    def test_the_draft_is_looked_for_in_the_list_of_the_releases(self):
        # The endpoint of a single tag answers for the PUBLISHED releases only:
        # a draft is not there, even for a credential with push access. The
        # list of the releases is the one place where a draft is visible, so
        # the list is what the script asks for.
        result = self.run_script(self.tag, self.sha)
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls()
        self.assertTrue(calls, "the wait asked nothing")
        for call in calls:
            self.assertIn("repos/gazon1/sing/releases?", call)
            self.assertNotIn("/releases/tags/", call)


class DraftWaitRefusalTest(DraftWaitCase):
    """The draft is missing, wrong, or the API cannot answer: the wait refuses."""

    def test_a_draft_that_does_not_appear_before_the_deadline_is_a_refusal(self):
        self.state.write_text("not-found", encoding="utf-8")
        result = self.run_script(self.tag, self.sha, "0", "0")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("no semantic-release draft appeared", result.stderr)

    def test_a_missing_release_is_an_answer_and_not_a_failure_in_check_mode(self):
        self.state.write_text("not-found", encoding="utf-8")
        result = self.run_script("--check", self.tag)
        self.assertEqual(result.returncode, EXIT_ABSENT, result.stderr)

    def test_an_api_that_forbids_the_read_is_a_refusal_and_not_an_absence(self):
        self.state.write_text("forbidden", encoding="utf-8")
        result = self.run_script(self.tag, self.sha, "60", "0")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("could not answer", result.stderr)
        # The refusal is immediate: the API answered, it did not say "not yet".
        self.assertEqual(len(self.calls()), 1, self.calls())

    def test_an_api_that_fails_is_a_refusal_and_not_an_absence(self):
        self.state.write_text("server-error", encoding="utf-8")
        result = self.run_script(self.tag, self.sha, "60", "0")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("could not answer", result.stderr)
        self.assertEqual(len(self.calls()), 1, self.calls())

    def test_a_published_release_is_a_refusal(self):
        self.state.write_text("published", encoding="utf-8")
        result = self.run_script(self.tag, self.sha)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("published, not a draft", result.stderr)

    def test_a_release_of_another_tag_is_a_refusal(self):
        # The list holds a release of another tag and no release of this one:
        # there is no release of this tag, and that is an answer, not a
        # failure — the publisher keeps waiting for its own draft.
        self.state.write_text("other-tag", encoding="utf-8")
        result = self.run_script("--check", self.tag)
        self.assertEqual(result.returncode, EXIT_ABSENT, result.stderr)

    def test_a_tag_that_is_not_in_the_checkout_is_a_refusal(self):
        result = self.run_script("v9.9.9", self.sha)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("not in the checkout", result.stderr)

    def test_a_tag_that_points_at_another_commit_is_a_refusal(self):
        (self.repo / "file.txt").write_text("second\n", encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "--quiet", "-m", "chore: second", cwd=self.repo, env=self.env)
        second = git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)
        result = self.run_script(self.tag, second)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("points at", result.stderr)


class DraftWaitContractTest(DraftWaitCase):
    """The arguments and the environment the script needs."""

    def test_the_repository_is_named_by_the_caller(self):
        environment = dict(os.environ)
        environment.pop("GITHUB_SHA", None)
        environment["PATH"] = f"{self.bin}{os.pathsep}{environment['PATH']}"
        environment.pop("GH_REPO", None)
        result = subprocess.run(
            ["bash", str(SCRIPT), self.tag, self.sha],
            cwd=str(self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )
        self.assertEqual(result.returncode, 2, result.stdout)
        self.assertIn("GH_REPO is not set", result.stderr)

    def test_a_deadline_that_is_not_a_number_is_a_refusal(self):
        result = self.run_script(self.tag, self.sha, "soon")
        self.assertEqual(result.returncode, 2, result.stdout)
        self.assertIn("deadline is not a number", result.stderr)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
