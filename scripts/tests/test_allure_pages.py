"""Tests for the Allure Pages publication and retention helper."""

import contextlib
import importlib.util
import io
import json
import pathlib
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "ci" / "allure_pages.py"
spec = importlib.util.spec_from_file_location("allure_pages", MODULE_PATH)
ap = importlib.util.module_from_spec(spec)
sys.modules["allure_pages"] = ap
spec.loader.exec_module(ap)


def pub(
    run_id=100,
    run_number=10,
    run_attempt=1,
    event="push",
    sha="abc",
    population="fast",
    report_path=None,
):
    if report_path is None:
        report_path = str(run_number)
    return ap.Publication(
        run_id=run_id,
        run_number=run_number,
        run_attempt=run_attempt,
        event=event,
        sha=sha,
        population=population,
        report_path=report_path,
    )


def manifest_of(population="fast", latest=None, publications=None):
    """A manifest model with the invariants a real manifest satisfies."""
    if publications is None:
        publications = {}
    if latest is not None and not publications:
        publications = {latest.identity: latest}
    return ap.Manifest(
        schema_version=ap.SCHEMA_VERSION,
        population=population,
        latest=latest,
        publications=publications,
    )


class AllurePagesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        self.site = self.root / "site"
        self.site.mkdir()
        self.gh = self.root / "gh-pages"
        self.gh.mkdir()

    def tearDown(self):
        self.tmp.cleanup()

    def pop_dir(self, site, population="fast"):
        d = pathlib.Path(site) / population
        d.mkdir(parents=True, exist_ok=True)
        (d / "last-history").mkdir(exist_ok=True)
        return d

    def write_index(self, population_dir, report_path):
        """The population index, as the publication state writes it."""
        ap._atomic_write_text(
            pathlib.Path(population_dir) / "index.html", ap._population_index_html(report_path)
        )

    def make_report(self, site, population="fast", path="10"):
        pdir = self.pop_dir(site, population)
        report_dir = pdir / path
        report_dir.mkdir(parents=True, exist_ok=True)
        (report_dir / "index.html").write_text("<html>report</html>", encoding="utf-8")
        return report_dir

    def manifest(self, site, population="fast"):
        return ap.load_manifest(ap.manifest_path(pathlib.Path(site) / population), population)

    # ── Pages input ───────────────────────────────────────────────────────────

    def test_validate_pages_input_requires_result_json(self):
        with tempfile.TemporaryDirectory() as td:
            d = pathlib.Path(td)
            with self.assertRaises(ap.PublishError):
                ap.validate_pages_input(d)
            (d / "foo-result.json").write_text("{}", encoding="utf-8")
            ap.validate_pages_input(d)

    def test_validate_pages_input_missing_dir_fails(self):
        with self.assertRaises(ap.PublishError):
            ap.validate_pages_input(self.site / "missing")

    def test_rejects_unknown_population(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            pub(population="canary")
        with self.assertRaises(ap.PublishError):
            ap.prepare_namespace(self.gh, "canary")

    # ── Ordering and idempotency ─────────────────────────────────────────────

    def test_empty_manifest_publishes(self):
        manifest = manifest_of("fast")
        action, _ = ap.decide(manifest, pub(population="fast"))
        self.assertEqual(action, "publish")

    def test_ordering_newer_run_number_wins(self):
        latest = pub(run_id=1, run_number=10, population="fast")
        manifest = manifest_of("fast", latest)
        action, _ = ap.decide(manifest, pub(run_id=2, run_number=11, population="fast"))
        self.assertEqual(action, "publish")

    def test_late_older_run_is_stale(self):
        latest = pub(run_id=2, run_number=11, population="fast")
        manifest = manifest_of("fast", latest)
        action, reason = ap.decide(manifest, pub(run_id=1, run_number=10, population="fast"))
        self.assertEqual(action, "skip-stale")
        self.assertIn("not newer", reason)

    def test_same_run_higher_attempt_wins(self):
        first = pub(run_id=5, run_number=10, run_attempt=1, population="fast")
        manifest = manifest_of("fast", first)
        action, _ = ap.decide(
            manifest, pub(run_id=5, run_number=10, run_attempt=2, population="fast")
        )
        self.assertEqual(action, "publish")

    def test_same_identity_duplicate_is_idempotent(self):
        current = pub(run_id=5, run_number=10, run_attempt=1, population="fast")
        manifest = manifest_of("fast", current)
        action, _ = ap.decide(manifest, current)
        self.assertEqual(action, "skip-duplicate")

    def test_same_identity_different_metadata_fails(self):
        current = pub(run_id=5, run_number=10, run_attempt=1, sha="abc", population="fast")
        manifest = manifest_of("fast", current)
        with self.assertRaises(ap.PublishError):
            ap.decide(
                manifest, pub(run_id=5, run_number=10, run_attempt=1, sha="def", population="fast")
            )

    # ── Applying a publication ───────────────────────────────────────────────

    def test_apply_publish_updates_manifest_and_indexes(self):
        self.make_report(self.site, "fast", "10")
        result = ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        self.assertEqual(result["action"], "publish")
        manifest = self.manifest(self.site, "fast")
        self.assertEqual(manifest.latest.run_id, 1)
        self.assertIn(
            "URL=10/index.html", (self.site / "fast" / "index.html").read_text(encoding="utf-8")
        )
        self.assertIn("fast/index.html", (self.site / "index.html").read_text(encoding="utf-8"))

    def test_root_index_links_the_legacy_reports(self):
        legacy = self.site / "2807"
        legacy.mkdir()
        (legacy / "index.html").write_text("<html>legacy</html>", encoding="utf-8")
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        root = (self.site / "index.html").read_text(encoding="utf-8")
        self.assertIn('href="fast/index.html"', root)
        self.assertIn('href="2807/index.html"', root)

    def test_root_index_does_not_link_a_folder_that_is_not_a_report(self):
        (self.site / "2808").mkdir()
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        root = (self.site / "index.html").read_text(encoding="utf-8")
        self.assertNotIn('href="2808/index.html"', root)

    def test_a_namespace_with_the_legacy_visible_manifest_is_published(self):
        # A site published before the rename carries the visible manifest.
        # Asking only about the dotfile made that population disappear from
        # the root index and from the tree check.
        pdir = self.pop_dir(self.site, "fast")
        current = pub(run_id=7, run_number=70, population="fast", report_path="70")
        (pdir / "allure-manifest.json").write_text(
            ap.manifest_json(manifest_of("fast", current, {current.identity: current})),
            encoding="utf-8",
        )
        self.assertEqual(ap.present_populations(self.site), ["fast"])

        self.make_report(self.site, "fast", "70")
        self.write_index(pdir, "70")
        ap._atomic_write_text(self.site / "index.html", ap.build_root_index(self.site, ["fast"]))
        ap.validate_publish_tree(self.site)

    def test_a_namespace_without_a_manifest_is_not_published(self):
        self.pop_dir(self.site, "fast")
        self.assertEqual(ap.present_populations(self.site), [])

    def test_the_dotfile_manifest_wins_over_the_legacy_visible_one(self):
        pdir = self.pop_dir(self.site, "fast")
        current = pub(run_id=7, run_number=70, population="fast", report_path="70")
        older = pub(run_id=6, run_number=60, population="fast", report_path="60")
        ap.save_manifest(
            ap.manifest_path(pdir), manifest_of("fast", current, {current.identity: current})
        )
        (pdir / "allure-manifest.json").write_text(
            ap.manifest_json(manifest_of("fast", older, {older.identity: older})),
            encoding="utf-8",
        )
        manifest = ap.load_manifest(ap.manifest_path(pdir), "fast")
        self.assertEqual(manifest.latest.run_number, 70)

    def test_apply_stale_does_not_regress_latest_or_indexes(self):
        self.make_report(self.site, "fast", "11")
        newer = pub(run_id=2, run_number=11, population="fast", report_path="11")
        ap.apply_publication(self.site, newer)
        # simulate late build overwriting population index toward older report
        self.make_report(self.site, "fast", "10")
        self.write_index(self.site / "fast", "10")
        older = pub(run_id=1, run_number=10, population="fast", report_path="10")
        result = ap.apply_publication(self.site, older)
        self.assertEqual(result["action"], "skip-stale")
        manifest = self.manifest(self.site, "fast")
        self.assertEqual(manifest.latest.run_number, 11)
        self.assertIn(
            "URL=11/index.html", (self.site / "fast" / "index.html").read_text(encoding="utf-8")
        )
        self.assertNotIn("10-1", manifest.publications)

    def test_apply_duplicate_is_idempotent(self):
        self.make_report(self.site, "fast", "10")
        current = pub(run_id=1, run_number=10, population="fast", report_path="10")
        ap.apply_publication(self.site, current)
        mpath = ap.manifest_path(self.site / "fast")
        before = mpath.read_text(encoding="utf-8")
        result = ap.apply_publication(self.site, current)
        self.assertEqual(result["action"], "skip-duplicate")
        self.assertEqual(before, mpath.read_text(encoding="utf-8"))

    def test_apply_missing_report_target_fails(self):
        self.pop_dir(self.site, "fast")
        with self.assertRaises(ap.PublishError):
            ap.apply_publication(
                self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
            )

    def test_validate_population_state_detects_missing_target(self):
        pdir = self.pop_dir(self.site, "fast")
        latest = pub(run_id=1, run_number=10, population="fast", report_path="10")
        manifest = manifest_of("fast", latest)
        ap.save_manifest(ap.manifest_path(pdir), manifest)
        self.write_index(pdir, "10")
        with self.assertRaises(ap.PublishError):
            ap.validate_population_state(pdir, "fast", manifest)

    def test_malformed_manifest_fails(self):
        pdir = self.pop_dir(self.site, "fast")
        ap.manifest_path(pdir).write_text("{not json", encoding="utf-8")
        with self.assertRaises(ap.PublishError):
            ap.load_manifest(ap.manifest_path(pdir), "fast")

    # ── Population isolation ──────────────────────────────────────────────────

    def test_fast_full_histories_are_independent(self):
        self.make_report(self.site, "fast", "10")
        self.make_report(self.site, "full", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        ap.apply_publication(
            self.site, pub(run_id=2, run_number=10, population="full", report_path="10", sha="def")
        )
        fast = self.manifest(self.site, "fast")
        full = self.manifest(self.site, "full")
        self.assertEqual(fast.latest.sha, "abc")
        self.assertEqual(full.latest.sha, "def")
        self.assertEqual(set(fast.publications), {"1-1"})
        self.assertEqual(set(full.publications), {"2-1"})
        # interleaving: fast update does not affect full latest/history state
        self.make_report(self.site, "fast", "11")
        ap.apply_publication(
            self.site, pub(run_id=3, run_number=11, population="fast", report_path="11")
        )
        full2 = self.manifest(self.site, "full")
        self.assertEqual(full2.latest.run_id, 2)

    def test_sequence_fast_full_fast(self):
        for n, (pop, rid) in enumerate([("fast", 1), ("full", 2), ("fast", 3)], start=10):
            self.make_report(self.site, pop, str(n))
            ap.apply_publication(
                self.site, pub(run_id=rid, run_number=n, population=pop, report_path=str(n))
            )
        self.assertEqual(self.manifest(self.site, "fast").latest.run_number, 12)
        self.assertEqual(self.manifest(self.site, "full").latest.run_number, 11)
        self.assertNotIn("2-1", self.manifest(self.site, "fast").publications)

    def test_sequence_full_fast_full(self):
        for n, (pop, rid) in enumerate([("full", 1), ("fast", 2), ("full", 3)], start=10):
            self.make_report(self.site, pop, str(n))
            ap.apply_publication(
                self.site, pub(run_id=rid, run_number=n, population=pop, report_path=str(n))
            )
        self.assertEqual(self.manifest(self.site, "full").latest.run_number, 12)
        self.assertEqual(self.manifest(self.site, "fast").latest.run_number, 11)

    def test_prepare_namespace_resets_mixed_history_baseline(self):
        # simulate existing gh-pages with mixed root last-history
        (self.gh / "last-history").mkdir()
        (self.gh / "last-history" / "history.json").write_text("mixed", encoding="utf-8")
        result = ap.prepare_namespace(self.gh, "fast")
        self.assertTrue((self.gh / "fast" / "last-history").is_dir())
        self.assertFalse((self.gh / "fast" / "last-history" / "history.json").exists())
        self.assertTrue(result["clean_history"])

    # ── Retention ────────────────────────────────────────────────────────────

    def test_pruning_is_population_scoped_and_keeps_latest_and_history(self):
        for n in range(1, 8):  # 7 reports, keep 5
            self.make_report(self.site, "fast", str(n))
            ap.apply_publication(
                self.site,
                pub(run_id=n, run_number=n, population="fast", report_path=str(n)),
                keep_reports=5,
            )
        pdir = self.site / "fast"
        remaining = sorted(d.name for d in pdir.iterdir() if d.is_dir() and d.name.isdigit())
        self.assertEqual(remaining, ["3", "4", "5", "6", "7"])
        self.assertTrue((pdir / "last-history").is_dir())
        self.assertTrue((pdir / "7" / "index.html").is_file())
        manifest = self.manifest(self.site, "fast")
        self.assertEqual(manifest.latest.run_number, 7)
        self.assertNotIn("1-1", manifest.publications)
        self.assertIn("7-1", manifest.publications)

    def test_fast_pruning_cannot_remove_full_reports(self):
        for n in range(1, 8):
            self.make_report(self.site, "fast", str(n))
            ap.apply_publication(
                self.site,
                pub(run_id=n, run_number=n, population="fast", report_path=str(n)),
                keep_reports=5,
            )
            self.make_report(self.site, "full", str(n))
            ap.apply_publication(
                self.site,
                pub(run_id=100 + n, run_number=n, population="full", report_path=str(n)),
                keep_reports=20,
            )
        fast_remaining = sorted(
            d.name for d in (self.site / "fast").iterdir() if d.is_dir() and d.name.isdigit()
        )
        full_remaining = sorted(
            d.name for d in (self.site / "full").iterdir() if d.is_dir() and d.name.isdigit()
        )
        self.assertEqual(fast_remaining, ["3", "4", "5", "6", "7"])
        self.assertEqual(full_remaining, ["1", "2", "3", "4", "5", "6", "7"])

    def test_retention_keeps_a_report_the_manifest_does_not_name(self):
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        unexplained = self.make_report(self.site, "fast", "9")
        self.make_report(self.site, "fast", "11")
        ap.apply_publication(
            self.site,
            pub(run_id=2, run_number=11, population="fast", report_path="11"),
            keep_reports=1,
        )
        self.assertTrue(unexplained.is_dir())

    def test_retention_drops_a_publication_whose_report_is_gone(self):
        # A report directory that disappears out of band — the report action
        # prunes its namespace before the helper applies the publication —
        # leaves a manifest entry naming something that is not there. The
        # entry goes; the publications that are still there stay.
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        self.make_report(self.site, "fast", "11")
        ap.apply_publication(
            self.site, pub(run_id=2, run_number=11, population="fast", report_path="11")
        )
        shutil.rmtree(self.site / "fast" / "10")
        self.make_report(self.site, "fast", "12")
        ap.apply_publication(
            self.site,
            pub(run_id=3, run_number=12, population="fast", report_path="12"),
            keep_reports=20,
        )
        manifest = self.manifest(self.site, "fast")
        self.assertNotIn("1-1", manifest.publications)
        self.assertIn("2-1", manifest.publications)

    def test_apply_writes_the_publication_state_as_one_unit(self):
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        before = ap.manifest_path(self.site / "fast").read_text(encoding="utf-8")
        self.make_report(self.site, "fast", "11")
        # The population index cannot be replaced. The manifest must not be
        # left naming a report the index does not point at.
        index = self.site / "fast" / "index.html"
        index.unlink()
        index.mkdir()
        with self.assertRaises(OSError):
            ap.apply_publication(
                self.site, pub(run_id=2, run_number=11, population="fast", report_path="11")
            )
        self.assertEqual(ap.manifest_path(self.site / "fast").read_text(encoding="utf-8"), before)

    def test_a_failed_commit_restores_a_file_that_is_not_text(self):
        # The rollback puts back what was there, and what was there is bytes.
        target = self.root / "state.bin"
        target.write_bytes(b"\x00\x01\xffbinary")
        original = ap._atomic_write_text
        calls = {"n": 0}

        def fail_on_second(path, content):
            calls["n"] += 1
            if calls["n"] == 2:
                raise OSError("disk full")
            original(path, content)

        ap._atomic_write_text = fail_on_second
        try:
            with self.assertRaises(OSError):
                ap._commit_files({target: "new", self.root / "other.txt": "new"})
        finally:
            ap._atomic_write_text = original
        self.assertEqual(target.read_bytes(), b"\x00\x01\xffbinary")

    # ── Publish tree ──────────────────────────────────────────────────────────

    def test_publish_tree_validation_rejects_git_and_temp_archives(self):
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        (self.site / ".git").mkdir()
        with self.assertRaises(ap.PublishError):
            ap.validate_publish_tree(self.site, ["fast"])
        import shutil

        shutil.rmtree(self.site / ".git")
        ap.validate_publish_tree(self.site, ["fast"])
        (self.site / "tmp.tar.gz").write_text("x", encoding="utf-8")
        with self.assertRaises(ap.PublishError):
            ap.validate_publish_tree(self.site, ["fast"])

    def test_publish_tree_requires_root_and_population_files(self):
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        ap.validate_publish_tree(self.site, ["fast"])
        (self.site / "fast" / "index.html").unlink()
        with self.assertRaises(ap.PublishError):
            ap.validate_publish_tree(self.site, ["fast"])

    # ── History bootstrap ────────────────────────────────────────────────────

    def make_tarball(self, files, top="repo-gh-pages"):
        tar_path = self.root / "gh-pages.tar.gz"
        with tarfile.open(tar_path, "w:gz") as tar:
            for name, content in files.items():
                data = content.encode("utf-8")
                info = tarfile.TarInfo(name=f"{top}/{name}")
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
        return tar_path

    def test_bootstrap_success_extracts_tarball(self):
        tar = self.make_tarball(
            {"10/index.html": "ok", "last-history/x": "h", "index.html": "root"}
        )
        result = ap.bootstrap_history_from_tarball(self.gh, tar, 200)
        self.assertEqual(result["status"], "ok")
        self.assertTrue((self.gh / "10" / "index.html").is_file())
        self.assertTrue((self.gh / "last-history").is_dir())

    def test_bootstrap_missing_branch_is_first_publication(self):
        result = ap.bootstrap_history_from_tarball(self.gh, None, 404)
        self.assertEqual(result["status"], "missing-branch")
        self.assertTrue((self.gh / "last-history").is_dir())
        self.assertFalse((self.gh / ".git").exists())

    def test_bootstrap_failed_http_preserves_the_previous_tree(self):
        (self.gh / "junk.txt").write_text("partial", encoding="utf-8")
        result = ap.bootstrap_history_from_tarball(self.gh, None, 500)
        self.assertEqual(result["status"], "download-failed")
        self.assertTrue((self.gh / "junk.txt").is_file())

    def test_bootstrap_malformed_tarball_preserves_the_previous_tree(self):
        bad = self.root / "gh-pages.tar.gz"
        bad.write_text("not a tarball", encoding="utf-8")
        (self.gh / "junk.txt").write_text("partial", encoding="utf-8")
        result = ap.bootstrap_history_from_tarball(self.gh, bad, 200)
        self.assertEqual(result["status"], "malformed-tarball")
        self.assertTrue((self.gh / "junk.txt").is_file())

    def test_bootstrap_refuses_an_unsafe_path_and_keeps_the_previous_tree(self):
        tar_path = self.root / "gh-pages.tar.gz"
        with tarfile.open(tar_path, "w:gz") as tar:
            data = b"x"
            info = tarfile.TarInfo(name="top/../escape.txt")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
        (self.gh / "junk.txt").write_text("partial", encoding="utf-8")
        result = ap.bootstrap_history_from_tarball(self.gh, tar_path, 200)
        self.assertIn(result["status"], {"malformed-tarball"})
        self.assertTrue((self.gh / "junk.txt").is_file())
        self.assertFalse((self.root / "escape.txt").exists())

    def test_bootstrap_refuses_a_tarball_that_holds_a_link(self):
        tar_path = self.root / "gh-pages.tar.gz"
        with tarfile.open(tar_path, "w:gz") as tar:
            link = tarfile.TarInfo(name="top/elsewhere")
            link.type = tarfile.SYMTYPE
            link.linkname = "/etc"
            tar.addfile(link)
        (self.gh / "junk.txt").write_text("partial", encoding="utf-8")
        result = ap.bootstrap_history_from_tarball(self.gh, tar_path, 200)
        self.assertEqual(result["status"], "malformed-tarball")
        self.assertTrue((self.gh / "junk.txt").is_file())

    def test_bootstrap_promotes_a_complete_tree(self):
        tar = self.make_tarball({"10/index.html": "ok"})
        (self.gh / "stale.txt").write_text("old", encoding="utf-8")
        result = ap.bootstrap_history_from_tarball(self.gh, tar, 200)
        self.assertEqual(result["status"], "ok")
        self.assertTrue((self.gh / "10" / "index.html").is_file())
        self.assertFalse((self.gh / "stale.txt").exists())
        leftovers = [p.name for p in self.root.iterdir() if p.name.startswith("allure-history-")]
        self.assertEqual(leftovers, [])

    def test_the_manifest_is_invisible_to_the_listing_the_prune_uses(self):
        # `ls` does not list dotfiles, so the listing the pinned action prunes
        # with never names the manifest. This is the part of the property
        # that does not depend on the shell the prune happens to run in.
        pdir = self.pop_dir(self.site, "fast")
        ap.save_manifest(ap.manifest_path(pdir), manifest_of("fast"))
        listing = subprocess.run(["ls"], cwd=pdir, capture_output=True, text=True, check=True)
        self.assertNotIn(".allure-manifest.json", listing.stdout.split())

    @unittest.skipUnless(
        sys.platform.startswith("linux"),
        "the pinned action's prune is GNU: `head -n -N` and `xargs -r`",
    )
    def test_manifest_survives_the_pinned_actions_retention_prune(self):
        # `simple-elf/allure-report-action` prunes its own `<population>/`
        # directory with `ls | sort -n | grep -v CNAME | head -n -N | xargs rm`.
        # A visible non-numeric state file sorts first and is deleted at ~20
        # reports; the dotfile must be invisible to that listing.
        pdir = self.pop_dir(self.site, "fast")
        for n in range(1, 20):
            self.make_report(self.site, "fast", str(n))
        ap.save_manifest(ap.manifest_path(pdir), manifest_of("fast"))
        (pdir / "index.html").write_text("redirect", encoding="utf-8")
        prune = "rm index.html last-history -rf; ls | sort -n | grep -v CNAME | head -n -19 | xargs -r rm -rf"
        subprocess.run(["bash", "-c", prune], cwd=pdir, check=True)
        self.assertTrue(ap.manifest_path(pdir).is_file())
        self.assertTrue((pdir / "19").is_dir())

    def test_legacy_visible_manifest_is_read_once(self):
        pdir = self.pop_dir(self.site, "fast")
        current = pub(run_id=7, run_number=70, population="fast", report_path="70")
        (pdir / "allure-manifest.json").write_text(
            ap.manifest_json(manifest_of("fast", current, {current.identity: current})),
            encoding="utf-8",
        )
        manifest = ap.load_manifest(ap.manifest_path(pdir), "fast")
        self.assertEqual(manifest.latest.run_number, 70)

    def test_tree_stats_counts_files_and_bytes(self):
        self.make_report(self.site, "fast", "10")
        stats = ap.tree_stats(self.site)
        self.assertGreater(stats["files"], 0)
        self.assertGreater(stats["bytes"], 0)

    # ── The legacy root ───────────────────────────────────────────────────────

    def test_drop_legacy_root_removes_the_legacy_reports_and_the_shared_history(self):
        legacy = self.site / "2807"
        legacy.mkdir()
        (legacy / "index.html").write_text("<html>legacy</html>", encoding="utf-8")
        (self.site / "last-history").mkdir()
        (self.site / "last-history" / "widgets.json").write_text("{}", encoding="utf-8")
        self.make_report(self.site, "fast", "10")

        result = ap.drop_legacy_root(self.site)

        self.assertEqual(result["removed_reports"], ["2807"])
        self.assertTrue(result["removed_history"])
        self.assertGreater(result["removed_files"], 0)
        self.assertGreater(result["removed_bytes"], 0)
        self.assertFalse(legacy.exists())
        self.assertFalse((self.site / "last-history").exists())
        # The population namespace is not the legacy root.
        self.assertTrue((self.site / "fast" / "10").is_dir())
        self.assertTrue((self.site / "fast" / "last-history").is_dir())

    def test_drop_legacy_root_is_idempotent(self):
        legacy = self.site / "2807"
        legacy.mkdir()
        (legacy / "index.html").write_text("<html>legacy</html>", encoding="utf-8")
        self.assertEqual(ap.drop_legacy_root(self.site)["removed_reports"], ["2807"])
        second = ap.drop_legacy_root(self.site)
        self.assertEqual(second["removed_reports"], [])
        self.assertFalse(second["removed_history"])

    def test_drop_legacy_root_leaves_a_folder_that_is_not_a_report(self):
        (self.site / "2808").mkdir()
        result = ap.drop_legacy_root(self.site)
        self.assertEqual(result["removed_reports"], [])
        self.assertTrue((self.site / "2808").is_dir())

    def test_drop_legacy_root_keeps_the_cname_and_the_root_index(self):
        # The custom domain file and the index that names what is published
        # are not the legacy root: a dropped CNAME takes the custom domain
        # with it, and a dropped index names nothing.
        (self.site / "CNAME").write_text("maxdrobin.ru\n", encoding="utf-8")
        (self.site / "index.html").write_text("<html>index</html>", encoding="utf-8")
        (self.site / "2807").mkdir()

        ap.drop_legacy_root(self.site)

        self.assertTrue((self.site / "CNAME").is_file())
        self.assertTrue((self.site / "index.html").is_file())

    def test_the_root_index_stops_linking_the_dropped_legacy_reports(self):
        legacy = self.site / "2807"
        legacy.mkdir()
        (legacy / "index.html").write_text("<html>legacy</html>", encoding="utf-8")
        self.make_report(self.site, "fast", "10")
        ap.apply_publication(
            self.site, pub(run_id=1, run_number=10, population="fast", report_path="10")
        )
        self.assertIn(
            'href="2807/index.html"', (self.site / "index.html").read_text(encoding="utf-8")
        )

        ap.drop_legacy_root(self.site)
        self.make_report(self.site, "fast", "11")
        ap.apply_publication(
            self.site, pub(run_id=2, run_number=11, population="fast", report_path="11")
        )

        root = (self.site / "index.html").read_text(encoding="utf-8")
        self.assertIn('href="fast/index.html"', root)
        self.assertNotIn('href="2807/index.html"', root)


class PublicationContractTest(unittest.TestCase):
    """The contracts: what a publication and a manifest may contain."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)

    def test_ids_must_be_positive_integers(self):
        for bad in (0, -1, 10.5, "10"):
            with self.assertRaises((ap.ValidationError, ap.PublishError)):
                pub(run_id=bad)

    def test_unknown_fields_are_refused(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            ap.Publication(
                run_id=1,
                run_number=10,
                run_attempt=1,
                event="push",
                sha="abc",
                population="fast",
                report_path="10",
                surprise="value",
            )

    def test_blank_event_and_sha_are_refused(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            pub(event=" ")
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            pub(sha="")

    def test_manifest_refuses_an_identity_key_mismatch(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            ap.Manifest(
                schema_version=ap.SCHEMA_VERSION,
                population="fast",
                latest=None,
                publications={"9-9": pub()},
            )

    def test_manifest_refuses_a_publication_of_another_population(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            ap.Manifest(
                schema_version=ap.SCHEMA_VERSION,
                population="fast",
                latest=None,
                publications={"100-1": pub(population="full")},
            )

    def test_manifest_refuses_a_latest_that_is_not_stored(self):
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            ap.Manifest(
                schema_version=ap.SCHEMA_VERSION,
                population="fast",
                latest=pub(),
                publications={},
            )

    def test_manifest_refuses_a_latest_that_differs_from_the_stored_record(self):
        stored = pub(sha="abc")
        doctored = pub(sha="def")
        with self.assertRaises((ap.ValidationError, ap.PublishError)):
            ap.Manifest(
                schema_version=ap.SCHEMA_VERSION,
                population="fast",
                latest=doctored,
                publications={stored.identity: stored},
            )

    def test_a_v1_manifest_is_migrated_explicitly(self):
        pdir = self.tmp / "fast"
        pdir.mkdir(parents=True)
        path = ap.manifest_path(pdir)
        fast = pub(run_id=1, run_number=10, population="fast")
        full = pub(run_id=2, run_number=11, population="full")
        path.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "latest": fast.model_dump(mode="json"),
                    "publications": {
                        fast.identity: fast.model_dump(mode="json"),
                        full.identity: full.model_dump(mode="json"),
                    },
                }
            ),
            encoding="utf-8",
        )
        manifest = ap.load_manifest(path, "fast")
        self.assertEqual(manifest.schema_version, 2)
        self.assertEqual(manifest.population, "fast")
        self.assertEqual(sorted(manifest.publications), [fast.identity])
        self.assertIsNotNone(manifest.latest)
        self.assertEqual(manifest.latest.identity, fast.identity)

    def test_a_legacy_site_manifest_is_migrated_into_the_namespace(self):
        # Schema v1 kept one manifest for the whole site, above the namespace.
        fast = pub(run_id=1, run_number=10, population="fast")
        (self.tmp / "allure-manifest.json").write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "latest": None,
                    "publications": {fast.identity: fast.model_dump(mode="json")},
                }
            ),
            encoding="utf-8",
        )
        manifest = ap.load_manifest(ap.manifest_path(self.tmp / "fast"), "fast")
        self.assertEqual(manifest.schema_version, 2)
        self.assertEqual(sorted(manifest.publications), [fast.identity])
        self.assertIsNotNone(manifest.latest)
        self.assertEqual(manifest.latest.identity, fast.identity)

    def test_an_unknown_schema_version_is_refused(self):
        pdir = self.tmp / "fast"
        pdir.mkdir(parents=True)
        path = ap.manifest_path(pdir)
        path.write_text(
            json.dumps(
                {"schema_version": 3, "population": "fast", "latest": None, "publications": {}}
            ),
            encoding="utf-8",
        )
        with self.assertRaises(ap.PublishError):
            ap.load_manifest(path, "fast")

    def test_schema_version_must_be_exact_integer(self):
        pdir = self.tmp / "fast"
        pdir.mkdir(parents=True)
        path = ap.manifest_path(pdir)
        for bad in (True, False, 1.0, "1"):
            path.write_text(
                json.dumps(
                    {
                        "schema_version": bad,
                        "population": "fast",
                        "latest": None,
                        "publications": {},
                    }
                ),
                encoding="utf-8",
            )
            with self.assertRaises(ap.PublishError):
                ap.load_manifest(path, "fast")
        path.write_text(
            json.dumps(
                {"schema_version": None, "population": "fast", "latest": None, "publications": {}}
            ),
            encoding="utf-8",
        )
        with self.assertRaises(ap.PublishError):
            ap.load_manifest(path, "fast")
        path.write_text(
            json.dumps({"population": "fast", "latest": None, "publications": {}}),
            encoding="utf-8",
        )
        with self.assertRaises(ap.PublishError):
            ap.load_manifest(path, "fast")

    def test_v1_manifest_rejects_unknown_top_level_fields(self):
        pdir = self.tmp / "fast"
        pdir.mkdir(parents=True)
        path = ap.manifest_path(pdir)
        fast = pub(run_id=1, run_number=10, population="fast")
        path.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "latest": fast.model_dump(mode="json"),
                    "publications": {fast.identity: fast.model_dump(mode="json")},
                    "extra": "nope",
                }
            ),
            encoding="utf-8",
        )
        with self.assertRaises(ap.PublishError):
            ap.load_manifest(path, "fast")

    def test_manifest_round_trip_keeps_the_agreed_format(self):
        latest = pub(run_id=1, run_number=10, population="fast", report_path="10")
        manifest = manifest_of("fast", latest)
        text = ap.manifest_json(manifest)
        self.assertTrue(text.endswith("\n"))
        self.assertNotIn(" ", text)
        payload = json.loads(text)
        self.assertEqual(
            sorted(payload), ["latest", "population", "publications", "schema_version"]
        )
        self.assertEqual(
            sorted(payload["latest"]),
            ["event", "population", "report_path", "run_attempt", "run_id", "run_number", "sha"],
        )

    def test_cli_refuses_a_fractional_run_number(self):
        args = ap.build_parser().parse_args(
            [
                "apply",
                "--site-dir",
                "site",
                "--run-id",
                "1",
                "--run-number",
                "10.5",
                "--run-attempt",
                "1",
                "--event",
                "push",
                "--sha",
                "abc",
                "--population",
                "fast",
                "--report-path",
                "10",
            ]
        )
        with self.assertRaises(ap.PublishError):
            ap._publication_from_args(args)

    def test_report_path_policy_refuses_unsafe_paths(self):
        for bad in ("/etc/passwd", "../escape", "a/b", "a\\b", ".", "..", "", "a b", 'a"><script>'):
            with self.assertRaises(ap.PublishError):
                ap.safe_report_path(bad)
        self.assertEqual(ap.safe_report_path("10"), "10")
        self.assertEqual(ap.safe_report_path("2026-11-11_run.1"), "2026-11-11_run.1")

    def test_the_tarball_caps_sit_above_the_published_branch(self):
        # The branch holds the legacy root-level reports (~25 000 files) plus
        # the retention window: twenty reports per population, ~4 900 files
        # each. A cap below that is a pipeline that fails on the day the
        # history grows past it, which is what 20 000 members did — the branch
        # holds 25 249 members today.
        self.assertGreater(ap.MAX_TAR_MEMBERS, 25_000 + 2 * 20 * 5_000)
        self.assertGreater(ap.MAX_TAR_BYTES, 2 * 1024 * 1024 * 1024)

    def test_cli_reports_a_filesystem_failure_as_a_publication_error(self):
        # A failed delete or a full disk is an OSError, not a PublishError.
        # The CLI must still say what happened in one line.
        original = ap.apply_publication

        def fail(*args, **kwargs):
            raise OSError("disk full")

        ap.apply_publication = fail
        stderr = io.StringIO()
        try:
            with contextlib.redirect_stderr(stderr):
                code = ap.main(
                    [
                        "apply",
                        "--site-dir",
                        str(self.tmp),
                        "--run-id",
                        "1",
                        "--run-number",
                        "10",
                        "--run-attempt",
                        "1",
                        "--event",
                        "push",
                        "--sha",
                        "abc",
                        "--population",
                        "fast",
                        "--report-path",
                        "10",
                    ]
                )
        finally:
            ap.apply_publication = original
        self.assertEqual(code, 1)
        self.assertIn("publication error: disk full", stderr.getvalue())
        self.assertNotIn("Traceback", stderr.getvalue())

    def test_cli_refuses_an_unknown_population(self):
        # The exit behaviour of this command is a contract: an unknown
        # population was refused before the refactoring and must stay refused.
        args = ap.build_parser().parse_args(
            ["validate-state", "--site-dir", str(self.tmp), "--population", "bogus"]
        )
        with self.assertRaises(ap.PublishError):
            ap.cmd_validate_state(args)


class AllurePagesIntegrationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.gh = self.root / "gh-pages"
        self.site = self.root / "site"
        self.gh.mkdir()
        self.site.mkdir()

    def make_tarball(self, files, top="repo-gh-pages"):
        tar_path = self.root / "gh-pages.tar.gz"
        with tarfile.open(tar_path, "w:gz") as tar:
            for name, content in files.items():
                data = content.encode("utf-8")
                info = tarfile.TarInfo(name=f"{top}/{name}")
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
        return tar_path

    def make_report(self, site, population="fast", path="10"):
        pdir = pathlib.Path(site) / population
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "last-history").mkdir(exist_ok=True)
        report_dir = pdir / path
        report_dir.mkdir(parents=True, exist_ok=True)
        (report_dir / "index.html").write_text("<html>report</html>", encoding="utf-8")
        return report_dir

    def pub(
        self,
        run_id=100,
        run_number=10,
        run_attempt=1,
        event="push",
        sha="abc",
        population="fast",
        report_path=None,
    ):
        if report_path is None:
            report_path = str(run_number)
        return ap.Publication(
            run_id=run_id,
            run_number=run_number,
            run_attempt=run_attempt,
            event=event,
            sha=sha,
            population=population,
            report_path=report_path,
        )

    def test_bootstrap_then_publish_preserves_history_and_validates(self):
        # Seed an existing gh-pages tree with a previous valid publication
        prev_tar = self.make_tarball(
            {
                "fast/5/index.html": "<html>old</html>",
                "fast/last-history/h.json": "{}",
                "fast/index.html": "redirect",
            },
            top="repo-gh-pages",
        )
        # bootstrap from tarball into fresh gh-pages
        res = ap.bootstrap_history_from_tarball(self.gh, prev_tar, 200)
        self.assertEqual(res["status"], "ok")
        self.assertTrue((self.gh / "fast" / "5" / "index.html").is_file())
        self.assertTrue((self.gh / "fast" / "last-history").is_dir())

        # prepare namespace (as workflow does)
        prep = ap.prepare_namespace(self.gh, "fast")
        self.assertEqual(prep["population"], "fast")
        self.assertTrue((self.gh / "fast").is_dir())

        # simulate having applied previous publication state into site
        self.make_report(self.site, "fast", "5")
        ap.apply_publication(
            self.site, self.pub(run_id=1, run_number=5, population="fast", report_path="5")
        )

        # seed existing Pages tree into history input location (copy gh-pages history state)
        shutil.copytree(
            self.gh / "fast" / "last-history",
            self.site / "fast" / "last-history",
            dirs_exist_ok=True,
        )
        # also copy previous report if present
        if (self.gh / "fast" / "5").exists() and not (self.site / "fast" / "5").exists():
            shutil.copytree(self.gh / "fast" / "5", self.site / "fast" / "5")

        # apply new publication
        self.make_report(self.site, "fast", "10")
        result = ap.apply_publication(
            self.site, self.pub(run_id=2, run_number=10, population="fast", report_path="10")
        )
        self.assertEqual(result["action"], "publish")

        # validate resulting publish tree
        ap.validate_publish_tree(self.site, ["fast"])
        manifest = ap.load_manifest(ap.manifest_path(self.site / "fast"), "fast")
        self.assertIsNotNone(manifest.latest)
        self.assertEqual(manifest.latest.run_number, 10)
        # previous valid report still present (kept by retention defaults)
        self.assertTrue((self.site / "fast" / "5" / "index.html").is_file())
        self.assertTrue((self.site / "fast" / "10" / "index.html").is_file())
        self.assertIn("fast/index.html", (self.site / "index.html").read_text(encoding="utf-8"))

    def test_failed_bootstrap_or_apply_does_not_destroy_previous_valid_tree(self):
        # establish previous valid publication
        self.make_report(self.site, "fast", "5")
        ap.apply_publication(
            self.site, self.pub(run_id=1, run_number=5, population="fast", report_path="5")
        )
        ap.validate_publish_tree(self.site, ["fast"])
        before_manifest = ap.manifest_path(self.site / "fast").read_text(encoding="utf-8")
        before_index = (self.site / "fast" / "index.html").read_text(encoding="utf-8")

        # failed bootstrap attempt does not touch existing site
        bad_tar = self.root / "bad.tar.gz"
        bad_tar.write_text("not a tarball", encoding="utf-8")
        res = ap.bootstrap_history_from_tarball(self.site, bad_tar, 200)
        self.assertEqual(res["status"], "malformed-tarball")
        ap.validate_publish_tree(self.site, ["fast"])
        self.assertEqual(
            ap.manifest_path(self.site / "fast").read_text(encoding="utf-8"), before_manifest
        )

        # failed apply does not make partial tree publishable or destroy previous valid tree
        self.pop_dir_check()
        # try to apply with missing report target
        with self.assertRaises(ap.PublishError):
            ap.apply_publication(
                self.site, self.pub(run_id=2, run_number=10, population="fast", report_path="10")
            )
        ap.validate_publish_tree(self.site, ["fast"])
        self.assertEqual(
            ap.manifest_path(self.site / "fast").read_text(encoding="utf-8"), before_manifest
        )
        self.assertEqual(
            (self.site / "fast" / "index.html").read_text(encoding="utf-8"), before_index
        )
        self.assertTrue((self.site / "fast" / "5" / "index.html").is_file())

    def pop_dir_check(self):
        # ensure namespace exists as in real flow
        pdir = pathlib.Path(self.site) / "fast"
        pdir.mkdir(parents=True, exist_ok=True)
        (pdir / "last-history").mkdir(exist_ok=True)


if __name__ == "__main__":
    unittest.main()
