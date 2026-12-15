#!/usr/bin/env python3
"""Behavior tests for the branch-aware test population policy.

The selection and validation logic runs in the workflow's shell steps. These
tests execute those actual steps with event-shaped inputs and assert the
selected population or the failure, rather than re-encoding the workflow's
YAML shape.
"""

from __future__ import annotations

import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


def _step_script(step_id: str) -> str:
    for job in (_workflow().get("jobs") or {}).values():
        if not isinstance(job, dict):
            continue
        for step in job.get("steps") or []:
            if isinstance(step, dict) and step.get("id") == step_id:
                return str(step.get("run") or "")
    raise AssertionError(f"the workflow has no step with id {step_id!r}")


def run_selector(**case: object) -> tuple[int, str | None, str]:
    script = _step_script("population")
    with tempfile.TemporaryDirectory(prefix="ci-select-") as tmp:
        output = pathlib.Path(tmp) / "github-output"
        output.write_text("", encoding="utf-8")
        labels = case.get("labels")
        env = os.environ.copy()
        env.update(
            {
                "GITHUB_OUTPUT": str(output),
                "EVENT_NAME": str(case.get("event", "")),
                "PR_BASE": str(case.get("base", "")),
                "PR_HEAD": str(case.get("head", "")),
                "LABEL_NAME": str(case.get("label_name", "")),
                "PR_LABELS": (
                    labels
                    if isinstance(labels, str)
                    else json.dumps(labels)
                    if isinstance(labels, list)
                    else "null"
                ),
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
        selected = None
        for line in output.read_text(encoding="utf-8").splitlines():
            if line.startswith("TEST_POPULATION="):
                selected = line.split("=", 1)[1]
        return proc.returncode, selected, proc.stdout + proc.stderr


def run_validation(
    population: str,
    config_text: str | None = None,
) -> subprocess.CompletedProcess[str]:
    script = _step_script("population-validation")
    with tempfile.TemporaryDirectory(prefix="ci-population-file-") as tmp:
        if config_text is None:
            cwd = ROOT
        else:
            cwd = pathlib.Path(tmp)
            module = cwd / "scripts" / "src" / "workflow_gradle.py"
            module.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / "scripts" / "src" / "workflow_gradle.py", module)
            properties = cwd / "config" / "test-populations.properties"
            properties.parent.mkdir(parents=True, exist_ok=True)
            properties.write_text(config_text, encoding="utf-8")
        env = os.environ.copy()
        env["TEST_POPULATION"] = population
        return subprocess.run(
            ["bash", "-c", script],
            cwd=cwd,
            env=env,
            capture_output=True,
            text=True,
        )


def select_and_validate(**case: object) -> tuple[int, str | None, str]:
    code, selected, output = run_selector(**case)
    if code != 0:
        return code, None, output
    validation = run_validation(selected or "")
    return (
        validation.returncode,
        selected,
        output + validation.stdout + validation.stderr,
    )


class PopulationRoutingTest(unittest.TestCase):
    def assert_selected(self, expected: str, **case: object) -> None:
        code, selected, output = select_and_validate(**case)
        self.assertEqual(0, code, output)
        self.assertEqual(expected, selected, output)

    def assert_rejected(self, **case: object) -> None:
        code, _selected, output = select_and_validate(**case)
        self.assertNotEqual(0, code, output)

    def test_dev_pr_without_label_is_fast(self):
        for action in ("opened", "synchronize", "reopened"):
            with self.subTest(action=action):
                self.assert_selected(
                    "fast",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    labels=[],
                )

    def test_run_full_tests_label_on_dev_pr_selects_full_from_event_or_list(self):
        for case in (
            {"label_name": "run-full-tests", "labels": []},
            {"label_name": "", "labels": ["run-full-tests"]},
            {"label_name": "run-full-tests", "labels": ["run-full-tests"]},
        ):
            with self.subTest(case=case):
                self.assert_selected(
                    "full",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    **case,
                )

    def test_unknown_or_missing_labels_are_ignored_on_dev_pr(self):
        for labels in (["run-device-tests"], [], "null", "not-json"):
            with self.subTest(labels=labels):
                self.assert_selected(
                    "fast",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    labels=labels,
                )

    def test_main_pr_is_full_with_or_without_labels(self):
        for case in (
            {"base": "main", "head": "dev", "labels": []},
            {"base": "main", "head": "dev", "label_name": "run-full-tests", "labels": []},
            {"base": "main", "head": "hotfix/example", "labels": ["unrelated"]},
        ):
            with self.subTest(case=case):
                self.assert_selected(
                    "full",
                    event="pull_request",
                    **case,
                )

    def test_push_to_dev_selects_fast(self):
        self.assert_selected("fast", event="push", push_branch="dev")

    def test_push_to_main_selects_fast_for_the_post_merge_release_gate(self):
        self.assert_selected("fast", event="push", push_branch="main")

    def test_schedule_selects_full(self):
        self.assert_selected("full", event="schedule")

    def test_manual_dispatch_accepts_only_declared_population(self):
        for population in ("fast", "full"):
            with self.subTest(population=population):
                self.assert_selected(
                    population,
                    event="workflow_dispatch",
                    manual_population=population,
                )
        for population in ("nightly", "fastx"):
            with self.subTest(population=population):
                self.assert_rejected(
                    event="workflow_dispatch",
                    manual_population=population,
                )

    def test_malformed_manual_population_is_not_written_to_output(self):
        for population in (".*", "f.st", "", "fast\nfull", "fast full", "-fast"):
            with self.subTest(population=population):
                code, selected, output = run_selector(
                    event="workflow_dispatch",
                    manual_population=population,
                )
                self.assertNotEqual(0, code, output)
                self.assertIsNone(selected, output)

    def test_unknown_pr_base_and_unexpected_branch_pairs_fail(self):
        for case in (
            {"base": "release", "head": "dev"},
            {"base": "dev", "head": "dev"},
            {"base": "main", "head": "main"},
            {"base": "", "head": "dev"},
            {"base": "dev", "head": ""},
        ):
            with self.subTest(case=case):
                self.assert_rejected(
                    event="pull_request",
                    labels=[],
                    **case,
                )

    def test_unknown_push_branch_fails(self):
        for branch in ("feature/example", ""):
            with self.subTest(branch=branch):
                self.assert_rejected(event="push", push_branch=branch)


class PopulationFileValidationTest(unittest.TestCase):
    VALID = (
        "fast=fast\n"
        "full=fast,slow\n"
        "fast.includes-slow: false\n"
        "full.includes-slow: true\n"
    )

    def _fails(self, population: str, config: str) -> subprocess.CompletedProcess[str]:
        proc = run_validation(population, config)
        self.assertNotEqual(0, proc.returncode, proc.stdout + proc.stderr)
        return proc

    def test_valid_file_accepts_declared_populations(self):
        for population in ("fast", "full"):
            with self.subTest(population=population):
                proc = run_validation(population, self.VALID)
                self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)

    def test_unknown_population_fails(self):
        self._fails("nightly", self.VALID)
        self._fails("fastx", self.VALID)

    def test_duplicate_population_key_fails(self):
        self._fails("fast", "fast=fast\nfast=fast,slow\n")

    def test_duplicate_property_key_fails(self):
        self._fails(
            "fast",
            "fast=fast\n"
            "fast.includes-slow: false\n"
            "fast.includes-slow: true\n",
        )

    def test_malformed_file_structure_fails(self):
        self._fails("fast", "fast=fast\nnot a population\n")
        self._fails("fast", "fast=\n")
        self._fails("fast", "fast.includes-slow=false\nfast=fast\n")
        self._fails("fast", "fast=fast\ngone.includes-slow: false\n")


class SgateBaseRefIsolationTest(unittest.TestCase):
    def test_no_workflow_or_job_level_sgate_base_ref(self):
        workflow = _workflow()
        self.assertNotIn("SGATE_BASE_REF", workflow.get("env") or {})
        for job_name, job in (workflow.get("jobs") or {}).items():
            self.assertNotIn(
                "SGATE_BASE_REF",
                (job or {}).get("env") or {},
                f"{job_name} has job-level SGATE_BASE_REF",
            )

    def test_only_the_two_consumers_define_the_same_base_expression(self):
        consumers: list[tuple[str, str]] = []
        for job in (_workflow().get("jobs") or {}).values():
            if not isinstance(job, dict):
                continue
            for step in job.get("steps") or []:
                if not isinstance(step, dict):
                    continue
                env = step.get("env") or {}
                if "SGATE_BASE_REF" in env:
                    consumers.append((str(step.get("run") or ""), str(env["SGATE_BASE_REF"])))
        self.assertEqual(2, len(consumers), consumers)
        self.assertEqual(1, len({expression for _, expression in consumers}))
        expression = consumers[0][1]
        for token in (
            "github.base_ref",
            "github.event.before",
            "github.ref_name",
            "format('origin/{0}'",
        ):
            self.assertIn(token, expression)
        runs = "\n".join(run for run, _ in consumers)
        self.assertIn("scripts/check-baseline-ratchet.py", runs)
        self.assertIn("scripts/test-impact-map.py", runs)

    def test_the_tooling_test_step_does_not_inherit_sgate_base_ref(self):
        workflow = _workflow()
        for job in (workflow.get("jobs") or {}).values():
            if not isinstance(job, dict):
                continue
            for step in job.get("steps") or []:
                if not isinstance(step, dict):
                    continue
                if "python3 -m unittest discover -s scripts/tests" not in str(
                    step.get("run") or ""
                ):
                    continue
                inherited = {}
                for block in (
                    workflow.get("env"),
                    job.get("env"),
                    step.get("env"),
                ):
                    if isinstance(block, dict):
                        inherited.update(block)
                self.assertNotIn("SGATE_BASE_REF", inherited)
                return
        self.fail("the tooling test step was not found")


if __name__ == "__main__":
    unittest.main()
