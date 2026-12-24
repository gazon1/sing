"""Tests for check-maestro-shard.py.

The shard is the piece of the E2E lane that runs the flows, and its verdict is
the one the promotion gate sees. The rule it applies is the registry's rule, so
the properties that matter are the ways that verdict can lie:

  - a failure on a cause the registry accepts as debt is green — the debt is
    measured against the floor by the whole-run gate, and a shard that is red
    for debt nobody has agreed to carry blocks the promotion for nothing;
  - a failure on a cause the registry has never heard of is red — the debt
    changed kind, and nothing has agreed to carry it;
  - a failure on a cause the registry marks as fixed is red — that is a
    regression;
  - a crash under a passing run is red — a run that crashed did not test what
    it says it tested;
  - a shard that did not run is red — no report is not a skip.

The tests write their own reports, their own registry and their own facts: a
gate that is only exercised against the data of one particular run is a gate
whose behaviour nobody knows when the run changes shape.
"""

import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest

MODULE_PATH = (
    pathlib.Path(__file__).resolve().parent.parent / 'ci' / 'check-maestro-shard.py'
)
spec = importlib.util.spec_from_file_location('check_maestro_shard', MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
sys.modules['check_maestro_shard'] = mod  # must precede exec_module
spec.loader.exec_module(mod)


REPORT_TEMPLATE = """<?xml version='1.0' encoding='UTF-8'?>
<testsuites>
  <testsuite name="Test Suite" device="Medium_Phone" tests="1" failures="{failures}" time="1.0">
    <testcase id="{stem}" name="{stem}" classname="{stem}" file="{flow}" time="1.0" status="{status}">
      {body}
    </testcase>
  </testsuite>
</testsuites>
"""

PASSING_REPORT = REPORT_TEMPLATE.format(
    stem="01-open-tab",
    flow="Maestro/flows/smoke/01-open-tab.yaml",
    failures="0",
    status="passed",
    body="",
)


def failing_report(flow: str, message: str) -> str:
    """A report of a flow that failed with the given message."""
    stem = pathlib.PurePosixPath(flow).stem
    return REPORT_TEMPLATE.format(
        stem=stem,
        flow=flow,
        failures="1",
        status="ERROR",
        body=f'<failure message="{message}" type="TestError">{message}</failure>',
    )


REGISTRY_TEMPLATE = """causes:
- key: "{key}"
  issue: 869
  owner: test
  status: {status}
  flows: 1
  note: "a cause the repository has agreed to carry"
"""


class ShardVerdictTest(unittest.TestCase):
    """The shard's verdict, on reports the test writes itself."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.results = self.root / 'maestro-results'
        self.results.mkdir()
        self.debt = self.root / 'maestro-debt.yaml'

    def tearDown(self):
        self._tmp.cleanup()

    def write_report(self, name: str, content: str) -> None:
        (self.results / name).write_text(content, encoding='utf-8')

    def write_facts(self, exit_code: int, crashes=()) -> None:
        (self.results / 'shard-facts.json').write_text(
            json.dumps({'exit_code': exit_code, 'crashes': list(crashes)}),
            encoding='utf-8',
        )

    def write_registry(self, key: str, status: str) -> None:
        self.debt.write_text(
            REGISTRY_TEMPLATE.format(key=key, status=status), encoding='utf-8'
        )

    def run_gate(self) -> int:
        return mod.main(
            [
                '--results-dir',
                str(self.results),
                '--debt',
                str(self.debt),
            ]
        )

    def test_a_failure_on_an_accepted_cause_is_green(self):
        """Debt the repository has agreed to carry is not a red shard."""
        key = 'Assertion is false: id: task_item_buy_milk is not visible'
        self.write_report(
            'swipe.xml', failing_report('Maestro/flows/tasks/10-swipe.yaml', key)
        )
        self.write_registry(key, 'accepted')
        self.write_facts(1)

        self.assertEqual(mod.CLEAN, self.run_gate())

    def test_a_failure_on_an_unknown_cause_is_red(self):
        """A cause nobody has agreed to carry blocks the shard."""
        key = 'Assertion is false: id: task_item_buy_milk is not visible'
        self.write_report(
            'swipe.xml', failing_report('Maestro/flows/tasks/10-swipe.yaml', key)
        )
        self.write_registry('some other cause', 'accepted')
        self.write_facts(1)

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_fixed_cause_that_comes_back_is_red(self):
        """A regression is not debt: the registry said it was gone."""
        key = 'Assertion is false: id: task_item_buy_milk is not visible'
        self.write_report(
            'swipe.xml', failing_report('Maestro/flows/tasks/10-swipe.yaml', key)
        )
        self.write_registry(key, 'fixed')
        self.write_facts(1)

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_crash_under_a_passing_run_is_red(self):
        """A run that crashed did not test what it says it tested."""
        self.write_report('open-tab.xml', PASSING_REPORT)
        self.write_registry('some other cause', 'accepted')
        self.write_facts(1, crashes=['FATAL EXCEPTION: main'])

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_device_that_never_came_up_is_red(self):
        """A shard that ran nothing is not a green shard."""
        self.write_report('open-tab.xml', PASSING_REPORT)
        self.write_registry('some other cause', 'accepted')
        self.write_facts(mod.EXIT_DEVICE_UNAVAILABLE)

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_shard_without_facts_is_red(self):
        """The runner did not finish, so the shard did not run."""
        self.write_report('open-tab.xml', PASSING_REPORT)
        self.write_registry('some other cause', 'accepted')

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_shard_without_reports_is_red(self):
        """No report is a missing result, not a passing one."""
        self.write_registry('some other cause', 'accepted')
        self.write_facts(0)

        self.assertEqual(mod.VALIDATION_FAILURE, self.run_gate())

    def test_a_passing_shard_is_green(self):
        """The ordinary case: the flows passed and nothing crashed."""
        self.write_report('open-tab.xml', PASSING_REPORT)
        self.write_registry('some other cause', 'accepted')
        self.write_facts(0)

        self.assertEqual(mod.CLEAN, self.run_gate())

    def test_an_unreadable_registry_is_an_error(self):
        """A gate that cannot read its own inputs must not judge them."""
        self.write_report('open-tab.xml', PASSING_REPORT)
        self.write_facts(0)

        self.assertEqual(mod.IO_ERROR, self.run_gate())


if __name__ == '__main__':
    unittest.main()
