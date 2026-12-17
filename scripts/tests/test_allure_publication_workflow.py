"""Tests for the publication workflow of `.github/workflows/ci.yml`.

The publication is a sequence of steps in one file, and the file is the
workflow: the steps are not called by anything, they are *run* by GitHub
Actions. A unit test of the helpers cannot say whether the workflow calls
them in the right order, on the right event, with the right permissions —
so this module reads the workflow and pins those properties.

What is pinned, and why each of them matters:

* **the order of the CNAME steps** — the custom domain lives in a file at
  the root of the `gh-pages` branch, and the deploy replaces the branch
  contents with the publish tree. A CNAME that is captured *after* the tree
  changed is a capture of the wrong tree, and a CNAME that is restored after
  the deploy is restored into a branch that has already been published.
  The capture comes first, the restore before the deploy, and the check
  after it;
* **the links are posted on a push only** — a scheduled run publishes the
  tip of the default branch, and the pull request that merged that commit
  is long closed. Its marker comment would be taken over by a run that has
  nothing to do with it;
* **the link step is advisory** — a report that was published must not be
  un-published because a comment did not post;
* **the permissions are minimal and sufficient** — the job writes the
  branch, comments on issues, reads the Pages address and reads the pull
  request. It does not administer the repository, and it does not write
  anywhere else;
* **a re-run is a different publication** — the run attempt is part of the
  publication identity, so a re-run of the same workflow run does not
  collide with the publication it repeats.

Every assertion is about the file as it is, in this repository. A test that
asserts a synthetic workflow proves that the parser reads what it claims to
read, and nothing about the workflow this repository runs.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/ci.yml"

#: The job that publishes the report.
JOB = "publish-allure"


def _workflow() -> dict:
    return yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}


def _job() -> dict:
    jobs = _workflow().get("jobs") or {}
    return jobs.get(JOB) or {}


def _steps() -> list[dict]:
    return list(_job().get("steps") or [])


#: The job that judges the leaves.
GATE_JOB = "ci-gate"


def _gate_job() -> dict:
    jobs = _workflow().get("jobs") or {}
    return jobs.get(GATE_JOB) or {}


def _gate_run() -> str:
    steps = list(_gate_job().get("steps") or [])
    return str((steps[0].get("run") or "") if steps else "")


GATE_RESULT_ENV = (
    "STATIC",
    "TESTS",
    "CONCURRENCY",
    "ANDROID",
    "CHANGES",
    "QUICK",
    "DETEKT",
    "TOOLCHAIN",
    "ALLURE",
)
#: The outputs of the path filter that the gate reads. They are not job
#: results: a missing one is an empty answer, not a missing verdict.
GATE_OUTPUT_ENV = ("BUILD",)
GATE_DEFAULT_RESULTS = {
    "STATIC": "skipped",
    "TESTS": "skipped",
    "CONCURRENCY": "skipped",
    "ANDROID": "skipped",
    "CHANGES": "success",
    "QUICK": "success",
    "DETEKT": "skipped",
    "TOOLCHAIN": "skipped",
    "ALLURE": "skipped",
}
GATE_DEFAULT_OUTPUTS = {
    # The BUILD filter did not match: the toolchain lane is not selected.
    "BUILD": "false",
}


def _run_gate_script(
    *,
    omit: tuple[str, ...] = (),
    **overrides: str,
) -> subprocess.CompletedProcess[str]:
    environment = {
        key: value
        for key, value in os.environ.items()
        if key not in GATE_RESULT_ENV
        and key not in GATE_OUTPUT_ENV
        and key not in ("GITHUB_EVENT_NAME", "GITHUB_REF", "GITHUB_BASE_REF")
    }
    environment["GITHUB_EVENT_NAME"] = "pull_request"
    environment["GITHUB_REF"] = "refs/pull/1/merge"
    environment["GITHUB_BASE_REF"] = "dev"
    environment.update(GATE_DEFAULT_RESULTS)
    environment.update(GATE_DEFAULT_OUTPUTS)
    environment.update({key: str(value) for key, value in overrides.items()})
    for name in omit:
        environment.pop(name, None)
    return subprocess.run(
        ["bash", "-c", _gate_run()],
        env=environment,
        capture_output=True,
        text=True,
        check=False,
    )


def _index_of(name: str) -> int:
    """The position of the step with that name."""
    for index, step in enumerate(_steps()):
        if step.get("name") == name:
            return index
    raise AssertionError(f"the workflow has no step named {name!r}")


def _step(name: str) -> dict:
    return _steps()[_index_of(name)]


def _run_of(name: str) -> str:
    return str(_step(name).get("run") or "")


def _condition_of(name: str) -> str:
    return str(_step(name).get("if") or "")


class JobShapeTest(unittest.TestCase):
    """The job itself: when it runs and with what permissions."""

    def test_the_job_does_not_publish_on_a_push_to_the_integration_branch(self):
        condition = str(_job().get("if") or "")
        self.assertNotIn("github.event_name == 'push'", condition)

    def test_the_job_publishes_on_the_schedule_and_on_a_manual_run(self):
        condition = str(_job().get("if") or "")
        self.assertIn("github.event_name == 'schedule'", condition)
        self.assertIn("github.event_name == 'workflow_dispatch'", condition)

    def test_the_job_waits_for_the_tests_it_publishes_the_results_of(self):
        needs = _job().get("needs") or []
        self.assertIn("tests", needs)
        condition = str(_job().get("if") or "")
        self.assertIn("needs.tests.result != 'skipped'", condition)

    def test_the_permissions_are_the_ones_the_publication_needs(self):
        permissions = _job().get("permissions") or {}
        self.assertEqual("write", permissions.get("contents"))
        self.assertEqual("read", permissions.get("actions"))
        self.assertEqual("write", permissions.get("issues"))
        self.assertEqual("read", permissions.get("pages"))
        self.assertEqual("write", permissions.get("pull-requests"))

    def test_the_job_may_write_the_comment_on_the_pull_request(self):
        # The link goes on the merged pull request, and a comment on a pull
        # request is not a comment on an issue: the token may not write it
        # without the scope of a pull request. The API answers 403 with
        # `issues: write` alone, and the publication says nothing about the
        # report it published.
        permissions = _job().get("permissions") or {}
        self.assertEqual("write", permissions.get("pull-requests"))
        self.assertIn(
            "scripts/ci/allure_report_link.py",
            _run_of("Link the report on the merged PR and on the issues it closes (advisory)"),
        )

    def test_the_job_may_read_the_deployments_the_check_after_the_deploy_reads(self):
        # The check after the deploy learns the published commit from the
        # Pages deployments, and the API answers 403 without this scope. The
        # scope is named in the job, the reader is named in the step: a check
        # that reads the deployments and a job that may not read them are two
        # halves of one contract.
        permissions = _job().get("permissions") or {}
        self.assertEqual("read", permissions.get("deployments"))
        self.assertIn(
            "scripts/ci/allure_deploy.py",
            _run_of("The custom domain CNAME survived the deploy"),
        )

    def test_the_permissions_are_exactly_the_ones_the_publication_needs(self):
        # The whole set, not the write scopes alone: a scope that is missing
        # is a scope nobody notices until the API answers 403 in the middle
        # of a publication.
        permissions = _job().get("permissions") or {}
        self.assertEqual(
            {
                "contents": "write",
                "actions": "read",
                "issues": "write",
                "pages": "read",
                "pull-requests": "write",
                "deployments": "read",
            },
            permissions,
        )

    def test_the_job_writes_nothing_else(self):
        permissions = _job().get("permissions") or {}
        writable = {name for name, level in permissions.items() if level == "write"}
        self.assertEqual({"contents", "issues", "pull-requests"}, writable)

    def test_the_job_never_administers_the_repository(self):
        permissions = _job().get("permissions") or {}
        self.assertNotIn("administration", permissions)
        self.assertNotIn("workflows", permissions)
        self.assertNotIn("packages", permissions)
        self.assertNotIn("id-token", permissions)


class StepOrderTest(unittest.TestCase):
    """The order the CNAME is captured, restored and checked in."""

    def test_the_cname_is_captured_before_the_tree_is_changed(self):
        capture = _index_of("Capture the custom domain CNAME")
        drop = _index_of("Drop the legacy root reports")
        self.assertLess(capture, drop)

    def test_the_cname_is_restored_into_the_publish_tree_before_the_deploy(self):
        preserve = _index_of("Preserve custom domain CNAME")
        deploy = _index_of("Publish Allure report to GitHub Pages")
        self.assertLess(preserve, deploy)

    def test_the_publish_tree_is_checked_before_the_deploy(self):
        check = _index_of("The custom domain CNAME is still in the publish tree")
        deploy = _index_of("Publish Allure report to GitHub Pages")
        self.assertLess(check, deploy)

    def test_the_deployed_branch_is_checked_after_the_deploy(self):
        deploy = _index_of("Publish Allure report to GitHub Pages")
        survived = _index_of("The custom domain CNAME survived the deploy")
        self.assertLess(deploy, survived)

    def test_the_state_is_validated_before_the_deploy(self):
        validate = _index_of("Validate publication state before deploy")
        deploy = _index_of("Publish Allure report to GitHub Pages")
        self.assertLess(validate, deploy)

    def test_the_links_are_posted_after_the_report_is_published(self):
        deploy = _index_of("Publish Allure report to GitHub Pages")
        link = _index_of(
            "Link the report on the merged PR and on the issues it closes (advisory)"
        )
        self.assertLess(deploy, link)


class PostDeployCheckTest(unittest.TestCase):
    """The check that reads the branch back after the deploy."""

    def test_the_check_waits_for_the_deployed_revision(self):
        run = _run_of("The custom domain CNAME survived the deploy")
        self.assertIn("allure_deploy.py verify-cname", run)

    def test_the_check_names_the_deployment_by_its_identifier(self):
        # The deployment of this publication is the one whose identifier the
        # snapshot taken before the deploy does not name. A moment cannot do
        # that: the API answers `created_at` with a second of precision.
        run = _run_of("The custom domain CNAME survived the deploy")
        self.assertIn("--snapshot-file deployments.before.json", run)
        self.assertNotIn("--since", run)

    def test_the_check_is_about_the_branch_that_was_published(self):
        run = _run_of("The custom domain CNAME survived the deploy")
        self.assertIn("--branch gh-pages", run)

    def test_the_check_compares_against_the_captured_cname(self):
        run = _run_of("The custom domain CNAME survived the deploy")
        self.assertIn("--expected-file cname.expected", run)

    def test_the_deployments_are_snapshotted_before_the_deploy(self):
        snapshot = _index_of("Snapshot the Pages deployments")
        deploy = _index_of("Publish Allure report to GitHub Pages")
        self.assertLess(snapshot, deploy)
        run = _run_of("Snapshot the Pages deployments")
        self.assertIn("allure_deploy.py snapshot-deployments", run)
        self.assertIn("--output deployments.before.json", run)

    def test_the_deploy_start_is_marked_before_the_deploy(self):
        mark = _index_of("Mark deploy start")
        deploy = _index_of("Publish Allure report to GitHub Pages")
        self.assertLess(mark, deploy)
        self.assertIn("ts=", _run_of("Mark deploy start"))

    def test_the_check_is_bound_to_the_publication_that_is_verified(self):
        condition = _condition_of("The custom domain CNAME survived the deploy")
        self.assertIn("steps.decide.outputs.action == 'publish'", condition)


class ReportLinkStepTest(unittest.TestCase):
    """The step that posts the links."""

    def test_the_links_are_posted_on_a_push_only(self):
        condition = _condition_of(
            "Link the report on the merged PR and on the issues it closes (advisory)"
        )
        self.assertIn("github.event_name == 'push'", condition)
        self.assertNotIn("schedule", condition)

    def test_the_links_are_posted_for_a_publication_only(self):
        condition = _condition_of(
            "Link the report on the merged PR and on the issues it closes (advisory)"
        )
        self.assertIn("steps.decide.outputs.action == 'publish'", condition)

    def test_the_step_is_advisory(self):
        step = _step("Link the report on the merged PR and on the issues it closes (advisory)")
        self.assertIs(True, step.get("continue-on-error"))

    def test_the_step_runs_the_helper(self):
        run = _run_of("Link the report on the merged PR and on the issues it closes (advisory)")
        self.assertIn("allure_report_link.py", run)


class PublicationIdentityTest(unittest.TestCase):
    """A re-run is a publication of its own."""

    def test_the_run_attempt_is_part_of_the_artifact_name(self):
        env = _job().get("env") or {}
        self.assertIn("github.run_attempt", str(env.get("ALLURE_PAGES_INPUT") or ""))

    def test_the_decision_carries_the_run_attempt(self):
        step = _step("Decide publication state")
        self.assertIn("--run-attempt", str(step.get("run") or ""))
        self.assertIn("github.run_attempt", str((step.get("env") or {}).get("RUN_ATTEMPT") or ""))

    def test_the_published_state_carries_the_run_attempt(self):
        step = _step("Apply publication state (monotonic/idempotent)")
        self.assertIn("--run-attempt", str(step.get("run") or ""))
        self.assertIn("github.run_attempt", str((step.get("env") or {}).get("RUN_ATTEMPT") or ""))


class ReportBuildTest(unittest.TestCase):
    """The report is built by this repository, not by a third-party action.

    The action this replaced was a Docker action: the runner rebuilt its
    image on every run, from a floating base image, and the image
    downloaded the Allure CLI from Maven Central without a retry. An HTTP
    429 there failed the job on 2026-11-19.
    """

    def test_no_third_party_action_builds_the_report(self):
        for step in _steps():
            self.assertNotIn("simple-elf/allure-report-action", str(step.get("uses") or ""))

    def test_the_cli_is_installed_by_the_helper(self):
        run = _run_of("Install the Allure CLI (pinned)")
        self.assertIn("allure_report_build.py install", run)

    def test_the_report_is_built_by_the_helper(self):
        run = _run_of("Build Allure report for Pages")
        self.assertIn("allure_report_build.py build", run)
        self.assertIn("--gh-pages-dir gh-pages", run)
        self.assertIn("--history-dir allure-history", run)

    def test_the_java_the_cli_needs_is_there_before_the_report_is_built(self):
        java = _index_of("Set up Java for the Allure CLI")
        install = _index_of("Install the Allure CLI (pinned)")
        build = _index_of("Build Allure report for Pages")
        self.assertLess(java, install)
        self.assertLess(install, build)

    def test_the_build_runs_only_for_a_publication(self):
        condition = _condition_of("Build Allure report for Pages")
        self.assertIn("steps.decide.outputs.action == 'publish'", condition)

    def test_nothing_takes_the_tree_back_from_root(self):
        # The action ran as root and left the tree owned by root; the helper
        # runs as the runner user, so the chown that repaired it is gone.
        for step in _steps():
            self.assertNotIn("sudo chown", str(step.get("run") or ""))


class GateScriptTest(unittest.TestCase):
    """The gate is a shell script, and a shell script can be wrong.

    The gate reads the results of the leaves from the environment and judges
    them. The judgement lives in a `case`, and a `case` that is closed with
    `done` instead of `esac` is a syntax error: the step fails, and the gate
    fails with it — a green repository, a red gate. The script is therefore
    parsed and executed here, with the results of the leaves as input.
    """

    def _run_gate(
        self,
        *,
        omit: tuple[str, ...] = (),
        **overrides: str,
    ) -> subprocess.CompletedProcess:
        return _run_gate_script(omit=omit, **overrides)

    def _assert_passes(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def _assert_fails(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)

    def test_the_gate_script_is_a_valid_shell_script(self):
        result = subprocess.run(
            ["bash", "-n", "-c", _gate_run()],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stderr)

    def test_a_green_run_passes_the_gate(self):
        result = self._run_gate(ALLURE="success")
        self._assert_passes(result)

    def test_a_failed_publication_does_not_fail_the_gate(self):
        result = self._run_gate(ALLURE="failure")
        self._assert_passes(result)
        self.assertIn("::warning::the Allure report was not published", result.stdout)

    def test_a_cancelled_publication_fails_the_gate(self):
        result = self._run_gate(ALLURE="cancelled")
        self._assert_fails(result)
        self.assertIn("FAILED: the Allure publication was", result.stdout)

    def test_a_failed_leaf_fails_the_gate(self):
        result = self._run_gate(STATIC="failure", ALLURE="success")
        self._assert_fails(result)
        self.assertIn("FAILED: failure", result.stdout)

    def test_fast_dev_pr_allows_heavy_and_path_filtered_jobs_to_skip(self):
        for job in ("STATIC", "TESTS", "ANDROID", "DETEKT", "CONCURRENCY", "TOOLCHAIN"):
            with self.subTest(job=job):
                self._assert_passes(self._run_gate(**{job: "skipped"}))
                self._assert_fails(self._run_gate(**{job: "failure"}))
                self._assert_fails(self._run_gate(**{job: "cancelled"}))

    def test_a_build_pull_request_must_have_compiled(self):
        # A version bump is the one change the affected-test selector cannot
        # see: no source file changed, so the ordinary lanes compile nothing
        # and the gate would be green on a toolchain that does not build.
        for result in ("skipped", "failure", "cancelled"):
            with self.subTest(result=result):
                outcome = self._run_gate(BUILD="true", TOOLCHAIN=result)
                self._assert_fails(outcome)
                self.assertIn("toolchain pull request", outcome.stdout)

    def test_a_compiled_build_pull_request_passes_the_gate(self):
        self._assert_passes(self._run_gate(BUILD="true", TOOLCHAIN="success"))

    def test_a_pull_request_that_changes_nothing_but_the_build_may_skip_it(self):
        self._assert_passes(self._run_gate(BUILD="false", TOOLCHAIN="skipped"))

    def test_fast_dev_pr_requires_quick_signal(self):
        self._assert_fails(self._run_gate(QUICK="skipped"))
        self._assert_fails(self._run_gate(QUICK="failure"))

    def test_non_filtered_events_require_unconditional_leaves(self):
        scenarios = (
            {
                "GITHUB_EVENT_NAME": "pull_request",
                "GITHUB_REF": "refs/pull/1/merge",
                "GITHUB_BASE_REF": "main",
                "required": ("STATIC", "TESTS", "CONCURRENCY", "ANDROID", "DETEKT"),
                "optional": ("QUICK",),
            },
            {
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/dev",
                "GITHUB_BASE_REF": "",
                "required": ("STATIC", "TESTS", "CONCURRENCY", "ANDROID"),
                "optional": ("QUICK", "DETEKT"),
            },
            {
                "GITHUB_EVENT_NAME": "schedule",
                "GITHUB_REF": "refs/heads/main",
                "GITHUB_BASE_REF": "",
                "required": ("STATIC", "TESTS", "CONCURRENCY", "ANDROID", "DETEKT"),
                "optional": ("QUICK",),
            },
            {
                "GITHUB_EVENT_NAME": "workflow_dispatch",
                "GITHUB_REF": "refs/heads/dev",
                "GITHUB_BASE_REF": "",
                "required": ("STATIC", "TESTS", "CONCURRENCY", "ANDROID", "DETEKT"),
                "optional": ("QUICK",),
            },
        )
        for scenario in scenarios:
            environment = {
                key: "success"
                for key in ("STATIC", "TESTS", "CONCURRENCY", "ANDROID", "DETEKT", "CHANGES")
            }
            environment["QUICK"] = "skipped"
            environment["ALLURE"] = "skipped"
            environment.update({key: value for key, value in scenario.items() if key not in ("required", "optional")})
            with self.subTest(event=scenario["GITHUB_EVENT_NAME"]):
                self._assert_passes(self._run_gate(**environment))
                for job in scenario["required"]:
                    with self.subTest(event=scenario["GITHUB_EVENT_NAME"], job=job):
                        self._assert_fails(self._run_gate(**{**environment, job: "skipped"}))
                for job in scenario["optional"]:
                    with self.subTest(event=scenario["GITHUB_EVENT_NAME"], job=job):
                        self._assert_passes(self._run_gate(**{**environment, job: "skipped"}))

    def test_unexpected_event_or_branch_fails_the_gate(self):
        for scenario in (
            {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_BASE_REF": "release"},
            {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/feature"},
            {"GITHUB_EVENT_NAME": "issues"},
        ):
            with self.subTest(scenario=scenario):
                self._assert_fails(self._run_gate(**scenario))

    def test_fast_dev_pr_requires_changes_and_judges_skipped_concurrency(self):
        for result in ("skipped", "failure", "cancelled"):
            with self.subTest(job="CHANGES", result=result):
                self._assert_fails(self._run_gate(CHANGES=result))
        self._assert_fails(self._run_gate(omit=("CHANGES",)))

        self._assert_passes(self._run_gate(CONCURRENCY="skipped"))
        for result in ("failure", "cancelled"):
            with self.subTest(job="CONCURRENCY", result=result):
                self._assert_fails(self._run_gate(CONCURRENCY=result))
        self._assert_fails(self._run_gate(omit=("CONCURRENCY",)))

    def test_any_missing_job_result_fails_the_gate(self):
        for job in GATE_RESULT_ENV:
            with self.subTest(job=job):
                self._assert_fails(self._run_gate(omit=(job,)))

    def test_post_merge_requires_every_release_critical_leaf_to_succeed(self):
        successful = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/main",
            "STATIC": "success",
            "TESTS": "success",
            "CONCURRENCY": "success",
            "ANDROID": "success",
            "CHANGES": "success",
            "QUICK": "skipped",
            "DETEKT": "skipped",
            "ALLURE": "skipped",
        }
        for job in ("STATIC", "TESTS", "CONCURRENCY", "ANDROID", "CHANGES"):
            for result in ("skipped", "failure", "cancelled"):
                with self.subTest(job=job, result=result):
                    outcome = self._run_gate(**{**successful, job: result})
                    self._assert_fails(outcome)
            with self.subTest(job=job, result="missing"):
                outcome = self._run_gate(omit=(job,), **successful)
                self._assert_fails(outcome)

    def test_post_merge_requires_release_critical_leaves_to_succeed(self):
        result = self._run_gate(
            GITHUB_EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            STATIC="success",
            TESTS="skipped",
            CONCURRENCY="success",
            ANDROID="success",
            CHANGES="success",
            QUICK="skipped",
            DETEKT="skipped",
            ALLURE="skipped",
        )
        self._assert_fails(result)
        self.assertIn(
            "post-merge release gate expected success, got skipped",
            result.stdout,
        )

    def test_post_merge_passes_with_release_critical_leaves_successful(self):
        result = self._run_gate(
            GITHUB_EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            STATIC="success",
            TESTS="success",
            CONCURRENCY="success",
            ANDROID="success",
            CHANGES="success",
            QUICK="skipped",
            DETEKT="skipped",
            ALLURE="skipped",
        )
        self._assert_passes(result)

    def test_post_merge_accepts_skipped_quick_and_detekt_separately(self):
        for job, other in (("QUICK", "DETEKT"), ("DETEKT", "QUICK")):
            with self.subTest(job=job):
                result = self._run_gate(
                    GITHUB_EVENT_NAME="push",
                    GITHUB_REF="refs/heads/main",
                    STATIC="success",
                    TESTS="success",
                    CONCURRENCY="success",
                    ANDROID="success",
                    CHANGES="success",
                    ALLURE="skipped",
                    **{job: "skipped", other: "success"},
                )
                self._assert_passes(result)

    def test_post_merge_judges_allure_as_advisory_but_not_cancelled(self):
        base = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/main",
            "STATIC": "success",
            "TESTS": "success",
            "CONCURRENCY": "success",
            "ANDROID": "success",
            "CHANGES": "success",
            "QUICK": "skipped",
            "DETEKT": "skipped",
        }
        failed = self._run_gate(ALLURE="failure", **base)
        self._assert_passes(failed)
        self.assertIn("::warning::the Allure report was not published", failed.stdout)
        self._assert_fails(self._run_gate(ALLURE="cancelled", **base))

    def test_post_merge_still_fails_on_a_failed_optional_leaf(self):
        result = self._run_gate(
            GITHUB_EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            STATIC="success",
            TESTS="success",
            CONCURRENCY="success",
            ANDROID="success",
            CHANGES="success",
            QUICK="skipped",
            DETEKT="failure",
            ALLURE="skipped",
        )
        self._assert_fails(result)
        self.assertIn("FAILED: failure", result.stdout)


class AdvisoryPublicationTest(unittest.TestCase):
    """The publication does not block a merge or a release.

    A report that could not be published says nothing about the commit, and
    the gate that blocks merges and releases must not fall for it.
    """

    def test_the_publication_does_not_fail_the_run(self):
        self.assertIs(True, _job().get("continue-on-error"))

    def test_the_gate_judges_the_publication_apart(self):
        env = (list(_gate_job().get("steps") or [])[0].get("env") or {})
        self.assertIn("ALLURE", env)
        self.assertIn("needs.publish-allure.result", str(env.get("ALLURE") or ""))

    def test_a_failed_publication_is_reported_and_does_not_fail_the_gate(self):
        result = _run_gate_script(ALLURE="failure")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("::warning::the Allure report was not published", result.stdout)

    def test_a_cancelled_publication_fails_the_gate(self):
        result = _run_gate_script(ALLURE="cancelled")
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("FAILED: the Allure publication was", result.stdout)

    def test_the_gate_still_fails_on_a_failed_leaf(self):
        result = _run_gate_script(STATIC="failure")
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("FAILED: failure", result.stdout)

    def test_the_gate_still_waits_for_the_publication(self):
        self.assertIn("publish-allure", list(_gate_job().get("needs") or []))


if __name__ == "__main__":
    unittest.main()
