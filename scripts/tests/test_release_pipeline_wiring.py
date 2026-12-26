"""The wiring of the release pipeline: who owns what, and who holds which credential.

The release pipeline is three workflows and a set of scripts, and the promises
it makes are structural: one owner of the version, one owner of the draft,
one job that publishes, and a credential that only the job that signs with it
can read. A promise like that is only real if the configuration says so, so
this test reads the configuration — the parsed workflow, not a string — and
states what each job is allowed to do.

The workflow files are parsed as YAML, so a step is a step and a job is a job:
the assertions are about the job, its environment, its permissions and its
dependencies, not about how a line is spelled.
"""

from __future__ import annotations

import pathlib
import re
import subprocess
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"

#: The signing credentials, and the job that is allowed to read each of them.
SIGNING_SECRETS = {
    "ANDROID_KEYSTORE_BASE64": "android",
    "ANDROID_KEYSTORE_PASSWORD": "android",
    "ANDROID_KEY_ALIAS": "android",
    "ANDROID_KEY_PASSWORD": "android",
    "RPM_GPG_PRIVATE_KEY_BASE64": "publish",
    "RPM_GPG_KEY_ID": "publish",
}


def load(name: str) -> dict:
    """A parsed workflow file."""
    text = (WORKFLOWS / name).read_text(encoding="utf-8")
    return yaml.safe_load(text)


def triggers(workflow: dict) -> dict:
    """The events a workflow reacts to.

    YAML 1.1 reads a bare `on` as a boolean, so PyYAML hands it back under
    the key `True`. Both spellings are the same thing.
    """
    return workflow.get("on", workflow.get(True))


def steps_of(job: dict) -> list[dict]:
    return list(job.get("steps") or [])


def step_names(job: dict) -> list[str]:
    return [str(step.get("name") or step.get("uses") or "") for step in steps_of(job)]


def step_text(step: dict) -> str:
    """Everything the step says, as one searchable string."""
    parts: list[str] = []
    for key in ("name", "run", "uses"):
        value = step.get(key)
        if value:
            parts.append(str(value))
    for section in ("env", "with"):
        values = step.get(section) or {}
        if isinstance(values, dict):
            parts.extend(f"{k}={v}" for k, v in values.items())
    return "\n".join(parts)


def job_text(job: dict) -> str:
    return "\n".join(step_text(step) for step in steps_of(job))


def workflow_text(workflow: dict) -> str:
    return "\n".join(job_text(job) for job in workflow.get("jobs", {}).values())


class ResponsibilityTest(unittest.TestCase):
    """3.1 — one owner per decision."""

    def setUp(self) -> None:
        self.release = load("release.yml")
        self.semantic = load("semantic-release.yml")
        self.ci = load("ci.yml")

    def test_semantic_release_is_the_only_thing_that_chooses_a_version(self):
        chooses = [
            name
            for name, workflow in (("release.yml", self.release), ("semantic-release.yml", self.semantic))
            if "npx semantic-release" in workflow_text(workflow)
        ]
        self.assertEqual(["semantic-release.yml"], chooses)

    def test_the_release_workflow_reads_the_version_from_the_tag(self):
        meta = self.release["jobs"]["meta"]
        self.assertIn("scripts/release/release-versions.sh", job_text(meta))
        self.assertIn("github.ref_name", job_text(meta))

    def test_no_workflow_computes_the_next_version_itself(self):
        # A second mechanism would be a version that another component chooses.
        for name, workflow in (("release.yml", self.release), ("semantic-release.yml", self.semantic)):
            text = workflow_text(workflow)
            self.assertNotIn("git describe --tags --abbrev=0", text)
            self.assertNotIn("npm version", text)

    def test_only_the_publish_job_changes_the_published_state(self):
        publishers = {
            name
            for name, job in self.release["jobs"].items()
            if "gh release edit" in job_text(job)
        }
        self.assertEqual({"publish"}, publishers)

    def test_no_workflow_creates_the_release_of_the_tag(self):
        # The draft belongs to semantic-release. A workflow that created a
        # release for the tag would be a second owner of it.
        for name, workflow in (("release.yml", self.release), ("semantic-release.yml", self.semantic)):
            text = workflow_text(workflow)
            self.assertNotIn('gh release create "$GITHUB_REF_NAME"', text)
            self.assertNotIn("gh release create $GITHUB_REF_NAME", text)

    def test_the_build_jobs_only_build_and_verify(self):
        for name in ("android", "android-dry-run", "desktop"):
            job = self.release["jobs"][name]
            text = job_text(job)
            self.assertNotIn("gh release", text, f"the {name} job touches a release")
            self.assertEqual("read", job["permissions"].get("contents"))

    def test_the_ci_workflow_holds_no_production_publication_credential(self):
        # CI may write: the detekt auto-correct branch and the Allure report
        # are written from CI. What CI may not do is publish a release, and
        # what it may not hold is a signing credential.
        for name, job in self.ci["jobs"].items():
            environment = str(job.get("environment") or "")
            self.assertNotIn("production", environment, f"the {name} job names a release environment")
            self.assertNotIn("signing", environment, f"the {name} job names a signing environment")
            text = job_text(job)
            for secret in SIGNING_SECRETS:
                self.assertNotIn(f"secrets.{secret}", text, f"the {name} job may read {secret}")
        # The release itself is a reusable workflow call with read-only rights.
        release = self.ci["jobs"]["release"]
        self.assertEqual("read", release["permissions"].get("contents"))
        # The reusable workflow has no input to switch it on: the publication
        # is the only path that reaches it, and the caller says nothing but
        # the credentials it passes.
        self.assertNotIn("with", release)
        self.assertNotIn("inputs", triggers(self.semantic)["workflow_call"])

    def test_the_publisher_uses_the_draft_that_semantic_release_created(self):
        publish = self.release["jobs"]["publish"]
        text = job_text(publish)
        self.assertIn("scripts/release/wait-for-release-draft.sh", text)
        self.assertIn('gh release upload "$GITHUB_REF_NAME"', text)


class SecurityBoundaryTest(unittest.TestCase):
    """3.2 — the boundary between the manual path and the production path."""

    def setUp(self) -> None:
        self.release = load("release.yml")
        self.semantic = load("semantic-release.yml")
        self.dry_run = load("semantic-release-dry-run.yml")
        self.jobs = self.release["jobs"]

    def test_meta_names_no_environment_and_reads_no_secret(self):
        meta = self.jobs["meta"]
        self.assertNotIn("environment", meta)
        self.assertNotIn("secrets.", job_text(meta))

    def test_android_names_the_android_signing_environment(self):
        self.assertEqual("android-signing", self.jobs["android"].get("environment"))

    def test_the_dry_run_job_names_no_environment_and_reads_no_signing_secret(self):
        dry = self.jobs["android-dry-run"]
        self.assertNotIn("environment", dry)
        text = job_text(dry)
        for secret in SIGNING_SECRETS:
            self.assertNotIn(f"secrets.{secret}", text, f"the dry run may read {secret}")
        # The only secret the dry run may read is the Google client id, which
        # ships inside every copy of the app.
        secrets_read = set(re.findall(r"secrets\.([A-Z0-9_]+)", text))
        self.assertLessEqual(secrets_read, {"GOOGLE_CLIENT_ID"})

    def test_the_desktop_job_names_no_environment_and_reads_no_secret(self):
        desktop = self.jobs["desktop"]
        self.assertNotIn("environment", desktop)
        self.assertNotIn("secrets.", job_text(desktop))

    def test_publish_names_the_production_environment(self):
        self.assertEqual("production", self.jobs["publish"].get("environment"))

    def test_each_signing_credential_is_readable_by_exactly_one_job(self):
        for secret, owner in SIGNING_SECRETS.items():
            readers = {
                name for name, job in self.jobs.items() if f"secrets.{secret}" in job_text(job)
            }
            self.assertEqual({owner}, readers, f"{secret} is readable by {readers}")

    def test_a_manual_run_cannot_reach_the_publish_job(self):
        condition = str(self.jobs["publish"].get("if"))
        self.assertIn("github.event_name == 'push'", condition)

    def test_a_manual_run_reaches_the_unsigned_and_uncredentialed_path(self):
        condition = str(self.jobs["android-dry-run"].get("if"))
        self.assertIn("github.event_name != 'push'", condition)
        self.assertEqual("read", self.jobs["android-dry-run"]["permissions"].get("contents"))

    def test_a_manual_run_creates_no_tag_and_no_release(self):
        # The manual path is a workflow of its own: the reusable workflow has
        # no dispatch trigger at all, so there is exactly one way in by hand
        # and that way is a dry run.
        self.assertNotIn("workflow_dispatch", triggers(self.semantic))
        manual = triggers(self.dry_run)["workflow_dispatch"]
        inputs = manual.get("inputs", {}) if isinstance(manual, dict) else {}
        self.assertNotIn("publish", inputs)
        # The dry run is the only path a manual run can take: every
        # invocation of the tool in it is a dry run.
        for step in steps_of(self.dry_run["jobs"]["dry-run"]):
            text = step_text(step)
            if "semantic-release" in text and "--dry-run" not in text:
                self.fail(f"the rehearsal runs a publishing invocation: {text}")
        self.assertIn("npx semantic-release --dry-run", job_text(self.dry_run["jobs"]["dry-run"]))
        # The publication is the only path that publishes.
        for step in steps_of(self.semantic["jobs"]["release"]):
            text = step_text(step)
            if "npx semantic-release" in text:
                self.assertNotIn("--dry-run", text)

    def test_the_permissions_of_every_job_are_the_ones_it_needs(self):
        writers = {
            name
            for name, job in self.jobs.items()
            if (job.get("permissions") or {}).get("contents") == "write"
        }
        # `publish` writes the release and the production repository tree;
        # `cleanup-staging` writes the gh-pages branch, and only to REMOVE the
        # staging tree of this run.
        self.assertEqual({"publish", "cleanup-staging"}, writers)
        for name, job in self.jobs.items():
            permissions = job.get("permissions") or {}
            self.assertLessEqual(
                set(permissions), {"contents", "checks"}, f"the {name} job asks for more than it needs"
            )
            if name in {"publish", "cleanup-staging"}:
                self.assertEqual("write", permissions["contents"])
            elif name == "meta":
                self.assertEqual("read", permissions["checks"])
            else:
                self.assertEqual("read", permissions.get("contents"))

    def test_the_app_token_is_minted_before_the_checkout(self):
        steps = steps_of(self.semantic["jobs"]["release"])
        names = [str(step.get("id") or "") for step in steps]
        uses = [str(step.get("uses") or "") for step in steps]
        token_step = next(i for i, use in enumerate(uses) if "create-github-app-token" in use)
        checkout_step = next(i for i, use in enumerate(uses) if use.startswith("actions/checkout"))
        self.assertLess(token_step, checkout_step, "the token is minted after the checkout")
        self.assertIn("app-token", names[token_step])

    def test_the_checkout_of_a_publication_carries_the_app_token(self):
        steps = steps_of(self.semantic["jobs"]["release"])
        checkout = next(step for step in steps if str(step.get("uses") or "").startswith("actions/checkout"))
        token = str((checkout.get("with") or {}).get("token"))
        self.assertIn("steps.app-token.outputs.token", token)
        # The App token and nothing else: the token of the run cannot create
        # a tag, and a tag pushed with it does not trigger the release.
        self.assertNotIn("github.token", token)
        # The whole history: the version is computed from the commits since the
        # last tag.
        self.assertEqual(0, int((checkout.get("with") or {}).get("fetch-depth")))

    def test_the_dry_run_of_the_release_workflow_holds_no_production_credential(self):
        for name, job in self.jobs.items():
            if "dry-run" not in name:
                continue
            self.assertNotIn("environment", job)
            for secret in SIGNING_SECRETS:
                self.assertNotIn(f"secrets.{secret}", job_text(job))

    def test_the_validation_holds_a_credential_the_tool_can_verify(self):
        # semantic-release verifies that its credential may push the tag
        # BEFORE it looks at whether it is a dry run, so the validation needs
        # a write-scoped token — a read-only one fails with
        # EGITNOPERMISSION and computes nothing.
        # The credential belongs to the rehearsal workflow, and the rehearsal
        # is a workflow of its own: a called workflow may only narrow what its
        # caller granted, so the write cannot live in the reusable workflow.
        # The publication is the only caller of the reusable workflow, and it
        # grants `contents: read` — so the reusable workflow declares the same.
        self.assertEqual("read", self.semantic.get("permissions", {}).get("contents"))
        self.assertNotIn("permissions", self.semantic["jobs"]["release"])
        job = self.dry_run["jobs"]["dry-run"]
        self.assertEqual("write", job["permissions"].get("contents"))
        # The workflow itself reads the repository; the job that has to prove
        # that its credential may push a tag is the one that writes. The
        # job-level permission overrides the workflow-level one, and the
        # called workflow inherits the job's permission.
        self.assertEqual("read", self.dry_run.get("permissions", {}).get("contents"))
        # The rehearsal reads no secret at all: it holds no production
        # credential, and the only credential it has is the token of the run.
        self.assertNotIn("secrets", job)
        self.assertNotIn("secrets", self.dry_run)

    def test_the_publication_still_runs_read_only(self):
        # The publication is called by a caller that grants `contents: read`,
        # and the reusable workflow inherits that: the write of the rehearsal
        # is unreachable for the publication.
        ci = load("ci.yml")
        self.assertEqual("read", ci["jobs"]["release"]["permissions"].get("contents"))
        callers = [
            job
            for workflow in (ci, self.release, self.dry_run)
            for job in workflow.get("jobs", {}).values()
            if str(job.get("uses") or "").endswith("semantic-release.yml")
        ]
        self.assertEqual(1, len(callers), f"the release is called by {len(callers)} callers")
        # The publication is the only caller, and it publishes: there is no
        # input left that could turn it into anything else.
        self.assertNotIn("with", callers[0])

    def test_the_validation_proves_that_it_wrote_nothing(self):
        # The validation holds a token that may write, so the step reads the
        # state before and after and fails on a difference — the promise is
        # checked, not assumed.
        steps = steps_of(self.dry_run["jobs"]["dry-run"])
        step = next(s for s in steps if "--dry-run" in step_text(s))
        text = step_text(step)
        self.assertIn("git ls-remote --tags origin", text)
        self.assertIn("gh release list", text)
        self.assertIn("tags_before", text)
        self.assertIn("tags_after", text)
        self.assertIn("releases_before", text)
        self.assertIn("releases_after", text)
        self.assertIn("exit 1", text)


class ArtifactVerificationTest(unittest.TestCase):
    """3.3 — what the pipeline proves about the files it ships."""

    def setUp(self) -> None:
        self.release = load("release.yml")

    def test_the_android_build_proves_the_identity_of_the_apk(self):
        text = job_text(self.release["jobs"]["android"])
        self.assertIn("com.singularity.todo", text)
        self.assertIn("apk_name", text)
        self.assertIn("apk_code", text)
        self.assertIn("EXPECTED_CERT_SHA256", text)
        self.assertIn("apksigner", text)
        # The release APK must not carry the instrumented-test scaffolding.
        self.assertIn("ComponentActivity", text)

    def test_the_dry_run_proves_the_identity_but_demands_no_signature(self):
        text = job_text(self.release["jobs"]["android-dry-run"])
        self.assertIn("com.singularity.todo", text)
        self.assertIn("apk_name", text)
        self.assertIn("apk_code", text)
        self.assertNotIn("apksigner", text)
        self.assertNotIn("EXPECTED_CERT_SHA256", text)

    def test_the_desktop_build_proves_the_version_of_both_package_formats(self):
        text = job_text(self.release["jobs"]["desktop"])
        self.assertIn("dpkg-deb -f", text)
        self.assertIn("rpm -qp --queryformat", text)
        self.assertIn("LINUX_PKG_VERSION", text)

    def test_the_desktop_build_installs_and_starts_the_package(self):
        text = job_text(self.release["jobs"]["desktop"])
        self.assertIn("install-and-smoke.py", text)

    def test_the_release_ships_no_windows_installer(self):
        self.assertNotIn("desktop-windows", self.release["jobs"])
        self.assertNotIn(".msi", workflow_text(self.release))


class PublicationOrderTest(unittest.TestCase):
    """3.4 — the order of the publication, and 3.7 — the currency of the release."""

    def setUp(self) -> None:
        self.release = load("release.yml")
        self.publish_steps = steps_of(self.release["jobs"]["publish"])
        self.names = step_names(self.release["jobs"]["publish"])

    def index_of(self, needle: str) -> int:
        for index, name in enumerate(self.names):
            if needle in name:
                return index
        self.fail(f"the publish job has no step named {needle!r}: {self.names}")

    def test_the_release_is_signed_described_and_checksummed_before_it_is_uploaded(self):
        sign = self.index_of("Sign the RPM")
        manifest = self.index_of("Artifact manifest")
        checksums = self.index_of("Checksums")
        describe = self.index_of("Release describes itself")
        upload = self.index_of("Attach the artifacts")
        self.assertLess(sign, manifest)
        self.assertLess(manifest, checksums)
        self.assertLess(checksums, describe)
        self.assertLess(describe, upload)

    def test_the_uploaded_files_are_downloaded_again_and_verified(self):
        upload = self.index_of("Attach the artifacts")
        verify = self.index_of("Verify the draft release assets")
        self.assertLess(upload, verify)
        self.assertIn("sha256sum -c SHA256SUMS.txt", step_text(self.publish_steps[verify]))

    def test_the_staging_repository_is_verified_before_production_is_touched(self):
        staging = self.index_of("Stage the signed DNF repository")
        smoke = self.index_of("Verify HTTPS staging repository")
        promote = self.index_of("Promote the tested repository")
        self.assertLess(staging, smoke)
        self.assertLess(smoke, promote)

    def test_the_production_tree_is_replaced_by_the_tested_tree(self):
        # The tree that goes live is the tree that was smoke tested, and not
        # the tested tree plus whatever the previous release left behind.
        # createrepo_c names its metadata files after the content it writes,
        # so every release produces file names the previous release did not
        # have: copying the tested tree into the production tree left the
        # metadata of the previous release next to the new one.
        step = self.publish_steps[self.index_of("Promote the tested repository")]
        text = step_text(step)
        self.assertIn("rpm_repository.py promote-repository", text)
        self.assertIn('--staging "$staging_site/rpm"', text)
        self.assertIn("--production gh-pages/rpm", text)
        self.assertNotIn('cp -a "$staging_site/rpm/."', text)

    def test_the_release_is_published_last(self):
        publish = self.index_of("Publish the verified release")
        self.assertEqual(len(self.names) - 1, publish, f"the last step is {self.names[-1]!r}")

    def test_the_currency_of_the_release_is_checked_three_times(self):
        checks = [
            (name, job)
            for name, job in self.release["jobs"].items()
            if "--check-latest-release" in job_text(job)
        ]
        self.assertEqual(2, len(checks), f"the currency check runs in {checks}")
        self.assertIn("meta", [name for name, _ in checks])
        # The second check is in the publisher, before the production tree is
        # promoted, and again before the draft is published.
        publish_text = job_text(self.release["jobs"]["publish"])
        self.assertEqual(2, publish_text.count("--check-latest-release"))

    def test_a_superseded_release_stops_the_publication_and_restores_production(self):
        text = job_text(self.release["jobs"]["publish"])
        self.assertIn("Roll back the production repository", text)
        self.assertIn("latest-release-final", text)
        self.assertIn("the release stays a draft", text)

    def test_the_version_code_guard_runs_once_and_excludes_only_this_tag(self):
        text = job_text(self.release["jobs"]["meta"])
        self.assertIn("--check-version-code", text)
        self.assertIn('--exclude-tag "$GITHUB_REF_NAME"', text)

    def test_no_workflow_implements_a_second_tag_comparison(self):
        for name in ("release.yml", "semantic-release.yml"):
            text = workflow_text(load(name))
            self.assertNotIn("git describe --tags --abbrev=0", text)
            self.assertNotIn("git tag --sort=-creatordate", text)


class RecoveryTest(unittest.TestCase):
    """3.6 — what a repeated run and a failed run do."""

    def setUp(self) -> None:
        self.release = load("release.yml")
        self.publish = self.release["jobs"]["publish"]
        self.names = step_names(self.publish)

    def index_of(self, needle: str) -> int:
        for index, name in enumerate(self.names):
            if needle in name:
                return index
        self.fail(f"the publish job has no step named {needle!r}: {self.names}")

    def test_a_repeated_upload_replaces_only_the_files_of_this_release(self):
        step = steps_of(self.publish)[self.index_of("Attach the artifacts")]
        text = step_text(step)
        self.assertIn('gh release upload "$GITHUB_REF_NAME"', text)
        self.assertIn("--clobber", text)

    def test_the_publication_only_ever_unpublishes_the_draft(self):
        step = steps_of(self.publish)[self.index_of("Publish the verified release")]
        text = step_text(step)
        self.assertIn('gh release edit "$GITHUB_REF_NAME" --draft=false', text)
        self.assertNotIn("--draft=true", text)

    def test_the_staging_tree_is_removed_even_when_the_run_failed(self):
        cleanup = self.release["jobs"]["cleanup-staging"]
        self.assertIn("always()", str(cleanup.get("if")))
        text = job_text(cleanup)
        self.assertIn("rpm-staging/", text)
        self.assertIn("verify-staging-gone.sh", text)

    def test_a_failed_smoke_restores_the_previous_production_tree(self):
        rollback = steps_of(self.publish)[self.index_of("Roll back the production repository")]
        self.assertIn("always()", str(rollback.get("if")))
        condition = str(rollback.get("if"))
        self.assertIn("steps.production-smoke.outcome != 'success'", condition)
        self.assertIn("steps.latest-release-final.outcome == 'failure'", condition)
        self.assertIn("steps.promote.outcome == 'success'", condition)

    def test_the_restored_tree_is_proven_over_https(self):
        self.assertIn("Verify the production rollback", self.names)
        self.assertIn("verify-production-rollback.sh", job_text(self.publish))

    def test_the_failed_rpm_payload_is_removed(self):
        self.assertIn("Remove the failed RPM payload", self.names)

    def test_a_failed_check_keeps_the_release_a_draft(self):
        # The publication is the last step, so every check that could refuse
        # has already refused before the draft is published.
        self.assertEqual(len(self.names) - 1, self.index_of("Publish the verified release"))

    def test_the_publish_job_requires_every_build_to_have_succeeded(self):
        condition = str(self.publish.get("if"))
        self.assertIn("always()", condition)
        self.assertIn("needs.android.result == 'success'", condition)
        self.assertIn("needs.desktop.result == 'success'", condition)
        self.assertIn("needs.meta.result == 'success'", condition)


class PullRequestTitleTest(unittest.TestCase):
    """3.8 — the pull request title is a Conventional Commit."""

    def setUp(self) -> None:
        self.ci = load("ci.yml")

    def test_the_check_runs_on_every_event_that_can_change_the_title(self):
        pull_request = triggers(self.ci)["pull_request"]
        types = set(pull_request["types"])
        self.assertEqual({"opened", "synchronize", "reopened", "edited"}, types)

    def test_the_check_reads_the_title_of_the_pull_request(self):
        job = self.ci["jobs"]["pr-title"]
        text = job_text(job)
        self.assertIn("github.event.pull_request.title", text)
        self.assertIn("commitlint", text)
        self.assertEqual("read", job["permissions"].get("contents"))

    def test_the_check_is_part_of_the_gate_the_merge_reads(self):
        gate = self.ci["jobs"]["ci-gate"]
        self.assertIn("pr-title", gate["needs"])

    def test_a_malformed_title_fails_the_check(self):
        commitlint = ROOT / "node_modules" / ".bin" / "commitlint"
        if not commitlint.exists():
            self.skipTest("the linter is not installed (npm ci has not run here)")
        for title, valid in (
            ("feat(core): a new thing", True),
            ("fix: a repair", True),
            ("chore(deps): a bump", True),
            ("not a conventional commit", False),
            ("Feat: a capitalised type", False),
        ):
            with self.subTest(title=title):
                result = subprocess.run(
                    [str(commitlint), "--verbose"],
                    input=f"{title}\n",
                    capture_output=True,
                    text=True,
                    cwd=str(ROOT),
                    check=False,
                )
                self.assertEqual(0 if valid else 1, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
