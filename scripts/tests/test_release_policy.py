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

import importlib.util
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
CONFIG = ROOT / ".releaserc.json"
SEMANTIC_RELEASE = ROOT / "node_modules" / ".bin" / "semantic-release"
# The plugin that cuts a release body that GitHub would refuse. It is a
# local plugin, so the path in the configuration is a path in the repository
# — and a fixture that runs semantic-release needs the file to be there.
NOTES_LIMIT_PLUGIN = "./scripts/release/semantic-release-notes-limit.cjs"
NOTES_LIMIT_FILE = ROOT / "scripts" / "release" / "semantic-release-notes-limit.cjs"
# The plugin writes the notes of the standard generator, so the toolchain
# (npm ci) is what makes the plugin runnable at all. Without it the tests
# that call the plugin skip and say so.
NOTES_GENERATOR = (
    ROOT / "node_modules" / "@semantic-release" / "release-notes-generator"
)

# The promotion merge commit is written down in one place — the script the
# operator runs — and the release policy reads it from there. A second copy of
# the subject in this file would be a second contract, and the two could
# disagree about what a promotion looks like to the analyzer.
_promote_spec = importlib.util.spec_from_file_location(
    "release_promote", ROOT / "scripts" / "release" / "promote.py"
)
_promote = importlib.util.module_from_spec(_promote_spec)
sys.modules[_promote_spec.name] = _promote
_promote_spec.loader.exec_module(_promote)
MERGE_SUBJECT = _promote.MERGE_SUBJECT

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


# The tags this repository has published. They were created by hand, one per
# release attempt, and they are history: they are not deleted, not moved and
# not rewritten. The list is here so that a test can tell "the tag is gone"
# from "the tag was never there" — and so that the first automatic release is
# counted from the real history instead of from a fixture that merely looks
# like one.
HISTORICAL_TAGS = (
    "v0.1.0",
    "v0.2.0",
    "v0.2.1",
    "v0.2.1-rc.1",
    "v0.2.2",
    "v0.2.3-rc.1",
    "v0.2.3-rc.2",
    "v0.2.3-rc.3",
    "v0.2.3-rc.4",
    "v0.2.3-rc.5",
    "v0.2.3-rc.6",
    "v0.2.3-rc.7",
)


def _semver_compare(left: str, right: str) -> int:
    """Compare two SemVer versions the way SemVer 2.0.0 says.

    A test helper, not a second SemVer parser in the pipeline: the pipeline
    keeps its version rules in semantic-release and in
    `scripts/release/release-versions.sh`, and this only has to say which of
    two versions is the greater one.
    """

    def parse(version: str) -> tuple[tuple[int, ...], list[str]]:
        core, _, prerelease = version.partition("-")
        numbers = tuple(int(part) for part in core.split("."))
        identifiers = prerelease.split(".") if prerelease else []
        return numbers, identifiers

    left_numbers, left_ids = parse(left)
    right_numbers, right_ids = parse(right)
    if left_numbers != right_numbers:
        return -1 if left_numbers < right_numbers else 1
    if not left_ids and not right_ids:
        return 0
    if not left_ids:
        return 1  # a release is greater than any prerelease of the same core
    if not right_ids:
        return -1
    for left_id, right_id in zip(left_ids, right_ids):
        if left_id == right_id:
            continue
        left_numeric, right_numeric = left_id.isdigit(), right_id.isdigit()
        if left_numeric and right_numeric:
            return -1 if int(left_id) < int(right_id) else 1
        if left_numeric != right_numeric:
            return -1 if left_numeric else 1
        return -1 if left_id < right_id else 1
    if len(left_ids) == len(right_ids):
        return 0
    return -1 if len(left_ids) < len(right_ids) else 1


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


def _git_output(repo: pathlib.Path, *args: str) -> str:
    """What git says, in text."""
    completed = subprocess.run(
        ["git", *args], cwd=repo, check=True, capture_output=True, text=True
    )
    return completed.stdout


def _git_succeeds(repo: pathlib.Path, *args: str) -> bool:
    """Did git answer without an error?"""
    completed = subprocess.run(
        ["git", *args], cwd=repo, capture_output=True, text=True
    )
    return completed.returncode == 0


def _version_key(version: str) -> tuple:
    """A sort key for a version: the core first, a stable above a candidate."""
    core, _, prerelease = version.partition("-")
    numbers = tuple(int(part) for part in core.split("."))
    return (numbers, prerelease == "", prerelease)


def _run_release(repo: pathlib.Path) -> tuple[int, str]:
    """Run semantic-release in dry-run mode; return (exit code, log).

    The ambient identity of the machine is removed before the tool runs: the
    variables that name the run the test happens to sit in would otherwise
    decide the branch the tool publishes from.
    """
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


def _version_of(log: str) -> str | None:
    """The version semantic-release decided on, or None when it decided on none.

    Two wordings carry it: "The next release version is 1.2.3" when there
    is a previous release, and "There is no previous release, the next
    release version is 1.0.0" for the bootstrap.
    """
    match = re.search(
        r"next release version is ([0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.]+)?)", log
    )
    return match.group(1) if match else None


def _link_release_scripts(repo: pathlib.Path) -> None:
    """Put the local release plugin where the configuration expects it.

    The configuration names the plugin by a path in the repository, and a
    fixture is a repository of its own. The plugin of THIS repository is put
    there — the same file the pipeline runs, not a fixture of its own. A
    fixture that clones this repository at main's tip has no plugin yet (the
    clone is of a commit that predates it), so the file is copied in.
    """
    target = repo / "scripts" / "release"
    target.mkdir(parents=True, exist_ok=True)
    source = ROOT / "scripts" / "release" / NOTES_LIMIT_FILE.name
    destination = target / source.name
    if not destination.exists():
        shutil.copy2(source, destination)


def _notes_script(wrong_shape: bool = False) -> str:
    """A node script that runs the plugin over a history of commits.

    The plugin is called the way semantic-release calls a step of a plugin:
    `generateNotes(pluginConfig, context)`. The context is the second
    argument, and a plugin that reads it from the first one reads the
    configuration instead — and writes nothing at all, silently.

    The history is built in the script, so that a release with thousands of
    commits does not have to travel through a command line. The script also
    writes the notes of the standard generator, so that a test can say what
    the plugin did to them: the body of a release that fits is the notes of
    the generator, and the body of a release that does not fit is those notes
    with a cut.

    With `wrong_shape` the plugin is called the way it is NOT called — the
    context in the first argument — and the script fails with the message of
    the plugin.
    """
    call = (
        "plugin.generateNotes(context)"
        if wrong_shape
        else "plugin.generateNotes({}, context)"
    )
    return (
        "const {createRequire} = require('node:module');"
        "const {pathToFileURL} = require('node:url');"
        "const pluginPath = process.argv[1];"
        "const count = Number(process.argv[2]);"
        "const scopedRequire = createRequire(pluginPath);"
        "const plugin = scopedRequire(pluginPath);"
        "const warnings = [];"
        "const commits = [];"
        "for (let index = 0; index < count; index += 1) {"
        "  commits.push({hash: String(index).padStart(40, '0'),"
        "    message: 'feat(scope): the change number ' + index + ' does a thing',"
        "    author: {name: 'Max', email: 'max@example.invalid'},"
        "    committer: {name: 'Max', email: 'max@example.invalid',"
        "      date: '2026-01-01T00:00:00.000Z'}});"
        "}"
        "const context = {commits,"
        "  lastRelease: {gitTag: 'v0.2.2', gitHead: 'a'.repeat(40), version: '0.2.2'},"
        "  nextRelease: {gitTag: 'v0.3.0', gitHead: 'b'.repeat(40), version: '0.3.0'},"
        "  options: {repositoryUrl: 'https://github.com/gazon1/sing'},"
        "  cwd: process.cwd(),"
        "  logger: {log() {}, warn(message) { warnings.push(message); },"
        "    error() {}, success() {}}};"
        "(async () => {"
        f"  const body = await {call};"
        "  const generator = await import(pathToFileURL("
        "    scopedRequire.resolve('@semantic-release/release-notes-generator')"
        "  ).href);"
        "  const notes = await generator.generateNotes({}, context);"
        "  process.stdout.write(JSON.stringify({"
        "    length: body.length,"
        "    head: body.slice(0, 8),"
        "    tail: body.slice(-400),"
        "    body: body,"
        "    notes: notes,"
        "    warnings: warnings"
        "  }));"
        "})().catch((error) => {"
        "  process.stderr.write(String((error && error.message) || error));"
        "  process.exit(1);"
        "});"
    )


class ReleasePolicyTest(unittest.TestCase):
    """The rules, proved by running semantic-release."""

    maxDiff = None

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="release-policy-")
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)

    # -- the fixture -------------------------------------------------------

    def _fixture(self, commits: list[str], tags: list[str] | None = None) -> pathlib.Path:
        """A repository with `commits` after the given tags, on `main`.

        The default tag is a convenience of the fixture: it gives the tool a
        previous release to count from, so that a rule about the NEXT version
        can be observed. It is not a statement about this repository's history
        — the real tags, and what they mean for the first automatic release,
        are read from the real history in `HistoricalBaselineTest`.
        """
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
        _link_release_scripts(repo)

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
            # The placeholder {sha} is the commit the message talks about: a
            # revert names the commit it undoes, and the fixture cannot know
            # that sha before the message is written. The placeholder is the
            # HEAD of the fixture at that moment — the already released
            # commit when the revert comes after the tag, and the unreleased
            # one when it comes before.
            head = _git_output(repo, "rev-parse", "HEAD").strip()
            _git(repo, "commit", "-q", "-am", message.replace("{sha}", head))
            _git(repo, "push", "-q", "origin", "main")
        return repo

    def _release(self, repo: pathlib.Path) -> tuple[int, str]:
        """Run semantic-release in dry-run mode; return (exit code, log)."""
        return _run_release(repo)

    def _version(self, log: str) -> str | None:
        """The version semantic-release decided on, or None when it decided on none.

        Two wordings carry it: "The next release version is 1.2.3" when there
        is a previous release, and "There is no previous release, the next
        release version is 1.0.0" for the bootstrap.
        """
        return _version_of(log)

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
    def test_a_revert_commit_produces_no_release(self) -> None:
        # A revert undoes a change that is already released: it is not a new
        # feature, a new fix and a new performance change. The policy says
        # that everything outside feat/fix/perf/breaking releases nothing, and
        # a revert is everything else.
        #
        # The analyzer is the reason this test exists: the custom rules of
        # .releaserc.json are consulted FIRST, and the built-in rules of
        # @semantic-release/commit-analyzer are consulted when no custom rule
        # matched. The built-in rules know a revert as a patch release, so a
        # revert that no custom rule covers used to be released as one.
        repo = self._fixture([
            "revert: undo the thing that was released\n\nThis reverts commit {sha}."
        ])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertIsNone(self._version(log), log)

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_git_revert_commit_produces_no_release(self) -> None:
        # The shape git itself writes: a quoted subject of the reverted
        # commit and the sha it undoes. It has no type of its own, so a rule
        # about the type "revert" does not cover it.
        repo = self._fixture([
            'Revert "feat(notes): add the thing"\n\nThis reverts commit {sha}.'
        ])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertIsNone(self._version(log), log)

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_breaking_revert_is_still_a_major_release(self) -> None:
        # The rule that excludes a revert must not swallow a breaking
        # change: a revert that removes a public contract is a major release,
        # and the exclusion of a plain revert says nothing about it.
        repo = self._fixture([
            'Revert "feat(notes): add the thing"\n\n'
            "This reverts commit {sha}.\n\n"
            "BREAKING CHANGE: the reverted feature was public"
        ])
        code, log = self._release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(self._version(log), "1.0.0")
        self.assertIn("### BREAKING CHANGES", log)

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


class PromotionPolicyTest(unittest.TestCase):
    """The promotion merge commit, read by the real analyzer.

    The promotion of @BT@dev@BT@ into @BT@main@BT@ is a merge commit, and the
    subject of that commit is an input of the release policy — the policy reads
    every commit that is new since the last tag, and the promotion commit is
    one of them. So the subject is proved here, against the pinned
    semantic-release, instead of being assumed:

    1. a promotion on its own releases nothing;
    2. a promotion that carries a feature is a minor release, and the release
       notes mention the feature once and the promotion not at all;
    3. the second promotion releases only what was added to @BT@dev@BT@ after the
       first one — the work of the first promotion is not mentioned again.
    """

    maxDiff = None

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="release-promotion-policy-")
        self.addCleanup(self._tmp.cleanup)
        self.tmp = pathlib.Path(self._tmp.name)

    # -- the fixture -------------------------------------------------------

    def _fixture(self) -> pathlib.Path:
        """A repository with @BT@dev@BT@ and @BT@main@BT@, and a remote that knows both.

        The remote is a local bare repository, so the whole fixture runs
        offline and cannot touch the real repository. The toolchain is the
        repository's own, so the fixture runs the versions
        @BT@package-lock.json@BT@ names.
        """
        origin = self.tmp / "origin.git"
        repo = self.tmp / "repo"
        subprocess.run(["git", "init", "-q", "--bare", str(origin)], check=True)
        subprocess.run(
            ["git", "-C", str(origin), "symbolic-ref", "HEAD", "refs/heads/main"],
            check=True,
        )
        repo.mkdir()
        _git(repo, "init", "-q", "-b", "main")
        _git(repo, "config", "user.email", "promotion-policy@example.invalid")
        _git(repo, "config", "user.name", "Promotion policy")
        _git(repo, "remote", "add", "origin", f"file://{origin}")
        (repo / "node_modules").symlink_to(ROOT / "node_modules")
        _link_release_scripts(repo)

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
                    "name": "release-promotion-fixture",
                    "private": True,
                    "type": "module",
                    "version": "0.0.0",
                    "repository": {"type": "git", "url": f"file://{origin}"},
                }
            )
        )

        (repo / "file.txt").write_text("one\n")
        _git(repo, "add", "-A")
        _git(repo, "commit", "-q", "-m", "chore: the first commit")
        _git(repo, "tag", "v0.1.0")
        _git(repo, "push", "-q", "origin", "main", "--tags")
        _git(repo, "checkout", "-q", "-b", "dev")
        return repo

    def _commit_on_dev(self, repo: pathlib.Path, message: str) -> None:
        """One commit on @BT@dev@BT@."""
        (repo / "file.txt").write_text(f"{message}\n")
        _git(repo, "commit", "-q", "-am", message)

    def _promote(self, repo: pathlib.Path) -> None:
        """Merge @BT@dev@BT@ into @BT@main@BT@ the way the recipe does."""
        _git(repo, "checkout", "-q", "main")
        _git(repo, "merge", "--no-ff", "-m", MERGE_SUBJECT, "dev")
        _git(repo, "push", "-q", "origin", "main")

    # -- the rules ---------------------------------------------------------

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_promotion_on_its_own_releases_nothing(self) -> None:
        repo = self._fixture()
        self._commit_on_dev(repo, "chore(release): tidy the release tooling")
        self._promote(repo)
        code, log = _run_release(repo)
        self.assertEqual(code, 0, log)
        self.assertIsNone(_version_of(log), log)
        self.assertIn("no relevant changes", log)

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_a_promotion_carries_the_feature_it_promotes(self) -> None:
        repo = self._fixture()
        self._commit_on_dev(repo, "feat(notes): add the thing")
        self._promote(repo)
        code, log = _run_release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(_version_of(log), "0.2.0", log)
        self.assertIn("### Features", log)
        self.assertIn("add the thing", log)
        # The promotion is not a feature of the release: it is a chore, and the
        # notes do not mention it.
        self.assertNotIn(MERGE_SUBJECT, log.split("Release note for version")[-1])

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    def test_the_second_promotion_releases_only_the_new_work(self) -> None:
        repo = self._fixture()
        self._commit_on_dev(repo, "feat(notes): add the thing")
        self._promote(repo)
        code, log = _run_release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(_version_of(log), "0.2.0", log)

        # The release happened: the tag is there, and the next release counts
        # from it.
        _git(repo, "tag", "v0.2.0")
        _git(repo, "push", "-q", "origin", "main", "--tags")

        self._commit_on_dev(repo, "fix(notes): repair the thing")
        self._promote(repo)
        code, log = _run_release(repo)
        self.assertEqual(code, 0, log)
        self.assertEqual(_version_of(log), "0.2.1", log)
        notes = log.split("Release note for version")[-1]
        self.assertIn("repair the thing", notes)
        # The work of the first promotion is not presented again: it is
        # already in the release that carried it.
        self.assertNotIn("add the thing", notes)


class HistoricalBaselineTest(unittest.TestCase):
    """The real tag history — the baseline the first automatic release counts from.

    The `v*` tags of this repository were created by hand, one per release
    attempt. The first automatic release was counted from them, so their
    facts are facts the release depends on: they exist, they are inside
    `main`'s history, and the version semantic-release counted on from them is
    above every version that was published before.

    This test reads the repository's own git history. It does not read
    `config/docs/releases-snapshot.json`: that file is a note about the
    releases that carry assets, not the history of the tags, and a note cannot
    stand in for the tags the release will be counted from. The snapshot lists
    three of them; the history carries twelve.

    When the checkout does not carry the history — no `main`, or a history that
    is truncated — the class skips and says why. A skip is never reported as a
    pass.
    """

    maxDiff = None

    @classmethod
    def setUpClass(cls) -> None:
        cls._tmp = tempfile.TemporaryDirectory(prefix="release-baseline-")
        cls.addClassCleanup(cls._tmp.cleanup)
        cls.main_ref = None
        for candidate in ("refs/remotes/origin/main", "refs/heads/main"):
            if _git_succeeds(ROOT, "rev-parse", "--verify", "--quiet", candidate):
                cls.main_ref = candidate
                break
        if cls.main_ref is None:
            raise unittest.SkipTest("this checkout carries no reference to main")
        cls.main_sha = _git_output(ROOT, "rev-parse", cls.main_ref).strip()
        if not cls._history_of_main_is_complete():
            raise unittest.SkipTest("the history of main is truncated in this checkout")
        cls.merged_tags = _git_output(
            ROOT, "tag", "--merged", cls.main_ref, "--list", "v[0-9]*"
        ).split()
        cls._analysis_cache: tuple[int, str] | None = None

    # -- the helpers -------------------------------------------------------

    @classmethod
    def _history_of_main_is_complete(cls) -> bool:
        """Is main's history whole, or does it stop at a shallow boundary?

        A checkout that was cloned with a depth cuts the history at a commit,
        and the file that names the cut is `shallow` in the git directory. The
        history of `main` is whole when none of those cut points is on main's
        way — the cut may sit on some other branch.
        """
        common = pathlib.Path(
            _git_output(ROOT, "rev-parse", "--path-format=absolute", "--git-common-dir").strip()
        )
        boundary = common / "shallow"
        if not boundary.exists():
            return True
        for line in boundary.read_text().split():
            if cls._is_ancestor(line, cls.main_sha):
                return False
        return True

    @staticmethod
    def _is_ancestor(commit: str, descendant: str) -> bool:
        completed = subprocess.run(
            ["git", "merge-base", "--is-ancestor", commit, descendant],
            cwd=ROOT,
            capture_output=True,
        )
        return completed.returncode == 0

    @classmethod
    def _analysis(cls) -> tuple[int, str]:
        """Run the real semantic-release over the real history of main.

        The run is a dry run against a throwaway clone of this repository: the
        clone is checked out at main's tip, the release configuration is the
        repository's own (without the GitHub plugin, which publishes), and the
        tool is the one package-lock.json installs. The answer is therefore the
        answer the pipeline would get.
        """
        if cls._analysis_cache is None:
            cls._analysis_cache = cls._run_analysis()
        return cls._analysis_cache

    @classmethod
    def _run_analysis(cls) -> tuple[int, str]:
        source = pathlib.Path(
            _git_output(ROOT, "rev-parse", "--path-format=absolute", "--git-common-dir").strip()
        )
        clone = pathlib.Path(cls._tmp.name) / "clone"
        remote = pathlib.Path(cls._tmp.name) / "origin.git"
        subprocess.run(
            ["git", "clone", "--quiet", "--shared", "--no-checkout", str(source), str(clone)],
            check=True,
            capture_output=True,
        )
        # The branch the release publishes from is `main`, and the history under
        # analysis is main's history — not the branch this test happens to run
        # on.
        subprocess.run(
            ["git", "-C", str(clone), "checkout", "--quiet", "-B", "main", cls.main_sha],
            check=True,
            capture_output=True,
        )
        # The remote the tool talks to is a repository of its own.
        #
        # The clone's own `origin` is the checkout this test runs in, and its
        # branches are the checkout's branches: a pull request checkout has
        # no local branches at all, only the remote-tracking refs of the
        # branches it fetched. A local `checkout -B main` does not make the
        # remote advertise `refs/heads/main` — the branch of the clone and the
        # branch of the remote are different refs — so the tool would count
        # its history from a branch the remote does not have, and the answer
        # would depend on the machine the test ran on.
        #
        # The bare repository below is built for this test: `main` is pushed
        # into it at the commit under analysis, with the tags the history
        # carries, so the remote really has the branch, its HEAD names it, and
        # the ancestry behind it is the real one.
        subprocess.run(["git", "init", "-q", "--bare", str(remote)], check=True)
        subprocess.run(
            ["git", "-C", str(remote), "symbolic-ref", "HEAD", "refs/heads/main"],
            check=True,
        )
        subprocess.run(
            [
                "git",
                "-C",
                str(clone),
                "push",
                "--quiet",
                str(remote),
                f"{cls.main_sha}:refs/heads/main",
                "--tags",
            ],
            check=True,
            capture_output=True,
        )
        # A URL the notes generator can build a compare link from: a plain path
        # is not a URL, and the generator refuses it.
        subprocess.run(
            ["git", "-C", str(clone), "remote", "set-url", "origin", f"file://{remote}"],
            check=True,
            capture_output=True,
        )
        # The remote-tracking ref is what the tool compares the local branch
        # against, and the push above did not move it.
        subprocess.run(
            ["git", "-C", str(clone), "fetch", "--quiet", "origin"],
            check=True,
            capture_output=True,
        )
        cls._assert_the_remote_advertises_main(clone)
        (clone / "node_modules").symlink_to(ROOT / "node_modules")
        _link_release_scripts(clone)
        config = _config()
        config["plugins"] = [
            plugin
            for plugin in config["plugins"]
            if not (isinstance(plugin, list) and plugin[0] == "@semantic-release/github")
        ]
        (clone / ".releaserc.json").write_text(json.dumps(config, indent=2))
        (clone / "package.json").write_text(
            json.dumps(
                {
                    "name": "release-baseline-fixture",
                    "private": True,
                    "type": "module",
                    "version": "0.0.0",
                    "repository": {"type": "git", "url": f"file://{remote}"},
                },
                indent=2,
            )
        )
        environment = {
            key: value for key, value in os.environ.items() if key not in CI_IDENTITY
        }
        completed = subprocess.run(
            [str(SEMANTIC_RELEASE), "--dry-run", "--no-ci"],
            cwd=clone,
            env=environment,
            capture_output=True,
            text=True,
        )
        return completed.returncode, completed.stdout + completed.stderr

    @classmethod
    def _assert_the_remote_advertises_main(cls, clone: pathlib.Path) -> None:
        """The remote the tool reads must really have `main` at the commit under analysis.

        The check is on the remote's own advertisement, not on the clone's
        local branch: a local `main` and a remote `refs/heads/main` are two
        different refs, and only the second one is what the tool asks the
        remote for. The tags are checked for the same reason — the version
        the tool counts from is a tag of the remote, and a remote without the
        historical tags would count from nothing.
        """
        heads = _git_output(clone, "ls-remote", "--heads", "origin", "main").split()
        if heads != [cls.main_sha, "refs/heads/main"]:
            raise AssertionError(
                "the fixture's origin does not advertise main at the commit under "
                f"analysis: expected {cls.main_sha} refs/heads/main, got {heads}"
            )
        advertised = {
            line.split("\t")[1]
            for line in _git_output(clone, "ls-remote", "--tags", "origin").splitlines()
            if "\t" in line
        }
        missing = [
            tag for tag in HISTORICAL_TAGS if f"refs/tags/{tag}" not in advertised
        ]
        if missing:
            raise AssertionError(
                f"the fixture's origin does not carry the historical tags: {missing}"
            )

    @staticmethod
    def _base_version(log: str) -> str | None:
        """The version semantic-release counted the commits on from."""
        match = re.search(
            r"Found git tag (\S+) associated with version (\S+) on branch (\S+)", log
        )
        return match.group(2) if match else None

    @staticmethod
    def _next_version(log: str) -> str | None:
        match = re.search(
            r"next release version is ([0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.]+)?)", log
        )
        return match.group(1) if match else None

    # -- the history -------------------------------------------------------

    def test_every_historical_tag_is_still_there(self) -> None:
        # A tag that was deleted is a version the pipeline can no longer count
        # from, and a version nobody can ask about any more.
        missing = [
            tag
            for tag in HISTORICAL_TAGS
            if not _git_succeeds(ROOT, "rev-parse", "--verify", "--quiet", f"refs/tags/{tag}")
        ]
        self.assertEqual([], missing, f"the published tags are gone: {missing}")

    def test_every_historical_tag_points_into_main(self) -> None:
        # A tag that was moved out of main's history is a tag the release
        # would no longer count from, and a version that main does not carry.
        outside = [
            tag
            for tag in HISTORICAL_TAGS
            if not self._is_ancestor(f"{tag}^{{commit}}", self.main_sha)
        ]
        self.assertEqual(
            [], outside, f"the published tags no longer point into main: {outside}"
        )

    def test_the_snapshot_cannot_invent_history(self) -> None:
        # The snapshot is a note about the releases that carry assets. Every tag
        # it names has to be a tag of the repository — and the repository has
        # more tags than the snapshot knows, so the two cannot be swapped.
        snapshot = json.loads(
            (ROOT / "config/docs/releases-snapshot.json").read_text(encoding="utf-8")
        )
        named = [release["tag"] for release in snapshot["releases"]]
        for tag in named:
            self.assertTrue(
                _git_succeeds(ROOT, "rev-parse", "--verify", "--quiet", f"refs/tags/{tag}"),
                f"the snapshot names {tag}, which is not a tag of this repository",
            )
        self.assertLess(
            len(named),
            len(self.merged_tags),
            "the snapshot and the history are the same set of tags: the snapshot is "
            "not a substitute for the history, and the baseline has to come from git",
        )

    # -- the baseline ------------------------------------------------------

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_the_previous_release_is_the_highest_stable_tag(self) -> None:
        # The base semantic-release counts from is the tag it finds on the
        # branch — and the rule that decides it is: only a stable tag counts,
        # a release candidate does not.
        code, log = self._analysis()
        self.assertEqual(0, code, log)
        self.assertNotIn("There is no previous release", log)
        base = self._base_version(log)
        self.assertIsNotNone(base, log)
        self.assertNotIn("-", base, f"the previous release is a candidate: {base}")
        stable = [tag[1:] for tag in self.merged_tags if "-" not in tag]
        highest = max(stable, key=_version_key)
        self.assertEqual(
            highest, base, f"the previous release is {base}, the highest stable tag is {highest}"
        )

    @unittest.skipUnless(SEMANTIC_RELEASE.exists(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_the_first_automatic_version_is_above_every_published_version(self) -> None:
        # The version the release takes has to be above every version that was
        # published — otherwise the pipeline would publish a version that
        # already exists.
        #
        # The release that was cut from this history is the version the
        # pipeline took, so the version under test is the next one when there
        # is one, and the release itself when the history since it carries no
        # release. Both are the same claim: the version of the automatic
        # release is above every version that was published by hand.
        code, log = self._analysis()
        self.assertEqual(0, code, log)
        version = self._next_version(log)
        if version is None:
            version = self._base_version(log)
            self.assertIsNotNone(version, log)
        for tag in self.merged_tags:
            published = tag[1:]
            if published == version:
                # The tag of the release under test: it is compared with
                # itself, and a version is not below itself.
                continue
            if "-" in published:
                # A candidate is not a stable release: the release that follows
                # the candidate series is the stable of the same core, and that
                # one is allowed to be the version that comes next.
                self.assertGreaterEqual(
                    _semver_compare(version, published),
                    0,
                    f"the next version {version} is below the published candidate {published}",
                )
            else:
                self.assertGreater(
                    _semver_compare(version, published),
                    0,
                    f"the next version {version} is not above the published {published}",
                )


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
        # The notes are written by the plugin that cuts them, and by it alone:
        # two `generateNotes` steps are joined together, so the standard
        # generator next to ours would write the notes twice.
        self.assertNotIn("@semantic-release/release-notes-generator", plugins)
        self.assertIn(NOTES_LIMIT_PLUGIN, plugins)
        # The notes are the ones the standard generator writes.
        self.assertIn(
            "@semantic-release/release-notes-generator",
            NOTES_LIMIT_FILE.read_text(),
        )

    def test_the_release_rules_are_the_documented_ones(self) -> None:
        rules = _plugin("@semantic-release/commit-analyzer")["releaseRules"]
        by_type = {rule.get("type"): rule.get("release") for rule in rules if "type" in rule}
        self.assertEqual(by_type.get("feat"), "minor")
        self.assertEqual(by_type.get("fix"), "patch")
        self.assertEqual(by_type.get("perf"), "patch")
        self.assertIn({"breaking": True, "release": "major"}, rules)

    def test_a_revert_is_excluded_from_the_release(self) -> None:
        # The exclusion is a rule of its own, and it is the LAST rule: it is
        # the "everything else releases nothing" of the policy, and a rule
        # that comes later than the others cannot lower what they decided.
        rules = _plugin("@semantic-release/commit-analyzer")["releaseRules"]
        exclusions = [rule for rule in rules if rule.get("release") is False]
        self.assertEqual(len(exclusions), 1, rules)
        # The exclusion is about a REVERT, not about a type: git writes a
        # revert without a type of its own ("Revert \"feat: ...\""), and a
        # rule about the type "revert" would not cover that shape.
        self.assertIs(exclusions[0].get("revert"), True)
        self.assertIs(rules[-1], exclusions[0], rules)

    def test_no_release_label_policy_survived(self) -> None:
        # The release labels of the old proposal are not a second authority:
        # nothing in the configuration or in the workflows reads them.
        for name in (".github/workflows/release.yml", ".github/workflows/semantic-release.yml"):
            text = (ROOT / name).read_text()
            self.assertNotIn("release:major", text)
            self.assertNotIn("release:minor", text)
            self.assertNotIn("release:patch", text)

    def test_nothing_else_calculates_the_next_version(self) -> None:
        # The version of a release is decided by semantic-release and written down
        # in `.releaserc.json`. A second place that maps a commit type to a version
        # bump is a second authority over the same decision: the two would drift,
        # and the drift would show up as a release whose name disagrees with its
        # notes.
        #
        # The shape looked for is a commit type and a version bump in the same
        # line — the shape a rule of its own takes wherever it is written. The
        # test files are excluded: they PROVE the rules and therefore quote them.
        type_word = re.compile(r"\b(feat|fix|perf|revert|chore|refactor|docs|style)\b")
        bump_word = re.compile(r"\b(minor|major|patch)\b")
        suspicious: list[str] = []
        for path in sorted((ROOT / "scripts").rglob("*")) + sorted((ROOT / ".github").rglob("*")):
            if not path.is_file():
                continue
            if "tests" in path.parts or path.suffix in {".pyc", ".png", ".jar"}:
                continue
            if path.suffix not in {".py", ".sh", ".yml", ".yaml", ".ps1", ".json"}:
                continue
            if path.name == ".releaserc.json":
                continue
            try:
                text = path.read_text(encoding="utf-8")
            except (UnicodeDecodeError, OSError):
                continue
            for number, line in enumerate(text.splitlines(), start=1):
                if type_word.search(line) and bump_word.search(line):
                    suspicious.append(f"{path.relative_to(ROOT)}:{number}: {line.strip()}")
        self.assertEqual(
            suspicious,
            [],
            "правило «тип коммита → размер версии» продублировано вне .releaserc.json:\n"
            + "\n".join(suspicious),
        )

    def test_the_release_rules_are_not_written_anywhere_but_the_configuration(self) -> None:
        # The plugin and its options are named in the configuration and in the
        # lockfile that installs it. A workflow that configured the analyzer a
        # second time would be a second policy, whether or not the options differ.
        for path in sorted((ROOT / "scripts").rglob("*")) + sorted((ROOT / ".github").rglob("*")):
            if not path.is_file() or "tests" in path.parts:
                continue
            if path.suffix not in {".py", ".sh", ".yml", ".yaml", ".ps1"}:
                continue
            text = path.read_text(encoding="utf-8")
            self.assertNotIn(
                "releaseRules",
                text,
                f"{path.relative_to(ROOT)} описывает правила релиза второй раз",
            )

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


class ReleaseNotesLimitTest(unittest.TestCase):
    """The body of a release has to fit into the body GitHub accepts.

    GitHub refuses a release body longer than 125000 characters, and the
    refusal is a failure of the publication: the draft is never created, and
    the release that waits for the draft waits for nothing. A release that
    carries thousands of commits writes such a body — the notes of the 2081
    commits since v0.2.2 are longer than the limit — so the body is cut, and
    the cut is stated in the body.
    """

    @unittest.skipUnless(NOTES_GENERATOR.is_dir(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_a_long_body_is_cut_at_a_line_and_says_so(self) -> None:
        script = _notes_script()
        completed = subprocess.run(
            [shutil.which("node"), "-e", script, str(NOTES_LIMIT_FILE), "1500"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        result = json.loads(completed.stdout)
        self.assertLessEqual(result["length"], 125000)
        self.assertTrue(result["body"].startswith("# [0.3.0]"), result["head"])
        self.assertIn("compare link", result["tail"])
        # The notes of the generator are longer than the body GitHub accepts:
        # the body that is written is the cut of those notes, and the cut is
        # said out loud.
        self.assertGreater(len(result["notes"]), 125000)
        self.assertNotEqual(result["body"], result["notes"])
        self.assertTrue(result["warnings"], result["warnings"])
        # The cut is at a line boundary: the body never ends in half a line.
        cut = result["body"].split("\n\n_The list of the commits")[0]
        self.assertTrue(cut.rstrip().endswith(")"), repr(cut[-40:]))
        # The marker is a paragraph of its own.
        self.assertIn("\n\n_The list of the commits", result["body"])

    @unittest.skipUnless(NOTES_GENERATOR.is_dir(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_a_short_body_is_left_alone(self) -> None:
        script = _notes_script()
        completed = subprocess.run(
            [shutil.which("node"), "-e", script, str(NOTES_LIMIT_FILE), "3"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        result = json.loads(completed.stdout)
        # The body of a release that fits is the notes of the generator, whole:
        # the plugin cuts nothing and says nothing.
        self.assertEqual(result["body"], result["notes"])
        self.assertNotIn("compare link above", result["body"])
        self.assertEqual(result["warnings"], [])

    @unittest.skipUnless(NOTES_GENERATOR.is_dir(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_the_notes_are_the_notes_of_the_commits(self) -> None:
        """The body of a release is the notes of the commits of the release.

        The cut is a cut and nothing else: the commits are still analysed, and
        the body still tells what the release carries.
        """
        script = _notes_script()
        completed = subprocess.run(
            [shutil.which("node"), "-e", script, str(NOTES_LIMIT_FILE), "3"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        body = json.loads(completed.stdout)["body"]
        self.assertIn("the change number 0 does a thing", body)
        self.assertIn("the change number 2 does a thing", body)
        # The compare link is the way to the whole list of the commits.
        self.assertIn("compare/v0.2.2...v0.3.0", body)

    @unittest.skipUnless(NOTES_GENERATOR.is_dir(), "the release toolchain is not installed (npm ci)")
    @unittest.skipUnless(shutil.which("node"), "node is not on the PATH")
    def test_the_plugin_reads_the_context_from_the_second_argument_the_way_semantic_release_calls_it(self) -> None:
        """semantic-release calls a step of a plugin as `step(pluginConfig, context)`.

        The context is the second argument. A plugin that reads it from the
        first one reads the configuration instead, finds no release there, and
        writes nothing at all — silently, and without a word of warning: a
        plugin that writes nothing is a plugin that is not there. The body
        then reaches GitHub whole, and GitHub refuses it.

        The plugin that writes the body of a release is not allowed to be
        silent about it: it says what is wrong and stops the release.
        """
        completed = subprocess.run(
            [
                shutil.which("node"),
                "-e",
                _notes_script(wrong_shape=True),
                str(NOTES_LIMIT_FILE),
                "3",
            ],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(completed.returncode, 0, completed.stdout)
        self.assertIn("step(pluginConfig, context)", completed.stderr)

    def test_the_plugin_is_part_of_the_release_configuration(self) -> None:
        plugins = [p[0] if isinstance(p, list) else p for p in _config()["plugins"]]
        self.assertIn(NOTES_LIMIT_PLUGIN, plugins)

    def test_the_configuration_names_a_plugin_that_exists(self) -> None:
        # A path in the configuration is a promise that the file is there: the
        # tool loads every plugin before it does anything, and a missing file
        # is a failure of the release before the release is even calculated.
        for plugin in _config()["plugins"]:
            name = plugin[0] if isinstance(plugin, list) else plugin
            if name.startswith("./"):
                self.assertTrue((ROOT / name).is_file(), name)


if __name__ == "__main__":
    unittest.main()
