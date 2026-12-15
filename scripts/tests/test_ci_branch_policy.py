#!/usr/bin/env python3
"""Tests for the two-branch CI policy in `.github/workflows/ci.yml`.

The population decision is shell in the `changes` job because GitHub needs a
single value for every downstream job. These tests execute that exact step,
with the same inputs GitHub exposes, so the decision table is checked as a
behaviour rather than by reading the YAML.
"""

from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"
SCRIPT_SRC = ROOT / "scripts" / "src"
if str(SCRIPT_SRC) not in sys.path:
    sys.path.insert(0, str(SCRIPT_SRC))

import workflow_gradle as wg  # noqa: E402


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


def _on(workflow: dict) -> dict:
    return workflow.get("on") or workflow.get(True) or {}


def _jobs() -> dict:
    return _workflow().get("jobs") or {}


def _step(job: str, name: str) -> dict:
    for step in (_jobs().get(job) or {}).get("steps") or []:
        if isinstance(step, dict) and step.get("name") == name:
            return step
    raise AssertionError(f"{job} has no step named {name!r}")


def _normalise(text: object) -> str:
    return " ".join(str(text or "").split())


def _labels(value: object) -> str:
    if isinstance(value, str) or value is None:
        return "null" if value is None else value
    return json.dumps(value)


def run_selector(**case: object) -> tuple[int, str | None, str]:
    """Run the workflow's Select test population step with the given inputs."""
    script = str(_step("changes", "Select test population").get("run") or "")
    with tempfile.TemporaryDirectory(prefix="ci-population-") as tmp:
        output = pathlib.Path(tmp) / "github-output"
        output.write_text("", encoding="utf-8")
        env = os.environ.copy()
        env.update(
            {
                "GITHUB_OUTPUT": str(output),
                "EVENT_NAME": str(case.get("event", "")),
                "PR_BASE": str(case.get("base", "")),
                "PR_HEAD": str(case.get("head", "")),
                "LABEL_NAME": str(case.get("label_name", "")),
                "PR_LABELS": _labels(case.get("labels")),
                "PUSH_BRANCH": str(case.get("push_branch", "")),
                "MANUAL_POPULATION": str(case.get("manual_population", "")),
            }
        )
        proc = subprocess.run(
            ["bash", "-c", script],
            cwd=ROOT,
            env=env,
            capture_output=True,
            text=True,
        )
        population = None
        for line in output.read_text(encoding="utf-8").splitlines():
            if line.startswith("TEST_POPULATION="):
                population = line.split("=", 1)[1]
        return proc.returncode, population, proc.stdout + proc.stderr


class PopulationDecisionTest(unittest.TestCase):
    def assert_population(self, expected: str, **case: object) -> None:
        code, population, output = run_selector(**case)
        self.assertEqual(0, code, output)
        self.assertEqual(expected, population, output)

    def assert_rejected(self, **case: object) -> None:
        code, _, output = run_selector(**case)
        self.assertNotEqual(0, code, output)

    def test_opened_synchronize_and_reopened_on_dev_are_fast(self):
        for action in ("opened", "synchronize", "reopened"):
            with self.subTest(action=action):
                self.assert_population(
                    "fast",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    labels=[],
                )

    def test_run_full_tests_label_makes_a_dev_pr_full(self):
        cases = (
            {"label_name": "run-full-tests", "labels": []},
            {"label_name": "", "labels": ["run-full-tests"]},
            {"label_name": "", "labels": ["unrelated", "run-full-tests"]},
        )
        for case in cases:
            with self.subTest(case=case):
                self.assert_population(
                    "full",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    **case,
                )

    def test_unknown_or_missing_labels_do_not_promote_a_dev_pr(self):
        cases = (
            {"label_name": "run-device-tests", "labels": ["run-device-tests"]},
            {"label_name": "not-run-full-tests", "labels": ["not-run-full-tests"]},
            {"label_name": "", "labels": None},
            {"label_name": "", "labels": "null"},
            {"label_name": "", "labels": "[]"},
            {"label_name": "", "labels": "not-json"},
        )
        for case in cases:
            with self.subTest(case=case):
                self.assert_population(
                    "fast",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    **case,
                )

    def test_dev_to_main_is_full_regardless_of_labels(self):
        cases = (
            {"labels": []},
            {"label_name": "run-full-tests", "labels": ["run-full-tests"]},
            {"label_name": "unrelated", "labels": ["unrelated"]},
            {"labels": None},
            {"labels": "not-json"},
        )
        for case in cases:
            with self.subTest(case=case):
                self.assert_population(
                    "full",
                    event="pull_request",
                    base="main",
                    head="dev",
                    **case,
                )

    def test_an_unexpected_head_into_main_is_still_conservatively_full(self):
        self.assert_population(
            "full",
            event="pull_request",
            base="main",
            head="hotfix/emergency",
            labels=[],
        )

    def test_unexpected_pull_request_branch_pairs_fail_closed(self):
        for case in (
            {"base": "dev", "head": "dev"},
            {"base": "release", "head": "dev"},
            {"base": "", "head": "dev"},
        ):
            with self.subTest(case=case):
                self.assert_rejected(event="pull_request", labels=[], **case)

    def test_push_to_dev_or_main_selects_fast(self):
        for branch in ("dev", "main"):
            with self.subTest(branch=branch):
                self.assert_population("fast", event="push", push_branch=branch)

    def test_an_unexpected_push_branch_fails_closed(self):
        for branch in ("feature/example", ""):
            with self.subTest(branch=branch):
                self.assert_rejected(event="push", push_branch=branch)

    def test_schedule_selects_full(self):
        self.assert_population("full", event="schedule")

    def test_manual_dispatch_selects_the_requested_population(self):
        self.assert_population("full", event="workflow_dispatch", manual_population="full")
        self.assert_population("fast", event="workflow_dispatch", manual_population="fast")

    def test_manual_dispatch_without_a_population_fails_closed(self):
        self.assert_rejected(event="workflow_dispatch", manual_population="")


class PopulationValidationTest(unittest.TestCase):
    def _validate(self, population: str) -> subprocess.CompletedProcess[str]:
        script = str(
            _step("changes", "Test population is one of the known ones").get("run") or ""
        )
        env = os.environ.copy()
        env["TEST_POPULATION"] = population
        return subprocess.run(
            ["bash", "-c", script],
            cwd=ROOT,
            env=env,
            capture_output=True,
            text=True,
        )

    def test_declared_populations_pass(self):
        for population in ("fast", "full"):
            with self.subTest(population=population):
                proc = self._validate(population)
                self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)

    def test_an_undeclared_population_fails(self):
        proc = self._validate("nightly")
        self.assertNotEqual(0, proc.returncode, proc.stdout + proc.stderr)
        self.assertIn("unknown TEST_POPULATION='nightly'", proc.stdout + proc.stderr)


class WorkflowWiringTest(unittest.TestCase):
    def test_triggers_cover_both_protected_branches_and_all_pr_actions(self):
        on = _on(_workflow())
        push = on.get("push") or {}
        pr = on.get("pull_request") or {}
        self.assertEqual(["dev", "main"], push.get("branches"))
        self.assertEqual(["dev", "main"], pr.get("branches"))
        self.assertEqual(
            ["opened", "synchronize", "reopened", "labeled"],
            pr.get("types"),
        )
        dispatch = on.get("workflow_dispatch") or {}
        population = (dispatch.get("inputs") or {}).get("population") or {}
        self.assertEqual("full", population.get("default"))
        self.assertIs(True, population.get("required"))
        self.assertIn("schedule", on)

    def test_the_changes_job_owns_the_single_population_decision(self):
        changes = _jobs()["changes"]
        self.assertEqual(
            "${{ steps.population.outputs.TEST_POPULATION }}",
            (changes.get("outputs") or {}).get("population"),
        )
        names = [step.get("name") for step in changes.get("steps") or []]
        self.assertEqual(1, names.count("Select test population"))
        self.assertEqual(1, names.count("Test population is one of the known ones"))
        self.assertLess(
            names.index("Select test population"),
            names.index("Test population is one of the known ones"),
        )
        validation = _step("changes", "Test population is one of the known ones")
        self.assertIn("config/test-populations.properties", str(validation.get("run")))

    def test_every_test_capable_invocation_in_the_suite_uses_the_selected_population(self):
        tests = _jobs()["tests"]
        self.assertEqual(
            "${{ needs.changes.outputs.population }}",
            (tests.get("env") or {}).get("TEST_POPULATION"),
        )
        invocations = []
        for step in tests.get("steps") or []:
            run = step.get("run") if isinstance(step, dict) else None
            if isinstance(run, str):
                invocations.extend(
                    inv
                    for inv in wg.iter_invocations(
                        run, f"ci.yml::tests::{step.get('name', '')}"
                    )
                    if inv.test_capable
                )
        self.assertGreaterEqual(len(invocations), 2)
        for invocation in invocations:
            with self.subTest(location=invocation.location):
                self.assertEqual("$TEST_POPULATION", invocation.selector)

    def test_quick_is_distinct_and_compares_against_the_pr_base(self):
        quick = _jobs()["quick"]
        self.assertIn(
            "needs.changes.outputs.population != 'full'",
            _normalise(quick.get("if")),
        )
        selection = _step("quick", "Select the affected tests")
        run = str(selection.get("run") or "")
        self.assertIn("--population fast", run)
        self.assertIn('--base "$SGATE_BASE_REF"', run)

    def test_one_base_ref_is_named_for_the_workflow(self):
        workflow_env = _workflow().get("env") or {}
        base = str(workflow_env.get("SGATE_BASE_REF") or "")
        self.assertIn("github.base_ref", base)
        self.assertIn("github.event.before", base)
        self.assertIn("github.ref_name", base)
        for job_name, job in _jobs().items():
            self.assertNotIn(
                "SGATE_BASE_REF",
                (job or {}).get("env") or {},
                f"{job_name} overrides the workflow base ref",
            )

    def test_push_to_main_does_not_repeat_the_full_or_expensive_lanes(self):
        for job_name in ("tests", "detekt", "android"):
            condition = _normalise(_jobs()[job_name].get("if"))
            with self.subTest(job=job_name):
                self.assertIn("github.event_name != 'push'", condition)
                self.assertIn("github.ref != 'refs/heads/main'", condition)
                self.assertIn(
                    "(github.event_name == 'push' && github.ref == 'refs/heads/dev')",
                    condition,
                )
        concurrency = _normalise(_jobs()["concurrency"].get("if"))
        self.assertIn("github.event_name != 'push'", concurrency)
        self.assertIn("github.ref != 'refs/heads/main'", concurrency)

    def test_full_paths_keep_coverage_measurement(self):
        coverage = str((_jobs()["tests"].get("env") or {}).get("COVERAGE_ENABLED") or "")
        self.assertIn("github.event.pull_request.base.ref == 'main'", coverage)
        self.assertIn("run-full-tests", coverage)
        self.assertIn("github.event_name == 'schedule'", coverage)
        self.assertIn("github.event_name == 'workflow_dispatch'", coverage)
        self.assertIn(
            "github.event_name == 'push' && github.ref == 'refs/heads/dev'",
            coverage,
        )
        self.assertNotIn(
            "github.event_name == 'push' ||",
            coverage,
        )

    def test_ci_gate_keeps_its_stable_name_and_required_leaves(self):
        gate = _jobs()["ci-gate"]
        self.assertEqual("CI gate", gate.get("name"))
        self.assertIn("always()", _normalise(gate.get("if")))
        needs = set(gate.get("needs") or [])
        self.assertTrue(
            {
                "static",
                "tests",
                "concurrency",
                "android",
                "changes",
                "agent-review",
                "quick",
                "detekt",
                "publish-allure",
            }.issubset(needs)
        )
        run = _normalise((gate.get("steps") or [{}])[0].get("run"))
        self.assertIn("success|skipped", run)
        self.assertIn("echo \"FAILED:", run)

    def test_allure_publication_publishes_the_dev_trunk_and_nightly_runs(self):
        condition = _normalise(_jobs()["publish-allure"].get("if"))
        self.assertIn(
            "github.event_name == 'push' && github.ref == 'refs/heads/dev'",
            condition,
        )
        self.assertIn("github.event_name == 'schedule'", condition)
        self.assertIn("github.event_name == 'workflow_dispatch'", condition)
        self.assertIn("needs.tests.result != 'skipped'", condition)

    def test_adr_gate_follows_the_integration_trunk(self):
        condition = _normalise(_jobs()["adr-gate"].get("if"))
        self.assertIn("needs.changes.outputs.adr == 'true'", condition)
        self.assertIn(
            "github.event_name == 'push' && github.ref == 'refs/heads/dev'",
            condition,
        )
        self.assertIn("github.event_name == 'schedule'", condition)


if __name__ == "__main__":
    unittest.main()
