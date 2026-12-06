"""Behavioural tests for the production repository rollback verifier."""

import os
import pathlib
import subprocess
import tempfile
import textwrap
import unittest
import hashlib

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "release" / "verify-production-rollback.sh"

FAKE_CURL = textwrap.dedent(
    """\
    #!/usr/bin/env bash
    set -euo pipefail
    output=""
    write_out=""
    url=""
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --output) output="$2"; shift 2 ;;
        --write-out) write_out="$2"; shift 2 ;;
        --proto|--proto-redir|--max-redirs|--connect-timeout|--max-time)
          shift 2 ;;
        --fail|--silent|--show-error|--location) shift ;;
        *) url="$1"; shift ;;
      esac
    done
    case "$url" in
      */singularity-0.2.3-linux-x64.rpm)
        [ -z "$write_out" ] || printf '%s' "${FAKE_FAILED_RPM_STATUS:-404}"
        exit 0
        ;;
    esac
    if [ "$output" = /dev/null ]; then
      printf '%s' "${FAKE_PLAIN_STATUS:-404}"
      exit 0
    fi
    relative="${url#https://example.test/rpm/}"
    source="$FAKE_REMOTE/$relative"
    [ -f "$source" ] || exit 22
    cp "$source" "$output"
    """
)


class VerifyProductionRollbackTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = pathlib.Path(self.tmp.name)
        self.backup = self.root / "backup"
        self.remote = self.root / "remote"
        for base in (self.backup / "rpm", self.remote):
            (base / "x86_64" / "repodata").mkdir(parents=True, exist_ok=True)
        self.write_tree(self.backup / "rpm", "previous")
        self.write_tree(self.remote, "previous")
        (self.backup / "existed").write_text("true\n", encoding="utf-8")
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.curl = self.bin / "curl"
        self.curl.write_text(FAKE_CURL, encoding="utf-8")
        self.curl.chmod(0o755)
        for tool in ("gpg", "docker"):
            fake = self.bin / tool
            if tool == "gpg":
                fake.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
            else:
                fake.write_text(
                    '#!/usr/bin/env bash\n'
                    '[ "${FAKE_DNF_FAIL:-}" != true ] || exit 1\n'
                    '[ -z "${FAKE_DNF_ARGS_FILE:-}" ] || printf "%s\\n" "$@" > "$FAKE_DNF_ARGS_FILE"\n',
                    encoding="utf-8",
                )
            fake.chmod(0o755)

    def write_tree(self, root: pathlib.Path, value: str) -> None:
        (root / "singularity-todo.repo").write_text(f"repo={value}\n", encoding="utf-8")
        (root / "RPM-GPG-KEY-singularity").write_text(f"key={value}\n", encoding="utf-8")
        metadata = f"primary={value}\n".encode()
        checksum = hashlib.sha256(metadata).hexdigest()
        (root / "x86_64" / "repodata" / "primary.xml.zst").write_bytes(metadata)
        (root / "x86_64" / "repodata" / "repomd.xml").write_text(
            "<?xml version='1.0' encoding='UTF-8'?>\n"
            "<repomd xmlns='http://linux.duke.edu/metadata/repo'>\n"
            "  <data type='primary'>\n"
            "    <checksum type='sha256'>" + checksum + "</checksum>\n"
            "    <location href='repodata/primary.xml.zst'/>\n"
            "  </data>\n"
            "</repomd>\n",
            encoding="utf-8",
        )
        (root / "x86_64" / "repodata" / "repomd.xml.asc").write_text(
            f"signature={value}\n", encoding="utf-8"
        )

    def run_script(self, **extra_env):
        env = dict(os.environ)
        env.update(
            {
                "PATH": f"{self.bin}:{env['PATH']}",
                "FAKE_REMOTE": str(self.remote),
                "ROLLBACK_WAIT_SECONDS": "0",
                "ROLLBACK_POLL_SECONDS": "1",
                "STAGING_GONE_WAIT_SECONDS": "0",
                "STAGING_GONE_POLL_SECONDS": "1",
            }
        )
        env.update(extra_env)
        return subprocess.run(
            ["bash", str(SCRIPT), "https://example.test/rpm", str(self.backup), "0.2.3"],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )

    def test_the_saved_repository_is_confirmed_over_https(self):
        result = self.run_script(FAKE_FAILED_RPM_STATUS="404")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("production rollback is live", result.stdout)

    def test_the_public_key_is_compared_with_the_backup(self):
        (self.remote / "RPM-GPG-KEY-singularity").write_text(
            "different-key\n", encoding="utf-8"
        )
        result = self.run_script(FAKE_FAILED_RPM_STATUS="404")
        self.assertEqual(1, result.returncode)
        self.assertIn("saved production tree", result.stderr)

    def test_a_stale_remote_repository_fails(self):
        self.write_tree(self.remote, "new")
        result = self.run_script(FAKE_FAILED_RPM_STATUS="404")
        self.assertEqual(1, result.returncode)
        self.assertIn("saved production tree", result.stderr)

    def test_a_still_downloadable_failed_rpm_fails(self):
        result = self.run_script(FAKE_FAILED_RPM_STATUS="200")
        self.assertEqual(1, result.returncode)
        self.assertIn("failed RPM is still public", result.stderr)

    def test_metadata_checksum_mismatch_fails(self):
        (self.remote / "x86_64" / "repodata" / "primary.xml.zst").write_text(
            "tampered\n", encoding="utf-8"
        )
        result = self.run_script(FAKE_FAILED_RPM_STATUS="404")
        self.assertEqual(1, result.returncode)
        self.assertIn("production rollback was not confirmed", result.stderr)
        self.assertIn("metadata checksum mismatch", result.stderr)

    def test_dnf_makecache_failure_fails(self):
        result = self.run_script(
            FAKE_FAILED_RPM_STATUS="404", FAKE_DNF_FAIL="true"
        )
        self.assertEqual(1, result.returncode)
        self.assertIn("production rollback was not confirmed", result.stderr)
        self.assertIn("dnf makecache failed", result.stderr)

    def test_dnf_is_forced_to_use_the_restored_repository_only(self):
        args_file = self.root / "dnf-args"
        result = self.run_script(
            FAKE_FAILED_RPM_STATUS="404", FAKE_DNF_ARGS_FILE=str(args_file)
        )
        self.assertEqual(0, result.returncode, result.stderr)
        args = args_file.read_text(encoding="utf-8")
        self.assertIn("--disablerepo=*", args)
        self.assertIn("--enablerepo=singularity-todo", args)
        self.assertIn("--setopt=skip_if_unavailable=False", args)

    def test_no_previous_repository_requires_every_artifact_to_be_absent(self):
        (self.backup / "existed").write_text("false\n", encoding="utf-8")
        result = self.run_script(FAKE_PLAIN_STATUS="404", FAKE_FAILED_RPM_STATUS="404")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("staging URLs are gone", result.stdout)


if __name__ == "__main__":
    unittest.main()
