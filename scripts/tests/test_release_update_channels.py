"""Tests for the release workflow's supported update channels.

The pieces are tested separately by test_release_versions.py and
test_rpm_repository.py. This file checks the wiring: the release job must run those
pieces, deploy the Pages tree before publishing the draft, and use the same Pages
concurrency group as the Allure publication.
"""

import pathlib
import re
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
RELEASE = ROOT / ".github" / "workflows" / "release.yml"
CI = ROOT / ".github" / "workflows" / "ci.yml"

#: The character a markdown code span is written with.
BACKTICK = chr(96)


def load(path):
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def steps(job):
    return job.get("steps") or []


def step_named(job, name):
    for step in steps(job):
        if step.get("name") == name:
            return step
    raise AssertionError(f"no step named {name!r}")


def step_names(job):
    return [step.get("name") for step in steps(job)]


class ReleaseWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.workflow = load(RELEASE)
        self.jobs = self.workflow["jobs"]

    def test_meta_requires_the_rpm_signing_secrets_on_a_tag(self):
        # The key lives in the `production` environment, so the job that holds
        # it is the job that checks it: `publish`, before anything is signed.
        publish = self.jobs["publish"]
        rpm = step_named(publish, "Require the RPM repository signing key")
        self.assertIn("RPM_GPG_PRIVATE_KEY_BASE64", str(rpm.get("env")))
        self.assertIn("RPM_GPG_KEY_ID", str(rpm.get("env")))
        # It fails closed: a missing key stops the job before a package is
        # signed, and the publish job's first step is that check.
        self.assertIn("exit 1", rpm["run"])
        self.assertEqual(steps(publish)[0].get("name"),
                         "Require the RPM repository signing key")
        # The version computation holds no secret at all.
        self.assertNotIn("rpm_signing", self.jobs["meta"]["outputs"])

    def test_meta_exposes_the_linux_package_version(self):
        meta = self.jobs["meta"]
        self.assertIn("linux_package_version", meta["outputs"])
        parse = next(step for step in steps(meta) if step.get("id") == "v")
        # The facts come from one script, which writes the outputs itself.
        self.assertIn("scripts/release/release-versions.sh", parse["run"])

    def test_desktop_passes_the_linux_version_to_gradle(self):
        package = step_named(self.jobs["desktop"], "Package")
        self.assertIn('-PlinuxPackageVersion="$LINUX_PKG_VERSION"', package["run"])
        self.assertIn("needs.meta.outputs.linux_package_version", str(package["env"]))

    def test_android_identity_is_read_from_the_apk(self):
        run = step_named(self.jobs["android"], "Stage and verify the embedded version")["run"]
        self.assertIn("dump badging", run)
        # The identity is read with the tool that printed it, and each of the
        # three values is compared with the version this release was given.
        self.assertIn("com.singularity.todo", run)
        self.assertIn("versionName", run)
        self.assertIn("versionCode", run)
        self.assertNotIn("release_version.py", run)

    def test_a_release_compares_the_explicit_counter_with_every_tag(self):
        run = step_named(
            self.jobs["meta"], "A new release cannot reuse or lower an Android versionCode"
        )["run"]
        self.assertIn("git fetch --prune --tags --force origin", run)
        self.assertIn("+refs/heads/main:refs/remotes/origin/main", run)
        # The comparison is a call to the one script that owns the version
        # facts, against the tags that are already on main.
        self.assertIn("scripts/release/release-versions.sh", run)
        self.assertIn("--check-version-code", run)
        self.assertIn('"$VERSION_CODE"', run)
        self.assertIn("origin/main", run)
        # The tag of this release is already in main's history — semantic-release
        # pushed it before the publisher started — so it is excluded by name.
        # Without that exclusion every normal release compares its code with
        # itself and fails.
        self.assertIn('--exclude-tag "$GITHUB_REF_NAME"', run)

    def test_the_comparison_is_strict(self):
        # A code that is EQUAL to an earlier one is a collision, not an
        # improvement: the comparison stops the release at >=, never at >.
        script = (
            ROOT / "scripts" / "release" / "release-versions.sh"
        ).read_text(encoding="utf-8")
        self.assertIn('"$previous" -ge "$code"', script)
        self.assertNotIn('"$previous" -gt "$code"', script)

    def test_a_release_must_be_the_release_main_points_at(self):
        run = step_named(
            self.jobs["meta"], "Tag must be the release main points at"
        )["run"]
        # The tagged commit has to be contained in main...
        self.assertIn('git merge-base --is-ancestor "$GITHUB_SHA" origin/main', run)
        # ...and the tag has to be the release main points at: the same rule the
        # version authority applies before it tags, applied to the object this
        # workflow owns — the tag.
        self.assertIn("scripts/release/release-versions.sh", run)
        self.assertIn("--check-latest-release", run)
        self.assertIn('"$GITHUB_REF_NAME"', run)
        self.assertIn("origin/main", run)

    def test_the_ci_verdict_of_the_release_is_read_from_the_check_runs(self):
        # The publisher asks the Checks API about the exact commit, not the
        # workflow runs: the run list has the wrong answer when an old
        # success and a newer failure coexist.
        step = step_named(self.jobs["meta"], "The CI gate of this exact commit must be green")
        run = str(step["run"])
        self.assertIn("commits/$GITHUB_SHA/check-runs", run)
        self.assertIn("filter=latest", run)
        self.assertIn('select(.name == "CI gate")', run)
        self.assertIn('select(.head_sha == $sha)', run)
        self.assertIn('select(.app.slug == "github-actions")', run)
        self.assertIn('select(.status == "completed")', run)
        self.assertIn('select(.conclusion == "success")', run)

    def test_the_publisher_never_asks_for_a_successful_workflow_run(self):
        # The old query filtered by success before it limited the sample, so
        # an old success could vouch for a commit whose latest run failed.
        for job in self.jobs.values():
            for step in steps(job):
                self.assertNotIn("gh run list", str(step.get("run") or ""))

    def test_the_publisher_may_read_the_check_runs_and_nothing_else(self):
        meta = self.jobs["meta"]
        self.assertEqual({"checks": "read", "contents": "read"}, meta.get("permissions"))

    def test_publish_requires_an_available_rpm_signing_key(self):
        # The publish job does not read the key to decide whether it may run;
        # it reads it to sign with it, and it fails closed when it is absent.
        condition = str(self.jobs["publish"].get("if"))
        self.assertNotIn("rpm_signing", condition)
        publish = self.jobs["publish"]
        self.assertEqual(publish.get("environment"), "production")
        self.assertEqual(publish.get("permissions"), {"contents": "write"})

    def test_windows_is_required_only_when_its_certificate_is_configured(self):
        condition = str(self.jobs["publish"].get("if"))
        self.assertIn("needs.desktop-windows.outputs.msi != 'true'", condition)
        self.assertIn("needs.desktop-windows.result == 'success'", condition)
        # The certificate is an environment secret, so the job that holds it is
        # the job that checks it; the answer travels as a job output, not as a
        # secret read by the version computation.
        windows = self.jobs["desktop-windows"]
        self.assertEqual(windows.get("environment"), "windows-signing")
        cert = step_named(windows, "Look for the Windows signing certificate")
        self.assertIn("present", str(cert))
        self.assertEqual(windows["outputs"]["msi"], "${{ steps.cert.outputs.present }}")
        self.assertNotIn("windows_cert", self.jobs["meta"]["outputs"])

    def test_each_signing_credential_has_an_environment_of_its_own(self):
        # One credential per environment. A shared environment would have given
        # the Android job the Windows certificate and the Windows job the
        # Android keystore.
        android = self.jobs["android"]
        windows = self.jobs["desktop-windows"]
        publish = self.jobs["publish"]
        self.assertEqual("android-signing", android.get("environment"))
        self.assertEqual("windows-signing", windows.get("environment"))
        self.assertEqual("production", publish.get("environment"))
        self.assertNotEqual(android.get("environment"), windows.get("environment"))

    def test_only_the_job_that_signs_names_a_signing_environment(self):
        owners = {
            job.get("environment"): name
            for name, job in self.jobs.items()
            if job.get("environment") in {"android-signing", "windows-signing"}
        }
        self.assertEqual(
            {"android-signing": "android", "windows-signing": "desktop-windows"},
            owners,
        )

    def test_the_manual_twins_name_no_environment_at_all(self):
        # The manual twin of a signing job names no environment: naming one IS
        # the grant, so a twin that named one would hold the credential even
        # if none of its steps read it.
        for name in ("android-dry-run", "desktop-windows-dry-run"):
            self.assertIsNone(self.jobs[name].get("environment"), name)

    def test_no_build_job_reaches_the_publishing_environment(self):
        for name, job in self.jobs.items():
            if name == "publish":
                continue
            self.assertNotEqual(
                "production", job.get("environment"), f"{name} may reach the RPM key"
            )

    def test_the_version_job_holds_no_secret(self):
        meta = self.jobs["meta"]
        self.assertIsNone(meta.get("environment"))
        for step in steps(meta):
            for value in (step.get("env") or {}).values():
                self.assertNotIn("secrets.", str(value))

    def test_a_secret_reaches_a_step_only_through_its_environment(self):
        # A secret that is interpolated into a script is a secret that can end
        # up in a log line. The only way in is the environment of the step.
        for name, job in self.jobs.items():
            self.assertNotIn("secrets.", str(job.get("outputs", "")))
            self.assertNotIn("secrets.", str(job.get("env", "")))
            allowed = 0
            for step in steps(job):
                self.assertNotIn(
                    "secrets.",
                    str(step.get("run", "")),
                    f"a secret is interpolated into a script of {name}",
                )
                allowed += str(step.get("with", "")).count("secrets.")
                for value in (step.get("env") or {}).values():
                    allowed += str(value).count("secrets.")
            self.assertEqual(
                allowed,
                str(job).count("secrets."),
                "a secret is read from somewhere other than a step environment or input",
            )

    def test_the_publish_job_cannot_read_a_signing_key(self):
        publish = str(self.jobs["publish"])
        for secret in (
            "ANDROID_KEYSTORE",
            "ANDROID_KEY_ALIAS",
            "ANDROID_KEY_PASSWORD",
            "WINDOWS_CERT",
        ):
            self.assertNotIn(secret, publish, f"the publish job can read {secret}")

    def test_the_certificate_fingerprint_reaches_the_android_job_as_a_variable(self):
        # A fingerprint is not a secret, but it belongs to the signing
        # environment, and it arrives as an environment variable rather than
        # as an expression pasted into the script that reads it.
        stage = step_named(self.jobs["android"], "Stage and verify the embedded version")
        self.assertEqual(
            "${{ vars.ANDROID_CERT_FINGERPRINT }}", stage["env"]["EXPECTED_CERT_SHA256"]
        )
        self.assertIn('expected_sha256="$EXPECTED_CERT_SHA256"', stage["run"])
        self.assertNotIn("${{ vars.ANDROID_CERT_FINGERPRINT }}", stage["run"])

    def test_the_release_is_published_only_after_the_repository_deploy(self):
        names = step_names(self.jobs["publish"])
        sign = names.index("Sign the RPM that will be published")
        scriptlets = names.index("Record the RPM scriptlets")
        manifest = names.index("Artifact manifest")
        stage = names.index("Stage the signed DNF repository")
        draft = names.index("Attach the artifacts to the semantic-release draft")
        assets = names.index("Verify the draft release assets")
        staged_pages = names.index("Publish the staged gh-pages tree")
        staging_smoke = names.index("Verify HTTPS staging repository install and upgrade")
        promote = names.index("Promote the tested repository to production")
        promoted_pages = names.index("Publish the promoted gh-pages tree")
        production_smoke = names.index("Verify HTTPS production repository install and upgrade")
        rollback = names.index("Roll back the production repository")
        publish_rollback = names.index("Publish the production rollback")
        verify_rollback = names.index("Verify the production rollback")
        publish = names.index("Publish the verified release")
        self.assertLess(sign, scriptlets)
        self.assertLess(scriptlets, manifest)
        self.assertLess(manifest, stage)
        self.assertLess(stage, draft)
        self.assertLess(draft, assets)
        self.assertLess(assets, staged_pages)
        self.assertLess(staged_pages, staging_smoke)
        self.assertLess(staging_smoke, promote)
        self.assertLess(promote, promoted_pages)
        self.assertLess(promoted_pages, production_smoke)
        self.assertLess(production_smoke, rollback)
        self.assertLess(rollback, publish_rollback)
        self.assertLess(publish_rollback, verify_rollback)
        self.assertLess(verify_rollback, publish)
        self.assertLess(production_smoke, publish)
        self.assertIn(
            "dist/RPM-SCRIPTS.txt",
            step_named(self.jobs["publish"], "Artifact manifest")["run"],
        )
        stage_run = step_named(self.jobs["publish"], "Stage the signed DNF repository")["run"]
        self.assertIn(
            "rpm-staging/${{ github.run_id }}/rpm",
            str(step_named(self.jobs["publish"], "Stage the signed DNF repository")["env"]),
        )
        self.assertIn("cp -a gh-pages/rpm", stage_run)
        self.assertNotIn("http://maxdrobin.ru", str(self.jobs["publish"]))
        draft_run = step_named(
            self.jobs["publish"], "Attach the artifacts to the semantic-release draft"
        )["run"]
        # The draft belongs to semantic-release: this workflow attaches assets
        # to it and publishes it. It never creates a release and never deletes
        # one — a draft that carries the generated release notes must survive.
        self.assertNotIn("gh release delete", draft_run)
        self.assertNotIn("gh release create", draft_run)
        self.assertIn("gh release upload", draft_run)
        self.assertIn("--clobber", draft_run)
        # The wait for the draft is one script, and the script is the one that
        # checks that the draft is a draft of THIS tag at THIS commit.
        self.assertIn("scripts/release/wait-for-release-draft.sh", draft_run)
        self.assertIn('"$GITHUB_REF_NAME" "$GITHUB_SHA"', draft_run)
        assets_run = step_named(self.jobs["publish"], "Verify the draft release assets")["run"]
        self.assertIn("sha256sum -c SHA256SUMS.txt", assets_run)
        final_run = step_named(self.jobs["publish"], "Publish the verified release")["run"]
        self.assertIn('git rev-parse "$GITHUB_REF_NAME^{}"', final_run)
        self.assertIn('"$actual" = "$GITHUB_SHA"', final_run)
        promote_run = step_named(
            self.jobs["publish"], "Promote the tested repository to production"
        )["run"]
        self.assertIn("render-repo", promote_run)
        self.assertIn('diff -r "$staging_site/rpm/x86_64" gh-pages/rpm/x86_64', promote_run)
        self.assertIn("cp -a gh-pages/rpm \"$previous_site/rpm\"", promote_run)
        self.assertIn("previous_site=$previous_site", promote_run)
        staging_run = step_named(
            self.jobs["publish"], "Verify HTTPS staging repository install and upgrade"
        )["run"]
        self.assertIn('smoke-rpm-repository.sh "$REPO_ROOT"', staging_run)
        production_run = step_named(
            self.jobs["publish"], "Verify HTTPS production repository install and upgrade"
        )["run"]
        self.assertIn('smoke-rpm-repository.sh "$REPO_ROOT"', production_run)
        production_env = step_named(
            self.jobs["publish"], "Verify HTTPS production repository install and upgrade"
        )["env"]
        self.assertEqual(
            "https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm",
            production_env["REPO_ROOT"],
        )
        https_run = step_named(
            self.jobs["publish"], "Verify HTTPS staging repository install and upgrade"
        )[
            "run"
        ]
        self.assertIn("smoke-rpm-repository.sh", https_run)

    def test_the_staging_and_production_smoke_share_one_script(self):
        script = (
            ROOT / "scripts" / "release" / "smoke-rpm-repository.sh"
        ).read_text(encoding="utf-8")
        self.assertIn('endswith("-linux-x64.rpm")', script)
        self.assertIn('-e REPO_ROOT="$repo_root"', script)
        self.assertIn("verify-rpm-repository.py", script)
        self.assertIn('select(.tagName | startswith("v"))', script)

    def test_pages_keeps_large_rpm_off_the_tree(self):
        stage = step_named(self.jobs["publish"], "Stage the signed DNF repository")
        self.assertIn("--package-base-url", stage["run"])
        self.assertIn("releases/download", stage["env"]["PACKAGE_BASE_URL"])
        self.assertIn("-size +100M", stage["run"])
        promote = step_named(self.jobs["publish"], "Promote the tested repository to production")
        self.assertIn("--allow-external-packages", promote["run"])
        names = step_names(self.jobs["publish"])
        self.assertLess(
            names.index("Publish the RPM payload asset"),
            names.index("Attach the artifacts to the semantic-release draft"),
            "the staging metadata points at the payload before it is smoked",
        )
        self.assertIn("Remove the failed RPM payload", names)
        self.assertIn("FAILED_RPM_URL", str(
            step_named(self.jobs["publish"], "Verify the production rollback")["env"]
        ))

    def test_staging_is_removed_even_when_the_smoke_fails(self):
        publish_steps = self.jobs["publish"]["steps"]
        cleanup = step_named(self.jobs["publish"], "Remove this run's staging tree")
        publish = step_named(self.jobs["publish"], "Publish the staging cleanup to gh-pages")
        report = step_named(self.jobs["publish"], "Report staging cleanup")
        self.assertEqual("always()", cleanup["if"])
        self.assertIn("steps.remove-staging.outcome == 'success'", publish["if"])
        self.assertEqual("always()", report["if"])
        self.assertIn("gh-pages/rpm-staging/${GITHUB_RUN_ID}", cleanup["run"])
        self.assertNotIn("rm -rf gh-pages/rpm", cleanup["run"])
        self.assertIn("could not be published", report["run"])
        self.assertEqual("pages-publish", self.jobs["publish"]["concurrency"]["group"])
        cleanup_index = publish_steps.index(cleanup)
        publish_index = publish_steps.index(publish)
        self.assertLess(cleanup_index, publish_index)

    def test_smoke_waits_for_the_expected_repomd_before_dnf(self):
        script = (
            ROOT / "scripts" / "release" / "smoke-rpm-repository.sh"
        ).read_text(encoding="utf-8")
        self.assertIn("EXPECTED_REPOMD", script)
        self.assertIn("cmp -s \"$remote_repomd\" \"$EXPECTED_REPOMD\"", script)
        self.assertIn("REPOMD_WAIT_SECONDS", script)
        self.assertIn("while (( SECONDS <= deadline ))", script)
        self.assertIn("timed out after", script)
        staging_env = step_named(
            self.jobs["publish"], "Verify HTTPS staging repository install and upgrade"
        )["env"]
        production_env = step_named(
            self.jobs["publish"], "Verify HTTPS production repository install and upgrade"
        )["env"]
        self.assertIn("EXPECTED_REPOMD", staging_env)
        self.assertEqual("gh-pages/rpm/x86_64/repodata/repomd.xml", production_env["EXPECTED_REPOMD"])

    def test_staging_cleanup_is_serialized_and_unprivileged(self):
        cleanup = step_named(self.jobs["publish"], "Publish the staging cleanup to gh-pages")
        uses = cleanup["uses"]
        self.assertIn("peaceiris/actions-gh-pages", uses)
        self.assertEqual("${{ secrets.GITHUB_TOKEN }}", cleanup["with"]["github_token"])
        self.assertNotIn("sudo", cleanup.get("run", ""))

    def test_a_cancelled_publish_has_a_fallback_cleanup_job(self):
        cleanup_job = self.jobs["cleanup-staging"]
        self.assertEqual("always() && github.event_name == 'push'", str(cleanup_job["if"]))
        self.assertEqual(["meta", "publish"], cleanup_job["needs"])
        self.assertEqual("pages-publish", cleanup_job["concurrency"]["group"])
        self.assertEqual("max", cleanup_job["concurrency"]["queue"])
        checkouts = [step for step in steps(cleanup_job) if str(step.get("uses", "")).startswith("actions/checkout")]
        self.assertEqual(2, len(checkouts), "cleanup needs the tagged scripts and gh-pages")
        self.assertNotIn("ref", checkouts[0].get("with", {}))
        self.assertEqual("gh-pages", checkouts[1]["with"]["ref"])
        verify = step_named(cleanup_job, "Verify the staging URL is gone")
        self.assertIn("verify-staging-gone.sh", verify["run"])
        self.assertIn("needs.meta.outputs.version", str(verify["run"]))
        remove = step_named(cleanup_job, "Remove any remaining staging tree for this run")
        self.assertIn("gh-pages/rpm-staging/${GITHUB_RUN_ID}", remove["run"])

    def test_the_pages_budget_belongs_to_the_job_that_publishes(self):
        """The budget that timed out is the publish job's, not another job's.

        #3412 raised the android job's timeout instead; v0.2.3-rc.6 then spent
        the publish job's 30 minutes inside the production publish.
        """
        self.assertGreaterEqual(self.jobs["publish"]["timeout-minutes"], 60)

    def test_production_failure_restores_the_saved_tree_before_the_release_is_published(self):
        publish_job = self.jobs["publish"]
        promote = step_named(publish_job, "Promote the tested repository to production")
        publish_production = step_named(publish_job, "Publish the promoted gh-pages tree")
        production_smoke = step_named(
            publish_job, "Verify HTTPS production repository install and upgrade"
        )
        rollback = step_named(publish_job, "Roll back the production repository")
        publish_rollback = step_named(publish_job, "Publish the production rollback")
        verify_rollback = step_named(publish_job, "Verify the production rollback")
        final = step_named(publish_job, "Publish the verified release")

        self.assertIn("previous_site", promote["run"])
        self.assertIn("cp -a gh-pages/rpm", promote["run"])
        self.assertEqual("promote", promote["id"])
        self.assertEqual("publish-production", publish_production["id"])
        self.assertEqual("production-smoke", production_smoke["id"])
        self.assertIs(True, publish_production["continue-on-error"])
        self.assertIs(True, production_smoke["continue-on-error"])
        self.assertIs(True, rollback["continue-on-error"])
        self.assertIn("steps.promote.outcome == 'success'", str(rollback["if"]))
        self.assertIn("steps.publish-production.outcome != 'success'", str(rollback["if"]))
        self.assertIn("steps.production-smoke.outcome != 'success'", str(rollback["if"]))
        self.assertIn("PREVIOUS_SITE", str(rollback["env"]))
        self.assertIn("cp -a \"$PREVIOUS_SITE/rpm\" gh-pages/rpm", rollback["run"])
        self.assertIn("verify-production-rollback.sh", verify_rollback["run"])
        self.assertNotIn("production-smoke", str(final.get("if", "")))

    def test_rollback_is_verified_over_https(self):
        script = (
            ROOT / "scripts" / "release" / "verify-production-rollback.sh"
        ).read_text(encoding="utf-8")
        self.assertIn("cmp -s \"$observed_repomd\" \"$expected_repomd\"", script)
        self.assertIn("cmp -s \"$observed_signature\" \"$expected_signature\"", script)
        self.assertIn("failed_rpm_url", script)
        self.assertIn("--proto '=https'", script)
        self.assertIn("--proto-redir '=https'", script)
        self.assertIn("ROLLBACK_WAIT_SECONDS", script)

    def test_rollback_proves_the_whole_repository_is_usable(self):
        script = (
            ROOT / "scripts" / "release" / "verify-production-rollback.sh"
        ).read_text(encoding="utf-8")
        self.assertIn("expected_key", script)
        self.assertIn("metadata.tsv", script)
        self.assertIn("checksum_kind", script)
        self.assertIn("dnf makecache", script)
        self.assertIn("--verify", script)

    def test_cleanup_job_checks_every_public_staging_artifact(self):
        script = (
            ROOT / "scripts" / "release" / "verify-staging-gone.sh"
        ).read_text(encoding="utf-8")
        for artifact in (
            "singularity-todo.repo",
            "RPM-GPG-KEY-singularity",
            "repomd.xml",
            "repomd.xml.asc",
            "singularity-$version-linux-x64.rpm",
        ):
            with self.subTest(artifact=artifact):
                self.assertIn(artifact, script)
        self.assertIn("--proto", script)
        self.assertIn("=https", script)
        self.assertIn("STAGING_GONE_WAIT_SECONDS", script)

    def test_inline_cleanup_proves_absence_before_promotion(self):
        names = step_names(self.jobs["publish"])
        cleanup = names.index("Publish the staging cleanup to gh-pages")
        verify = names.index("Verify the staging repository is no longer public")
        promote = names.index("Promote the tested repository to production")
        self.assertLess(cleanup, verify)
        self.assertLess(verify, promote)
        step = step_named(
            self.jobs["publish"], "Verify the staging repository is no longer public"
        )
        self.assertIn("verify-staging-gone.sh", step["run"])
        self.assertIn("needs.meta.outputs.version", str(step["run"]))


class DryRunSecretBoundaryTest(unittest.TestCase):
    """The manual run holds no production credential.

    `workflow_dispatch` can be started for any ref, and the workflow runs the
    code of that ref — so a manual run is not trusted code, whatever started
    it. The boundary is therefore not a condition on a signing step: it is the
    environment of a job. A job that names `android-signing` holds the
    production keystore, and a job that names `windows-signing` holds the
    Authenticode certificate, whether or not any of its steps read them.

    So the signed build and the unsigned build are two jobs, and only the
    signed one names an environment. These tests read the workflow and
    evaluate its job conditions for the two events, so the claim is about
    which jobs a manual run starts — not about a word in a comment.
    """

    #: The credentials that must not reach a manual run.
    SIGNING_SECRETS = (
        "ANDROID_KEYSTORE_BASE64",
        "ANDROID_KEYSTORE_PASSWORD",
        "ANDROID_KEY_ALIAS",
        "ANDROID_KEY_PASSWORD",
        "WINDOWS_CERT_BASE64",
        "WINDOWS_CERT_PASSWORD",
    )

    #: The environments that hold a credential of the release.
    SIGNING_ENVIRONMENTS = {"android-signing", "windows-signing", "production"}

    def setUp(self):
        self.workflow = load(RELEASE)
        self.jobs = self.workflow["jobs"]

    def _runs_on(self, job, event):
        """Would this job start for this event?

        The conditions of this workflow are about the event and about nothing
        else, so they can be evaluated here. A condition this test cannot
        evaluate is a failure and not a guess: the answer would be a guess.
        """
        condition = str(job.get("if") or "")
        if not condition:
            return True
        if "github.event_name != 'push'" in condition:
            return event != "push"
        if "github.event_name == 'push'" in condition:
            return event == "push"
        raise AssertionError(f"a job condition this test cannot evaluate: {condition!r}")

    def _manual_jobs(self):
        return {
            name: job
            for name, job in self.jobs.items()
            if self._runs_on(job, "workflow_dispatch")
        }

    def _push_jobs(self):
        return {
            name: job
            for name, job in self.jobs.items()
            if self._runs_on(job, "push")
        }

    def test_a_manual_run_starts_no_job_that_names_an_environment(self):
        manual = self._manual_jobs()
        # The manual twins are there, and they are the only build jobs.
        self.assertIn("android-dry-run", manual)
        self.assertIn("desktop-windows-dry-run", manual)
        for name, job in manual.items():
            self.assertIsNone(
                job.get("environment"), f"{name} holds an environment on a manual run"
            )

    def test_a_manual_run_starts_no_signed_build(self):
        manual = self._manual_jobs()
        for name in ("android", "desktop-windows", "publish", "cleanup-staging"):
            self.assertNotIn(name, manual, f"a manual run starts {name}")

    def test_a_manual_run_reads_no_signing_credential(self):
        for name, job in self._manual_jobs().items():
            text = str(job)
            for secret in self.SIGNING_SECRETS:
                self.assertNotIn(secret, text, f"{name} can read {secret}")

    def test_the_only_secret_a_manual_run_can_read_is_not_a_credential(self):
        # The Google client id is not a credential: it ships inside every copy
        # of the app that uses it, and it is a repository secret, so it needs
        # no environment. It is the only secret a manual run may read.
        for name, job in self._manual_jobs().items():
            for step in steps(job):
                for value in (step.get("env") or {}).values():
                    for secret in re.findall(r"secrets\.([A-Z_]+)", str(value)):
                        self.assertEqual(
                            "GOOGLE_CLIENT_ID", secret, f"{name} reads {secret}"
                        )

    def test_every_job_that_holds_a_credential_runs_only_for_a_tag_push(self):
        for name, job in self.jobs.items():
            if job.get("environment") in self.SIGNING_ENVIRONMENTS:
                self.assertIn(
                    "github.event_name == 'push'",
                    str(job.get("if")),
                    f"{name} holds a credential and is not push-only",
                )

    def test_the_manual_android_build_never_receives_the_keystore(self):
        job = self.jobs["android-dry-run"]
        # There is no step that provisions a key, and no step that writes a
        # signing configuration into the environment of the build: Gradle
        # never sees a production password.
        self.assertNotIn("Provision signing key", step_names(job))
        for step in steps(job):
            self.assertNotIn("SIGNING_KEY", str(step.get("run", "")))

    def test_the_manual_android_build_still_verifies_the_apk(self):
        # What can be checked without a key survives: the identity of the APK
        # is read from the APK itself, and the release manifest is checked for
        # the test scaffolding it must not carry.
        stage = step_named(self.jobs["android-dry-run"], "Stage and verify the embedded version")
        run = stage["run"]
        self.assertIn('[ "$apk_package" = "com.singularity.todo" ]', run)
        self.assertIn('[ "$apk_name" = "$VERSION" ]', run)
        self.assertIn('[ "$apk_code" = "$VERSION_CODE" ]', run)
        self.assertIn("androidx.activity.ComponentActivity", run)
        # The signature check cannot survive: there is no certificate.
        self.assertNotIn("apksigner", run)
        self.assertNotIn("EXPECTED_CERT_SHA256", str(stage))

    def test_the_signed_android_build_still_fails_closed(self):
        provision = step_named(self.jobs["android"], "Provision signing key")
        self.assertIn("ANDROID_KEYSTORE_BASE64", str(provision.get("env")))
        self.assertIn("exit 1", provision["run"])

    def test_the_manual_windows_build_signs_nothing(self):
        job = self.jobs["desktop-windows-dry-run"]
        names = step_names(job)
        self.assertNotIn("Sign MSI (Authenticode)", names)
        self.assertNotIn("Validate signing secrets", names)
        for step in steps(job):
            self.assertNotIn("WINDOWS_CERT", str(step))
        # The MSI is staged, and it is unsigned: there was no certificate.
        stage = step_named(job, "Stage the unsigned MSI")
        self.assertIn("windows-x64.msi", stage["run"])

    def test_the_signed_msi_is_verified_before_it_is_staged(self):
        # Signing is not verifying: the fact that a certificate was applied to
        # the file says nothing about whether the file carries a valid
        # signature. The step below is the check that turns the first into the
        # second, and it has to happen before the installer is staged and
        # uploaded.
        job = self.jobs["desktop-windows"]
        names = step_names(job)
        self.assertIn("Verify the MSI signature", names)
        signed = names.index("Sign MSI (Authenticode)")
        verified = names.index("Verify the MSI signature")
        staged = names.index("Stage signed MSI")
        self.assertLess(signed, verified)
        self.assertLess(verified, staged)

        step = step_named(job, "Verify the MSI signature")
        run = step["run"]
        # The signature is verified with a tool that can verify it — the same
        # two tools the signing step may use.
        self.assertIn("signtool verify", run)
        self.assertIn("osslsigncode verify", run)
        # Fail-closed: a runner with no verification tool refuses instead of
        # publishing an unverified installer.
        self.assertIn("exit 1", run)
        # The step reads no secret. The certificate is not needed to check a
        # signature, and a step that can read the password is a step that can
        # leak it.
        self.assertNotIn("secrets.", str(step.get("env") or ""))
        self.assertNotIn("WINDOWS_CERT", str(step))
        # A failed verification must not be ignored: no `continue-on-error`,
        # no `|| true`.
        self.assertNotIn("continue-on-error", step)
        self.assertNotIn("|| true", run)

    def test_the_unsigned_msi_is_not_verified(self):
        # The dry run has no certificate, so its MSI carries no signature, so
        # there is nothing to verify: a verification step there would fail
        # the dry run for the wrong reason.
        job = self.jobs["desktop-windows-dry-run"]
        self.assertNotIn("Verify the MSI signature", step_names(job))

    def test_the_publish_refuses_an_incomplete_or_unverified_file_set(self):
        publish = self.jobs["publish"]
        names = step_names(publish)

        # The set that was built and the set that was uploaded are compared
        # name by name: a file that did not reach the draft, or a file that
        # was never built, stops the release.
        assets = step_named(publish, "Verify the draft release assets")["run"]
        self.assertIn("expected=", assets)
        self.assertIn("actual=", assets)
        self.assertIn('[ "$expected" = "$actual" ]', assets)
        # And the files that reached the draft are the ones whose checksums
        # were written: the sums are verified after the upload, on the
        # downloaded copy.
        self.assertIn("sha256sum -c SHA256SUMS.txt", assets)

        # The manifest and the checksums are part of the set: they are built
        # before the upload, so the comparison above covers them too.
        manifest = step_named(publish, "Artifact manifest")["run"]
        self.assertIn("dist/MANIFEST.txt", manifest)
        checksums = step_named(publish, "Checksums")["run"]
        self.assertIn("SHA256SUMS.txt", checksums)

        # The comparison happens before the release is published — a release
        # whose file set was never verified is never public.
        self.assertLess(
            names.index("Verify the draft release assets"),
            names.index("Publish the verified release"),
        )

        # The platform packages are required by the job conditions, not by
        # luck: the Android and the desktop jobs must have succeeded, and the
        # Windows one must have succeeded whenever there is a certificate to
        # sign the MSI with.
        condition = str(publish.get("if"))
        self.assertIn("needs.android.result == 'success'", condition)
        self.assertIn("needs.desktop.result == 'success'", condition)
        self.assertIn("needs.desktop-windows.outputs.msi != 'true'", condition)
        self.assertIn("needs.desktop-windows.result == 'success'", condition)

    def test_the_dry_run_artifacts_carry_a_name_of_their_own(self):
        # The publisher downloads every artifact named `release-*`. An unsigned
        # APK and an unsigned MSI must not answer to the names the publisher
        # collects.
        def artifact(name):
            for step in steps(self.jobs[name]):
                value = (step.get("with") or {}).get("name")
                if value:
                    return value
            raise AssertionError(f"{name} uploads nothing")

        self.assertEqual("release-android", artifact("android"))
        self.assertEqual("release-android-dry-run", artifact("android-dry-run"))
        self.assertEqual(
            "release-desktop-windows-x64-msi", artifact("desktop-windows")
        )
        self.assertEqual(
            "release-desktop-windows-x64-msi-dry-run",
            artifact("desktop-windows-dry-run"),
        )

    def test_a_manual_run_cannot_publish(self):
        publish = self.jobs["publish"]
        self.assertIn("github.event_name == 'push'", str(publish.get("if")))
        # The publisher needs the signed jobs: on a manual run they do not
        # run, so it cannot be reached even by accident.
        self.assertIn("android", publish.get("needs"))
        self.assertIn("desktop-windows", publish.get("needs"))


class PagesConcurrencyTest(unittest.TestCase):
    def test_rpm_and_allure_publications_share_one_group(self):
        release = load(RELEASE)["jobs"]["publish"]["concurrency"]["group"]
        allure = load(CI)["jobs"]["publish-allure"]["concurrency"]["group"]
        self.assertEqual("pages-publish", release)
        self.assertEqual(release, allure)
        self.assertEqual("max", load(RELEASE)["jobs"]["publish"]["concurrency"]["queue"])
        self.assertEqual("max", load(CI)["jobs"]["publish-allure"]["concurrency"]["queue"])


class DocumentationTest(unittest.TestCase):
    def test_the_release_counter_is_derived_not_committed(self):
        # The counter used to be a file a human advanced by hand. It is derived
        # from the commit history now, so there is no file to advance — and no
        # way to forget to advance it.
        self.assertFalse((ROOT / "config" / "release" / "version-code.txt").exists())
        script = (ROOT / "scripts" / "release" / "release-versions.sh").read_text(encoding="utf-8")
        self.assertIn("git rev-list --count", script)

    def test_android_and_desktop_paths_are_documented(self):
        doc = (ROOT / "docs" / "how-to" / "update-channels.md").read_text(encoding="utf-8")
        self.assertIn("Obtainium", doc)
        self.assertIn("dnf upgrade singularity-todo", doc)
        self.assertIn("repo_gpgcheck=1", doc)
        self.assertIn("~/.singularity-todo", doc)
        self.assertIn("https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm", doc)
        self.assertNotIn("http://maxdrobin.ru", doc)
        self.assertIn("0.2.2~rc.1", doc)
        self.assertIn("rpm-staging", doc)
        self.assertIn("repomd.xml.asc", doc)
        self.assertIn("Signing-key rotation", doc)

    def test_the_decision_records_why_copr_was_rejected(self):
        adr = (ROOT / "docs" / "decisions" / "2026-12-06-supported-update-channels.md").read_text(
            encoding="utf-8"
        )
        self.assertIn("COPR", adr)
        self.assertIn("FSL-1.1-ALv2", adr)


class ReleaseDocumentationTest(unittest.TestCase):
    """The document a maintainer follows has to be followable.

    The migration of the secrets is the part that is followed exactly once,
    by one person, under time pressure: a command that does not exist stops
    the release, and a step in the wrong order destroys the only copy of a
    signing key.
    """

    def setUp(self):
        self.doc = (ROOT / "docs" / "how-to" / "release.md").read_text(encoding="utf-8")

    def test_the_migration_uses_no_command_that_does_not_exist(self):
        # GitHub never returns the value of a secret, and there is no
        # command that reads one back: a migration that copies the old value
        # cannot be written.
        self.assertNotIn("gh secret get", self.doc)
        self.assertIn("write-only", self.doc)

    def test_the_migration_verifies_the_new_secrets_before_it_deletes_the_old_ones(self):
        listing = self.doc.index("gh secret list --env")
        deleting = self.doc.index("gh secret delete")
        self.assertLess(
            listing,
            deleting,
            "the old repository secrets are deleted before the new ones are verified",
        )

    def test_the_fingerprint_moves_as_a_variable(self):
        self.assertIn(
            "gh variable set ANDROID_CERT_FINGERPRINT --env android-signing", self.doc
        )
        self.assertNotIn("gh secret set ANDROID_CERT_FINGERPRINT", self.doc)

    def test_the_document_names_the_three_environments(self):
        for environment in ("android-signing", "windows-signing", "production"):
            self.assertIn(f"{BACKTICK}{environment}{BACKTICK}", self.doc)
        self.assertNotIn(f"{BACKTICK}production-signing{BACKTICK}", self.doc)

    def test_the_matrix_in_the_document_matches_the_workflow(self):
        # The document has a second copy of the table above, and a copy that
        # has drifted is a claim rather than a boundary.
        documented = {}
        for line in self.doc.splitlines():
            if not line.startswith(f"| {BACKTICK}"):
                continue
            cells = [cell.strip() for cell in line.strip("|").split("|")]
            if len(cells) < 4 or cells[0] != f"{BACKTICK}release.yml{BACKTICK}":
                continue
            documented[cells[1].strip(BACKTICK)] = cells[3].strip(BACKTICK)
        release = load(RELEASE)["jobs"]
        self.assertEqual(
            set(release),
            set(documented),
            "the document and the workflow disagree about the jobs of the release",
        )
        for job, environment in documented.items():
            self.assertEqual(
                release[job].get("environment") or "—",
                environment,
                f"the document and the workflow disagree about the environment of {job}",
            )

    def test_the_decision_names_the_same_environments(self):
        adr = (
            ROOT
            / "docs"
            / "decisions"
            / "2026-12-16-the-release-pipeline-is-scoped-by-environments.md"
        ).read_text(encoding="utf-8")
        for environment in ("android-signing", "windows-signing", "production"):
            self.assertIn(f"{BACKTICK}{environment}{BACKTICK}", adr)

    def test_the_document_points_at_the_specification_of_the_release_system(self):
        # The specification says what the pipeline has to be; the how-to says
        # how to run it. A newcomer has to be able to find the first from the
        # second, and the register is what turns "it is in force" into
        # something a machine can check.
        self.assertIn("specs/017-release-pipeline/spec.md", self.doc)
        self.assertIn("specs/017-release-pipeline/traceability.md", self.doc)
        for path in ("specs/017-release-pipeline/spec.md",
                     "specs/017-release-pipeline/traceability.md"):
            self.assertTrue((ROOT / path).is_file(), path)

    def test_the_document_says_how_to_turn_the_automation_off(self):
        # The automation is switched on by the operator, so the way to switch it
        # off has to be written down as well — without moving a tag and without
        # a second way of computing a version.
        self.assertIn("## Turning the automation off", self.doc)
        section = self.doc.split("## Turning the automation off", 1)[1].split("\n## ", 1)[0]
        # The caller of the release workflow is what has to go.
        self.assertIn("ci.yml", section)
        self.assertIn("semantic-release.yml", section)
        # The tag ruleset stays: it is what refuses a hand-made tag while the
        # automation is off.
        self.assertIn("ruleset", section)
        # No second version authority.
        self.assertNotIn("release_version.py", section)


if __name__ == "__main__":
    unittest.main()
