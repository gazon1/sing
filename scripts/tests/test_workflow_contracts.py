"""The contracts of the generated GitHub Actions workflows.

The workflows under `.github/workflows/` are generated from the Pkl sources
under `.github/pkl/`. These tests read the *generated* YAML and assert the
things a consumer of the workflows can observe: which files exist, which jobs
they have, what triggers them, which permissions they ask for, which
artifacts they upload and which release guards they keep.

The tests are deliberately structural and focused. They are not a snapshot of
the YAML: a snapshot proves that nothing changed, while a snapshot also
passes when the thing that was broken is still broken in the same way. Every
assertion here names a contract that somebody outside this repository relies
on — a required check name, a branch policy, a credential boundary.

The tests never call the GitHub API and never need a secret: they read files.
"""

from __future__ import annotations

import importlib.util
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOWS_DIR = ROOT / ".github" / "workflows"
PKL_DIR = ROOT / ".github" / "pkl"
INDEX = PKL_DIR / "index.pkl"
GENERATOR = ROOT / "scripts" / "pkl-workflows.py"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")


def load_generator():
    """The generator module, imported as a module rather than run.

    The tests call the generator's own functions so that the thing under
    test is the code that publishes the workflows, not a copy of it.
    """
    spec = importlib.util.spec_from_file_location("pkl_workflows", GENERATOR)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def declared_sources() -> set[str]:
    """The workflow files the Pkl entry point declares."""
    text = INDEX.read_text(encoding="utf-8")
    return set(re.findall(r'\["(workflows/[^"]+\.yml)"\]', text))


def workflow_document(path: pathlib.Path) -> dict:
    """One generated workflow, parsed."""
    document = yaml.safe_load(path.read_text(encoding="utf-8"))
    assert isinstance(document, dict), f"{path.name} is not a workflow mapping"
    return document


def triggers(document: dict) -> dict:
    """The event triggers of a workflow.

    YAML 1.1 reads the `on` key as the boolean `True`, and every workflow in
    this repository uses the key in the ordinary way.
    """
    return document[True] if True in document else document["on"]


def steps_of(document: dict, job: str) -> list[dict]:
    return document["jobs"][job].get("steps") or []


class GeneratedFileSetTest(unittest.TestCase):
    """The file set the generator owns."""

    def test_every_committed_workflow_has_a_source(self) -> None:
        committed = {f"workflows/{path.name}" for path in WORKFLOWS_DIR.glob("*.yml")}
        declared = declared_sources()
        missing = sorted(committed - declared)
        self.assertEqual([], missing, f"workflows without a Pkl source: {missing}")

    def test_every_source_produces_a_committed_workflow(self) -> None:
        committed = {f"workflows/{path.name}" for path in WORKFLOWS_DIR.glob("*.yml")}
        declared = declared_sources()
        stale = sorted(declared - committed)
        self.assertEqual([], stale, f"sources without a committed workflow: {stale}")

    def test_every_committed_workflow_is_generated(self) -> None:
        """A handwritten workflow is a second source of truth; there is none."""
        for path in sorted(WORKFLOWS_DIR.glob("*.yml")):
            text = path.read_text(encoding="utf-8")
            self.assertTrue(
                text.startswith("# Generated from Pkl. DO NOT EDIT."),
                f"{path.name} is not marked as generated",
            )


class GenerationTest(unittest.TestCase):
    """The generator itself: fresh output, stable output, read-only checks."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.generator = load_generator()

    def test_the_committed_workflows_are_what_the_sources_produce(self) -> None:
        """The check mode is the gate: it fails on a stale workflow."""
        result = subprocess.run(
            [sys.executable, str(GENERATOR), "check"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(
            0,
            result.returncode,
            f"the committed workflows are stale:\n{result.stdout}\n{result.stderr}",
        )

    def test_two_generations_are_byte_identical(self) -> None:
        """The same sources produce the same bytes, every time."""
        binary, _ = self.generator.pkl_binary()
        with tempfile.TemporaryDirectory(prefix="workflow-contract-") as temporary:
            root = pathlib.Path(temporary)
            first = self.generator.evaluate(binary, root / "first")
            second = self.generator.evaluate(binary, root / "second")
            first_files = {path.name: path.read_bytes() for path in sorted(first.glob("*.yml"))}
            second_files = {path.name: path.read_bytes() for path in sorted(second.glob("*.yml"))}
        self.assertEqual(first_files, second_files)
        self.assertTrue(first_files, "the evaluation produced no workflows")

    def test_a_stale_workflow_is_detected_without_touching_the_checkout(self) -> None:
        """The check mode reports a stale workflow and writes nothing."""
        with tempfile.TemporaryDirectory(prefix="workflow-stale-") as temporary:
            sandbox = pathlib.Path(temporary) / "repo"
            (sandbox / "scripts").mkdir(parents=True)
            (sandbox / ".github").mkdir(parents=True)
            shutil.copy2(GENERATOR, sandbox / "scripts" / GENERATOR.name)
            shutil.copy2(ROOT / "mise.toml", sandbox / "mise.toml")
            shutil.copy2(ROOT / ".github" / "PklProject", sandbox / ".github" / "PklProject")
            shutil.copy2(
                ROOT / ".github" / "PklProject.deps.json",
                sandbox / ".github" / "PklProject.deps.json",
            )
            shutil.copytree(PKL_DIR, sandbox / ".github" / "pkl")
            shutil.copytree(WORKFLOWS_DIR, sandbox / ".github" / "workflows")

            stale = sandbox / ".github" / "workflows" / "osv-scanner.yml"
            before = stale.read_text(encoding="utf-8")
            stale.write_text(before + "\n# a stale line\n", encoding="utf-8")
            edited = stale.read_text(encoding="utf-8")

            result = subprocess.run(
                [sys.executable, str(sandbox / "scripts" / GENERATOR.name), "check"],
                cwd=sandbox,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, result.returncode, result.stdout)
            self.assertIn("osv-scanner.yml is stale", result.stderr)
            self.assertEqual(edited, stale.read_text(encoding="utf-8"))


class RoutingContractTest(unittest.TestCase):
    """The routing of CI: the events, the jobs and the test population."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = workflow_document(WORKFLOWS_DIR / "ci.yml")

    def test_the_events_of_ci_are_preserved(self) -> None:
        events = triggers(self.ci)
        self.assertEqual(["pull_request", "push", "schedule", "workflow_dispatch"], sorted(events))
        self.assertEqual(["dev", "main"], events["push"]["branches"])
        self.assertEqual(["dev", "main"], events["pull_request"]["branches"])
        self.assertEqual(
            ["opened", "synchronize", "reopened", "edited"],
            events["pull_request"]["types"],
        )
        self.assertEqual([{"cron": "0 1 * * *"}, {"cron": "0 6 * * 0"}], events["schedule"])

    def test_the_manual_inputs_of_ci_are_preserved(self) -> None:
        inputs = triggers(self.ci)["workflow_dispatch"]["inputs"]
        self.assertEqual("full", inputs["population"]["default"])
        self.assertTrue(inputs["population"]["required"])
        self.assertFalse(inputs["cold_cache"]["default"])

    def test_the_job_names_are_stable(self) -> None:
        """The names of the jobs are the check names the branch protection uses."""
        expected = {
            "changes": None,
            "static": "Static gates",
            "detekt": "detekt",
            "quick": "Affected tests",
            "tests": "JVM tests",
            "concurrency": "Concurrency tests",
            "android": "Android (${{ matrix.variant }})",
            "toolchain": "Toolchain build",
            "pr-title": "Conventional Commit title",
            "sync-database": "Sync database",
            "ci-gate": "CI gate",
            "release": "Semantic release",
            "publish-allure": "Publish Allure Pages",
        }
        actual = {job: body.get("name") for job, body in self.ci["jobs"].items()}
        for job, name in expected.items():
            self.assertIn(job, actual, f"the job '{job}' is gone")
            self.assertEqual(name, actual[job], f"the job '{job}' was renamed")

    def test_the_changes_job_owns_the_test_population(self) -> None:
        """One owner of the population decision, and it is `changes`."""
        owners = [
            job
            for job, body in self.ci["jobs"].items()
            if any(step.get("id") == "population" for step in (body.get("steps") or []))
        ]
        self.assertEqual(["changes"], owners)
        self.assertEqual(
            "${{ steps.population.outputs.TEST_POPULATION }}",
            self.ci["jobs"]["changes"]["outputs"]["population"],
        )

    def test_the_affected_lane_is_separate_from_the_full_suite(self) -> None:
        """The quick lane reads the population; the full lane does not depend on it."""
        quick = self.ci["jobs"]["quick"]
        tests = self.ci["jobs"]["tests"]
        self.assertIn("changes", quick.get("needs") or [])
        self.assertNotIn("quick", tests.get("needs") or [])

    def test_the_lanes_read_the_population_the_changes_job_decided(self) -> None:
        """A lane consumes the decision; it never makes one of its own."""
        self.assertEqual(
            "${{ needs.changes.outputs.population }}",
            (self.ci["jobs"]["tests"].get("env") or {}).get("TEST_POPULATION"),
        )

    def test_the_path_filters_are_the_declared_ones(self) -> None:
        """The filter step owns the lane selection, and its lanes are stable."""
        filter_steps = [
            step
            for step in steps_of(self.ci, "changes")
            if (step.get("uses") or "").startswith("dorny/paths-filter")
        ]
        self.assertEqual(1, len(filter_steps))
        filters = yaml.safe_load(filter_steps[0]["with"]["filters"])
        self.assertEqual(
            [
                "scripts",
                "gates",
                "sync_database",
                "android",
                "shared",
                "build",
                "release",
                "release_policy",
                "openspec",
                "maestro",
                "proto",
            ],
            list(filters),
        )
        self.assertIn("scripts/**", filters["scripts"])
        self.assertIn("**/build.gradle.kts", filters["build"])

    def test_the_database_job_forwards_live_results_to_the_required_gate(self) -> None:
        jobs = self.ci["jobs"]
        self.assertEqual("${{ steps.filter.outputs.sync_database }}", jobs["changes"]["outputs"]["sync_database"])
        database = jobs["sync-database"]
        self.assertEqual(["changes"], database["needs"])
        sync_inputs = "needs.changes.outputs.sync_database != 'false' || needs.changes.outputs.build != 'false'"
        quick = next(
            step for step in jobs["quick"]["steps"] if step.get("name") == "Run the sync contract and ingress tests"
        )
        self.assertEqual(sync_inputs, quick["if"])
        self.assertEqual(
            "${{ github.event_name == 'pull_request' && (github.event.pull_request.base.ref == 'main' || "
            + sync_inputs + ") }}",
            database["if"],
        )
        runner = next(step for step in database["steps"] if step.get("run") == "./gw :integration-tests:syncDatabaseTest -Pcoverage.enabled=false")
        self.assertFalse(runner.get("continue-on-error", False))
        self.assertFalse(database.get("continue-on-error", False))
        self.assertIn("sync-database", jobs["ci-gate"]["needs"])
        self.assertIn("always()", jobs["ci-gate"]["if"])
        verdict = next(step for step in steps_of(self.ci, "ci-gate") if step.get("uses", "").startswith("re-actors/alls-green@"))
        self.assertEqual(
            {"allowed-skips": "${{ steps.policy.outputs.allowed_skips }}", "jobs": "${{ toJSON(needs) }}"},
            verdict["with"],
        )
        upload = next(step for step in database["steps"] if step.get("name") == "Upload live database test results")
        self.assertEqual("${{ always() }}", upload["if"])
        self.assertEqual("integration-tests/build/test-results/syncDatabaseTest/*.xml", upload["with"]["path"])
        self.assertEqual("warn", upload["with"]["if-no-files-found"])

    def test_database_job_and_gate_share_the_requirement(self) -> None:
        policy = next(step for step in steps_of(self.ci, "ci-gate") if step.get("id") == "policy")
        self.assertEqual(self.ci["jobs"]["sync-database"]["if"], policy["env"]["SYNC_DATABASE_REQUIRED"])
        with tempfile.TemporaryDirectory(prefix="database-skip-policy-") as temporary:
            output = pathlib.Path(temporary) / "output.txt"
            for event, base, ref, required, can_skip in (
                ("pull_request", "dev", "", "false", True),
                ("pull_request", "dev", "", "true", False),
                ("pull_request", "dev", "", "", False),
                ("pull_request", "dev", "", "unknown", False),
                ("pull_request", "main", "", "true", False),
                ("push", "", "refs/heads/dev", "false", True),
                ("push", "", "refs/heads/main", "false", True),
                ("schedule", "", "refs/heads/dev", "false", True),
                ("workflow_dispatch", "", "refs/heads/dev", "false", True),
            ):
                with self.subTest(event=event, base=base, required=required):
                    output.write_text("", encoding="utf-8")
                    environment = dict(
                        os.environ,
                        GITHUB_OUTPUT=str(output),
                        EVENT=event,
                        BASE=base,
                        REF=ref,
                        BUILD="false",
                        SYNC_DATABASE_REQUIRED=required,
                    )
                    result = subprocess.run(
                        ["bash", "-c", policy["run"]],
                        env=environment,
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    self.assertEqual(0, result.returncode, result.stderr)
                    skips = output.read_text(encoding="utf-8").strip().removeprefix("allowed_skips=").split(",")
                    self.assertEqual(can_skip, "sync-database" in skips)


class SecurityContractTest(unittest.TestCase):
    """The credential boundaries of the workflows."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.documents = {
            path.name: workflow_document(path) for path in sorted(WORKFLOWS_DIR.glob("*.yml"))
        }

    def test_every_third_party_action_is_pinned_to_a_commit(self) -> None:
        for name, document in self.documents.items():
            for job, body in (document.get("jobs") or {}).items():
                for step in body.get("steps") or []:
                    uses = step.get("uses")
                    if not uses or uses.startswith("./") or uses.startswith("docker://"):
                        continue
                    base, _, reference = uses.partition("@")
                    self.assertTrue(
                        SHA_PATTERN.match(reference),
                        f"{name}:{job} pins '{base}' to '{reference}', not to a commit",
                    )

    def test_a_checkout_leaves_no_credential_behind(self) -> None:
        """Only the workflows that push or fetch keep the credential."""
        exceptions = {
            ("release.yml", "meta"),
            ("release.yml", "publish"),
            ("prune-stale-branches.yml", "prune"),
            ("ops-3827-production-release.yml", "probe"),
            ("semantic-release.yml", "release"),
            # The rehearsal keeps the credential because the tool has to ask
            # the remote whether it may push the tag before it computes
            # anything: a read-only token fails that check and the rehearsal
            # computes nothing at all.
            ("semantic-release-dry-run.yml", "dry-run"),
        }
        for name, document in self.documents.items():
            for job, body in (document.get("jobs") or {}).items():
                for step in body.get("steps") or []:
                    uses = step.get("uses") or ""
                    if not uses.startswith("actions/checkout"):
                        continue
                    inputs = step.get("with") or {}
                    persisted = inputs.get("persist-credentials", True)
                    if persisted is False:
                        continue
                    self.assertIn(
                        (name, job),
                        exceptions,
                        f"{name}:{job} keeps the credential without saying why",
                    )

    def test_only_the_jobs_that_hold_a_write_credential_ask_for_write(self) -> None:
        """Every job that asks for write access is on the list, and the list is short.

        The rehearsal of the release policy is on the list without publishing
        anything: semantic-release verifies that its credential may push the
        tag BEFORE it looks at whether it is a dry run, so the rehearsal needs
        a token it can verify a push with. The step that runs the analysis
        reads the tags and the releases before and after it, and a difference
        fails the run — the promise is measured, not claimed.
        """
        writers = {
            ("ci.yml", "detekt"),
            ("ci.yml", "publish-allure"),
            ("release.yml", "publish"),
            ("release.yml", "cleanup-staging"),
            ("prune-stale-branches.yml", "prune"),
            ("ops-3827-production-release.yml", "probe"),
            ("semantic-release-dry-run.yml", "dry-run"),
        }
        for name, document in self.documents.items():
            for job, body in (document.get("jobs") or {}).items():
                permissions = body.get("permissions") or {}
                if permissions.get("contents") != "write":
                    continue
                self.assertIn(
                    (name, job),
                    writers,
                    f"{name}:{job} asks for write access to the repository",
                )

    def test_the_workflows_a_pull_request_can_run_do_not_write_to_the_repository(self) -> None:
        """The workflow-level permission of a pull-request workflow is read-only."""
        for name, document in self.documents.items():
            events = triggers(document)
            if "pull_request" not in events:
                continue
            permissions = document.get("permissions")
            if permissions is None:
                continue
            self.assertNotEqual(
                "write",
                permissions.get("contents"),
                f"{name} grants write access to the whole workflow",
            )


class ReusableWorkflowContractTest(unittest.TestCase):
    """The contracts of the reusable workflows: their inputs and their outputs."""

    def test_the_avd_setup_declares_its_inputs_and_its_outputs(self) -> None:
        setup = workflow_document(WORKFLOWS_DIR / "_setup-avd.yml")
        call = triggers(setup)["workflow_call"]
        self.assertEqual(["avd_name", "system_image", "device"], list(call["inputs"]))
        self.assertEqual(
            [
                "avd_name",
                "android_avd_home",
                "sdk_root",
                "system_image",
                "device",
                "cache_key",
                "cache_key_prefix",
            ],
            list(call["outputs"]),
        )
        self.assertTrue(call["inputs"]["avd_name"]["required"])
        self.assertFalse(call["inputs"]["device"]["required"])

    def test_the_semantic_release_declares_its_publish_boundary(self) -> None:
        """The publication is a workflow of its own, and the token is a declared secret.

        The key is not REQUIRED at the call site: the rehearsal holds no
        secret, and a workflow that demands the key of a caller that holds
        none cannot be called by that caller. The publication still fails
        closed without the key — the App token step refuses an empty token.

        The reusable workflow has no input: it publishes, and the only way
        into it is the CI pipeline on a push to main. The rehearsal is a
        workflow of its own and never reaches it.
        """
        release = workflow_document(WORKFLOWS_DIR / "semantic-release.yml")
        call = triggers(release)["workflow_call"]
        self.assertNotIn("inputs", call)
        self.assertEqual(["RELEASE_APP_PRIVATE_KEY", "RELEASE_APP_ID"], list(call["secrets"]))
        self.assertFalse(call["secrets"]["RELEASE_APP_PRIVATE_KEY"]["required"])
        # The only way in is the CI pipeline, on a push to main, after the
        # gate succeeded.
        ci = workflow_document(WORKFLOWS_DIR / "ci.yml")
        caller = ci["jobs"]["release"]
        self.assertEqual("./.github/workflows/semantic-release.yml", caller["uses"])
        condition = str(caller.get("if"))
        self.assertIn("needs.ci-gate.result == 'success'", condition)
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("github.ref == 'refs/heads/main'", condition)


class ReleaseContractTest(unittest.TestCase):
    """The guards of the release: the exact SHA, the ancestry and the dry run."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.release = workflow_document(WORKFLOWS_DIR / "release.yml")

    def test_the_release_runs_on_a_tag_and_on_demand(self) -> None:
        events = triggers(self.release)
        self.assertEqual(["push", "workflow_dispatch"], sorted(events))

    def test_the_publisher_waits_for_the_builds_it_publishes(self) -> None:
        publish = self.release["jobs"]["publish"]
        self.assertEqual(["meta", "android", "desktop"], publish.get("needs"))
        condition = publish.get("if") or ""
        self.assertIn("always()", condition)
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("needs.meta.result == 'success'", condition)
        self.assertIn("needs.android.result == 'success'", condition)
        self.assertIn("needs.desktop.result == 'success'", condition)

    def test_the_dry_run_never_publishes(self) -> None:
        """A manual dispatch builds the artifacts; it does not publish them."""
        dry_run = self.release["jobs"]["android-dry-run"]
        self.assertIn("github.event_name != 'push'", dry_run.get("if") or "")
        self.assertEqual("read", (dry_run.get("permissions") or {}).get("contents"))

    def test_the_release_is_tied_to_the_commit_main_points_at(self) -> None:
        """The ancestry guard is a step of the publisher, not a comment."""
        names = [step.get("name") for step in steps_of(self.release, "publish")]
        self.assertIn("The release is still the release main points at", names)
        self.assertIn("Publish the verified release", names)

    def test_the_release_keeps_the_exact_sha(self) -> None:
        """The publication reads the tag of the run, not the tip of a branch."""
        runs = [
            step.get("run") or ""
            for step in steps_of(self.release, "publish")
            if step.get("name") == "Publish the verified release"
        ]
        self.assertEqual(1, len(runs))
        self.assertIn("git rev-parse", runs[0])
        self.assertIn("GITHUB_REF_NAME", runs[0])

    def test_the_cleanup_only_runs_after_a_publication(self) -> None:
        cleanup = self.release["jobs"]["cleanup-staging"]
        self.assertEqual(["meta", "publish"], cleanup.get("needs"))


class ReleaseCallerContractTest(unittest.TestCase):
    """The caller of the release: the job of `ci.yml` that starts it.

    A push to `main` skips the pull-request lanes, and GitHub propagates a
    skip through the `needs` graph. A job whose ancestor was skipped is
    skipped too unless its own condition says `always()` — so the release job
    has to say it, or it inherits the skip of lanes it never sees and never
    runs. The gate's conclusion stays in the same condition: `always()` alone
    would publish from a red gate. ADR
    `2026-12-24-the-release-job-survives-the-skipped-lanes.md`.
    """

    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = workflow_document(WORKFLOWS_DIR / "ci.yml")

    def test_the_release_job_survives_the_skipped_lanes_of_the_gate(self) -> None:
        condition = self.ci["jobs"]["release"].get("if") or ""
        self.assertIn("always()", condition)
        self.assertIn("!cancelled()", condition)

    def test_the_release_job_still_waits_for_the_gates_conclusion(self) -> None:
        condition = self.ci["jobs"]["release"].get("if") or ""
        self.assertIn("needs.ci-gate.result == 'success'", condition)
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("github.ref == 'refs/heads/main'", condition)


class ArtifactContractTest(unittest.TestCase):
    """The artifacts: their names, their paths and who consumes them."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.ci = workflow_document(WORKFLOWS_DIR / "ci.yml")

    def uploads(self, job: str) -> list[dict]:
        return [
            step
            for step in steps_of(self.ci, job)
            if (step.get("uses") or "").startswith("actions/upload-artifact")
        ]

    def test_the_evidence_of_a_run_is_uploaded_under_a_stable_name(self) -> None:
        uploads = self.uploads("tests")
        names = {upload["with"]["name"] for upload in uploads}
        self.assertIn("junit-results-${{ github.run_id }}-${{ github.run_attempt }}", names)
        self.assertIn("test-evidence-${{ github.run_id }}-${{ github.run_attempt }}", names)

    def test_the_evidence_upload_survives_a_failed_test(self) -> None:
        uploads = self.uploads("tests")
        conditions = {upload.get("if") for upload in uploads}
        self.assertIn("${{ always() && steps.checkout.outcome == 'success' }}", conditions)

    def test_the_artifact_retention_is_stated(self) -> None:
        for upload in self.uploads("tests"):
            self.assertIn("retention-days", upload["with"])
            self.assertGreaterEqual(upload["with"]["retention-days"], 1)


class ConcurrencyContractTest(unittest.TestCase):
    """The concurrency groups: one run per ref, no overlap."""

    def test_the_release_does_not_cancel_a_running_publication(self) -> None:
        release = workflow_document(WORKFLOWS_DIR / "release.yml")
        concurrency = release.get("concurrency") or {}
        self.assertFalse(concurrency.get("cancel-in-progress"))
        self.assertIn("github.ref", concurrency.get("group") or "")

    def test_the_pages_publication_is_queued(self) -> None:
        pages = workflow_document(WORKFLOWS_DIR / "store-screenshots.yml")
        concurrency = pages.get("concurrency") or {}
        self.assertEqual("store-screenshots", concurrency.get("group"))
        self.assertTrue(concurrency.get("cancel-in-progress"))

    def test_the_semantic_release_does_not_cancel_a_running_release(self) -> None:
        release = workflow_document(WORKFLOWS_DIR / "semantic-release.yml")
        concurrency = release.get("concurrency") or {}
        self.assertEqual("semantic-release-${{ github.ref }}", concurrency.get("group"))
        self.assertFalse(concurrency.get("cancel-in-progress"))


class CodeQLScanContractTest(unittest.TestCase):
    """The Kotlin scan waits for a compiler the extractor can instrument.

    The CodeQL extractor refuses a Kotlin newer than the one the workflow
    declares, and the refusal is in the compiler plugin: the build fails
    before the scanner reads a line. The workflow therefore reads the Kotlin of
    the repository and decides, in the run, whether the scan can happen at all.

    The decision is exercised here, with the shell of the workflow itself, so
    the contract is the behaviour and not the text of the step.
    """

    @classmethod
    def setUpClass(cls) -> None:
        cls.workflow = workflow_document(WORKFLOWS_DIR / "codeql.yml")

    def _decision(self, kotlin: str) -> str:
        """Run the workflow's own step against a catalog that pins ``kotlin``."""
        step = next(
            step
            for step in steps_of(self.workflow, "analyze")
            if step.get("id") == "toolchain"
        )
        with tempfile.TemporaryDirectory(prefix="codeql-pause-") as temporary:
            root = pathlib.Path(temporary)
            (root / "gradle").mkdir()
            catalog = 'kotlin = "' + kotlin + '"' + chr(10)
            (root / "gradle" / "libs.versions.toml").write_text(catalog, encoding="utf-8")
            output = root / "output.txt"
            output.touch()
            environment = dict(os.environ, GITHUB_OUTPUT=str(output))
            for key, value in (step.get("env") or {}).items():
                environment[key] = str(value)
            result = subprocess.run(
                ["bash", "-c", step["run"]],
                cwd=root,
                env=environment,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            return output.read_text(encoding="utf-8")

    def test_a_kotlin_the_extractor_cannot_instrument_pauses_the_scan(self) -> None:
        self.assertIn("paused=true", self._decision("2.5.0"))

    def test_a_kotlin_the_extractor_accepts_lets_the_scan_run(self) -> None:
        self.assertIn("paused=false", self._decision("2.4.10"))

    def test_the_scan_steps_are_skipped_only_while_the_scan_is_paused(self) -> None:
        steps = steps_of(self.workflow, "analyze")
        by_name = {step.get("name"): step for step in steps}
        for name in (
            "Initialize CodeQL",
            "Build the Kotlin sources",
            "Perform CodeQL Analysis",
        ):
            self.assertEqual(
                "steps.toolchain.outputs.paused != 'true'", by_name[name].get("if"), name
            )
        self.assertIn(
            "steps.toolchain.outputs.paused == 'true'",
            by_name["Report the paused scan"].get("if"),
        )


if __name__ == "__main__":
    unittest.main()
