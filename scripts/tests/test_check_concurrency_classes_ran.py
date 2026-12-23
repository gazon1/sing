"""Tests for check-concurrency-classes-ran.py — "did the class execute a test".

The gate exists because the previous version of the CI step asked a weaker
question: it grepped for `classname="…"` in the JUnit XML, which a report whose
cases are all `<skipped/>` answers too. A lane that stays green while one of its
four classes executed nothing is the defect the lane was built to prevent.

So the properties asserted here are exactly the ones that tell the two claims
apart: a skipped-only report fails, a class with one executed case passes, an
absent class fails, an absent directory fails, and a report belonging to another
class cannot satisfy the question.
"""

import contextlib
import importlib.util
import io
import pathlib
import sys
import tempfile
import unittest

SCRIPT = (
    pathlib.Path(__file__).resolve().parent.parent / 'ci' / 'check-concurrency-classes-ran.py'
)


def _load():
    spec = importlib.util.spec_from_file_location('check_concurrency_classes_ran', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    sys.modules['check_concurrency_classes_ran'] = module
    spec.loader.exec_module(module)
    return module


gate = _load()


def _write(directory: pathlib.Path, name: str, cases: str) -> None:
    (directory / name).write_text(
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="{name.removesuffix(".xml").removeprefix("TEST-")}[jvm]" tests="1">\n'
        f'{cases}\n'
        '</testsuite>\n',
        encoding='utf-8',
    )


@contextlib.contextmanager
def _results():
    with tempfile.TemporaryDirectory() as d:
        yield pathlib.Path(d)


class ExecutedByClassTest(unittest.TestCase):
    def test_a_passed_case_counts(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A" time="0.1"/>')
            self.assertEqual({'A': 1}, gate.executed_by_class(d))

    def test_a_skipped_case_is_known_but_counts_zero(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"><skipped/></testcase>')
            self.assertEqual({'A': 0}, gate.executed_by_class(d))

    def test_the_class_comes_from_the_case_not_the_suite(self):
        # Gradle writes `A[jvm]` in <testsuite name>; only <testcase classname>
        # carries the fully qualified name the gate is given.
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="a.b.A"/>')
            self.assertEqual({'a.b.A': 1}, gate.executed_by_class(d))

    def test_a_failure_still_counts_as_executed(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"><failure/></testcase>')
            self.assertEqual({'A': 1}, gate.executed_by_class(d))

    def test_a_malformed_report_contributes_nothing(self):
        with _results() as d:
            (d / 'TEST-A.xml').write_text('<testsuite', encoding='utf-8')
            self.assertEqual({}, gate.executed_by_class(d))

    def test_a_testcase_nested_under_a_wrapper_is_not_a_testcase(self):
        # The repository's own JUnit reader accepts only direct `testcase` children
        # of a suite; a gate that used `root.iter("testcase")` would accept this
        # and be green on a report the traceability pipeline reads as empty.
        with _results() as d:
            _write(d, 'TEST-A.xml', '<wrapper><testcase name="x()" classname="A"/></wrapper>')
            self.assertEqual({}, gate.executed_by_class(d))

    def test_an_unreadable_report_is_announced_but_does_not_abort(self):
        # A malformed report is missing evidence, so the class stays unproven —
        # but it is named rather than silently skipped, and the valid report
        # beside it still proves its own class.
        with _results() as d:
            (d / 'TEST-bad.xml').write_text('<testsuite', encoding='utf-8')
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                executed = gate.executed_by_class(d)
            self.assertEqual({'A': 1}, executed)
            self.assertIn('TEST-bad.xml', err.getvalue())

    def test_a_directory_named_like_a_report_is_announced_but_does_not_abort(self):
        # `glob("*.xml")` yields a directory whose name ends that way, and
        # `ET.parse` raises `IsADirectoryError` — an `OSError`, not a parse error.
        # A filesystem failure must not crash the gate while valid reports beside
        # it prove the classes, and it must not be silent either.
        with _results() as d:
            (d / 'TEST-bad.xml').mkdir()
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                executed = gate.executed_by_class(d)
            self.assertEqual({'A': 1}, executed)
            self.assertIn('TEST-bad.xml', err.getvalue())

    def test_a_report_with_an_unknown_encoding_is_announced_but_does_not_abort(self):
        # An XML declaration naming an encoding Python does not have raises
        # `LookupError` out of `ET.parse` — neither a parse error nor an OSError.
        with _results() as d:
            (d / 'TEST-enc.xml').write_text(
                '<?xml version="1.0" encoding="bogus-encoding"?>'
                '<testsuite><testcase name="x()" classname="X"/></testsuite>',
                encoding='utf-8',
            )
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                executed = gate.executed_by_class(d)
            self.assertEqual({'A': 1}, executed)
            self.assertIn('TEST-enc.xml', err.getvalue())

    def test_discovery_is_delegated_to_the_canonical_reader(self):
        # The direct-child rule is not enough on its own: a local `glob("*.xml")`
        # satisfies it too. This pins the *delegation* — the checker is asked to
        # discover through `iter_result_files`, so a future rewrite that swaps in
        # its own glob fails here even if it globs the same directory.
        real = gate.iter_result_files

        with _results() as d:
            # A valid report is on disk and must NOT be seen: the canonical reader is
            # told to return nothing, so a checker that calls it and then globs the
            # directory anyway finds the class and fails here. Spying on the call
            # proved invocation, not delegation — an implementation could call it and
            # discard the result.
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            gate.iter_result_files = lambda directory: []
            try:
                executed = gate.executed_by_class(d)
                problems = gate.find_problems(d, ['A'])
            finally:
                gate.iter_result_files = real
            self.assertEqual({}, executed, "the canonical reader's answer is what is read")
            self.assertNotEqual(
                [],
                problems,
                "and a class the reader did not report is not proved",
            )

    def test_a_programming_error_inside_the_parser_is_not_swallowed(self):
        # `IndexError` and `KeyError` inherit from `LookupError`, which an unknown
        # encoding legitimately raises. Catching the whole hierarchy would read a
        # programming error as "no evidence" — the failure the handler exists to
        # prevent.
        real = gate.parse_junit_file_strict

        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            gate.parse_junit_file_strict = lambda path: (_ for _ in ()).throw(KeyError('boom'))
            try:
                with self.assertRaises(KeyError):
                    gate.executed_by_class(d)
            finally:
                gate.parse_junit_file_strict = real

    def test_a_nested_report_is_not_discovered(self):
        # The canonical reader discovers direct children of the results directory.
        # A gate that globbed recursively would be green on a report the
        # traceability pipeline never reads.
        with _results() as d:
            nested = d / 'archive'
            nested.mkdir()
            _write(nested, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            self.assertEqual({}, gate.executed_by_class(d))
            self.assertNotEqual([], gate.find_problems(d, ['A']))

    def test_a_testsuites_container_is_read(self):
        with _results() as d:
            (d / 'TEST-A.xml').write_text(
                '<?xml version="1.0" encoding="UTF-8"?>\n'
                '<testsuites>'
                '<testsuite name="A[jvm]"><testcase name="x()" classname="A"/></testsuite>'
                '</testsuites>\n',
                encoding='utf-8',
            )
            self.assertEqual({'A': 1}, gate.executed_by_class(d))


class FindProblemsTest(unittest.TestCase):
    def test_every_class_ran_is_clean(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            _write(d, 'TEST-B.xml', '<testcase name="y()" classname="B"/>')
            self.assertEqual([], gate.find_problems(d, ['A', 'B']))

    def test_a_skipped_only_class_fails(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"><skipped/></testcase>')
            problems = gate.find_problems(d, ['A'])
            self.assertEqual(1, len(problems))
            self.assertIn('skipped', problems[0])

    def test_an_absent_class_fails(self):
        with _results() as d:
            _write(d, 'TEST-B.xml', '<testcase name="y()" classname="B"/>')
            problems = gate.find_problems(d, ['A'])
            self.assertEqual(1, len(problems))
            self.assertIn('did not run', problems[0])

    def test_another_class_cannot_satisfy_the_question(self):
        with _results() as d:
            # A class whose name merely contains the expected one.
            _write(d, 'TEST-A2.xml', '<testcase name="x()" classname="A2"/>')
            self.assertNotEqual([], gate.find_problems(d, ['A']))

    def test_a_class_with_one_executed_case_beside_skips_passes(self):
        with _results() as d:
            _write(
                d,
                'TEST-A.xml',
                '<testcase name="x()" classname="A"/>\n'
                '<testcase name="y()" classname="A"><skipped/></testcase>',
            )
            self.assertEqual([], gate.find_problems(d, ['A']))

    def test_a_missing_directory_fails(self):
        with _results() as d:
            problems = gate.find_problems(d / 'nope', ['A'])
            self.assertEqual(1, len(problems))
            self.assertIn('no JUnit report', problems[0])

    def test_an_empty_directory_fails(self):
        with _results() as d:
            self.assertNotEqual([], gate.find_problems(d, ['A']))


class CheckTest(unittest.TestCase):
    def test_an_existing_but_non_directory_path_fails(self):
        with _results() as d:
            f = d / 'results'
            f.write_text('', encoding='utf-8')
            ok, problems = gate.check(f, ['A'])
            self.assertFalse(ok)
            self.assertIn('is not a directory', problems[0])

    def test_a_missing_path_fails(self):
        with _results() as d:
            ok, problems = gate.check(d / 'missing', ['A'])
            self.assertFalse(ok)
            self.assertIn('no JUnit report', problems[0])


class CliTest(unittest.TestCase):
    def _run(self, argv, directory):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            try:
                gate.cli.main(
                    args=[*argv, '--results-dir', str(directory)],
                    standalone_mode=False,
                )
            except SystemExit as exc:
                return exc.code, out.getvalue(), err.getvalue()
        return 0, out.getvalue(), err.getvalue()

    def test_a_skipped_only_class_exits_one(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"><skipped/></testcase>')
            code, out, _ = self._run(['--class', 'A'], d)
            self.assertEqual(1, code)
            self.assertIn('skipped', out)

    def test_every_class_ran_exits_zero(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            code, out, _ = self._run(['--class', 'A', '--quiet'], d)
            self.assertEqual(0, code)
            self.assertEqual('', out)

    def test_a_directory_that_cannot_be_enumerated_is_an_io_error(self):
        # `pathlib` swallows the filesystem error and yields an empty list, so the
        # gate would otherwise answer "the class did not run" where its contract
        # promises exit code 2.
        with _results() as d:
            locked = d / 'results'
            locked.mkdir()
            locked.chmod(0o000)
            try:
                code, _, err = self._run(['--class', 'A'], locked)
            finally:
                locked.chmod(0o700)
            self.assertEqual(2, code)
            self.assertIn('cannot be read', err)

    def test_quiet_keeps_a_malformed_report_on_stderr(self):
        # `--quiet` suppresses the clean-run summary, not diagnostics: a report that
        # could not be read is evidence the reader has to know about even when every
        # expected class was proved beside it.
        with _results() as d:
            (d / 'TEST-bad.xml').write_text('<testsuite', encoding='utf-8')
            _write(d, 'TEST-A.xml', '<testcase name="x()" classname="A"/>')
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                code, out, err_text = self._run(['--class', 'A', '--quiet'], d)
            self.assertEqual(0, code)
            self.assertEqual('', out, "the summary is what --quiet suppresses")
            self.assertIn('TEST-bad.xml', err_text, "and the diagnostic is not")

    def test_a_missing_directory_is_an_io_error(self):
        with _results() as d:
            code, _, err = self._run(['--class', 'A'], d / 'nope')
            self.assertEqual(2, code)
            self.assertIn('is not a directory', err)

    def test_a_nested_testcase_does_not_satisfy_the_gate(self):
        with _results() as d:
            _write(d, 'TEST-A.xml', '<wrapper><testcase name="x()" classname="A"/></wrapper>')
            code, out, _ = self._run(['--class', 'A'], d)
            self.assertEqual(1, code)
            self.assertIn('did not run', out)


if __name__ == '__main__':
    unittest.main()
