"""Tests for the release workflow's supported update channels.

The pieces are tested separately by test_release_version.py and
test_rpm_repository.py. This file checks the wiring: the release job must run those
pieces, deploy the Pages tree before publishing the draft, and use the same Pages
concurrency group as the Allure publication.
"""

import pathlib
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
RELEASE = ROOT / ".github" / "workflows" / "release.yml"
CI = ROOT / ".github" / "workflows" / "ci.yml"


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
        meta = self.jobs["meta"]
        rpm = step_named(meta, "Require the RPM repository signing key")
        self.assertIn("RPM_GPG_PRIVATE_KEY_BASE64", str(rpm.get("env")))
        self.assertIn("RPM_GPG_KEY_ID", str(rpm.get("env")))
        self.assertIn("steps.rpm.outputs.present", meta["outputs"]["rpm_signing"])

    def test_meta_exposes_the_linux_package_version(self):
        meta = self.jobs["meta"]
        self.assertIn("linux_package_version", meta["outputs"])
        parse = next(step for step in steps(meta) if step.get("id") == "v")
        self.assertIn("linux_package_version=$linux_package_version", parse["run"])

    def test_desktop_passes_the_linux_version_to_gradle(self):
        package = step_named(self.jobs["desktop"], "Package")
        self.assertIn('-PlinuxPackageVersion="$LINUX_PKG_VERSION"', package["run"])
        self.assertIn("needs.meta.outputs.linux_package_version", str(package["env"]))

    def test_android_identity_is_read_from_the_apk(self):
        run = step_named(self.jobs["android"], "Stage and verify the embedded version")["run"]
        self.assertIn("dump badging", run)
        self.assertIn("scripts/release_version.py verify-apk", run)
        self.assertIn("--package com.singularity.todo", run)

    def test_a_release_compares_the_explicit_counter_with_every_tag(self):
        run = step_named(
            self.jobs["meta"], "A new release cannot reuse or lower an Android versionCode"
        )["run"]
        self.assertIn("git fetch --prune --tags --force origin", run)
        self.assertIn("+refs/heads/main:refs/remotes/origin/main", run)
        self.assertIn("release_version.py verify-history", run)
        self.assertIn("--exclude-tag", run)

    def test_publish_requires_an_available_rpm_signing_key(self):
        condition = str(self.jobs["publish"].get("if"))
        self.assertIn("needs.meta.outputs.rpm_signing == 'true'", condition)

    def test_windows_is_required_only_when_its_certificate_is_configured(self):
        condition = str(self.jobs["publish"].get("if"))
        self.assertIn("needs.meta.outputs.windows_cert != 'true'", condition)
        self.assertIn("needs.desktop-windows.result == 'success'", condition)

    def test_the_release_is_published_only_after_the_repository_deploy(self):
        names = step_names(self.jobs["publish"])
        sign = names.index("Sign the RPM that will be published")
        scriptlets = names.index("Record the RPM scriptlets")
        manifest = names.index("Artifact manifest")
        stage = names.index("Stage the signed DNF repository")
        draft = names.index("Create or replace the draft release")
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
        draft_run = step_named(self.jobs["publish"], "Create or replace the draft release")["run"]
        self.assertIn("gh release delete", draft_run)
        self.assertIn("gh release create", draft_run)
        self.assertIn("isDraft", draft_run)
        self.assertIn('git rev-parse "$GITHUB_REF_NAME^{}"', draft_run)
        self.assertIn('"$actual" = "$GITHUB_SHA"', draft_run)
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
            names.index("Create or replace the draft release"),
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


class PagesConcurrencyTest(unittest.TestCase):
    def test_rpm_and_allure_publications_share_one_group(self):
        release = load(RELEASE)["jobs"]["publish"]["concurrency"]["group"]
        allure = load(CI)["jobs"]["publish-allure"]["concurrency"]["group"]
        self.assertEqual("pages-publish", release)
        self.assertEqual(release, allure)
        self.assertEqual("max", load(RELEASE)["jobs"]["publish"]["concurrency"]["queue"])
        self.assertEqual("max", load(CI)["jobs"]["publish-allure"]["concurrency"]["queue"])


class DocumentationTest(unittest.TestCase):
    def test_the_release_counter_is_committed(self):
        raw = (ROOT / "config" / "release" / "version-code.txt").read_text(encoding="utf-8").strip()
        self.assertTrue(raw.isdigit())
        self.assertGreater(int(raw), 0)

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


if __name__ == "__main__":
    unittest.main()
