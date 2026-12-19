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
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from typing import Any

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"

sys.path.insert(0, str(ROOT / "scripts" / "src"))

import workflow_gradle as wg  # noqa: E402


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


class _Missing:
    """A GitHub Actions expression property that is absent."""

    def __bool__(self) -> bool:
        return False

    def __getattr__(self, _name: str) -> _Missing:
        return self

    def __eq__(self, other: object) -> bool:
        return self is other

    def __ne__(self, other: object) -> bool:
        return self is not other

    def __iter__(self):
        return iter(())

    def __contains__(self, _item: object) -> bool:
        return False

    def __repr__(self) -> str:
        return "<missing>"


_MISSING = _Missing()


class _Namespace:
    """Attribute access over the JSON-shaped GitHub Actions context."""

    def __init__(self, values: dict[str, Any]):
        self._values = values

    def __getattr__(self, name: str) -> object:
        if name.startswith("_"):
            raise AttributeError(name)
        return _wrap(self._values.get(name, _MISSING))


def _wrap(value: object) -> object:
    if isinstance(value, dict):
        return _Namespace(value)
    if isinstance(value, list):
        return [_wrap(item) for item in value]
    return value


def _pluck(value: object, field: str) -> list[object]:
    if isinstance(value, _Missing):
        return []
    items = value if isinstance(value, list) else [value]
    found: list[object] = []
    for item in items:
        if isinstance(item, _Namespace):
            candidate = getattr(item, field)
        elif isinstance(item, dict):
            candidate = _wrap(item.get(field, _MISSING))
        else:
            candidate = getattr(item, field, _MISSING)
        if not isinstance(candidate, _Missing):
            found.append(candidate)
    return found


def _contains(haystack: object, needle: object) -> bool:
    if isinstance(haystack, _Missing) or haystack is None:
        return False
    if isinstance(haystack, list):
        return any(item == needle for item in haystack)
    return str(needle) in str(haystack)


_STAR_FIELD = re.compile(r"([A-Za-z_][A-Za-z0-9_.]*)\.\*\.([A-Za-z_][A-Za-z0-9_]*)")
_UNARY_NOT = re.compile(r"(?<![!])!(?!=)")


def evaluate_expression(expression: object, context: dict[str, Any]) -> object:
    """Evaluate the GitHub Actions expression subset used by ci.yml's job wiring."""

    text = str(expression).strip()
    if text.startswith("${{") and text.endswith("}}"):
        text = text[3:-2].strip()
    text = re.sub(r"\r?\n", " ", text)
    code = _STAR_FIELD.sub(r"_pluck(\1, '\2')", text)
    code = code.replace("&&", " and ").replace("||", " or ")
    code = _UNARY_NOT.sub(" not ", code)
    status = str(context.get("_status", "success"))
    names = {
        "github": _wrap(context.get("github") or {}),
        "needs": _wrap(context.get("needs") or {}),
        "inputs": _wrap(context.get("inputs") or {}),
        "steps": _wrap(context.get("steps") or {}),
        "env": _wrap(context.get("env") or {}),
        "matrix": _wrap(context.get("matrix") or {}),
        "contains": _contains,
        "_pluck": _pluck,
        "always": lambda: True,
        "success": lambda: status == "success",
        "failure": lambda: status == "failure",
        "cancelled": lambda: status == "cancelled",
        "format": lambda template, *args: str(template).format(*args),
        "true": True,
        "false": False,
        "null": None,
    }
    return eval(code, {"__builtins__": {}}, names)  # noqa: S307


def _event_context(
    event: str,
    *,
    ref: str,
    base: str = "",
    head: str = "",
    label_name: str = "",
    labels: tuple[str, ...] = (),
    manual_population: str = "",
    population: str = "",
    path_outputs: dict[str, bool] | None = None,
    schedule_cron: str = "",
    cold_cache: bool = False,
    matrix_variant: str = "free",
) -> dict[str, Any]:
    outputs = {
        name: "false"
        for name in (
            "scripts",
            "gates",
            "android",
            "shared",
            "openspec",
            "maestro",
            "release",
            "release_policy",
        )
    }
    for name, enabled in (path_outputs or {}).items():
        outputs[name] = "true" if enabled else "false"
    outputs["population"] = population
    needs = {
        job: {"result": "success", "outputs": outputs if job == "changes" else {}}
        for job in (
            "static",
            "tests",
            "concurrency",
            "android",
            "changes",
            "quick",
            "detekt",
            "publish-allure",
        )
    }
    return {
        "github": {
            "event_name": event,
            "ref": ref,
            "ref_name": ref.removeprefix("refs/heads/"),
            "base_ref": base if event == "pull_request" else "",
            "head_ref": head if event == "pull_request" else "",
            "event": {
                "schedule": schedule_cron,
                "label": {"name": label_name},
                "pull_request": {
                    "base": {"ref": base},
                    "head": {"ref": head},
                    "labels": [{"name": label} for label in labels],
                },
            },
        },
        "needs": needs,
        "inputs": {"population": manual_population, "cold_cache": cold_cache},
        "matrix": {"variant": matrix_variant},
        "_status": "success",
    }


def _job_enabled(name: str, context: dict[str, Any]) -> bool:
    job = (_workflow().get("jobs") or {}).get(name) or {}
    condition = job.get("if")
    return True if condition is None else bool(evaluate_expression(condition, context))


def _job_env(name: str, variable: str, context: dict[str, Any]) -> object:
    job = (_workflow().get("jobs") or {}).get(name) or {}
    value = (job.get("env") or {}).get(variable)
    if value is None:
        raise AssertionError(f"{name} has no environment variable {variable}")
    return (
        evaluate_expression(value, context)
        if "${{" in str(value)
        else value
    )


def _step_enabled(job_name: str, step_name: str, context: dict[str, Any]) -> bool:
    job = (_workflow().get("jobs") or {}).get(job_name) or {}
    for step in job.get("steps") or []:
        if isinstance(step, dict) and step.get("name") == step_name:
            condition = step.get("if")
            return True if condition is None else bool(evaluate_expression(condition, context))
    raise AssertionError(f"{job_name} has no step named {step_name!r}")


def _setup_cache_disabled(job_name: str, context: dict[str, Any]) -> bool:
    job = (_workflow().get("jobs") or {}).get(job_name) or {}
    for step in job.get("steps") or []:
        if not isinstance(step, dict):
            continue
        if step.get("uses") != "./.github/actions/setup-jvm-gradle":
            continue
        value = (step.get("with") or {}).get("cache-disabled")
        if value is None:
            raise AssertionError(f"{job_name}'s setup-jvm-gradle does not pass cache-disabled")
        return bool(evaluate_expression(value, context))
    raise AssertionError(f"{job_name} has no setup-jvm-gradle step")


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

    def test_dev_pr_ignores_the_old_run_full_tests_label(self):
        for case in (
            {"label_name": "run-full-tests", "labels": []},
            {"label_name": "", "labels": ["run-full-tests"]},
            {"label_name": "run-full-tests", "labels": ["run-full-tests"]},
        ):
            with self.subTest(case=case):
                self.assert_selected(
                    "fast",
                    event="pull_request",
                    base="dev",
                    head="feature/example",
                    **case,
                )

    def test_unknown_or_missing_labels_are_ignored_on_dev_pr(self):
        for labels in (["run-device-tests"], ["run-full-tests"], [], "null", "not-json"):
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


class EventToJobContractTest(unittest.TestCase):
    def _route(
        self,
        *,
        event: str,
        ref: str,
        path_outputs: dict[str, bool] | None = None,
        **case: object,
    ) -> tuple[str, set[str], dict[str, Any]]:
        code, selected, output = select_and_validate(event=event, **case)
        self.assertEqual(0, code, output)
        self.assertIsNotNone(selected, output)
        assert selected is not None
        context = _event_context(
            event,
            ref=ref,
            base=str(case.get("base", "")),
            head=str(case.get("head", "")),
            label_name=str(case.get("label_name", "")),
            labels=tuple(case.get("labels") or ()),
            manual_population=str(case.get("manual_population", "")),
            schedule_cron=str(case.get("schedule_cron", "")),
            cold_cache=bool(case.get("cold_cache", False)),
            population=selected,
            path_outputs=path_outputs,
        )
        enabled = {
            name
            for name in (_workflow().get("jobs") or {})
            if _job_enabled(name, context)
        }
        return selected, enabled, context

    def _assert_ci_core(self, enabled: set[str]) -> None:
        self.assertIn("changes", enabled)
        self.assertIn("ci-gate", enabled)

    def test_dev_pr_runs_only_the_fast_signal_and_minimal_android_compile(self):
        selected, enabled, context = self._route(
            event="pull_request",
            ref="refs/pull/1/merge",
            base="dev",
            head="feature/example",
            labels=["run-full-tests"],
            path_outputs={"shared": True},
        )
        self.assertEqual("fast", selected)
        self._assert_ci_core(enabled)
        self.assertIn("quick", enabled)
        self.assertIn("android", enabled)
        for job in ("static", "tests", "detekt", "concurrency", "publish-allure"):
            self.assertNotIn(job, enabled)

        free = {**context, "matrix": {"variant": "free"}}
        pro = {**context, "matrix": {"variant": "pro"}}
        self.assertTrue(
            _step_enabled("android", "Compile the Android target (dev pull request)", free)
        )
        self.assertFalse(_step_enabled("android", "Compile / lint / test", free))
        self.assertFalse(
            _step_enabled("android", "Compile the Android target (dev pull request)", pro)
        )
        self.assertFalse(_step_enabled("android", "Compile / lint / test", pro))

    def test_dev_pr_runs_static_only_when_the_tooling_paths_changed(self):
        selected, enabled, _context = self._route(
            event="pull_request",
            ref="refs/pull/1/merge",
            base="dev",
            head="feature/example",
            path_outputs={"scripts": True, "gates": True},
        )
        self.assertEqual("fast", selected)
        self._assert_ci_core(enabled)
        self.assertIn("quick", enabled)
        self.assertIn("static", enabled)
        self.assertNotIn("android", enabled)
        self.assertNotIn("tests", enabled)
        self.assertNotIn("detekt", enabled)
        self.assertNotIn("concurrency", enabled)
        self.assertNotIn("publish-allure", enabled)

    def test_dev_pr_runs_static_for_a_release_toolchain_change_alone(self):
        """The release policy corpus selects the static lane by itself.

        A pull request that touches only the release toolchain (package.json,
        package-lock.json, .releaserc.json, mise.toml) sets the
        `release_policy` output and nothing else. The release-policy check
        lives inside the static job, so a static job that is skipped on the
        dev pull request path would skip the check that guards the release
        rules — silently, because the gate allows that skip.
        """

        selected, enabled, context = self._route(
            event="pull_request",
            ref="refs/pull/1/merge",
            base="dev",
            head="feature/example",
            path_outputs={"release_policy": True},
        )
        self.assertEqual("fast", selected)
        self._assert_ci_core(enabled)
        self.assertIn("static", enabled)
        self.assertTrue(
            _step_enabled(
                "static",
                "the release policy is the one semantic-release applies",
                context,
            )
        )
        # The rest of the policy is unchanged: a release-toolchain change does
        # not buy the application lanes.
        for job in ("tests", "detekt", "android", "concurrency", "publish-allure"):
            self.assertNotIn(job, enabled)

    def test_dev_tooling_only_pr_does_not_enable_a_fast_suite_or_heavy_job(self):
        _selected, enabled, _context = self._route(
            event="pull_request",
            ref="refs/pull/1/merge",
            base="dev",
            head="feature/example",
            path_outputs={"scripts": True},
        )
        self.assertIn("static", enabled)
        for job in ("tests", "detekt", "android", "concurrency", "publish-allure"):
            self.assertNotIn(job, enabled)

    def test_main_pr_runs_full_validation_regardless_of_label(self):
        for head, labels in (
            ("dev", []),
            ("dev", ["run-full-tests"]),
            ("hotfix/example", ["unrelated"]),
        ):
            with self.subTest(head=head, labels=labels):
                selected, enabled, context = self._route(
                    event="pull_request",
                    ref="refs/pull/1/merge",
                    base="main",
                    head=head,
                    labels=labels,
                    path_outputs={"shared": True},
                )
                self.assertEqual("full", selected)
                self._assert_ci_core(enabled)
                for job in ("static", "tests", "detekt", "android", "concurrency"):
                    self.assertIn(job, enabled)
                self.assertNotIn("quick", enabled)
                self.assertNotIn("publish-allure", enabled)
                self.assertEqual("true", _job_env("tests", "COVERAGE_ENABLED", context))
                self.assertTrue(_step_enabled("tests", "Slow tests ran", context))
                self.assertIn("slow", wg.load_populations()["full"])

    def test_push_dev_runs_fast_integration_without_detekt_coverage_or_allure(self):
        selected, enabled, context = self._route(
            event="push",
            ref="refs/heads/dev",
            push_branch="dev",
            path_outputs={"shared": True},
        )
        self.assertEqual("fast", selected)
        self._assert_ci_core(enabled)
        for job in ("static", "tests", "android", "concurrency"):
            self.assertIn(job, enabled)
        for job in ("detekt", "quick", "publish-allure"):
            self.assertNotIn(job, enabled)
        self.assertEqual("false", _job_env("tests", "COVERAGE_ENABLED", context))
        self.assertNotIn("slow", wg.population_tags("fast"))

    def test_push_main_runs_minimal_exact_sha_post_merge_gate(self):
        selected, enabled, context = self._route(
            event="push",
            ref="refs/heads/main",
            push_branch="main",
            path_outputs={"shared": True},
        )
        self.assertEqual("fast", selected)
        self._assert_ci_core(enabled)
        for job in ("static", "tests", "android", "concurrency"):
            self.assertIn(job, enabled)
        for job in ("detekt", "quick", "publish-allure"):
            self.assertNotIn(job, enabled)
        self.assertEqual("false", _job_env("tests", "COVERAGE_ENABLED", context))
        self.assertNotIn("slow", wg.population_tags("fast"))

    def test_schedule_runs_full_with_coverage_and_allure_publication(self):
        selected, enabled, context = self._route(
            event="schedule",
            ref="refs/heads/main",
        )
        self.assertEqual("full", selected)
        self._assert_ci_core(enabled)
        for job in ("static", "tests", "detekt", "android", "concurrency", "publish-allure"):
            self.assertIn(job, enabled)
        self.assertNotIn("quick", enabled)
        self.assertEqual("true", _job_env("tests", "COVERAGE_ENABLED", context))
        self.assertFalse(_setup_cache_disabled("tests", context))

    def test_weekly_schedule_is_a_full_cold_run(self):
        selected, enabled, context = self._route(
            event="schedule",
            ref="refs/heads/main",
            schedule_cron="0 6 * * 0",
        )
        self.assertEqual("full", selected)
        self._assert_ci_core(enabled)
        for job in ("static", "tests", "detekt", "android", "concurrency", "publish-allure"):
            self.assertIn(job, enabled)
        self.assertNotIn("quick", enabled)
        for job in ("detekt", "tests", "concurrency", "android"):
            with self.subTest(job=job):
                self.assertTrue(_setup_cache_disabled(job, context))

    def test_manual_dispatch_runs_full_and_can_request_a_cold_run(self):
        selected, enabled, context = self._route(
            event="workflow_dispatch",
            ref="refs/heads/dev",
            manual_population="full",
            cold_cache=True,
        )
        self.assertEqual("full", selected)
        self._assert_ci_core(enabled)
        for job in ("static", "tests", "detekt", "android", "concurrency", "publish-allure"):
            self.assertIn(job, enabled)
        self.assertNotIn("quick", enabled)
        self.assertEqual("true", _job_env("tests", "COVERAGE_ENABLED", context))
        for job in ("detekt", "tests", "concurrency", "android"):
            with self.subTest(job=job):
                self.assertTrue(_setup_cache_disabled(job, context))

    def test_ordinary_events_keep_the_cache(self):
        _selected, _enabled, context = self._route(
            event="pull_request",
            ref="refs/pull/1/merge",
            base="main",
            head="dev",
            path_outputs={"shared": True},
        )
        for job in ("detekt", "tests", "concurrency", "android"):
            with self.subTest(job=job):
                self.assertFalse(_setup_cache_disabled(job, context))

    def test_pro_detekt_is_absent_from_short_dev_paths_and_present_on_release_paths(self):
        cases = (
            (
                "dev pull request",
                dict(
                    event="pull_request",
                    ref="refs/pull/1/merge",
                    base="dev",
                    head="feature/example",
                    path_outputs={"shared": True},
                ),
                False,
            ),
            (
                "dev push",
                dict(event="push", ref="refs/heads/dev", push_branch="dev", path_outputs={"shared": True}),
                False,
            ),
            (
                "main pull request",
                dict(
                    event="pull_request",
                    ref="refs/pull/1/merge",
                    base="main",
                    head="dev",
                    path_outputs={"shared": True},
                ),
                True,
            ),
            (
                "main push",
                dict(event="push", ref="refs/heads/main", push_branch="main", path_outputs={"shared": True}),
                True,
            ),
            (
                "schedule",
                dict(event="schedule", ref="refs/heads/main", schedule_cron="0 1 * * *"),
                True,
            ),
            (
                "manual",
                dict(event="workflow_dispatch", ref="refs/heads/dev", manual_population="full"),
                True,
            ),
        )
        for label, route, expected in cases:
            with self.subTest(path=label):
                _selected, _enabled, context = self._route(**route)
                pro = {**context, "matrix": {"variant": "pro"}}
                self.assertEqual(
                    expected,
                    _step_enabled("android", "Gradle (pro detekt)", pro),
                )


class PathFilterAndTriggerContractTest(unittest.TestCase):
    def test_the_catch_all_filter_and_output_are_gone(self):
        changes = (_workflow().get("jobs") or {}).get("changes") or {}
        self.assertNotIn("all", changes.get("outputs") or {})

        filters_text = ""
        for step in changes.get("steps") or []:
            if isinstance(step, dict) and step.get("uses") == "dorny/paths-filter@v3":
                filters_text = str((step.get("with") or {}).get("filters") or "")
        self.assertTrue(filters_text)
        parsed = yaml.safe_load(filters_text) or {}
        self.assertNotIn("all", parsed)
        self.assertNotIn("- '**'", filters_text)

    def test_no_job_checks_the_removed_all_output(self):
        text = WORKFLOW.read_text(encoding="utf-8")
        self.assertNotIn("needs.changes.outputs.all", text)
        self.assertNotIn("- '**'", text)

    def test_the_run_full_tests_label_is_gone(self):
        self.assertNotIn("run-full-tests", WORKFLOW.read_text(encoding="utf-8"))

    def test_the_cold_schedule_and_manual_input_exist(self):
        workflow = _workflow()
        triggers = workflow.get("on")
        if not isinstance(triggers, dict):
            triggers = workflow.get(True) or {}

        crons = [item.get("cron") for item in triggers.get("schedule") or []]
        self.assertIn("0 1 * * *", crons)
        self.assertIn("0 6 * * 0", crons)

        cold = ((triggers.get("workflow_dispatch") or {}).get("inputs") or {}).get("cold_cache")
        self.assertIsNotNone(cold)
        self.assertEqual("boolean", cold.get("type"))
        self.assertIs(False, cold.get("default"))

    def test_pull_request_does_not_wait_for_a_label_event(self):
        workflow = _workflow()
        triggers = workflow.get("on")
        if not isinstance(triggers, dict):
            triggers = workflow.get(True) or {}
        pull_request = triggers.get("pull_request") or {}
        self.assertNotIn("labeled", pull_request.get("types") or [])


class ColdCacheActionContractTest(unittest.TestCase):
    ACTION = ROOT / ".github" / "actions" / "setup-jvm-gradle" / "action.yml"

    def _action(self) -> dict:
        return yaml.safe_load(self.ACTION.read_text(encoding="utf-8")) or {}

    def test_cache_disabled_input_defaults_to_false(self):
        inputs = self._action().get("inputs") or {}
        disabled = inputs.get("cache-disabled") or {}
        self.assertIsNotNone(disabled)
        self.assertEqual("false", str(disabled.get("default")))

    def test_setup_gradle_receives_the_switch(self):
        steps = (self._action().get("runs") or {}).get("steps") or []
        for step in steps:
            if str(step.get("uses") or "").startswith("gradle/actions/setup-gradle@"):
                self.assertEqual(
                    "${{ inputs.cache-disabled }}",
                    (step.get("with") or {}).get("cache-disabled"),
                )
                return
        self.fail("setup-jvm-gradle has no setup-gradle step")

    def test_robolectric_cache_steps_respect_the_switch(self):
        steps = (self._action().get("runs") or {}).get("steps") or []
        by_name = {str(step.get("name")): step for step in steps if step.get("name")}
        restore = by_name.get("Restore the Robolectric android-all jars") or {}
        save = by_name.get("Save the Robolectric android-all jars") or {}
        self.assertIn("inputs.cache-disabled", str(restore.get("if") or ""))
        self.assertIn("inputs.cache-disabled", str(save.get("if") or ""))
        self.assertIn("github.ref == 'refs/heads/main'", str(save.get("if") or ""))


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

    def test_every_consumer_defines_the_same_base_expression(self):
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
        self.assertEqual(3, len(consumers), consumers)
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
        self.assertIn("scripts/check-buf-breaking.py", runs)

    def test_no_step_compares_against_the_last_commit_of_the_push(self):
        """`HEAD^` names one commit; a push is a range of commits.

        A push of two commits whose first one breaks the schema has to be
        compared as a whole, so the base a push names is the revision the
        branch was at before the push — `github.event.before`.
        """
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertNotIn('base="HEAD^"', workflow)
        for job_name, job in (_workflow().get("jobs") or {}).items():
            if not isinstance(job, dict):
                continue
            for step in job.get("steps") or []:
                if not isinstance(step, dict):
                    continue
                if "scripts/check-buf-breaking.py" not in str(step.get("run") or ""):
                    continue
                expression = str((step.get("env") or {}).get("SGATE_BASE_REF") or "")
                self.assertIn("github.event.before", expression)
                self.assertIn("github.base_ref", expression)
                return
        self.fail("the Buf gate step was not found")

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
