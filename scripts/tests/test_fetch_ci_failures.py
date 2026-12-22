#!/usr/bin/env python3
"""Tests for fetch-ci-failures.py — the failures of a CI run, as text.

The script is the answer to "why did CI go red?", and the answer is wrong in
ways a test can catch:

  - a failing test is named with its class, its name and its message;
  - an `<error>` is a failure too — the reader the script uses says so, and
    the script must not launder an infrastructure failure into a pass;
  - the depth limit bounds the stack frames and nothing else;
  - a run with no failures says so in one line and exits 0;
  - a run with failures exits 1 and still prints the summary;
  - a report that cannot be parsed is a reported problem, not a traceback in
    the middle of a red build.

Nothing here touches the network or `gh`: the parsing and rendering take
their inputs as arguments, so the tests drive them with XML written into a
temporary directory.
"""

import contextlib
import importlib.util
import io
import pathlib
import sys
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "fetch-ci-failures.py"
spec = importlib.util.spec_from_file_location("fetch_ci_failures", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
# The dataclass decorator resolves the module through sys.modules, so the
# module has to be registered before it is executed.
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)


def report_xml(cases: list[tuple[str, str, str]]) -> str:
    """A JUnit XML with the given (class, name, tag) cases.

    The failure and error elements carry a message attribute and a body, the
    way Gradle writes them: the exception's `toString()` in one and the stack
    frames in the other.
    """
    body = []
    for class_name, case_name, tag in cases:
        if tag == "skipped":
            body.append(
                f'<testcase classname="{class_name}" name="{case_name}"><skipped/></testcase>'
            )
        else:
            body.append(
                f'<testcase classname="{class_name}" name="{case_name}">'
                f'<{tag} message="the message">the body</{tag}></testcase>'
            )
    return '<testsuite name="suite">' + "".join(body) + "</testsuite>"


class ReadReportsTest(unittest.TestCase):
    """The parsing side: the shared reader's results, not a second parser."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def write(self, name: str, text: str) -> pathlib.Path:
        """Write one report into the temporary directory."""
        path = self.root / name
        path.write_text(text, encoding="utf-8")
        return path

    def test_a_failing_test_is_reported_with_its_message(self):
        path = self.write(
            "TEST-a.xml",
            report_xml(
                [
                    ("com.example.A", "a1", "failure"),
                ]
            ),
        )

        report = mod.read_reports([path])

        self.assertEqual(1, len(report.failures))
        self.assertEqual("com.example.A", report.failures[0].classname)
        self.assertEqual("a1", report.failures[0].name)
        self.assertEqual("the message", report.failures[0].message)

    def test_an_error_is_a_failure_too(self):
        path = self.write(
            "TEST-a.xml",
            report_xml(
                [
                    ("com.example.A", "a1", "error"),
                ]
            ),
        )

        report = mod.read_reports([path])

        self.assertEqual(1, len(report.failures))
        self.assertEqual("a1", report.failures[0].name)

    def test_a_passing_test_is_not_a_failure(self):
        path = self.write(
            "TEST-a.xml",
            report_xml(
                [
                    ("com.example.A", "a1", "skipped"),
                ]
            ),
        )

        report = mod.read_reports([path])

        self.assertEqual([], report.failures)
        self.assertEqual(1, report.total)
        self.assertEqual(1, report.skipped)

    def test_a_malformed_report_is_a_problem_and_not_an_exception(self):
        path = self.write("TEST-broken.xml", '<testsuite name="suite">')

        report = mod.read_reports([path])

        self.assertEqual([], report.failures)
        self.assertEqual(1, len(report.problems))
        self.assertIn("parse error", report.problems[0])

    def test_one_broken_report_does_not_hide_the_others(self):
        broken = self.write("TEST-broken.xml", '<testsuite name="suite">')
        good = self.write(
            "TEST-good.xml",
            report_xml(
                [
                    ("com.example.A", "a1", "failure"),
                ]
            ),
        )

        report = mod.read_reports([broken, good])

        self.assertEqual(1, len(report.failures))
        self.assertEqual(1, len(report.problems))


class RenderTest(unittest.TestCase):
    """The rendering side: the shape of the output."""

    def test_the_depth_limit_bounds_the_printed_frames(self):
        report = mod.Report(
            failures=[
                mod.Failure(
                    classname="com.example.A",
                    name="a1",
                    message="the message",
                    stacktrace="\n".join(
                        f"at com.example.Frame{i}(Frame.kt:{i})" for i in range(20)
                    ),
                )
            ],
            total=1,
        )

        lines = mod.failure_lines(report.failures[0], 3)

        frames = [line for line in lines if "com.example.Frame" in line]
        self.assertEqual(3, len(frames))
        self.assertIn("com.example.Frame0", frames[0])
        self.assertNotIn("com.example.Frame3", " ".join(frames))

    def test_the_default_depth_is_eight_frames(self):
        report = mod.Report(
            failures=[
                mod.Failure(
                    classname="com.example.A",
                    name="a1",
                    message="the message",
                    stacktrace="\n".join(
                        f"at com.example.Frame{i}(Frame.kt:{i})" for i in range(30)
                    ),
                )
            ],
            total=1,
        )

        lines = mod.render(report, mod.DEFAULT_DEPTH)

        frames = [line for line in lines if "com.example.Frame" in line]
        self.assertEqual(mod.DEFAULT_DEPTH, len(frames))

    def test_a_run_without_failures_says_so_in_one_line(self):
        report = mod.Report(total=12, skipped=2)

        lines = mod.render(report, mod.DEFAULT_DEPTH)

        self.assertEqual(["no failing tests — 12 tests, 2 skipped"], lines)

    def test_the_summary_counts_the_failures_and_the_tests(self):
        report = mod.Report(
            failures=[
                mod.Failure("com.example.A", "a1", "the message", "the body"),
                mod.Failure("com.example.B", "b1", "the message", "the body"),
            ],
            total=10,
            skipped=1,
        )

        lines = mod.render(report, mod.DEFAULT_DEPTH)

        self.assertIn("summary: 2 failing / 10 tests (1 skipped)", lines)

    def test_the_failure_blocks_are_separated_by_a_rule(self):
        report = mod.Report(
            failures=[
                mod.Failure("com.example.A", "a1", "the message", "the body"),
                mod.Failure("com.example.B", "b1", "the message", "the body"),
            ],
            total=2,
        )

        lines = mod.render(report, mod.DEFAULT_DEPTH)

        rules = [line for line in lines if line == "=" * 72]
        self.assertEqual(3, len(rules))


class ExitCodeTest(unittest.TestCase):
    """The exit code is the contract a caller reads."""

    def test_a_run_with_failures_exits_one(self):
        report = mod.Report(failures=[mod.Failure("com.example.A", "a1", "m", "b")], total=1)

        self.assertEqual(1, mod.exit_code_for(report))

    def test_a_run_without_failures_exits_zero(self):
        report = mod.Report(total=5)

        self.assertEqual(0, mod.exit_code_for(report))

    def test_an_unreadable_report_is_not_a_green_run(self):
        report = mod.Report(problems=["broken.xml: parse error"])

        self.assertEqual(2, mod.exit_code_for(report))


class ArgumentTest(unittest.TestCase):
    """The command line is the contract a human reads."""

    def test_the_depth_default_is_eight(self):
        args = mod.parse_args([])

        self.assertEqual(8, args.depth)
        self.assertFalse(args.keep)
        self.assertIsNone(args.run_id)

    def test_a_run_id_and_the_flags_are_parsed(self):
        args = mod.parse_args(["37201155917", "--keep", "--depth", "3"])

        self.assertEqual("37201155917", args.run_id)
        self.assertTrue(args.keep)
        self.assertEqual(3, args.depth)

    def test_a_depth_that_is_not_a_number_is_refused(self):
        # argparse writes the usage message to stderr; the refusal is the
        # point of the test, not the noise around it.
        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as raised:
                mod.parse_args(["--depth", "many"])
        self.assertEqual(2, raised.exception.code)


class FindingTheReportsTest(unittest.TestCase):
    """The artifacts are found by their shape, not by a name convention alone."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def test_the_junit_xml_of_a_task_is_found(self):
        results = self.root / "shared" / "build" / "test-results" / "jvmTest"
        results.mkdir(parents=True)
        (results / "TEST-com.example.A.xml").write_text(report_xml([]), encoding="utf-8")

        found = mod.find_junit_xml(self.root)

        self.assertEqual(1, len(found))
        self.assertEqual("TEST-com.example.A.xml", found[0].name)

    def test_the_task_level_html_report_is_found(self):
        reports = self.root / "shared" / "build" / "reports" / "tests" / "jvmTest"
        reports.mkdir(parents=True)
        (reports / "index.html").write_text("<html></html>", encoding="utf-8")
        per_class = reports / "com.example.A"
        per_class.mkdir()
        (per_class / "index.html").write_text("<html></html>", encoding="utf-8")

        found = mod.find_html_reports(self.root)

        self.assertEqual(1, len(found))
        self.assertEqual("jvmTest", found[0].parent.name)

    def test_no_reports_means_no_paths(self):
        self.assertEqual([], mod.find_junit_xml(self.root))
        self.assertEqual([], mod.find_html_reports(self.root))


if __name__ == "__main__":
    unittest.main()
