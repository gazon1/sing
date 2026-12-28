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
import tempfile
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


#: The environment the policy step reads the event from.
POLICY_ENV = ("EVENT", "BASE", "REF", "BUILD", "SYNC_DATABASE")

#: The action that aggregates the leaves, pinned to the commit of its release.
AGGREGATOR = "re-actors/alls-green"


def _gate_steps() -> list[dict]:
    return list(_gate_job().get("steps") or [])


def _gate_step(step_id: str) -> dict:
    for step in _gate_steps():
        if step.get("id") == step_id:
            return step
    raise AssertionError(f"the gate has no step with the id {step_id!r}")


def _policy_run() -> str:
    return str(_gate_step("policy").get("run") or "")


def _aggregation_step() -> dict:
    for step in _gate_steps():
        if str(step.get("uses") or "").startswith(f"{AGGREGATOR}@"):
            return step
    raise AssertionError(f"the gate does not aggregate with {AGGREGATOR}")


def _run_policy(
    *,
    event: str = "pull_request",
    base: str = "dev",
    ref: str = "refs/pull/1/merge",
    build: str = "false",
    sync_database: str = "false",
) -> tuple[subprocess.CompletedProcess, str]:
    """Run the policy step and read the skips it allows.

    The step is a shell script, so it is run here with the event it reads:
    a case that is closed with done instead of esac is a syntax error, and a
    syntax error in the gate is a green repository and a red gate.
    """
    environment = {
        key: value
        for key, value in os.environ.items()
        if key not in POLICY_ENV and key != "GITHUB_OUTPUT"
    }
    environment["EVENT"] = event
    environment["BASE"] = base
    environment["REF"] = ref
    environment["BUILD"] = build
    environment["SYNC_DATABASE"] = sync_database
    with tempfile.TemporaryDirectory() as directory:
        output = pathlib.Path(directory) / "output"
        output.write_text("", encoding="utf-8")
        environment["GITHUB_OUTPUT"] = str(output)
        result = subprocess.run(
            ["bash", "-c", _policy_run()],
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )
        skips = ""
        for line in output.read_text(encoding="utf-8").splitlines():
            if line.startswith("allowed_skips="):
                skips = line.split("=", 1)[1].strip()
    return result, skips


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


class GatePolicyTest(unittest.TestCase):
    """The gate says which jobs the event may leave out — and it says it by running.

    The judgement of the leaves is done by the aggregation action; the policy
    of the leaves is done by a shell script in the same job, and that script
    is executed here with the event it reads. A script that answers the wrong
    question is a gate that accepts a commit it should not.
    """

    def _assert_passes(self, result: subprocess.CompletedProcess) -> None:
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def _assert_fails(self, result: subprocess.CompletedProcess) -> None:
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)

    def test_the_policy_script_is_a_valid_shell_script(self):
        result = subprocess.run(
            ["bash", "-n", "-c", _policy_run()],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stderr)

    def test_a_pull_request_to_dev_may_leave_out_the_slow_lanes(self):
        result, skips = _run_policy(event="pull_request", base="dev")
        self._assert_passes(result)
        self.assertEqual(
            {"static", "tests", "concurrency", "android", "detekt", "toolchain", "sync-database"},
            set(skips.split(",")) - {""},
        )

    def test_a_pull_request_to_main_may_leave_out_the_fast_lane_only(self):
        result, skips = _run_policy(event="pull_request", base="main")
        self._assert_passes(result)
        self.assertEqual({"quick", "toolchain"}, set(skips.split(",")) - {""})

    def test_a_push_may_leave_out_the_fast_lane_and_the_detekt_lane(self):
        for ref in ("refs/heads/dev", "refs/heads/main"):
            with self.subTest(ref=ref):
                result, skips = _run_policy(event="push", base="", ref=ref)
                self._assert_passes(result)
                self.assertEqual(
                    {"quick", "detekt", "toolchain", "pr-title", "sync-database"},
                    set(skips.split(",")) - {""},
                )

    def test_a_schedule_or_a_manual_run_may_leave_out_the_fast_lane_and_the_title(self):
        # There is no pull request on a schedule or on a manual run, so there
        # is no title to lint: the title lane is skipped there.
        for event in ("schedule", "workflow_dispatch"):
            with self.subTest(event=event):
                result, skips = _run_policy(event=event, base="", ref="refs/heads/main")
                self._assert_passes(result)
                self.assertEqual(
                    {"quick", "toolchain", "pr-title", "sync-database"},
                    set(skips.split(",")) - {""},
                )

    def test_a_pull_request_that_changes_the_build_may_not_leave_the_toolchain_out(self):
        # A version bump is the one change the affected-test selector cannot
        # see: no source file changed, so the ordinary lanes compile nothing.
        # The lane that compiles the build is therefore not a skip the event
        # allows where the build changed — a gate that allowed it would be
        # green on a bump that does not build.
        result, skips = _run_policy(event="pull_request", base="dev", build="true")
        self._assert_passes(result)
        skipped = set(skips.split(",")) - {""}
        self.assertNotIn("toolchain", skipped)
        for job in ("static", "tests", "concurrency", "android", "detekt"):
            with self.subTest(job=job):
                self.assertIn(job, skipped)

    def test_a_sync_pull_request_cannot_skip_the_database_job(self):
        for build, sync_database in (("true", "false"), ("false", "true"), ("false", "")):
            with self.subTest(build=build, sync_database=sync_database):
                result, skips = _run_policy(build=build, sync_database=sync_database)
                self._assert_passes(result)
                self.assertNotIn("sync-database", skips.split(","))

    def test_the_release_critical_lanes_of_a_push_to_main_are_never_skipped(self):
        # The post-merge gate of a push to main is the release-critical one:
        # static, tests, concurrency and android may not be skipped there.
        result, skips = _run_policy(event="push", base="", ref="refs/heads/main")
        self._assert_passes(result)
        skipped = set(skips.split(",")) - {""}
        for job in ("static", "tests", "concurrency", "android", "changes"):
            with self.subTest(job=job):
                self.assertNotIn(job, skipped)

    def test_the_changes_decision_is_never_skippable(self):
        for event, base, ref in (
            ("pull_request", "dev", "refs/pull/1/merge"),
            ("pull_request", "main", "refs/pull/1/merge"),
            ("push", "", "refs/heads/dev"),
            ("push", "", "refs/heads/main"),
            ("schedule", "", "refs/heads/main"),
            ("workflow_dispatch", "", "refs/heads/main"),
        ):
            with self.subTest(event=event, base=base, ref=ref):
                result, skips = _run_policy(event=event, base=base, ref=ref)
                self._assert_passes(result)
                self.assertNotIn("changes", set(skips.split(",")) - {""})

    def test_an_unexpected_event_fails_the_policy(self):
        result, _ = _run_policy(event="issues", base="", ref="refs/heads/main")
        self._assert_fails(result)

    def test_an_unexpected_pull_request_base_fails_the_policy(self):
        result, _ = _run_policy(event="pull_request", base="release", ref="refs/pull/1/merge")
        self._assert_fails(result)

    def test_an_unexpected_push_ref_fails_the_policy(self):
        result, _ = _run_policy(event="push", base="", ref="refs/heads/feature")
        self._assert_fails(result)

    def test_a_missing_event_fails_the_policy(self):
        result, _ = _run_policy(event="", base="", ref="refs/heads/main")
        self._assert_fails(result)


class GateAggregationTest(unittest.TestCase):
    """The gate aggregates the leaves with a maintained action, not by hand.

    The aggregation is the rule that decides whether a commit is green, and
    it is the one place where the difference between a failed job and a
    skipped one is worth something. It is delegated to an action, so the
    properties that matter are the shape of the call: which action, which
    commit it is pinned to, which jobs it is given and which skips it may
    forgive.
    """

    def test_the_gate_keeps_its_name_and_its_identifier(self):
        # The name is a branch-protection context: a rename would make the
        # required check disappear from the protected branches.
        self.assertEqual("CI gate", str(_gate_job().get("name") or ""))
        self.assertEqual("ci-gate", GATE_JOB)

    def test_the_gate_runs_even_when_the_jobs_it_waits_for_failed(self):
        condition = str(_gate_job().get("if") or "")
        self.assertIn("always()", condition)

    def test_the_gate_waits_for_every_decision_job(self):
        needs = list(_gate_job().get("needs") or [])
        for job in (
            "static",
            "tests",
            "concurrency",
            "android",
            "changes",
            "quick",
            "detekt",
            "toolchain",
            "pr-title",
            "sync-database",
        ):
            with self.subTest(job=job):
                self.assertIn(job, needs)

    def test_the_gate_aggregates_with_the_pinned_action(self):
        uses = str(_aggregation_step().get("uses") or "")
        self.assertTrue(uses.startswith(f"{AGGREGATOR}@"), uses)
        pinned = uses.split("@", 1)[1]
        self.assertRegex(pinned, r"^[0-9a-f]{40}$")

    def test_the_aggregation_is_given_every_job_the_gate_needs(self):
        with_ = (_aggregation_step().get("with") or {})
        self.assertEqual("$" + "{{ toJSON(needs) }}", str(with_.get("jobs") or ""))

    def test_the_aggregation_forbids_only_the_skips_the_policy_found(self):
        with_ = (_aggregation_step().get("with") or {})
        self.assertEqual(
            "$" + "{{ steps.policy.outputs.allowed_skips }}",
            str(with_.get("allowed-skips") or ""),
        )
        self.assertNotIn("allowed-failures", with_)

    def test_the_policy_step_runs_before_the_aggregation(self):
        steps = _gate_steps()
        self.assertLess(
            next(index for index, step in enumerate(steps) if step.get("id") == "policy"),
            next(
                index
                for index, step in enumerate(steps)
                if str(step.get("uses") or "").startswith(f"{AGGREGATOR}@")
            ),
        )

    def test_the_policy_reads_the_event_of_the_run(self):
        env = (_gate_step("policy").get("env") or {})
        self.assertIn("github.event_name", str(env.get("EVENT") or ""))
        self.assertIn("github.event.pull_request.base.ref", str(env.get("BASE") or ""))
        self.assertIn("github.ref", str(env.get("REF") or ""))
        # The build filter decides whether the toolchain lane may be left out.
        self.assertIn("needs.changes.outputs.build", str(env.get("BUILD") or ""))


class AdvisoryPublicationTest(unittest.TestCase):
    """The publication does not block a merge or a release.

    A report that could not be published says nothing about the commit, and
    the gate that blocks merges and releases must not fall for it. The
    publication is therefore not a job the gate waits for at all: it runs,
    its failure is visible in the run, and the verdict does not mention it.
    """

    def test_the_publication_does_not_fail_the_run(self):
        self.assertIs(True, _job().get("continue-on-error"))

    def test_the_gate_does_not_wait_for_the_publication(self):
        self.assertNotIn("publish-allure", list(_gate_job().get("needs") or []))

    def test_the_publication_still_runs(self):
        self.assertIn(JOB, (_workflow().get("jobs") or {}))

    def test_the_gate_still_judges_the_decision_jobs(self):
        # The leaves the gate judges are the decision jobs, and a failure in
        # one of them is a failure of the gate — the aggregation is given the
        # results of the jobs the gate needs, and nothing forgives them.
        needs = list(_gate_job().get("needs") or [])
        self.assertIn("static", needs)
        self.assertNotIn(
            "static",
            str((_aggregation_step().get("with") or {}).get("allowed-skips") or ""),
        )


if __name__ == "__main__":
    unittest.main()
