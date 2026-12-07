"""Tests for the Fedora HTTPS repository smoke script."""

import importlib.util
import os
import pathlib
import pwd
import stat
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "release" / "verify-rpm-repository.py"

_spec = importlib.util.spec_from_file_location("verify_rpm_repository", SCRIPT)
assert _spec is not None and _spec.loader is not None
verify = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = verify
_spec.loader.exec_module(verify)


DEFAULT_REPOMD = """<?xml version="1.0" encoding="UTF-8"?>
<repomd xmlns="http://linux.duke.edu/metadata/repo">
  <data type="primary">
    <checksum type="sha256">54f8d41b996c56ffccc64722b0350a96d781559b6cb823bda36e172e92c7022f</checksum>
    <location href="repodata/primary.xml.gz"/>
  </data>
</repomd>
"""


class FakeRunner:
    def __init__(
        self,
        version="singularity-todo 0.2.3 (2003)",
        dnf_ok=True,
        repomd_xml=DEFAULT_REPOMD,
        fail_url_substrings=(),
    ):
        self.version = version
        self.dnf_ok = dnf_ok
        self.repomd_xml = repomd_xml
        self.fail_url_substrings = tuple(fail_url_substrings)
        self.calls = []

    def __call__(self, args, cwd=None, env=None):
        self.calls.append(list(args))
        if args[0] == "curl":
            url = args[-1]
            if any(marker in url for marker in self.fail_url_substrings):
                return subprocess.CompletedProcess(args, 22, "", "redirect refused")
            if url.endswith(f"/{verify.REPO_NAME}.repo"):
                output = pathlib.Path(args[args.index("--output") + 1])
                base = url[: -len(f"/{verify.REPO_NAME}.repo")]
                output.write_text(
                    f"[{verify.REPO_NAME}]\n"
                    f"baseurl={base}/{verify.ARCH}/\n"
                    "enabled=1\n"
                    "gpgcheck=1\n"
                    "repo_gpgcheck=1\n"
                    f"gpgkey={base}/{verify.PUBLIC_KEY_NAME}\n",
                    encoding="utf-8",
                )
                return subprocess.CompletedProcess(args, 0, "", "")
            if url.endswith("/repodata/repomd.xml"):
                return subprocess.CompletedProcess(args, 0, self.repomd_xml, "")
            if url.endswith("/repodata/primary.xml.gz"):
                output = args[args.index("--output") + 1]
                if output != "-":
                    pathlib.Path(output).write_bytes(b"abc\x8b")
                return subprocess.CompletedProcess(args, 0, "", "")
            return subprocess.CompletedProcess(args, 0, "", "")
        if args[0] == "dnf":
            return subprocess.CompletedProcess(args, 0 if self.dnf_ok else 1, "", "")
        if args[0] == "runuser" and "cat" in args:
            path = pathlib.Path(args[-1])
            content = (
                verify.SENTINEL_TEXT if path.name == "upgrade-sentinel.txt" else verify.BACKUP_TEXT
            )
            return subprocess.CompletedProcess(args, 0, content, "")
        if args[0] == "runuser" and verify.LAUNCHER in args:
            return subprocess.CompletedProcess(args, 0, self.version, "")
        raise AssertionError(f"unexpected command: {args}")


class RepositorySmokeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.home = pathlib.Path(self.tmp.name) / "home"
        self.data = self.home / ".singularity-todo"
        self.sentinel = self.data / "upgrade-sentinel.txt"
        self.backup = self.data / "backups" / "keep.txt"
        self.repo_file = pathlib.Path(self.tmp.name) / "singularity-todo.repo"
        self.user = pwd.getpwuid(os.getuid()).pw_name

    def env(self, previous=""):
        return {
            "REPO_ROOT": "https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm",
            "EXPECT_VERSION": "0.2.3",
            "EXPECT_VERSION_CODE": "2003",
            "TEST_USER": self.user,
            "TEST_HOME": str(self.home),
            "PREVIOUS_RPM": previous,
            "REPO_FILE": str(self.repo_file),
        }

    def test_clean_install_uses_https_without_redirects(self):
        runner = FakeRunner()
        self.assertEqual(0, verify.main(self.env(), runner, file_exists=lambda _: True))
        curls = [call for call in runner.calls if call[0] == "curl"]
        # .repo, public key, repomd.xml, repomd.xml.asc and the referenced metadata.
        self.assertEqual(5, len(curls))
        for call in curls:
            self.assertIn("--max-redirs", call)
            self.assertIn("0", call)
            self.assertIn("=https", call)
        self.assertIn(["dnf", "install", "-y", "singularity-todo"], runner.calls)
        for path in (self.sentinel, self.backup):
            self.assertTrue(path.is_file())
            self.assertEqual(0o600, stat.S_IMODE(path.stat().st_mode))
            self.assertEqual(os.getuid(), path.stat().st_uid)
            self.assertEqual(os.getgid(), path.stat().st_gid)
        for path in (self.data, self.data / "backups"):
            self.assertEqual(0o700, stat.S_IMODE(path.stat().st_mode))
            self.assertEqual(os.getuid(), path.stat().st_uid)
            self.assertEqual(os.getgid(), path.stat().st_gid)

    def test_upgrade_installs_previous_rpm_first(self):
        previous = pathlib.Path(self.tmp.name) / "previous.rpm"
        previous.write_text("", encoding="utf-8")
        runner = FakeRunner()
        self.assertEqual(
            0, verify.main(self.env(str(previous)), runner, file_exists=lambda _: True)
        )
        install = ["dnf", "install", "-y", str(previous)]
        upgrade = ["dnf", "upgrade", "-y", "singularity-todo"]
        self.assertIn(install, runner.calls)
        self.assertIn(upgrade, runner.calls)
        self.assertLess(runner.calls.index(install), runner.calls.index(upgrade))
        self.assertTrue(
            any(
                call[0] == "runuser" and call[-2:] == ["cat", str(self.sentinel)]
                for call in runner.calls
            )
        )
        self.assertTrue(
            any(call[0] == "runuser" and verify.LAUNCHER in call for call in runner.calls)
        )

    def test_http_is_refused_before_any_command(self):
        runner = FakeRunner()
        env = self.env()
        env["REPO_ROOT"] = "http://example.test/rpm"
        self.assertEqual(1, verify.main(env, runner))
        self.assertEqual([], runner.calls)

    def test_a_missing_previous_rpm_is_reported(self):
        code = verify.main(self.env("/missing.rpm"), FakeRunner(), file_exists=lambda _: False)
        self.assertEqual(1, code)

    def test_a_redirected_repomd_signature_is_refused(self):
        runner = FakeRunner(fail_url_substrings=("repomd.xml.asc",))
        self.assertEqual(1, verify.main(self.env(), runner, file_exists=lambda _: True))
        self.assertFalse(any(call[0] == "dnf" for call in runner.calls))

    def test_a_redirected_metadata_file_is_refused(self):
        runner = FakeRunner(fail_url_substrings=("primary.xml.gz",))
        self.assertEqual(1, verify.main(self.env(), runner, file_exists=lambda _: True))
        self.assertFalse(any(call[0] == "dnf" for call in runner.calls))

    def test_binary_metadata_is_hashed_from_a_file_not_decoded_as_text(self):
        runner = FakeRunner()
        self.assertEqual(0, verify.main(self.env(), runner, file_exists=lambda _: True))
        metadata_call = next(
            call
            for call in runner.calls
            if call[0] == "curl" and call[-1].endswith("/repodata/primary.xml.gz")
        )
        output = metadata_call[metadata_call.index("--output") + 1]
        self.assertNotEqual("-", output)

    def test_a_non_https_metadata_location_is_refused(self):
        runner = FakeRunner(
            repomd_xml=DEFAULT_REPOMD.replace(
                "repodata/primary.xml.gz", "http://example.test/repodata/primary.xml.gz"
            )
        )
        self.assertEqual(1, verify.main(self.env(), runner, file_exists=lambda _: True))
        self.assertFalse(any(call[0] == "dnf" for call in runner.calls))

    def test_repo_file_must_point_at_the_smoke_root(self):
        self.repo_file.write_text(
            f"[{verify.REPO_NAME}]\n"
            "enabled=1\n"
            "gpgcheck=1\n"
            "repo_gpgcheck=1\n"
            "baseurl=https://example.test/wrong/x86_64/\n"
            "gpgkey=https://example.test/wrong/RPM-GPG-KEY-singularity\n",
            encoding="utf-8",
        )
        with self.assertRaises(RuntimeError):
            verify.check_repo_file(
                self.repo_file, "https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm"
            )

    def test_the_installed_version_is_exact(self):
        cases = {
            "singularity-todo 0.2.30 (2003)": 1,
            "singularity-todo 0.2.3rc.1 (2003)": 1,
            "singularity-todo 0.2.3 (2004)": 1,
            "singularity-todo 0.2.3 (2003)": 0,
        }
        for version, expected in cases.items():
            with self.subTest(version=version):
                code = verify.main(
                    self.env(),
                    FakeRunner(version=version),
                    file_exists=lambda _: True,
                )
                self.assertEqual(expected, code)


if __name__ == "__main__":
    unittest.main()
