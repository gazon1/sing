"""Tests for `scripts/gradle-stop-all.py` — the walk over the worktree homes.

Every worktree has its own GRADLE_USER_HOME and therefore its own daemon
registry, so "stop all the daemons" is a walk over the worktrees rather than a
command. Three things about that walk are worth pinning down:

  - the walk finds the registries of EVERY worktree, and only those: the
    shared `~/.gradle` belongs to whoever is running a build right now;
  - a version whose distribution is not on disk is skipped WITH A WARNING —
    the daemon it belongs to cannot be stopped, and pretending otherwise would
    be a lie the caller acts on;
  - the question ("Stop these daemons?") is the difference between stopping
    somebody's build and stopping nothing: an answer that is not a yes stops
    nothing, and the run says so.

The walk is driven with an injected worktree list, an injected stop command and
an injected process tree, so no daemon of this machine is ever touched.
"""

import contextlib
import importlib.util
import io
import pathlib
import shutil
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / "scripts" / "gradle-stop-all.py"

_spec = importlib.util.spec_from_file_location("gradle_stop_all", SCRIPT)
gradle_stop_all = importlib.util.module_from_spec(_spec)
gradle_stop_all.__name__ = "gradle_stop_all"
gradle_stop_all.__file__ = str(SCRIPT)
sys.modules["gradle_stop_all"] = gradle_stop_all  # must precede exec_module
_spec.loader.exec_module(gradle_stop_all)


def make_home(base: pathlib.Path, version: str, downloaded: bool = True) -> pathlib.Path:
    """Write a worktree with a private Gradle home.

    @param base: the directory the worktree lives in.
    @param version: the Gradle version whose registry the home holds.
    @param downloaded: whether the distribution is on disk.
    @return: the private Gradle home.
    """
    home = base / ".gradle-user-home"
    (home / "daemon" / version).mkdir(parents=True, exist_ok=True)
    if downloaded:
        binary = (
            home
            / "wrapper"
            / "dists"
            / f"gradle-{version}-bin"
            / "abc123"
            / f"gradle-{version}"
            / "bin"
            / "gradle"
        )
        binary.parent.mkdir(parents=True, exist_ok=True)
        binary.write_text("#!/bin/sh\n", encoding="utf-8")
    return home


def porcelain(*worktrees: pathlib.Path) -> str:
    """The `git worktree list --porcelain` report of some worktrees.

    @param worktrees: the worktrees.
    @return: the report.
    """
    lines = []
    for worktree in worktrees:
        lines.append(f"worktree {worktree}")
        lines.append("HEAD abcdef")
        lines.append("branch refs/heads/main")
        lines.append("")
    return "\n".join(lines)


class StopAllTest(unittest.TestCase):
    """The walk over the worktree homes."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="gradle-stop-all-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.root = self.tmp / "checkout"
        self.root.mkdir(parents=True, exist_ok=True)
        self.stopped: list[tuple[str, dict[str, str]]] = []

    def _stop_runner(self, code: int = 0):
        """A stop command that records what it was asked to do.

        @param code: the exit code the fake client reports.
        @return: the fake client.
        """

        def runner(binary: str, env: dict[str, str]) -> int:
            self.stopped.append((binary, env))
            return code

        return runner

    def _run(
        self, argv: list[str], git_output: str, stop_code: int = 0, stdin: str = ""
    ) -> tuple[int, str, str]:
        """Run the script with everything injected.

        @param argv: the command line arguments.
        @param git_output: the worktree report.
        @param stop_code: the exit code the fake client reports.
        @param stdin: what the person answering the question types.
        @return: the exit code, the stdout and the stderr.
        """
        out = io.StringIO()
        err = io.StringIO()
        original_stdin = sys.stdin
        sys.stdin = io.StringIO(stdin)
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = gradle_stop_all.main(
                    argv,
                    git_runner=lambda root: git_output,
                    runner=self._stop_runner(stop_code),
                    proc_root=self.tmp / "proc",
                    sleep=lambda seconds: None,
                    root=self.root,
                )
        finally:
            sys.stdin = original_stdin
        return code, out.getvalue(), err.getvalue()

    def test_it_finds_the_registries_of_every_worktree(self):
        """The daemons of a worktree nobody is working in are the largest
        consumer of the machine's memory."""
        first = self.tmp / "first"
        second = self.tmp / "second"
        make_home(first, "9.9.1")
        make_home(second, "9.8.2")
        code, out, _ = self._run(["--dry-run"], porcelain(first, second))
        self.assertEqual(code, 0)
        self.assertIn("2 daemon registr(ies) found", out)
        self.assertIn(f"{first / '.gradle-user-home'} (Gradle 9.9.1)", out)
        self.assertIn(f"{second / '.gradle-user-home'} (Gradle 9.8.2)", out)

    def test_a_version_that_is_not_downloaded_is_skipped_with_a_warning(self):
        """The daemon it belongs to cannot be stopped, and pretending
        otherwise would be a lie the caller acts on."""
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1", downloaded=False)
        code, out, err = self._run(["--dry-run"], porcelain(worktree))
        self.assertEqual(code, 0)
        self.assertIn("is not downloaded", err)
        self.assertIn("no download is attempted", err)
        self.assertNotIn("daemon registr(ies) found", out)

    def test_there_is_nothing_to_stop_when_there_is_no_registry(self):
        code, out, _ = self._run(["--dry-run"], porcelain(self.tmp / "nowhere"))
        self.assertEqual(code, 0)
        self.assertIn("no worktree daemon registry found — nothing to stop", out)

    def test_a_dry_run_stops_nothing(self):
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1")
        code, out, _ = self._run(["--dry-run"], porcelain(worktree))
        self.assertEqual(code, 0)
        self.assertIn("dry run — nothing was stopped", out)
        self.assertEqual(self.stopped, [])

    def test_an_unknown_argument_is_refused(self):
        code, _, err = self._run(["--nonsense"], "")
        self.assertEqual(code, 2)
        self.assertIn("unknown argument '--nonsense'", err)
        self.assertIn("try --dry-run, --force", err)

    def test_the_question_can_be_refused(self):
        """An answer that is not a yes stops nothing, and says so."""
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1")
        code, out, _ = self._run([], porcelain(worktree), stdin="n\n")
        self.assertEqual(code, 0)
        self.assertIn("cancelled", out)
        self.assertEqual(self.stopped, [])

    def test_the_question_can_be_answered_with_yes(self):
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1")
        code, out, _ = self._run([], porcelain(worktree), stdin="y\n")
        self.assertEqual(code, 0)
        self.assertIn("stopped:", out)
        self.assertEqual(len(self.stopped), 1)

    def test_the_force_flag_stops_without_a_question(self):
        worktree = self.tmp / "first"
        home = make_home(worktree, "9.9.1")
        code, out, _ = self._run(["--force"], porcelain(worktree))
        self.assertEqual(code, 0)
        self.assertIn("stopped:", out)
        self.assertEqual(len(self.stopped), 1)
        binary, env = self.stopped[0]
        self.assertIn("gradle-9.9.1", binary)
        self.assertEqual(env["GRADLE_USER_HOME"], str(home))

    def test_a_registry_that_cannot_be_stopped_is_reported(self):
        """The exit code says that something did not work."""
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1")
        code, _, err = self._run(["--force"], porcelain(worktree), stop_code=1)
        self.assertEqual(code, 1)
        self.assertIn("FAILED:", err)

    def test_the_memory_before_and_after_is_reported(self):
        worktree = self.tmp / "first"
        make_home(worktree, "9.9.1")
        code, out, _ = self._run(["--force"], porcelain(worktree))
        self.assertEqual(code, 0)
        self.assertIn("JVM RSS", out)

    def test_the_help_names_the_flags(self):
        code, out, _ = self._run(["--help"], "")
        self.assertEqual(code, 0)
        self.assertIn("--dry-run", out)
        self.assertIn("--force", out)


if __name__ == "__main__":
    unittest.main()
