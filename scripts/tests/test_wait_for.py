#!/usr/bin/env python3
"""Tests for `./wait-for` — wait for a line in a log, then print the tail once.

The defect: a long run was watched with a loop of "sleep 30 && tail -20". Each
poll cost a round of context, and each round cost the same whether the run had
thirty seconds left or thirty minutes — the reader could not tell "nothing has
happened yet" from "the run is stuck". The session that added the rule ("a long
run is one background task, not a loop of polls") broke the rule 140 times, and
the fix was not another rule: it was a tool.

So the tool is what the tests pin:

* it waits for the pattern and exits 0 — and it prints the tail once, at the
  moment the answer exists;
* it gives up on its own and exits 1, printing the tail anyway, so a timeout
  is a verdict rather than a hang;
* it refuses nonsense arguments with exit 2 instead of waiting forever.

The waits in these tests are short: the tool's own timeout is what is being
tested, and a test that waits out a real timeout is a slow test.

The tool is a Python program since the migration of the shell entrypoints
(issue #3370), so the tests drive the same command line the callers use: the
file is executed, not imported — the contract is what the shell sees.
"""

import json
import os
import pathlib
import re
import subprocess
import tempfile
import time
import unittest

REPO = pathlib.Path(__file__).resolve().parents[2]
TOOL = REPO / "wait-for"

#: The measured cost of the longest run in this repository.
#:
#: Read from the files that recorded it, so the number the tool is measured
#: against is the number the repository published:
#:
#: * `config/docs/gate-benchmarks.json` — the longest job of the recorded CI run;
#: * `docs/testing/gate-costs.md` — the instrumented coverage run.
#:
#: A default timeout shorter than the longest run turns one run into two
#: waits, which is the cost the tool exists to remove.


def _longest_ci_job_seconds() -> float:
    """The longest job of the last measured CI run, in seconds."""
    benchmarks = json.loads(
        (REPO / "config" / "docs" / "gate-benchmarks.json").read_text(encoding="utf-8"),
    )
    return max(benchmarks["ci"]["jobs"].values()) / 1000


def _instrumented_run_seconds() -> float:
    """The instrumented coverage run, in seconds — the longest local run."""
    text = (REPO / "docs" / "testing" / "gate-costs.md").read_text(encoding="utf-8")
    match = re.search(r"\|\s*fast\s*\|\s*(\d+)\s*min\s*(\d+)\s*s\s*\|", text)
    if match is None:
        raise AssertionError("the instrumented run cost is not where the test expects it")
    return int(match.group(1)) * 60 + int(match.group(2))


def _run(*arguments: str) -> subprocess.CompletedProcess:
    """Run the tool.

    @param arguments the command line, without the program name.
    @return the finished process.
    """
    return subprocess.run(
        [str(TOOL), *arguments],
        capture_output=True,
        text=True,
        timeout=120,
        stdin=subprocess.DEVNULL,
    )


class WaitForTest(unittest.TestCase):
    """The tool waits, prints once, and gives up on its own."""

    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory(prefix="wait-for-test-")
        self.log = pathlib.Path(self.directory.name) / "run.log"

    def tearDown(self) -> None:
        self.directory.cleanup()

    def test_the_tool_exists_and_is_executable(self) -> None:
        self.assertTrue(TOOL.is_file(), f"the tool is missing at {TOOL}")
        self.assertTrue(os.access(TOOL, os.X_OK), f"the tool is not executable: {TOOL}")

    def test_a_pattern_that_is_there_is_found(self) -> None:
        self.log.write_text("one\nBUILD SUCCESSFUL\nthree\n", encoding="utf-8")

        result = _run(str(self.log), "BUILD SUCCESSFUL", "--timeout", "5", "--interval", "1")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("BUILD SUCCESSFUL", result.stdout)
        self.assertIn("one", result.stdout)

    def test_a_pattern_that_never_appears_times_out(self) -> None:
        self.log.write_text("one\ntwo\n", encoding="utf-8")

        result = _run(str(self.log), "never appears", "--timeout", "2", "--interval", "1")

        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("never appeared", result.stdout)
        self.assertIn("one", result.stdout)

    def test_the_tail_is_bounded_by_the_lines_option(self) -> None:
        self.log.write_text(
            "\n".join(f"line {index}" for index in range(50)) + "\n", encoding="utf-8"
        )

        result = _run(str(self.log), "line 49", "--timeout", "5", "--interval", "1", "--lines", "5")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("line 49", result.stdout)
        self.assertNotIn("line 10\n", result.stdout)

    def test_a_log_that_does_not_exist_yet_is_waited_for(self) -> None:
        missing = pathlib.Path(self.directory.name) / "not-there.log"

        result = _run(str(missing), "anything", "--timeout", "2", "--interval", "1")

        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("does not exist", result.stdout)

    def test_the_arguments_are_checked(self) -> None:
        self.assertEqual(2, _run(str(self.log)).returncode)
        self.assertEqual(2, _run().returncode)
        self.assertEqual(2, _run(str(self.log), "pattern", "--timeout", "soon").returncode)

    def test_the_default_timeout_covers_the_longest_measured_run(self) -> None:
        """A 40-minute run must cost one wait, not two.

        The default timeout is the number the repository published: the longest
        CI job and the longest local run. A default shorter than those turns
        one run into two waits — the cost this tool exists to remove.
        """
        usage = _run("--help").stdout
        match = re.search(r"\(default (\d+)", usage)
        self.assertIsNotNone(match, f"the usage does not name a default timeout: {usage}")
        default = int(match.group(1))

        self.assertGreaterEqual(
            default,
            _longest_ci_job_seconds(),
            "the default timeout is shorter than the longest job of the recorded CI run",
        )
        self.assertGreaterEqual(
            default,
            _instrumented_run_seconds(),
            "the default timeout is shorter than the instrumented coverage run",
        )

    def test_a_timeout_of_zero_waits_without_a_limit(self) -> None:
        """The observer has no artificial ceiling.

        The harness caps a poll at 30 seconds, so a waiter that gives up on a
        schedule is a waiter that has to be called again. A timeout of zero
        says: wait until the answer exists.
        """
        log = pathlib.Path(self.directory.name) / "later.log"
        process = subprocess.Popen(
            [str(TOOL), str(log), "DONE", "--timeout", "0", "--interval", "1"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            time.sleep(2)
            log.write_text("DONE\n", encoding="utf-8")
            stdout, stderr = process.communicate(timeout=60)
        finally:
            process.kill()

        self.assertEqual(0, process.returncode, stdout or stderr)
        self.assertIn("DONE", stdout)


class ReportShapeTest(unittest.TestCase):
    """The report is the whole point: one output, in a known shape."""

    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory(prefix="wait-for-shape-")
        self.log = pathlib.Path(self.directory.name) / "build.log"

    def tearDown(self) -> None:
        self.directory.cleanup()

    def test_the_header_names_the_log_the_wait_and_the_pattern(self) -> None:
        self.log.write_text("BUILD SUCCESSFUL\n", encoding="utf-8")

        result = _run(str(self.log), "BUILD SUCCESSFUL", "--timeout", "5", "--interval", "1")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn(
            f"=== {self.log.name} — waited 0s, pattern: BUILD SUCCESSFUL ===",
            result.stdout,
        )

    def test_the_matching_lines_are_numbered_like_the_tool_always_did(self) -> None:
        self.log.write_text("first\nsecond\nBUILD SUCCESSFUL\n", encoding="utf-8")

        result = _run(str(self.log), "BUILD SUCCESSFUL", "--timeout", "5", "--interval", "1")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("--- matching lines ---", result.stdout)
        self.assertIn("3:BUILD SUCCESSFUL", result.stdout)

    def test_only_the_last_twenty_matching_lines_are_printed(self) -> None:
        self.log.write_text(
            "\n".join(f"hit {index}" for index in range(40)) + "\n", encoding="utf-8"
        )

        result = _run(str(self.log), "hit", "--timeout", "5", "--interval", "1")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("40:hit 39", result.stdout)
        self.assertNotIn("1:hit 0\n", result.stdout)

    def test_the_timeout_report_says_the_pattern_never_appeared(self) -> None:
        self.log.write_text("one\ntwo\n", encoding="utf-8")

        result = _run(str(self.log), "absent", "--timeout", "2", "--interval", "1")

        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("--- the pattern never appeared ---", result.stdout)
        self.assertNotIn("--- matching lines ---", result.stdout)

    def test_the_tail_is_printed_in_the_timeout_case_too(self) -> None:
        """A timeout is a verdict, not a hang — and a verdict carries evidence.

        The reader who is told "the run did not finish" needs to see how far it
        got; a report without the tail is a report without an answer.
        """
        self.log.write_text("progress 1\nprogress 2\n", encoding="utf-8")

        result = _run(str(self.log), "absent", "--timeout", "2", "--interval", "1")

        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("--- last 40 lines ---", result.stdout)
        self.assertIn("progress 2", result.stdout)

    def test_the_missing_log_is_named_in_the_report(self) -> None:
        missing = pathlib.Path(self.directory.name) / "gone.log"

        result = _run(str(missing), "anything", "--timeout", "2", "--interval", "1")

        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn(f"(the log '{missing}' does not exist)", result.stdout)


class OptionsTest(unittest.TestCase):
    """The three numbers are the tool's only knobs, and they are checked."""

    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory(prefix="wait-for-options-")
        self.log = pathlib.Path(self.directory.name) / "run.log"
        self.log.write_text("one\ntwo\n", encoding="utf-8")

    def tearDown(self) -> None:
        self.directory.cleanup()

    def test_the_lines_option_counts_the_tail(self) -> None:
        self.log.write_text(
            "\n".join(f"line {index}" for index in range(30)) + "\n", encoding="utf-8"
        )

        result = _run(str(self.log), "line 29", "--timeout", "5", "--interval", "1", "--lines", "3")

        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("--- last 3 lines ---", result.stdout)
        self.assertIn("line 29", result.stdout)
        self.assertNotIn("line 26\n", result.stdout)

    def test_the_timeout_option_bounds_the_wait(self) -> None:
        started = time.monotonic()

        result = _run(str(self.log), "absent", "--timeout", "2", "--interval", "1")

        elapsed = time.monotonic() - started
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertLess(elapsed, 30, "the timeout did not bound the wait")

    def test_the_interval_option_has_to_be_a_second_or_more(self) -> None:
        result = _run(str(self.log), "one", "--timeout", "5", "--interval", "0")

        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("interval", result.stderr)

    def test_the_numbers_have_to_be_whole_and_non_negative(self) -> None:
        for option, value in (
            ("--timeout", "-1"),
            ("--timeout", "1.5"),
            ("--interval", "x"),
            ("--lines", "-3"),
            ("--lines", "2.5"),
        ):
            with self.subTest(option=option, value=value):
                result = _run(str(self.log), "one", option, value)

                self.assertEqual(2, result.returncode, result.stdout)
                self.assertIn("whole numbers", result.stderr)

    def test_an_unknown_option_is_refused_with_the_usage(self) -> None:
        result = _run(str(self.log), "one", "--nonsense")

        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("unknown option", result.stderr)
        self.assertIn("usage: ./wait-for", result.stderr)

    def test_too_many_positional_arguments_are_refused(self) -> None:
        result = _run(str(self.log), "one", "two")

        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("too many arguments", result.stderr)
        self.assertIn("usage: ./wait-for", result.stderr)

    def test_a_missing_pattern_is_refused(self) -> None:
        result = _run(str(self.log))

        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("usage: ./wait-for", result.stderr)

    def test_the_help_is_printed_on_stdout_and_exits_zero(self) -> None:
        result = _run("--help")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("usage: ./wait-for", result.stdout)
