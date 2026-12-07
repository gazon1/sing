"""Behavioural tests for the public staging-absence verifier."""

import os
import pathlib
import subprocess
import tempfile
import textwrap
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "release" / "verify-staging-gone.sh"

FAKE_CURL = textwrap.dedent(
    """\
    #!/usr/bin/env bash
    set -euo pipefail
    url=""
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --output|--write-out|--proto|--proto-redir|--max-redirs|--connect-timeout|--max-time)
          if [ "$1" = "--write-out" ]; then write_out=1; else write_out=""; fi
          shift 2 ;;
        --fail|--silent|--show-error|--location) shift ;;
        *) url="$1"; shift ;;
      esac
    done
    printf '%s' "${FAKE_STATUS:-404}"
    """
)


class VerifyStagingGoneTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.bin = pathlib.Path(self.tmp.name) / "bin"
        self.bin.mkdir()
        curl = self.bin / "curl"
        curl.write_text(FAKE_CURL, encoding="utf-8")
        curl.chmod(0o755)

    def run_script(self, status):
        env = dict(os.environ)
        env.update(
            {
                "PATH": f"{self.bin}:{env['PATH']}",
                "FAKE_STATUS": status,
                "STAGING_GONE_WAIT_SECONDS": "0",
                "STAGING_GONE_POLL_SECONDS": "1",
            }
        )
        return subprocess.run(
            [
                "bash",
                str(SCRIPT),
                "https://example.test/rpm-staging/123/rpm",
                "0.2.3",
            ],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )

    def test_404_and_410_mean_gone(self):
        for status in ("404", "410"):
            with self.subTest(status=status):
                result = self.run_script(status)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("staging URLs are gone", result.stdout)

    def test_a_public_artifact_fails(self):
        result = self.run_script("200")
        self.assertEqual(1, result.returncode)
        self.assertIn("not confirmed absent", result.stderr)


if __name__ == "__main__":
    unittest.main()
