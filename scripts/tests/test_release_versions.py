"""Tests for scripts/release/release-versions.sh.

The script answers one question: given a release's tag, what are the version
strings this release needs — the Android version code, the MSI-safe package
version, the Debian/RPM package version and the prerelease flag.

The version itself is NOT decided here. The tag is the version, and
semantic-release decides which tag that is. What is tested below is the
mapping from a tag to the strings the package formats want, and the rule that
derives the Android version code from the commit history.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

import yaml

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from git_sandbox import assert_own_repository, git, git_output, sandbox_env  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "release" / "release-versions.sh"

#: The version code of every release this repository has actually issued.
#: Read from the MANIFEST.txt of the real releases, not from a snapshot of
#: them: v0.2.1-rc.1 and v0.2.1 carry 2001, v0.2.2 carries 2002, and the
#: v0.2.3-rc.1 .. v0.2.3-rc.7 prereleases carry 2003 .. 2008. The published
#: ones are v0.2.2 (2002) and v0.2.3-rc.7 (2008); the two APKs of those
#: releases were read with aapt2 and carry the same codes. The highest of
#: them is the number a new release has to be above for an update to install
#: over it.
PUBLISHED_VERSION_CODES = (2001, 2002, 2003, 2004, 2005, 2006, 2007, 2008)

#: Android's documented maximum version code.
ANDROID_MAX_VERSION_CODE = 2_100_000_000

#: The step of the release workflow that proves the new version code is above
#: every earlier release on main.
GUARD_STEP = "A new release cannot reuse or lower an Android versionCode"


def run_script(*args: str, cwd: pathlib.Path | None = None, env: dict | None = None):
    """Run the script and return the completed process."""
    environment = dict(os.environ)
    environment.pop("GITHUB_OUTPUT", None)
    # The script is the subject of this test, not the environment it runs in:
    # GITHUB_SHA is the workflow's commit in CI, and a script that read it
    # would name a commit this fixture repository does not have.
    environment.pop("GITHUB_SHA", None)
    if env:
        environment.update(env)
    return subprocess.run(
        ["bash", str(SCRIPT), *args],
        cwd=str(cwd) if cwd else None,
        capture_output=True,
        text=True,
        env=environment,
        check=False,
    )


def facts(*args: str, cwd: pathlib.Path | None = None) -> dict[str, str]:
    """The facts the script prints, as a dictionary."""
    result = run_script(*args, cwd=cwd)
    assert result.returncode == 0, result.stderr
    return dict(line.split("=", 1) for line in result.stdout.strip().splitlines() if "=" in line)


def guard_script() -> str:
    """The shell of the guard step, read from the workflow that runs it.

    The step is the rule, and a test that copies the rule into itself tests
    the copy. The shell comes from the workflow file instead, so the test
    fails when the workflow changes and the rule does not follow.
    """
    workflow = yaml.safe_load(
        (ROOT / ".github" / "workflows" / "release.yml").read_text(encoding="utf-8")
    )
    for step in workflow["jobs"]["meta"]["steps"]:
        if step.get("name") == GUARD_STEP:
            return step["run"]
    raise AssertionError(f"no step named {GUARD_STEP!r} in release.yml")


class MappingTest(unittest.TestCase):
    """The tag-to-package-version mapping."""

    def test_a_stable_version_maps_to_itself(self):
        got = facts("v1.2.3", cwd=ROOT)
        self.assertEqual("1.2.3", got["version"])
        self.assertEqual("1.2.3", got["package_version"])
        self.assertEqual("1.2.3", got["linux_package_version"])
        self.assertEqual("false", got["prerelease"])

    def test_a_prerelease_keeps_its_suffix_for_msi_and_uses_a_tilde_for_linux(self):
        got = facts("v1.2.3-rc.1", cwd=ROOT)
        self.assertEqual("1.2.3-rc.1", got["version"])
        # MSI accepts the numeric base only.
        self.assertEqual("1.2.3", got["package_version"])
        # Debian and RPM read `~` as "sorts before", so an RC can upgrade to its
        # final release. RPM orders a dash-less `1.2.3rc.1` ABOVE `1.2.3`.
        self.assertEqual("1.2.3~rc.1", got["linux_package_version"])
        self.assertEqual("true", got["prerelease"])

    def test_a_tag_that_is_not_a_release_version_is_refused(self):
        for tag in ("nightly", "v1.2", "v1.2.3.4", "v1.2.3; rm -rf /", ""):
            with self.subTest(tag=tag):
                result = run_script(tag, cwd=ROOT)
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn("version=", result.stdout)

    def test_the_facts_are_written_to_the_github_output_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = pathlib.Path(tmp) / "out.txt"
            result = run_script("v1.2.3", cwd=ROOT, env={"GITHUB_OUTPUT": str(output)})
            self.assertEqual(0, result.returncode, result.stderr)
            written = dict(
                line.split("=", 1)
                for line in output.read_text(encoding="utf-8").strip().splitlines()
                if "=" in line
            )
        self.assertEqual("1.2.3", written["version"])
        self.assertIn("version_code", written)
        self.assertEqual("1.2.3", written["package_version"])


class VersionCodeTest(unittest.TestCase):
    """The Android version code is derived from the commit history."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = pathlib.Path(self.tmp.name) / "repo"
        self.repo.mkdir()
        git("init", "-q", "-b", "main", cwd=self.repo)
        git("config", "user.email", "release@example.invalid", cwd=self.repo)
        git("config", "user.name", "Release", cwd=self.repo)
        self.addCleanup(self.tmp.cleanup)

    def commit(self, message: str) -> str:
        (self.repo / "file.txt").write_text(message, encoding="utf-8")
        git("add", "file.txt", cwd=self.repo)
        git("commit", "-q", "-m", message, cwd=self.repo)
        return git_output("rev-parse", "HEAD", cwd=self.repo)

    def code_of(self, sha: str) -> int:
        result = run_script("--version-code", sha, cwd=self.repo)
        self.assertEqual(0, result.returncode, result.stderr)
        return int(result.stdout.strip())

    def test_the_same_commit_always_gets_the_same_code(self):
        first = self.commit("feat: one")
        code = self.code_of(first)
        self.assertEqual(code, self.code_of(first))
        self.commit("fix: two")
        self.assertEqual(
            code, self.code_of(first), "a later commit must not change an earlier code"
        )

    def test_a_later_commit_gets_a_higher_code(self):
        first = self.commit("feat: one")
        second = self.commit("fix: two")
        self.assertLess(self.code_of(first), self.code_of(second))

    def test_the_code_is_above_every_published_code_and_below_androids_maximum(self):
        sha = self.commit("feat: one")
        code = self.code_of(sha)
        self.assertGreater(code, max(PUBLISHED_VERSION_CODES))
        self.assertGreater(code, 0)
        self.assertLess(code, ANDROID_MAX_VERSION_CODE)

    def test_the_code_does_not_depend_on_the_tag(self):
        sha = self.commit("feat: one")
        self.assertEqual(self.code_of(sha), int(facts("v1.2.3", cwd=self.repo)["version_code"]))


class WorkflowWiringTest(unittest.TestCase):
    """The release workflow reads the version facts from the script."""

    def setUp(self):
        self.workflow = (ROOT / ".github" / "workflows" / "release.yml").read_text(encoding="utf-8")

    def test_the_removed_python_module_is_gone(self):
        self.assertFalse((ROOT / "scripts" / "release_version.py").exists())
        self.assertFalse((ROOT / "config" / "release" / "version-code.txt").exists())
        self.assertNotIn(
            "release_version.py", self.workflow, "the workflow still calls the removed module"
        )

    def test_the_workflow_asks_the_script_for_the_version_facts(self):
        self.assertIn("scripts/release/release-versions.sh", self.workflow)

    def test_the_script_the_workflow_runs_is_executable(self):
        # The workflow runs the script directly, not through `bash`, so a file
        # that is not executable stops the release at its very first step.
        # The mode in the index is what a checkout produces.
        listed = subprocess.run(
            ["git", "ls-files", "-s", str(SCRIPT.relative_to(ROOT))],
            cwd=str(ROOT),
            capture_output=True,
            text=True,
            check=True,
        ).stdout.split()
        self.assertTrue(
            listed and listed[0] == "100755",
            f"release-versions.sh is committed as {listed[0] if listed else 'missing'}",
        )


class VersionCodeGuardTest(unittest.TestCase):
    """The publisher proves the new version code is above every earlier release.

    The proof is a step of the release workflow, so the test runs that step:
    a real git repository, a real `origin` with a `main`, real tags, and the
    shell the workflow runs. Nothing here is a stand-in for the thing being
    tested.

    The bug this guards against is the one the first version of the workflow
    had. semantic-release pushes the tag BEFORE the publisher starts, so the
    tag of the release being built is already in main's history when the check
    runs: the check compared the new code with itself, and every normal
    release failed.
    """

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        self.origin = self.root / "origin.git"
        self.repo = self.root / "repo"
        self.env = sandbox_env(self.repo)
        git("init", "-q", "--bare", str(self.origin), cwd=self.root, env=self.env)
        self.repo.mkdir()
        git("init", "-q", "-b", "main", cwd=self.repo, env=self.env)
        git("config", "user.email", "release@example.invalid", cwd=self.repo, env=self.env)
        git("config", "user.name", "Release", cwd=self.repo, env=self.env)
        # The workflow runs the script from the checked-out tree, so the
        # fixture's repository carries its own copy of it.
        script_dir = self.repo / "scripts" / "release"
        script_dir.mkdir(parents=True)
        shutil.copy(SCRIPT, script_dir / "release-versions.sh")
        git("remote", "add", "origin", str(self.origin), cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)
        self.addCleanup(self.tmp.cleanup)

    def commit(self, message: str) -> str:
        (self.repo / "file.txt").write_text(message, encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "-q", "-m", message, cwd=self.repo, env=self.env)
        return git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)

    def tag(self, name: str, sha: str) -> None:
        git("tag", name, sha, cwd=self.repo, env=self.env)

    def push_to_origin(self) -> None:
        """Publish main and its tags, the way the repository's origin holds them."""
        git("push", "-q", "origin", "main", cwd=self.repo, env=self.env)
        git("push", "-q", "origin", "--tags", cwd=self.repo, env=self.env)

    def code_of(self, tag: str) -> int:
        result = run_script("--version-code", f"{tag}^{{}}", cwd=self.repo, env=self.env)
        self.assertEqual(0, result.returncode, result.stderr)
        return int(result.stdout.strip())

    def merged_tags(self) -> list[str]:
        """The tags `git tag --merged origin/main` reports, as the workflow sees them."""
        git(
            "fetch",
            "-q",
            "--prune",
            "--tags",
            "--force",
            "origin",
            "+refs/heads/main:refs/remotes/origin/main",
            cwd=self.repo,
            env=self.env,
        )
        raw = git_output("tag", "--merged", "origin/main", "v[0-9]*", cwd=self.repo, env=self.env)
        return raw.split()

    def run_guard(self, current_tag: str) -> subprocess.CompletedProcess:
        environment = dict(self.env)
        environment["GITHUB_REF_NAME"] = current_tag
        environment["VERSION_CODE"] = str(self.code_of(current_tag))
        return subprocess.run(
            ["bash", "-e", "-c", guard_script()],
            cwd=str(self.repo),
            capture_output=True,
            text=True,
            env=environment,
            check=False,
        )

    def test_the_current_tag_is_in_the_merged_set_and_is_the_one_that_is_excluded(self):
        # The situation the guard runs in: the tag of the release being built
        # is already on main, because semantic-release pushed it first.
        first = self.commit("feat: one")
        self.tag("v0.1.0", first)
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        self.push_to_origin()

        merged = self.merged_tags()
        self.assertIn("v0.2.0", merged, "the current tag is on main before the check runs")
        self.assertIn("v0.1.0", merged)

        # A release whose earlier release owns a LOWER code passes.
        result = self.run_guard("v0.2.0")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_an_earlier_release_with_an_equal_code_blocks_the_release(self):
        # Two tags on one commit: the codes are equal, so the second release
        # would claim a code a user already has. The comparison is strict.
        only = self.commit("feat: one")
        self.tag("v0.1.0", only)
        self.tag("v0.2.0", only)
        self.push_to_origin()

        result = self.run_guard("v0.2.0")
        self.assertNotEqual(0, result.returncode, "an equal code must block the release")
        self.assertIn("v0.1.0", result.stdout + result.stderr)
        self.assertIn("already owns version code", result.stdout + result.stderr)

    def test_an_earlier_release_with_a_higher_code_blocks_the_release(self):
        first = self.commit("feat: one")
        self.tag("v0.1.0", first)
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        third = self.commit("feat: three")
        self.tag("v0.3.0", third)
        self.push_to_origin()

        result = self.run_guard("v0.2.0")
        self.assertNotEqual(0, result.returncode, "a higher code must block the release")
        self.assertIn("v0.3.0", result.stdout + result.stderr)

    def test_a_prerelease_of_another_series_is_not_excluded(self):
        # Only the tag of the release being built is left out. A prerelease
        # tag stays in the set, and a release that would claim its code stops.
        first = self.commit("feat: one")
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        third = self.commit("feat: three")
        self.tag("v0.3.0-rc.1", third)
        self.push_to_origin()

        result = self.run_guard("v0.2.0")
        self.assertNotEqual(0, result.returncode, "a prerelease tag is an earlier release too")
        self.assertIn("v0.3.0-rc.1", result.stdout + result.stderr)

    def test_a_prerelease_of_another_series_with_a_lower_code_does_not_block(self):
        first = self.commit("feat: one")
        self.tag("v0.1.0-rc.1", first)
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        self.push_to_origin()

        result = self.run_guard("v0.2.0")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_prerelease_and_its_final_version_from_one_commit_share_the_code(self):
        # The prerelease -> stable transition: semantic-release cuts the RC and
        # the final version from the SAME commit, so both tags own the same
        # version code. A stable release may not be blocked by that, or a user
        # on the RC has no way to update.
        only = self.commit("feat: one")
        self.tag("v1.2.3-rc.1", only)
        self.tag("v1.2.3", only)
        self.push_to_origin()

        self.assertEqual(
            self.code_of("v1.2.3-rc.1"),
            self.code_of("v1.2.3"),
            "one commit owns one version code",
        )

        result = self.run_guard("v1.2.3")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_prerelease_and_its_final_version_from_different_commits_are_strict(self):
        # The same pair, cut from two commits: the codes differ, and the strict
        # rule applies again -- the earlier release owns a lower code.
        first = self.commit("feat: one")
        self.tag("v1.2.3-rc.1", first)
        second = self.commit("feat: two")
        self.tag("v1.2.3", second)
        self.push_to_origin()

        self.assertLess(self.code_of("v1.2.3-rc.1"), self.code_of("v1.2.3"))

        result = self.run_guard("v1.2.3")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_two_prereleases_with_an_equal_code_block_the_release(self):
        # Two prereleases of different versions on one commit own the same
        # code. The transition the rule allows is prerelease -> stable, and
        # only that one.
        only = self.commit("feat: one")
        self.tag("v1.2.3-rc.1", only)
        self.tag("v1.2.4-rc.1", only)
        self.push_to_origin()

        result = self.run_guard("v1.2.4-rc.1")
        self.assertNotEqual(0, result.returncode, "two prereleases may not share a code")
        self.assertIn("v1.2.3-rc.1", result.stdout + result.stderr)

    def test_a_prerelease_of_another_version_with_an_equal_code_blocks_the_release(self):
        # The same commit, so the same code, but a different version: the
        # equality is a collision, not the prerelease -> stable transition.
        only = self.commit("feat: one")
        self.tag("v2.0.0-rc.1", only)
        self.tag("v1.2.3", only)
        self.push_to_origin()

        result = self.run_guard("v1.2.3")
        self.assertNotEqual(
            0, result.returncode, "a prerelease of another version may not share the code"
        )
        self.assertIn("v2.0.0-rc.1", result.stdout + result.stderr)

    def test_a_prerelease_of_another_series_with_an_equal_code_blocks_the_release(self):
        only = self.commit("feat: one")
        self.tag("v1.2.4-rc.1", only)
        self.tag("v1.2.3", only)
        self.push_to_origin()

        result = self.run_guard("v1.2.3")
        self.assertNotEqual(0, result.returncode, "another series may not share the code")
        self.assertIn("v1.2.4-rc.1", result.stdout + result.stderr)

    def test_the_check_stops_when_the_release_being_published_cannot_be_resolved(self):
        # Fail closed: the transition may only be proven with the commits of
        # both tags. A release whose own tag cannot be resolved stops instead
        # of claiming the code of another release.
        only = self.commit("feat: one")
        self.tag("v1.2.3-rc.1", only)
        self.push_to_origin()

        code = self.code_of("v1.2.3-rc.1")
        result = run_script(
            "--check-version-code",
            str(code),
            "origin/main",
            "--exclude-tag",
            "v1.2.3",
            cwd=self.repo,
            env=self.env,
        )
        self.assertNotEqual(0, result.returncode, "an unresolvable tag must stop the release")
        self.assertIn("::error::", result.stdout + result.stderr)

    def test_the_check_stops_when_the_earlier_releases_cannot_be_read(self):
        # Fail closed: a set of tags that cannot be read is not a set that
        # proves anything, so the release stops instead of passing a check
        # that checked nothing.
        only = self.commit("feat: one")
        self.tag("v0.2.0", only)
        self.push_to_origin()

        result = run_script(
            "--check-version-code", "10000001", "no-such-ref", cwd=self.repo, env=self.env
        )
        self.assertNotEqual(0, result.returncode, "an unreadable set of tags must stop the release")


class StrictSemVerTest(unittest.TestCase):
    """The version a release may carry.

    The tag is the version, and the version reaches a file name, a manifest
    string and an identifier in an update channel. The shape the pipeline used
    to accept — `1.2.3-`, `1.2.3-.`, `1.2.3-rc..1`, `1.2.3-rc.` — is not a
    version any SemVer tool or package manager agrees on, so the script now
    holds the version to SemVer 2.0.0.
    """

    def test_the_versions_this_pipeline_publishes_are_accepted(self) -> None:
        for tag in ("v1.2.3", "v1.2.3-rc.1", "v0.2.3-rc.7", "v1.2.3-0", "v1.2.3-rc-1", "v10.20.30"):
            with self.subTest(tag=tag):
                result = run_script(tag, cwd=ROOT)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("version=", result.stdout)

    def test_a_prerelease_identifier_is_judged_on_its_own(self) -> None:
        # The rule about leading zeros is about an identifier that is made of
        # digits and of nothing else. `01a` and `01-alpha` are alphanumeric
        # identifiers, and SemVer 2.0.0 says nothing about a leading zero in
        # them: the check that refused them read the whole prerelease as one
        # string and refused a version that every SemVer tool accepts.
        for tag in (
            "v1.2.3-01a",  # alphanumeric, with a leading zero
            "v1.2.3-01-alpha",  # alphanumeric, with a leading zero
            "v1.2.3-0",  # the one numeric identifier with no digits before it
            "v1.2.3-rc.1",  # the version this pipeline publishes
            "v1.2.3-rc.1.01a",  # an alphanumeric identifier after a numeric one
        ):
            with self.subTest(tag=tag):
                result = run_script(tag, cwd=ROOT)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("version=", result.stdout)

    def test_a_numeric_prerelease_identifier_carries_no_leading_zero(self) -> None:
        # The rule that was right: an identifier of digits only carries no
        # leading zero, and `0` itself is the one that may be zero.
        for tag in (
            "v1.2.3-rc.01",  # a numeric identifier with a leading zero
            "v1.2.3-01",  # a numeric identifier with a leading zero
            "v1.2.3-0.01",  # a numeric identifier with a leading zero
        ):
            with self.subTest(tag=tag):
                result = run_script(tag, cwd=ROOT)
                self.assertNotEqual(0, result.returncode, f"{tag} was accepted")
                self.assertNotIn("version=", result.stdout)
                self.assertIn("::error::", result.stderr)

    def test_a_version_that_is_not_strict_semver_is_refused(self) -> None:
        for tag in (
            "v1.2.3-",  # an empty prerelease
            "v1.2.3-.",  # a trailing dot
            "v1.2.3-rc..1",  # an empty identifier between two dots
            "v1.2.3-rc.",  # a trailing dot after an identifier
            "v1.2.3-rc.01",  # a numeric identifier with a leading zero
            "v1.2.3-01",  # a numeric identifier with a leading zero
            "v01.2.3",  # a core with a leading zero
            "v1.02.3",  # a core with a leading zero
            "v1.2.03",  # a core with a leading zero
            "v1.2.3-rc_1",  # an underscore is not a SemVer character
            "v1.2.3 rc.1",  # a space is not a SemVer character
            "v1.2",  # not a core
            "v1.2.3.4",  # not a core
        ):
            with self.subTest(tag=tag):
                result = run_script(tag, cwd=ROOT)
                self.assertNotEqual(0, result.returncode, f"{tag} was accepted")
                self.assertNotIn("version=", result.stdout)
                self.assertIn("::error::", result.stderr)

    def test_build_metadata_is_refused_outright(self) -> None:
        # This pipeline publishes one version per release, and the formats it
        # writes (MSI, Deb, RPM) have no place for `+meta`. A version with
        # build metadata is refused loudly rather than truncated silently.
        result = run_script("v1.2.3+build.7", cwd=ROOT)
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("version=", result.stdout)
        self.assertIn("build metadata", result.stderr)


class LatestReleaseTest(unittest.TestCase):
    """The publisher proves the tag is the release `main` points at.

    The check is a step of the release workflow, so the test runs that step's
    rule against a real git repository: real commits, real tags, a real
    `origin` with a real `main`.
    """

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        self.origin = self.root / "origin.git"
        self.repo = self.root / "repo"
        self.env = sandbox_env(self.repo)
        git("init", "-q", "--bare", str(self.origin), cwd=self.root, env=self.env)
        self.repo.mkdir()
        git("init", "-q", "-b", "main", cwd=self.repo, env=self.env)
        git("config", "user.email", "release@example.invalid", cwd=self.repo, env=self.env)
        git("config", "user.name", "Release", cwd=self.repo, env=self.env)
        git("remote", "add", "origin", str(self.origin), cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)
        self.addCleanup(self.tmp.cleanup)

    def commit(self, message: str) -> str:
        (self.repo / "file.txt").write_text(message, encoding="utf-8")
        git("add", "file.txt", cwd=self.repo, env=self.env)
        git("commit", "-q", "-m", message, cwd=self.repo, env=self.env)
        return git_output("rev-parse", "HEAD", cwd=self.repo, env=self.env)

    def tag(self, name: str, sha: str) -> None:
        git("tag", name, sha, cwd=self.repo, env=self.env)

    def push(self) -> None:
        git("push", "-q", "origin", "main", cwd=self.repo, env=self.env)
        git("push", "-q", "origin", "--tags", cwd=self.repo, env=self.env)

    def check(self, tag: str) -> subprocess.CompletedProcess:
        return run_script("--check-latest-release", tag, "origin/main", cwd=self.repo, env=self.env)

    def test_the_newest_release_on_main_is_the_release_main_points_at(self) -> None:
        first = self.commit("feat: one")
        self.tag("v0.1.0", first)
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        self.push()

        result = self.check("v0.2.0")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_release_that_a_newer_release_superseded_is_refused(self) -> None:
        first = self.commit("feat: one")
        self.tag("v0.1.0", first)
        second = self.commit("feat: two")
        self.tag("v0.2.0", second)
        self.push()

        # v0.1.0 is contained in main, but a newer release has superseded it.
        result = self.check("v0.1.0")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("v0.2.0 is a newer release than v0.1.0", result.stderr)

    def test_a_prerelease_and_its_final_version_may_share_a_commit(self) -> None:
        sha = self.commit("feat: one")
        self.tag("v0.1.0-rc.1", sha)
        self.tag("v0.1.0", sha)
        self.push()

        for tag in ("v0.1.0-rc.1", "v0.1.0"):
            with self.subTest(tag=tag):
                result = self.check(tag)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_tag_that_main_never_reached_is_refused(self) -> None:
        sha = self.commit("feat: one")
        self.tag("v0.1.0", sha)
        self.push()
        # A tag that exists locally but is not on main is not a release of main.
        other = self.commit("feat: two")
        self.tag("v0.2.0", other)
        git("push", "-q", "origin", "v0.2.0", cwd=self.repo, env=self.env)

        result = self.check("v0.2.0")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("is not contained in origin/main", result.stderr)


if __name__ == "__main__":
    unittest.main()
