"""Tests for scripts/check-supabase-merge-lane.py.

The migration suite is the merge lane's verdict, and it is the most expensive
check in the repository. It runs when `dev` is merged into `main` and nowhere
else — so the arrangement has to be held by something, or it drifts back into
the everyday lanes one edit at a time.

The tests plant each way the arrangement can break — a merge workflow that
gained a second trigger, a job that lost its `merged` question, a suite that
crept back into the ordinary workflow — and assert that the check reports it.
The first test is the other direction: the workflows this repository ships have
to pass.
"""

import importlib.util
import pathlib
import sys
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "check-supabase-merge-lane.py"
spec = importlib.util.spec_from_file_location("check_supabase_merge_lane", MODULE_PATH)
merge_lane = importlib.util.module_from_spec(spec)
sys.modules["check_supabase_merge_lane"] = merge_lane
spec.loader.exec_module(merge_lane)


MERGE_CONDITION = (
    "github.event.pull_request.merged == true && "
    "github.event.pull_request.head.ref == 'dev'"
)


def _merge_workflow(
    *,
    types: str = "[closed]",
    branches: str = "[main]",
    condition: str | None = MERGE_CONDITION,
    runs_the_suite: bool = True,
) -> str:
    """A merge workflow with the shape the check reads."""
    guard = f"    if: {condition}\n" if condition else ""
    suite = (
        "      - name: The migrations, applied to a real PostgreSQL\n"
        "        run: ./gradlew :integration-tests:test -Pcoverage.enabled=false\n"
        if runs_the_suite
        else ""
    )
    return (
        "name: Supabase migrations\n"
        "on:\n"
        "  pull_request:\n"
        f"    types: {types}\n"
        f"    branches: {branches}\n"
        "jobs:\n"
        "  migrations:\n"
        f"{guard}"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        "      - uses: actions/checkout@v7\n"
        f"{suite}"
    )


def _ordinary_workflow(
    *,
    runs_the_suite: bool = False,
    runs_the_conflict_gate: bool = True,
) -> str:
    """An ordinary workflow with the shape the check reads."""
    suite = (
        "      - name: Gradle (tests)\n"
        "        run: ./gradlew :shared:jvmTest :integration-tests:test\n"
        if runs_the_suite
        else ""
    )
    gate = (
        "      - name: the migrations declare every name once\n"
        "        run: python3 scripts/check-supabase-migration-conflicts.py\n"
        if runs_the_conflict_gate
        else ""
    )
    return (
        "name: CI\n"
        "on:\n  push:\n    branches: [dev, main]\n"
        "jobs:\n"
        "  static:\n"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        f"{suite}"
        f"{gate}"
    )


class MergeLaneTest(unittest.TestCase):
    """The suite runs at the merge of `dev` into `main`, and nowhere else."""

    def test_the_arrangement_the_repository_ships_passes(self) -> None:
        findings = merge_lane.check_merge_workflow(
            merge_lane._read(merge_lane.MERGE_WORKFLOW)
        )
        self.assertEqual([], findings)

        findings = merge_lane.check_ordinary_workflow(
            merge_lane._read(merge_lane.ORDINARY_WORKFLOW)
        )
        self.assertEqual([], findings)

    def test_the_suite_may_not_run_in_the_ordinary_workflow(self) -> None:
        findings = merge_lane.check_ordinary_workflow(
            yaml.safe_load(_ordinary_workflow(runs_the_suite=True))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("integration-tests:test", findings[0])

    def test_the_static_reading_of_the_corpus_may_not_disappear(self) -> None:
        findings = merge_lane.check_ordinary_workflow(
            yaml.safe_load(_ordinary_workflow(runs_the_conflict_gate=False))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("check-supabase-migration-conflicts.py", findings[0])

    def test_a_merge_workflow_without_the_suite_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(_merge_workflow(runs_the_suite=False))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("integration-tests:test", findings[0])

    def test_a_condition_without_the_merged_question_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(
                _merge_workflow(condition="github.event.pull_request.head.ref == 'dev'")
            )
        )
        self.assertEqual(1, len(findings))
        self.assertIn("MERGED", findings[0])

    def test_a_condition_without_the_source_branch_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(
                _merge_workflow(condition="github.event.pull_request.merged == true")
            )
        )
        self.assertEqual(1, len(findings))
        self.assertIn("'dev'", findings[0])

    def test_a_trigger_that_also_fires_for_open_pull_requests_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(_merge_workflow(types="[opened, closed]"))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("closed", findings[0])

    def test_a_trigger_that_fires_for_another_branch_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(_merge_workflow(branches="[dev]"))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("'main'", findings[0])

    def test_a_second_event_is_a_finding(self) -> None:
        workflow = (
            "name: Supabase migrations\n"
            "on:\n"
            "  pull_request:\n"
            "    types: [closed]\n"
            "    branches: [main]\n"
            "  schedule:\n"
            "    - cron: '0 3 * * *'\n"
            "jobs:\n"
            "  migrations:\n"
            f"    if: {MERGE_CONDITION}\n"
            "    runs-on: ubuntu-24.04\n"
            "    steps:\n"
            "      - uses: actions/checkout@v7\n"
            "      - name: The migrations\n"
            "        run: ./gradlew :integration-tests:test\n"
        )
        findings = merge_lane.check_merge_workflow(yaml.safe_load(workflow))
        self.assertEqual(1, len(findings))
        self.assertIn("schedule", findings[0])

    def test_a_job_without_a_condition_is_a_finding(self) -> None:
        findings = merge_lane.check_merge_workflow(
            yaml.safe_load(_merge_workflow(condition=None))
        )
        self.assertEqual(1, len(findings))
        self.assertIn("condition", findings[0])


if __name__ == "__main__":
    unittest.main()
