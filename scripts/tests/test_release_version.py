"""Tests for scripts/release_version.py.

The cases that matter are the ones that cost a tag run. Each of the three release
defects below was found by CI, not by a test, and each has a test here that fails on
the code that shipped it:

* a dashed version passed to Gradle — rpm refuses it, and because `packageVersion` is
  validated against every declared format, the deb job fails too;
* an underscore as the replacement — satisfies rpm, rejected by deb;
* `RELEASE=1` read as part of the version, so `0.2.1` verified as `0.2.1-1`.
* a SemVer-only versionCode gave every prerelease and its stable the same number.

A version module that only checks the happy path would not have caught any of them.
"""

import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "release_version.py"
sys.path.insert(0, str(MODULE_PATH.parent))

import release_version as rv  # noqa: E402


class ParseTest(unittest.TestCase):
    def test_plain_release(self):
        v = rv.parse("0.2.1", 2001)
        self.assertEqual(v.version, "0.2.1")
        self.assertEqual(v.version_code, 2001)
        self.assertFalse(v.prerelease)
        self.assertEqual(v.suffix, "")

    def test_leading_v_is_stripped(self):
        self.assertEqual(rv.parse("v0.2.1-rc.1", 2001).version, "0.2.1-rc.1")

    def test_prerelease(self):
        v = rv.parse("v0.2.1-rc.1", 2002)
        self.assertTrue(v.prerelease)
        self.assertEqual(v.suffix, "rc.1")
        self.assertEqual(v.base, "0.2.1")
        self.assertEqual(v.version_code, 2002)

    def test_version_code_is_explicit(self):
        self.assertEqual(rv.parse("0.0.0", 2003).version_code, 2003)
        self.assertEqual(rv.parse("1.2.3", 2004).version_code, 2004)

    def test_rejects_nonsense(self):
        for raw in ("", "0.2", "0.2.1.2", "a.b.c", "0.2.1-", "0.2.1-rc-1", "0.2.1_rc.1"):
            with self.subTest(raw=raw), self.assertRaises(rv.ReleaseVersionError):
                rv.parse(raw)

    def test_rejects_non_positive_and_oversized_codes(self):
        for code in (0, -1, rv.ANDROID_MAX_VERSION_CODE + 1):
            with self.subTest(code=code), self.assertRaises(rv.ReleaseVersionError):
                rv.parse("0.2.1", code)

    def test_accepts_the_android_maximum(self):
        self.assertEqual(
            rv.parse("0.2.1", rv.ANDROID_MAX_VERSION_CODE).version_code,
            rv.ANDROID_MAX_VERSION_CODE,
        )


class PackageVersionTest(unittest.TestCase):
    """The shared MSI-safe version and the Linux EVR-safe version stay distinct."""

    def test_shared_package_version_is_the_numeric_base(self):
        # MSI accepts X.Y.Z only; the suffix is carried by the Linux override.
        self.assertEqual(rv.parse("0.2.1-rc.1").package_version, "0.2.1")

    def test_linux_prerelease_sorts_below_final(self):
        self.assertEqual(rv.parse("0.2.1-rc.1").linux_package_version, "0.2.1~rc.1")

    def test_plain_release_unchanged(self):
        self.assertEqual(rv.parse("0.2.1").package_version, "0.2.1")

    def test_linux_version_uses_a_tilde_not_an_underscore(self):
        # deb: UPSTREAM_VERSION may contain only alphanumerics and '.', '+', '-', '~'.
        # An underscore satisfied rpm and broke deb; a tilde is accepted by both and
        # also sorts the prerelease below the final version.
        linux = rv.parse("0.2.1-rc.1").linux_package_version
        self.assertNotIn("_", linux)
        self.assertIn("~", linux)

    def test_only_one_dash_can_be_present(self):
        # Guaranteed by the regex, but the substitution depends on it: a second dash
        # would need replacing too and the single replace() would leave it behind.
        with self.assertRaises(rv.ReleaseVersionError):
            rv.parse("0.2.1-rc-1")


class RpmEmbeddedTest(unittest.TestCase):
    def test_default_release_is_not_part_of_the_version(self):
        # jpackage stamps RELEASE=1; appending it made 0.2.1 fail as '0.2.1-1'.
        self.assertEqual(rv.rpm_embedded("0.2.1", "1"), "0.2.1")

    def test_non_default_release_counts(self):
        self.assertEqual(rv.rpm_embedded("0.2.1", "rc.1"), "0.2.1-rc.1")
        self.assertEqual(rv.rpm_embedded("0.2.1", "2"), "0.2.1-2")

    def test_empty_release(self):
        self.assertEqual(rv.rpm_embedded("0.2.1", ""), "0.2.1")


class DebEmbeddedTest(unittest.TestCase):
    def test_plain(self):
        self.assertEqual(rv.deb_embedded("0.2.1~rc.1"), "0.2.1~rc.1")

    def test_strips_debian_revision(self):
        self.assertEqual(rv.deb_embedded("0.2.1~rc.1-1"), "0.2.1~rc.1")


class VerifyTest(unittest.TestCase):
    def test_accepts_what_the_pipeline_builds(self):
        for tag, fmt_version in (("0.2.1", "0.2.1"), ("0.2.1-rc.1", "0.2.1~rc.1")):
            with self.subTest(tag=tag):
                rv.verify("rpm", fmt_version, tag)

    def test_rejects_a_stale_package(self):
        # A package from an earlier build must not pass as the current tag.
        with self.assertRaises(rv.ReleaseVersionError):
            rv.verify("rpm", "0.2.0", "0.2.1")

    def test_rejects_a_prerelease_package_for_a_plain_tag(self):
        with self.assertRaises(rv.ReleaseVersionError):
            rv.verify("rpm", "0.2.1~rc.1", "0.2.1")

    def test_rejects_a_plain_package_for_a_prerelease_tag(self):
        with self.assertRaises(rv.ReleaseVersionError):
            rv.verify("rpm", "0.2.1", "0.2.1-rc.1")

    def test_error_names_both_spellings(self):
        # The tag and the package disagree by design, so the message has to show both
        # or a reader cannot tell which one is wrong.
        with self.assertRaises(rv.ReleaseVersionError) as ctx:
            rv.verify("rpm", "nonsense", "0.2.1-rc.1")
        message = str(ctx.exception)
        self.assertIn("nonsense", message)
        self.assertIn("0.2.1~rc.1", message)


class ApkIdentityTest(unittest.TestCase):
    """Android permits an update only when identity, signature and version agree."""

    BADGING = (
        "package: name='com.singularity.todo' versionCode='2002' versionName='0.2.2' "
        "platformBuildVersionName='16' platformBuildVersionCode='36'\n"
        "launchable-activity: name='com.singularity.todo.MainActivity'  label='' icon=''\n"
    )

    def test_reads_the_identity_aapt2_reports(self):
        identity = rv.parse_apk_badging(self.BADGING)
        self.assertEqual(identity.package_name, "com.singularity.todo")
        self.assertEqual(identity.version_code, 2002)
        self.assertEqual(identity.version_name, "0.2.2")

    def test_a_release_apk_matches_its_tag(self):
        rv.verify_apk(
            rv.parse_apk_badging(self.BADGING),
            "v0.2.2",
            "com.singularity.todo",
            2002,
        )

    def test_another_package_is_refused(self):
        identity = rv.ApkIdentity("com.example.other", 2002, "0.2.2")
        with self.assertRaises(rv.ReleaseVersionError) as ctx:
            rv.verify_apk(identity, "v0.2.2", "com.singularity.todo", 2002)
        self.assertIn("com.example.other", str(ctx.exception))

    def test_a_stale_version_code_is_refused(self):
        identity = rv.ApkIdentity("com.singularity.todo", 2001, "0.2.2")
        with self.assertRaises(rv.ReleaseVersionError) as ctx:
            rv.verify_apk(identity, "v0.2.2", "com.singularity.todo", 2002)
        self.assertIn("versionCode", str(ctx.exception))

    def test_a_different_version_name_is_refused(self):
        identity = rv.ApkIdentity("com.singularity.todo", 2002, "0.2.1")
        with self.assertRaises(rv.ReleaseVersionError) as ctx:
            rv.verify_apk(identity, "v0.2.2", "com.singularity.todo", 2002)
        self.assertIn("versionName", str(ctx.exception))

    def test_missing_package_line_fails_loudly(self):
        with self.assertRaises(rv.ReleaseVersionError):
            rv.parse_apk_badging("application-label:'Singularity'\n")


class UpgradeTest(unittest.TestCase):
    """Every published APK consumes a higher counter, prerelease or stable."""

    def test_no_previous_release_is_the_first_release(self):
        self.assertIsNone(rv.verify_upgrade(2003, []))

    def test_a_higher_version_code_passes(self):
        self.assertEqual(rv.verify_upgrade(2004, [2002, 2003]), 2003)

    def test_equal_version_code_is_refused(self):
        with self.assertRaises(rv.ReleaseVersionError):
            rv.verify_upgrade(2003, [2003])

    def test_a_lower_version_code_is_refused(self):
        with self.assertRaises(rv.ReleaseVersionError):
            rv.verify_upgrade(2002, [2003])

    def test_rc1_to_rc2_increases(self):
        self.assertEqual(rv.verify_upgrade(2004, [2003]), 2003)

    def test_rc2_to_stable_increases(self):
        self.assertEqual(rv.verify_upgrade(2005, [2003, 2004]), 2004)

    def test_stable_to_next_rc_increases(self):
        self.assertEqual(rv.verify_upgrade(2006, [2003, 2004, 2005]), 2005)

    def test_legacy_tags_still_seed_the_counter_after_migration(self):
        self.assertEqual(rv.legacy_version_code("v0.2.2-rc.1"), 2002)
        self.assertEqual(rv.verify_upgrade(2003, [rv.legacy_version_code("v0.2.2")]), 2002)


class VersionCodeFileTest(unittest.TestCase):
    def test_reads_one_positive_counter(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "version-code.txt"
            path.write_text("2003\n", encoding="utf-8")
            self.assertEqual(rv.read_version_code(path), 2003)

    def test_refuses_zero_and_nonsense(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "version-code.txt"
            for raw in ("0", "-1", "abc", "2003 2004"):
                with self.subTest(raw=raw):
                    path.write_text(raw, encoding="utf-8")
                    with self.assertRaises(rv.ReleaseVersionError):
                        rv.read_version_code(path)


class HistoryTest(unittest.TestCase):
    def git(self, *args):
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            capture_output=True,
            text=True,
            check=True,
        )

    def commit_with_code(self, code):
        path = self.repo / rv.VERSION_CODE_RELATIVE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"{code}\n", encoding="utf-8")
        self.git("add", rv.VERSION_CODE_RELATIVE)
        self.git("commit", "-m", f"code {code}")
        return self.git("rev-parse", "HEAD").stdout.strip()

    def test_a_tag_on_an_old_commit_is_checked_against_origin_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.repo = pathlib.Path(tmp)
            self.git("init", "-b", "main")
            self.git("config", "user.email", "test@example.com")
            self.git("config", "user.name", "Test User")
            self.commit_with_code(2001)
            b = self.commit_with_code(2002)
            self.git("tag", "v0.2.2", b)
            self.git("tag", "afk-claim-issue-1399", b)
            c = self.commit_with_code(2003)
            self.git("tag", "v0.2.3", c)
            self.git("update-ref", "refs/remotes/origin/main", "main")
            self.git("tag", "v0.2.4", b)
            self.git("checkout", "--detach", b)

            with self.assertRaises(rv.ReleaseVersionError) as ctx:
                rv.verify_history(
                    "v0.2.4",
                    "v0.2.4",
                    ref="origin/main",
                    repo=self.repo,
                )
            self.assertIn("2003", str(ctx.exception))

    def test_a_malformed_tag_counter_is_not_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.repo = pathlib.Path(tmp)
            self.git("init", "-b", "main")
            self.git("config", "user.email", "test@example.com")
            self.git("config", "user.name", "Test User")
            good = self.commit_with_code(2002)
            self.git("tag", "v0.2.2", good)
            bad = self.commit_with_code("abc")
            self.git("tag", "v0.2.3", bad)
            self.git("update-ref", "refs/remotes/origin/main", "main")
            self.git("checkout", "--detach", good)

            with self.assertRaises(rv.ReleaseVersionError) as ctx:
                rv.verify_history(
                    "v0.2.2",
                    "v0.2.2",
                    ref="origin/main",
                    repo=self.repo,
                )
            self.assertIn("must contain one positive integer", str(ctx.exception))

    def test_git_environment_cannot_redirect_repository_lookup(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.repo = pathlib.Path(tmp)
            self.git("init", "-b", "main")
            self.git("config", "user.email", "test@example.com")
            self.git("config", "user.name", "Test User")
            old = self.commit_with_code(2002)
            self.git("tag", "v0.2.2", old)
            current = self.commit_with_code(2003)
            self.git("tag", "v0.2.3", current)
            self.git("update-ref", "refs/remotes/origin/main", "main")
            self.git("checkout", "--detach", current)

            with mock.patch.dict(
                os.environ,
                {
                    "GIT_DIR": "/does-not-exist",
                    "GIT_WORK_TREE": "/does-not-exist",
                    "GIT_INDEX_FILE": "/does-not-exist/index",
                    "GIT_COMMON_DIR": "/does-not-exist/common",
                },
            ):
                self.assertEqual(
                    rv.verify_history(
                        "v0.2.3",
                        "v0.2.3",
                        ref="origin/main",
                        repo=self.repo,
                    ),
                    2002,
                )


class ManifestTest(unittest.TestCase):
    def test_lists_every_file(self):
        text = rv.manifest(rv.parse("0.2.1-rc.1", 2001), ["b.apk", "a.deb"])
        self.assertIn("version=0.2.1-rc.1", text)
        self.assertIn("version_code=2001", text)
        self.assertIn("prerelease=true", text)
        # sorted, so the manifest is stable between runs
        self.assertIn("files=a.deb b.apk", text)

    def test_plain_release_is_not_a_prerelease(self):
        self.assertIn("prerelease=false", rv.manifest(rv.parse("0.2.1", 2001), ["a.deb"]))

    def test_refuses_to_describe_nothing(self):
        # The manifest is the only thing standing between a green run and a release
        # with no files in it.
        with self.assertRaises(rv.ReleaseVersionError):
            rv.manifest(rv.parse("0.2.1", 2001), [])


class ParseFailureTest(unittest.TestCase):
    """`parse` must fail loudly.

    The workflow reads it as `out=$(python3 … parse "$RAW") || exit 1` followed by
    `eval "$out"`. The earlier form, `eval "$(python3 … parse "$RAW")"`, took the
    exit status of `eval` rather than of python — so a rejected version produced a
    traceback, left `version` empty, and the release carried on. Both halves matter:
    python must return non-zero, and the error must be a `::error::` line rather than
    a stack trace in a CI log.
    """

    def test_parse_exits_nonzero(self):
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            code = rv.main(["parse", "1.2"])
        self.assertEqual(code, 1)

    def test_parse_reports_a_ci_error_not_a_traceback(self):
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            rv.main(["parse", "1.2"])
        self.assertIn("::error::", buffer.getvalue())
        self.assertIn("not X.Y.Z", buffer.getvalue())

    def test_parse_emits_no_assignments_on_failure(self):
        # `eval "$out"` applies whatever it is handed. The `::error::` line is
        # harmless (it is not a valid assignment, so eval fails and the earlier
        # `|| exit 1` has already stopped the step), but no `name=value` may appear —
        # a half-populated set of variables is how a rejected version becomes a
        # release that says nothing.
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            self.assertEqual(rv.main(["parse", "1.2"]), 1)
        assignments = [
            line
            for line in buffer.getvalue().splitlines()
            if line.startswith(("version=", "prerelease=", "package_version="))
        ]
        self.assertEqual(assignments, [])

    def test_eval_form_cannot_swallow_the_failure(self):
        """The regression itself, run as the workflow runs it."""
        import subprocess

        script = 'out=$(python3 scripts/release_version.py parse "$RAW") || exit 1; eval "$out"; echo REACHED'
        env = {"RAW": "1.2", "PATH": "/usr/bin:/bin"}
        result = subprocess.run(
            ["bash", "-c", script],
            capture_output=True,
            text=True,
            cwd=MODULE_PATH.parent.parent,
            env=env,
        )
        self.assertNotEqual(result.returncode, 0, "a rejected version must not reach the eval")
        self.assertNotIn("REACHED", result.stdout)


class CliTest(unittest.TestCase):
    def test_parse_emits_key_value_lines(self):
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            self.assertEqual(
                rv.main(["parse", "v0.2.1-rc.1", "--version-code", "2001"]),
                0,
            )
        self.assertEqual(
            buffer.getvalue().split(),
            [
                "version=0.2.1-rc.1",
                "version_code=2001",
                "prerelease=true",
                "package_version=0.2.1",
                "linux_package_version=0.2.1~rc.1",
            ],
        )

    def test_parse_json(self):
        import contextlib
        import io
        import json

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            rv.main(["parse", "0.2.1", "--json", "--version-code", "2003"])
        parsed = json.loads(buffer.getvalue())
        self.assertEqual(parsed["package_version"], "0.2.1")
        self.assertEqual(parsed["linux_package_version"], "0.2.1")

    def test_verify_exits_nonzero_on_mismatch(self):
        # `main()` returns the exit code; only the `__main__` block raises SystemExit,
        # so a caller testing the function must check the return value, not an exception.
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            code = rv.main(["verify", "--format", "rpm", "--embedded", "0.2.0", "--tag", "0.2.1"])
        self.assertEqual(code, 1)
        self.assertIn("::error::", buffer.getvalue())

    def test_verify_upgrade_emits_a_ci_error_on_a_reused_code(self):
        import contextlib
        import io

        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            code = rv.main(["verify-upgrade", "--version-code", "2003", "--previous", "2003"])
        self.assertEqual(code, 1)
        self.assertIn("::error::", buffer.getvalue())


if __name__ == "__main__":
    unittest.main()
