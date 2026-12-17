"""The release policy — what semantic-release does with the commit history.

The version of a release is decided in exactly one place: semantic-release
reads the commits since the last tag and applies the rules in `.releaserc.json`.
This test drives that decision with the real semantic-release, against fixture
repositories, so the rules are proved by running them and not by reading them.

The fixtures are throwaway git repositories with a local bare "origin", so the
whole thing runs offline and cannot touch the real repository. The
`@semantic-release/github` plugin is dropped from the fixture configuration:
it publishes to GitHub, and this test is about the version and the notes.

The toolchain comes from `package-lock.json` (`npm ci`). When it is not
installed the test skips and says so — a skip is never reported as a pass.
"""

from __future__ import annotations

import json
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
CONFIG = ROOT / ".releaserc.json"
SEMANTIC_RELEASE = ROOT / "node_modules" / ".bin" / "semantic-release"

# The variables that name the run the test happens to sit in. `env-ci` reads
# them to decide which branch semantic-release is running on, and on a pull
# request it hands over `refs/pull/<n>/merge` — the branch of the workflow,
# not of the fixture. semantic-release then refuses to publish, because the
# fixture's `main` is not that branch, and every rule in this file goes
# unproved. The fixture decides: its own history names the branch, so the
# ambient identity is removed before the tool runs.
CI_IDENTITY = (
    "GITHUB_ACTIONS",
    "GITHUB_EVENT_NAME",
    "GITHUB_EVENT_PATH",
    "GITHUB_REF",
    "GITHUB_HEAD_REF",
    "GITHUB_BASE_REF",
    "GITHUB_SHA",
    "GITHUB_REPOSITORY",
    "GITHUB_SERVER_URL",
    "GITHUB_RUN_ID",
    "GITHUB_WORKSPACE",
    "GITHUB_OUTPUT",
    "GITHUB_ENV",
    "GITHUB_PATH",
    "GITHUB_STEP_SUMMARY",
    "GITHUB_TOKEN",
    "GH_TOKEN",
)


def _config() -> dict:
    return json.loads(CONFIG.read_text())


def _plugin(name: str) -> dict:
    """The options of one plugin of the real configuration."""
    for plugin in _config()["plugins"]:
        if isinstance(plugin, list) and plugin[0] == name:
            return plugin[1]
    raise AssertionError(f"{name} is not in the release configuration")


def _git(repo: pathlib.Path, *args: str) -> None:
    subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True)


class ReleasePolicyTest(unittest.TestCase):
    """The rules, proved by running semantic-release."""

    maxDiff = None

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="release-policy-")
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)

    # -- the fixture -------------------------------------------------------

    def _fixture(self, commits: list[str], tags: list[str] | None = None) -> pathlib.Path:
        """A repository with `commits` after the given tags, on `main`."""
        tags = ["v0.1.0"] if tags is None else tags
        origin = self.tmp / "origin.git"
        repo = self.tmp / "repo"
        subprocess.run(["git", "init", "-q", "--bare", str(origin)], check=True)
        # The bare origin's HEAD names the branch the fixture publishes. A
        # fresh bare repository points HEAD at `master` — unless the machine
        # happens to configure `init.defaultBranch` — and the branch the
        # fixture pushes is `main`. semantic-release fetches the remote HEAD,
        # so an origin whose HEAD names a branch that does not exist fails
        # with "couldn't find remote ref HEAD". The fixture decides, not the
        # machine it happens to run on: HEAD names `main`.
        subprocess.run(
            ["git", "-C", str(origin), "symbolic-ref", "HEAD", "refs/heads/main"],
            check=True,
        )
        repo.mkdir()
        _git(repo, "init", "-q", "-b", "main")
        _git(repo, "config", "user.email", "release-policy@example.invalid")
        _git(repo, "config", "user.name", "Release policy")
        _git(repo, "remote", "add", "origin", f"file://{origin}")

        # The toolchain is the repository's own, so the fixture runs the
        # versions package-lock.json names — not whatever npm would fetch.
        (repo / "node_modules").symlink_to(ROOT / "node_modules")

        config = _config()
        config["plugins"] = [
            plugin
            for plugin in config["plugins"]
            if not (isinstance(plugin, list) and plugin[0] == "@semantic-release/github")
        ]
        (repo / ".releaserc.json").write_text(json.dumps(config, indent=2))
        (repo / "package.json").write_text(
            json.dumps(
                {
                    "name": "release-policy-fixture",
                    "private": True,
                    "type": "module",
                    "version": "0.0.0",
                    # A file:// URL is a URL the notes generator can build a
                    # compare link from, and a path git can fetch from.
                    "repository": {"type": "git", "url": f"file://{origin}"},
                }
            )
        )

        (repo / "file.txt").write_text("one\n")
        _git(repo, "add", "-A")
        _git(repo, "commit", "-q", "-m", "chore: the first commit")
        for tag in tags:
            _git(repo, "tag", tag)
        _git(repo, "push", "-q", "origin", "main", *( ["--tags"] if tags else []))

        for index, message in enumerate(commits):
            (repo / "file.txt").write_text(f"{index}\n")
            _git(repo, "commit", "-q", "-am", message)
            _git(repo, "push", "-q", "origin", "main")
        return repo

    def _release(self, repo: pathlib.Path) -> tuple[int, str]:
        """Run semantic-release in dry-run mode; return (exit code, log)."""
        environment = {
            key: value for key, value in os.environ.items() if key not in CI_IDENTITY
        }
        completed = subprocess.run(
            [str(SEMANTIC_RELEASE), "--dry-run", "--no-ci"],
            cwd=repo,
            env=environment,
            capture_output=True,
            text=True,
        )
        return completed.returncode, completed.stdout + completed.stderr

    def _version(self, log: str) -> str | None:
        """The version semantic-release decided on, or None when it decided on none.

        Two wordings carry it: "The next release version is 1.2.3" when there
        is a previous release, and "There is no previous release, the next
        release version is 1.0.0" for the bootstrap.
        """
        match = re.search(r"next release version is ([0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.]+)?)", log)
        return match.group(1) if match else None

    # -- the rules ---------------------------------------------------------

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_fix_commit_is_a_patch_release(self) -> None:
        repo = self._fixture(["fix(notes): repair the thing that was broken"])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "0.1.1")

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_feat_commit_is_a_minor_release(self) -> None:
        repo = self._fixture(["feat(notes): add the thing"])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertIn("### Features", log)
        self.assertIn("add the thing", log)
        self.assertEqual(self._version(log), "0.2.0")

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_perf_commit_is_a_patch_release(self) -> None:
        repo = self._fixture(["perf(notes): make the thing faster"])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "0.1.1")

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_breaking_change_is_a_major_release(self) -> None:
        repo = self._fixture(["feat(notes)!: drop the old shape\n\nBREAKING CHANGE: the old shape is gone"])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "1.0.0")
        self.assertIn("### BREAKING CHANGES", log)

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_commits_that_are_not_releases_produce_no_release(self) -> None:
        repo = self._fixture([
            "docs: describe the thing",
            "chore: tidy the tree",
            "refactor(core): move the helper to where it belongs",
            "test(core): cover the thing that was broken",
        ])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertIsNone(self._version(log))
        self.assertIn("no relevant changes", log)

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_the_first_release_of_a_history_is_a_whole_version(self) -> None:
        # No tag at all: the bootstrap. The version is 1.0.0, not 0.0.1 — a
        # repository that has never released does not start at zero.
        repo = self._fixture(["feat(notes): the first thing"], tags=[])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "1.0.0")

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_prerelease_tag_is_not_a_previous_release(self) -> None:
        # This repository publishes release candidates as `v0.2.3-rc.7` and
        # friends. A candidate is not a stable release, so it does not become
        # the version the next release is counted from: the count continues
        # from the last STABLE tag (0.2.2), and the release after the candidate
        # series is the stable 0.2.3 — not 0.2.4 and not another candidate.
        repo = self._fixture(["fix(notes): repair the thing"], tags=["v0.2.2", "v0.2.3-rc.7"])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "0.2.3")
        self.assertNotIn("rc", self._version(log))

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_retry_of_the_same_commit_does_not_allocate_another_version(self) -> None:
        repo = self._fixture(["feat(notes): add the thing"])
        first_code, first_log = self._release(repo)
        self.assertEqual(first_code, 0, first_log)
        self.assertEqual(self._version(first_log), "0.2.0")

        # The tag the first run would have pushed is now there. The retry sees
        # it and has nothing left to release: one commit, one version.
        _git(repo, "tag", "v0.2.0")
        _git(repo, "push", "-q", "origin", "main", "--tags")
        second_code, second_log = self._release(repo)
        self.assertEqual(second_code, 0, second_log)
        self.assertIsNone(self._version(second_log))

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_branch_that_is_not_main_cannot_release(self) -> None:
        repo = self._fixture(["feat(notes): add the thing"])
        _git(repo, "checkout", "-q", "-b", "beta")
        _git(repo, "push", "-q", "origin", "beta")
        code, log = self._release(repo)
        # Not an error: semantic-release recognises the branch, sees it is not
        # one it publishes from, and publishes nothing.
        self.assertEqual(code, 0, log)
        self.assertIsNone(self._version(log))
        self.assertIn("only publish from main", log)


class ReleaseConfigurationTest(unittest.TestCase):
    """The configuration itself — what the rules above are read from."""

    def test_only_main_releases(self) -> None:
        self.assertEqual(_config()["branches"], ["main"])

    def test_the_tag_carries_the_v_prefix(self) -> None:
        self.assertEqual(_config()["tagFormat"], "v${version}")

    def test_the_release_is_a_draft(self) -> None:
        self.assertIs(_plugin("@semantic-release/github").get("draftRelease"), True)

    def test_the_release_does_not_comment_on_pull_requests(self) -> None:
        options = _plugin("@semantic-release/github")
        self.assertIs(options.get("successComment"), False)
        self.assertIs(options.get("failComment"), False)

    def test_the_notes_are_the_github_release_notes(self) -> None:
        # No changelog file and no commit that writes one: the GitHub Release
        # is the changelog.
        plugins = [p[0] if isinstance(p, list) else p for p in _config()["plugins"]]
        self.assertNotIn("@semantic-release/changelog", plugins)
        self.assertNotIn("@semantic-release/git", plugins)
        self.assertIn("@semantic-release/release-notes-generator", plugins)

    def test_the_release_rules_are_the_documented_ones(self) -> None:
        rules = _plugin("@semantic-release/commit-analyzer")["releaseRules"]
        by_type = {rule.get("type"): rule.get("release") for rule in rules if "type" in rule}
        self.assertEqual(by_type.get("feat"), "minor")
        self.assertEqual(by_type.get("fix"), "patch")
        self.assertEqual(by_type.get("perf"), "patch")
        self.assertIn({"breaking": True, "release": "major"}, rules)

    def test_no_release_label_policy_survived(self) -> None:
        # The release labels of the old proposal are not a second authority:
        # nothing in the configuration or in the workflows reads them.
        for name in (".github/workflows/release.yml", ".github/workflows/semantic-release.yml"):
            text = (ROOT / name).read_text()
            self.assertNotIn("release:major", text)
            self.assertNotIn("release:minor", text)
            self.assertNotIn("release:patch", text)

    def test_the_release_rules_have_one_home(self) -> None:
        # The rules are in .releaserc.json and nowhere else. A workflow that
        # spelled out a rule of its own would be a second authority over the
        # version, and the two would drift.
        for name in (
            ".github/workflows/ci.yml",
            ".github/workflows/release.yml",
            ".github/workflows/semantic-release.yml",
        ):
            text = (ROOT / name).read_text(encoding="utf-8")
            self.assertNotIn("releaseRules", text)
        # The workflows read the facts of a release from the one script that
        # maps a tag to the strings the package formats want; they do not
        # parse a version themselves.
        self.assertIn(
            "scripts/release/release-versions.sh",
            (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8"),
        )

    def test_the_node_toolchain_is_pinned_where_every_other_tool_is(self) -> None:
        mise = (ROOT / "mise.toml").read_text()
        self.assertIn('node = "', mise)
        package = json.loads((ROOT / "package.json").read_text())
        self.assertTrue(package["engines"]["node"])
        self.assertTrue((ROOT / "package-lock.json").exists())
        for dependency in package["devDependencies"].values():
            # An exact version, not a range: the lockfile and the manifest
            # cannot disagree about what was installed.
            self.assertNotIn("^", dependency)
            self.assertNotIn("~", dependency)


if __name__ == "__main__":
    unittest.main()
