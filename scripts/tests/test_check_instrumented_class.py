"""Tests for check-instrumented-class.py.

The gate gives one class of the device run a verdict. The verdict has to be
about the app, and it has to be about *that* class: a class that ran and
failed is a failure of the pull request, a class that ran and was green is a
pass, and a class that did not run is neither — it is a check that did not
answer, and the reason it did not answer decides which of the two remaining
answers it is.

Seven properties matter here, and each of them is a way the gate could report
green while the defect it exists for is still there:

  - a class whose tests failed is a finding;
  - a class whose test errored is a finding (an error is not a pass);
  - a skipped test is a finding (a test that did not run on a device);
  - a class that did not run in a *successful* run is a failure — the run said
    it was green and the class is not in the report, so the check did not
    happen, and a check that did not happen is not a check that passed;
  - a class that did not run because the *device* died is inconclusive — the
    machine said nothing about the app, and it must not be reported as a pass
    either;
  - a class that did not run because the run never happened is a failure —
    there is no device failure to blame;
  - another class's failure is not this class's failure.

The tests build a miniature report tree and point the module at it, so nothing
here depends on the repository's own numbers.
"""

import contextlib
import importlib.util
import io
import pathlib
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / 'check-instrumented-class.py'
spec = importlib.util.spec_from_file_location('check-instrumented-class', MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

CLASS_NAME = 'com.singularity.todo.i18n.AndroidLocaleResourceTest'
OTHER_CLASS = 'com.singularity.todo.ui.AppStartupTest'

PASSED = 0
FAILED = 1
INCONCLUSIVE = 2


def report_xml(cases: list[tuple[str, str, str | None]]) -> str:
    """A JUnit XML with the given (class, name, outcome) cases.

    The outcome is None for a pass, "failure" or "error" for the two ways a
    test can go wrong, and "skipped" for a test that did not run.
    """
    body = []
    for class_name, case_name, outcome in cases:
        if outcome is None:
            body.append(f'<testcase classname="{class_name}" name="{case_name}"/>')
        else:
            body.append(
                f'<testcase classname="{class_name}" name="{case_name}">'
                f'<{outcome}/></testcase>'
            )
    return '<testsuite name="suite">' + ''.join(body) + '</testsuite>'


class ClassVerdictTest(unittest.TestCase):
    def _run(self, cases, class_name: str = CLASS_NAME, run_outcome: str = 'success'):
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = pathlib.Path(tmp)
            (report_dir / 'TEST-report.xml').write_text(report_xml(cases), encoding='utf-8')
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = mod.main(
                    [
                        'check',
                        '--class',
                        class_name,
                        '--run-outcome',
                        run_outcome,
                        '--report-dir',
                        str(report_dir),
                    ]
                )
            return rc, out.getvalue()

    def test_a_class_that_passed_is_clean(self):
        rc, output = self._run([(CLASS_NAME, 'a', None), (CLASS_NAME, 'b', None)])
        self.assertEqual(PASSED, rc)
        self.assertIn('0 failed', output)

    def test_a_failed_test_is_a_finding(self):
        rc, output = self._run([(CLASS_NAME, 'a', None), (CLASS_NAME, 'b', 'failure')])
        self.assertEqual(FAILED, rc)
        self.assertIn(f'{CLASS_NAME}.b failed', output)

    def test_an_errored_test_is_a_finding(self):
        rc, output = self._run([(CLASS_NAME, 'a', 'error')])
        self.assertEqual(FAILED, rc)
        self.assertIn(f'{CLASS_NAME}.a failed', output)

    def test_a_skipped_test_is_a_finding(self):
        rc, output = self._run([(CLASS_NAME, 'a', 'skipped')])
        self.assertEqual(FAILED, rc)
        self.assertIn(f'{CLASS_NAME}.a was skipped', output)

    def test_another_classes_failure_is_not_this_classs_failure(self):
        # The other class failed, so the run failed, so this class is absent
        # for a reason that is not this class's doing: the device says nothing
        # about it, and it is not a failure of this class either.
        rc, output = self._run([(OTHER_CLASS, 'a', 'failure')], run_outcome='failed')
        self.assertEqual(INCONCLUSIVE, rc)
        self.assertNotIn(f'{CLASS_NAME}.a failed', output)

    def test_a_class_that_did_not_run_in_a_successful_run_is_a_failure(self):
        rc, output = self._run([(OTHER_CLASS, 'a', None)], run_outcome='success')
        self.assertEqual(FAILED, rc)
        self.assertIn('did not run in a successful instrumentation run', output)

    def test_no_report_at_all_in_a_successful_run_is_a_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = mod.main(
                    [
                        'check',
                        '--class',
                        CLASS_NAME,
                        '--run-outcome',
                        'success',
                        '--report-dir',
                        tmp,
                    ]
                )
            self.assertEqual(FAILED, rc)
            self.assertIn('did not run in a successful instrumentation run', out.getvalue())

    def test_a_device_that_did_not_finish_the_run_is_inconclusive(self):
        rc, output = self._run([(OTHER_CLASS, 'a', None)], run_outcome='failed')
        self.assertEqual(INCONCLUSIVE, rc)
        self.assertIn('the check did not answer', output)

    def test_a_cancelled_run_is_inconclusive(self):
        rc, output = self._run([(OTHER_CLASS, 'a', None)], run_outcome='cancelled')
        self.assertEqual(INCONCLUSIVE, rc)
        self.assertIn('the check did not answer', output)

    def test_a_run_that_never_happened_is_a_failure(self):
        rc, output = self._run([(OTHER_CLASS, 'a', None)], run_outcome='not_run')
        self.assertEqual(FAILED, rc)
        self.assertIn('the instrumentation run did not happen', output)

    def test_an_unknown_run_outcome_is_not_a_pass(self):
        rc, _ = self._run([(OTHER_CLASS, 'a', None)], run_outcome='unknown')
        self.assertNotEqual(PASSED, rc)

    def test_the_class_that_ran_wins_over_the_run_outcome(self):
        # The device failed *after* the class ran: the class's own verdict is
        # the one that counts.
        rc, output = self._run([(CLASS_NAME, 'a', 'failure')], run_outcome='failed')
        self.assertEqual(FAILED, rc)
        self.assertIn(f'{CLASS_NAME}.a failed', output)

    def test_a_class_that_passed_is_a_pass_even_when_the_device_failed_afterwards(self):
        rc, output = self._run([(CLASS_NAME, 'a', None)], run_outcome='failed')
        self.assertEqual(PASSED, rc)
        self.assertIn('0 failed', output)

    def test_the_json_report_carries_the_outcome(self):
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = pathlib.Path(tmp)
            (report_dir / 'TEST-report.xml').write_text(
                report_xml([(CLASS_NAME, 'a', 'failure')]), encoding='utf-8'
            )
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = mod.main(
                    [
                        'check',
                        '--class',
                        CLASS_NAME,
                        '--run-outcome',
                        'success',
                        '--report-dir',
                        str(report_dir),
                        '--json',
                    ]
                )
            self.assertEqual(FAILED, rc)
            self.assertIn('"failures"', out.getvalue())
            self.assertIn('"verdict": "failed"', out.getvalue())
            self.assertIn('AndroidLocaleResourceTest', out.getvalue())

    def test_the_json_report_says_inconclusive_when_the_device_died(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = mod.main(
                    [
                        'check',
                        '--class',
                        CLASS_NAME,
                        '--run-outcome',
                        'failed',
                        '--report-dir',
                        tmp,
                        '--json',
                    ]
                )
            self.assertEqual(INCONCLUSIVE, rc)
            self.assertIn('"verdict": "inconclusive"', out.getvalue())


if __name__ == '__main__':
    unittest.main()
