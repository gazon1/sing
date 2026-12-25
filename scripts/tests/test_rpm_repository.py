"""Tests for scripts/release/rpm_repository.py.

The release path must not publish an unsigned RPM or a repository that DNF would
silently treat as untrusted. These tests drive the decisions without gpg, rpm or
createrepo_c installed: external tools are a fake runner, and the filesystem is a
temporary directory.
"""

import importlib.util
import pathlib
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / "scripts" / "release" / "rpm_repository.py"

_spec = importlib.util.spec_from_file_location("rpm_repository", SCRIPT)
assert _spec is not None and _spec.loader is not None
rpm_repository = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = rpm_repository
_spec.loader.exec_module(rpm_repository)


class FakeRunner:
    def __init__(self, rpmkeys_ok=True):
        self.rpmkeys_ok = rpmkeys_ok
        self.calls = []

    def __call__(self, args, cwd=None, env=None):
        self.calls.append(list(args))
        if args[0] == "rpm" and "--initdb" in args:
            return subprocess.CompletedProcess(args, 0, "", "")
        if args[0] == "rpm" and "--import" in args:
            return subprocess.CompletedProcess(args, 0, "", "")
        if args[:3] == ["gpg", "--batch", "--armor"] and "--export" in args:
            return subprocess.CompletedProcess(
                args, 0, "-----BEGIN PGP PUBLIC KEY BLOCK-----\nkey\n", ""
            )
        if args[0] == "rpmsign":
            return subprocess.CompletedProcess(args, 0, "", "")
        if args[0] == "rpmkeys":
            output = "digests signatures OK" if self.rpmkeys_ok else "digests NOT OK"
            return subprocess.CompletedProcess(args, 0 if self.rpmkeys_ok else 1, output, "")
        raise AssertionError(f"unexpected command: {args}")


class RepoFileTest(unittest.TestCase):
    def test_repo_file_requires_package_and_metadata_signatures(self):
        text = rpm_repository.render_repo_file("https://example.test/sing/rpm/")
        self.assertIn("baseurl=https://example.test/sing/rpm/x86_64/", text)
        self.assertIn("gpgcheck=1", text)
        self.assertIn("repo_gpgcheck=1", text)
        self.assertIn(
            "gpgkey=https://example.test/sing/rpm/RPM-GPG-KEY-singularity",
            text,
        )

    def test_relative_url_is_refused(self):
        with self.assertRaises(rpm_repository.RepositoryError):
            rpm_repository.render_repo_file("/rpm")

    def test_http_is_refused(self):
        with self.assertRaises(rpm_repository.RepositoryError):
            rpm_repository.render_repo_file("http://example.test/rpm")

    def test_repository_paths_keep_the_key_above_the_architecture_directory(self):
        paths = rpm_repository.repository_paths(pathlib.Path("/site"))
        self.assertEqual(paths.packages, pathlib.Path("/site/rpm/x86_64"))
        self.assertEqual(paths.public_key, pathlib.Path("/site/rpm/RPM-GPG-KEY-singularity"))
        self.assertEqual(paths.repo_file, pathlib.Path("/site/rpm/singularity-todo.repo"))


class FindRpmTest(unittest.TestCase):
    def test_exactly_one_rpm_is_required(self):
        with tempfile.TemporaryDirectory() as tmp:
            dist = pathlib.Path(tmp)
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.find_rpm(dist)
            (dist / "one.rpm").write_text("", encoding="utf-8")
            self.assertEqual(rpm_repository.find_rpm(dist).name, "one.rpm")
            (dist / "two.rpm").write_text("", encoding="utf-8")
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.find_rpm(dist)


class PublishPreconditionTest(unittest.TestCase):
    def test_http_is_refused_before_any_side_effect(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            dist = root / "dist"
            dist.mkdir()
            site = root / "site"
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.publish(
                    dist=dist,
                    site=site,
                    base_url="http://example.test/rpm",
                    key_id="KEY",
                    gnupg_home=root / "gnupg",
                )
            self.assertFalse(site.exists())


class RewriteRepoFileTest(unittest.TestCase):
    def test_only_the_unsigned_repo_file_moves_to_the_production_url(self):
        with tempfile.TemporaryDirectory() as tmp:
            site = pathlib.Path(tmp)
            paths = rpm_repository.repository_paths(site)
            packages = paths.packages
            (packages / "repodata").mkdir(parents=True)
            repomd = packages / "repodata" / "repomd.xml"
            repomd.write_text("signed metadata", encoding="utf-8")
            paths.repo_file.write_text(
                rpm_repository.render_repo_file("https://staging.test/rpm"),
                encoding="utf-8",
            )

            rpm_repository.rewrite_repo_file(site, "https://production.test/rpm")

            text = paths.repo_file.read_text(encoding="utf-8")
            self.assertIn("baseurl=https://production.test/rpm/x86_64/", text)
            self.assertIn("gpgkey=https://production.test/rpm/RPM-GPG-KEY-singularity", text)
            self.assertEqual(repomd.read_text(encoding="utf-8"), "signed metadata")


class PromoteRepositoryTest(unittest.TestCase):
    """The production tree is the tested tree, and nothing else.

    createrepo_c names its metadata files after the content it writes, so
    every release produces file names the previous release did not have. A
    promotion that copies the tested tree INTO the production tree leaves the
    metadata of the previous release next to the new one, and the tree that
    goes live is then neither the tested tree nor a tree the metadata
    describes.
    """

    def test_the_metadata_of_the_previous_release_does_not_survive(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            staging = root / "staging" / "rpm"
            production = root / "gh-pages" / "rpm"
            old_metadata = production / "x86_64" / "repodata"
            old_metadata.mkdir(parents=True)
            (old_metadata / "old-primary.xml.gz").write_text("old", encoding="utf-8")
            (old_metadata / "repomd.xml").write_text("old metadata", encoding="utf-8")
            new_metadata = staging / "x86_64" / "repodata"
            new_metadata.mkdir(parents=True)
            (new_metadata / "new-primary.xml.gz").write_text("new", encoding="utf-8")
            (new_metadata / "repomd.xml").write_text("new metadata", encoding="utf-8")

            rpm_repository.promote_repository(staging=staging, production=production)

            self.assertFalse((old_metadata / "old-primary.xml.gz").exists())
            self.assertEqual(
                (production / "x86_64" / "repodata" / "new-primary.xml.gz").read_text(
                    encoding="utf-8"
                ),
                "new",
            )

    def test_the_production_tree_is_the_tested_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            staging = root / "staging" / "rpm"
            production = root / "gh-pages" / "rpm"
            (staging / "x86_64" / "repodata").mkdir(parents=True)
            (staging / "x86_64" / "repodata" / "repomd.xml").write_text(
                "new metadata", encoding="utf-8"
            )
            (staging / "singularity-todo.repo").write_text("staged", encoding="utf-8")

            rpm_repository.promote_repository(staging=staging, production=production)

            staged = sorted(
                path.relative_to(staging).as_posix()
                for path in staging.rglob("*")
                if path.is_file()
            )
            live = sorted(
                path.relative_to(production).as_posix()
                for path in production.rglob("*")
                if path.is_file()
            )
            self.assertEqual(live, staged)

    def test_a_missing_staged_tree_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.promote_repository(
                    staging=root / "staging",
                    production=root / "gh-pages" / "rpm",
                )


class ExternalPackageMetadataTest(unittest.TestCase):
    def test_createrepo_points_at_the_release_asset(self):
        calls = []

        def runner(args, cwd=None, env=None):
            calls.append(list(args))
            packages = pathlib.Path(args[args.index("--outputdir") + 1])
            (packages / "repodata").mkdir(parents=True, exist_ok=True)
            (packages / "repodata" / "repomd.xml").write_text(
                '<repomd><location href="repodata/primary.xml.zst"/></repomd>\n',
                encoding="utf-8",
            )
            primary = packages / "repodata" / "primary.xml.zst"
            primary.write_bytes(
                b'<location xml:base="https://github.example/assets/" href="app.rpm"/>'
            )
            return subprocess.CompletedProcess(args, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            packages = pathlib.Path(tmp)
            rpm_repository.create_metadata(
                packages,
                package_base_url="https://github.example/assets/",
                runner=runner,
            )

        command = calls[0]
        self.assertIn("--baseurl", command)
        self.assertEqual(
            "https://github.example/assets/", command[command.index("--baseurl") + 1]
        )

    def test_missing_repository_locations_are_rejected(self):
        def runner(args, cwd=None, env=None):
            packages = pathlib.Path(args[args.index("--outputdir") + 1])
            (packages / "repodata").mkdir(parents=True, exist_ok=True)
            (packages / "repodata" / "repomd.xml").write_text(
                "<repomd></repomd>\n",
                encoding="utf-8",
            )
            return subprocess.CompletedProcess(args, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.create_metadata(
                    pathlib.Path(tmp),
                    package_base_url="https://github.example/assets/",
                    runner=runner,
                )

    def test_createrepo_scans_the_rpm_the_pages_tree_does_not_hold(self):
        calls = []

        def runner(args, cwd=None, env=None):
            calls.append(list(args))
            source = pathlib.Path(args[-1])
            self.assertTrue((source / "app.rpm").is_file())
            packages = pathlib.Path(args[args.index("--outputdir") + 1])
            (packages / "repodata").mkdir(parents=True, exist_ok=True)
            (packages / "repodata" / "repomd.xml").write_text(
                '<repomd><location href="repodata/primary.xml.zst"/></repomd>\n',
                encoding="utf-8",
            )
            return subprocess.CompletedProcess(args, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            packages = root / "site" / "rpm" / "x86_64"
            content = root / "payload"
            packages.mkdir(parents=True)
            content.mkdir()
            (content / "app.rpm").write_bytes(b"signed rpm")

            rpm_repository.create_metadata(
                packages,
                package_base_url="https://github.example/assets/",
                content_dir=content,
                runner=runner,
            )

        self.assertEqual(content, pathlib.Path(calls[0][-1]))


class SignTest(unittest.TestCase):
    def test_sign_release_signs_and_checks_the_rpm(self):
        with tempfile.TemporaryDirectory() as tmp:
            dist = pathlib.Path(tmp)
            rpm = dist / "singularity-todo.rpm"
            rpm.write_text("", encoding="utf-8")
            runner = FakeRunner()
            gnupg_home = dist / "gnupg"
            gnupg_home.mkdir()
            signed = rpm_repository.sign_release(dist, "KEY", gnupg_home, runner)
            self.assertEqual(signed, rpm)
            self.assertIn("rpmsign", [call[0] for call in runner.calls])
            self.assertIn("rpmkeys", [call[0] for call in runner.calls])
            rpmsign = next(call for call in runner.calls if call[0] == "rpmsign")
            self.assertIn("__gpg /usr/bin/gpg", rpmsign)


class VerifyTest(unittest.TestCase):
    def test_an_unsigned_rpm_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            rpm = pathlib.Path(tmp) / "bad.rpm"
            rpm.write_text("", encoding="utf-8")
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.verify_rpm(
                    rpm, "KEY", pathlib.Path("/keys"), FakeRunner(rpmkeys_ok=False)
                )

    def test_missing_metadata_signature_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            site = pathlib.Path(tmp)
            paths = rpm_repository.repository_paths(site)
            paths.packages.mkdir(parents=True)
            paths.public_key.write_text("key", encoding="utf-8")
            paths.repo_file.write_text(
                rpm_repository.render_repo_file("https://example.test/rpm"), encoding="utf-8"
            )
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.verify_repository(
                    paths, "KEY", site, "https://example.test/rpm", FakeRunner()
                )

    def test_repo_values_in_comments_do_not_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            site = pathlib.Path(tmp)
            paths = rpm_repository.repository_paths(site)
            paths.packages.mkdir(parents=True)
            paths.public_key.write_text("key", encoding="utf-8")
            paths.repo_file.write_text(
                "# gpgcheck=1\n# repo_gpgcheck=1\n# gpgkey=https://example.test/key\n",
                encoding="utf-8",
            )
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.verify_repository(
                    paths, "KEY", site, "https://example.test/rpm", FakeRunner()
                )

    def test_a_wrong_base_url_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            site = pathlib.Path(tmp)
            paths = rpm_repository.repository_paths(site)
            paths.packages.mkdir(parents=True)
            paths.public_key.write_text("key", encoding="utf-8")
            paths.repo_file.write_text(
                rpm_repository.render_repo_file("https://wrong.test/rpm"), encoding="utf-8"
            )
            with self.assertRaises(rpm_repository.RepositoryError):
                rpm_repository.verify_repository(
                    paths, "KEY", site, "https://example.test/rpm", FakeRunner()
                )


if __name__ == "__main__":
    unittest.main()
