#!/usr/bin/env python3
"""Tests for gw-progress.py — the wrapper that watches a long build.

The wrapper does three things a caller depends on, and each of them is a
promise about streams and exit codes:

  - the progress line goes to **stderr**, redrawn in place, so a caller that
    captures stdout does not collect a scrolling line per poll;
  - the build's whole output is replayed on **stdout** at the end, so a caller
    that captures stdout still sees everything the build printed;
  - the exit code is the **build's** exit code, because the wrapper reports the
    build and does not decide whether it passed.

The tests drive the wrapper with a fake build — a Python snippet that prints
Gradle-shaped output and exits with a chosen code. No Gradle, no network, no
daemon.

What the tests hold the wrapper to:

  - the exit code survives;
  - the log lands on stdout, the summary on stderr, and the two do not mix;
  - the summary line is the last `actionable tasks:` line, and a build that
    printed none does not produce one;
  - the progress line names the most recent `> Task ` line;
  - the temporary log is created where TMPDIR points and is removed when the
    build is over.
"""

import importlib.util
import io
import os
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent

_spec = importlib.util.spec_from_file_location('gw_progress', SCRIPTS / 'gw-progress.py')
gw_progress = importlib.util.module_from_spec(_spec)
sys.modules['gw_progress'] = gw_progress
_spec.loader.exec_module(gw_progress)


def fake_build(body: str) -> list[str]:
    """A command that behaves like a Gradle build.

    @param body the Python source of the fake build.
    @return the command as an argument list.
    """
    return [sys.executable, '-c', body]


class ProgressLine(unittest.TestCase):
    """The line the reader watches."""

    def test_the_line_names_the_most_recent_task(self):
        text = '> Task :app:compileKotlin\n> Task :app:test\n'

        self.assertEqual(
            gw_progress.last_task_line(text),
            '> Task :app:test',
        )

    def test_an_output_without_a_task_names_none(self):
        self.assertEqual(gw_progress.last_task_line('hello\n'), '')

    def test_the_line_is_redrawn_in_place(self):
        line = gw_progress.format_progress(12, '> Task :app:test')

        self.assertTrue(line.startswith('\r\033[K['))
        self.assertIn('12s', line)
        self.assertIn('> Task :app:test', line)


class SummaryLine(unittest.TestCase):
    """The line the build ends with."""

    def test_the_last_actionable_line_is_the_summary(self):
        text = ('actionable tasks: 1 actionable task: 1 failed\n'
                'actionable tasks: 3 actionable tasks: 2 failed\n')

        self.assertEqual(
            gw_progress.actionable_summary_line(text),
            'actionable tasks: 3 actionable tasks: 2 failed',
        )

    def test_a_build_without_one_has_no_summary(self):
        self.assertEqual(gw_progress.actionable_summary_line('BUILD SUCCESSFUL\n'), '')


class RunBuild(unittest.TestCase):
    """What the wrapper does to a build."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)
        self.log = self.tmp / 'build.log'
        self.stdout = io.StringIO()
        self.stderr = io.StringIO()

    def run_fake(self, body: str, poll_interval: float = 0.05) -> int:
        """Run a fake build through the wrapper and return its exit code.

        @param body the Python source of the fake build.
        @param poll_interval how long the wrapper waits between polls.
        @return the exit code the wrapper reported.
        """
        return gw_progress.run_build(
            fake_build(body),
            self.log,
            self.tmp,
            poll_interval=poll_interval,
            stdout=self.stdout,
            stderr=self.stderr,
        )

    def test_the_exit_code_of_the_build_is_the_exit_code_of_the_wrapper(self):
        code = self.run_fake('raise SystemExit(3)')

        self.assertEqual(code, 3)

    def test_a_successful_build_reports_zero(self):
        code = self.run_fake('pass')

        self.assertEqual(code, 0)

    def test_the_whole_log_is_replayed_on_stdout(self):
        self.run_fake("print('BUILD SUCCESSFUL')")

        self.assertIn('BUILD SUCCESSFUL', self.stdout.getvalue())

    def test_the_summary_line_is_printed_on_stderr(self):
        self.run_fake("print('actionable tasks: 3 actionable tasks: 1 failed')")

        self.assertIn('actionable tasks: 3 actionable tasks: 1 failed', self.stderr.getvalue())

    def test_the_finished_line_names_the_exit_code(self):
        self.run_fake('raise SystemExit(7)')

        self.assertIn('--- gw finished (exit 7) ---', self.stderr.getvalue())

    def test_a_build_without_a_summary_prints_no_summary(self):
        self.run_fake("print('BUILD SUCCESSFUL')")

        self.assertNotIn('actionable tasks:', self.stderr.getvalue())

    def test_the_progress_line_appears_on_stderr(self):
        self.run_fake(
            "import time;print('> Task :app:test', flush=True);time.sleep(0.3)"
        )

        self.assertIn('> Task :app:test', self.stderr.getvalue())

    def test_the_streams_do_not_mix(self):
        self.run_fake("print('BUILD SUCCESSFUL')")

        self.assertNotIn('BUILD SUCCESSFUL', self.stderr.getvalue())
        self.assertNotIn('gw finished', self.stdout.getvalue())


class TemporaryLog(unittest.TestCase):
    """The log file the wrapper keeps while the build runs."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)

    def test_the_log_is_created_where_tmpdir_points(self):
        path = gw_progress.make_log_path(str(self.tmp))

        self.assertEqual(path.parent, self.tmp)
        self.assertTrue(path.exists())

    def test_tmpdir_is_honoured_when_no_directory_is_given(self):
        saved = os.environ.get('TMPDIR')
        os.environ['TMPDIR'] = str(self.tmp)
        self.addCleanup(self._restore_tmpdir, saved)

        path = gw_progress.make_log_path()

        self.assertEqual(path.parent, self.tmp)

    @staticmethod
    def _restore_tmpdir(saved: str | None) -> None:
        """Put TMPDIR back the way it was.

        @param saved the value TMPDIR had, or None when it had none.
        """
        if saved is None:
            os.environ.pop('TMPDIR', None)
        else:
            os.environ['TMPDIR'] = saved

    def test_the_log_is_removed_when_the_build_is_over(self):
        code = gw_progress.run_and_clean(
            fake_build("print('BUILD SUCCESSFUL')"),
            self.tmp,
            log_directory=str(self.tmp),
            stdout=io.StringIO(),
            stderr=io.StringIO(),
        )

        self.assertEqual(code, 0)
        self.assertEqual(list(self.tmp.glob('gw-progress-*.log')), [])

    def test_the_log_is_removed_when_the_build_fails(self):
        gw_progress.run_and_clean(
            fake_build('raise SystemExit(1)'),
            self.tmp,
            log_directory=str(self.tmp),
            stdout=io.StringIO(),
            stderr=io.StringIO(),
        )

        self.assertEqual(list(self.tmp.glob('gw-progress-*.log')), [])


if __name__ == '__main__':
    unittest.main()
