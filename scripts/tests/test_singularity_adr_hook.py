"""Tests for `.githooks/singularity-adr` — the ADR-CLI of this checkout, built when it must be.

The hook decides one thing: whether the distribution in front of it is still
the one this checkout would build. That decision is a pure function of three
sets of timestamps, so it is tested on its own — no Gradle, no binary, no
network. The end-to-end tests then run the hook file in a throwaway
repository whose `gradlew` is a stub that records the call and writes the
distribution, so the rebuild path, the marker on the binary and the hand-over
to ADR-CLI are all exercised without building anything.
"""

from __future__ import annotations

import importlib.util
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from importlib.machinery import SourceFileLoader

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO_ROOT / 'scripts' / 'tests'))

from git_sandbox import assert_own_repository, git, sandbox_env  # noqa: E402

#: The hook file. It has no `.py` suffix, so it is loaded by path.
HOOK = REPO_ROOT / '.githooks' / 'singularity-adr'

#: The distribution, relative to the root of the repository.
DIST_RELATIVE = pathlib.PurePosixPath(
    'adr-cli/build/install/singularity-adr/bin/singularity-adr',
)

#: A stand-in for the ADR-CLI: it says what it was called with.
DIST_STUB = """#!/usr/bin/env python3
import sys

print('DIST ' + ' '.join(sys.argv[1:]))
sys.exit(0)
"""

#: A stand-in for `gradlew`: it records the call and writes the distribution.
GRADLEW_STUB = """#!/usr/bin/env python3
import pathlib
import sys

args = sys.argv[1:]
root = pathlib.Path(args[args.index('-p') + 1])
(root / 'gradle-was-run').write_text(' '.join(args), encoding='utf-8')
print('GRADLE-STDOUT')
print('GRADLE-STDERR', file=sys.stderr)

dist = root / 'adr-cli/build/install/singularity-adr/bin/singularity-adr'
dist.parent.mkdir(parents=True, exist_ok=True)
dist.write_text((root / 'dist-template').read_text(encoding='utf-8'), encoding='utf-8')
dist.chmod(0o755)
"""


def load_hook():
    """The hook module, loaded from the file the user runs.

    @return the module, with its decision as a plain function.
    """
    loader = SourceFileLoader('singularity_adr_hook', str(HOOK))
    spec = importlib.util.spec_from_loader('singularity_adr_hook', loader)
    module = importlib.util.module_from_spec(spec)
    sys.modules['singularity_adr_hook'] = module
    loader.exec_module(module)
    return module


HOOK_MODULE = load_hook()


class StalenessDecisionTest(unittest.TestCase):
    """The decision whether the distribution has to be built again."""

    def test_a_distribution_that_is_not_there_has_to_be_built(self):
        decision = HOOK_MODULE.decide_staleness(None, [], None)
        self.assertTrue(decision.needs_build)
        self.assertEqual('dist-unusable', decision.reason)

    def test_a_fresh_distribution_is_left_alone(self):
        decision = HOOK_MODULE.decide_staleness(2000.0, [1000.0], 1000.0)
        self.assertFalse(decision.needs_build)
        self.assertEqual('fresh', decision.reason)

    def test_a_build_file_newer_than_the_distribution_forces_a_build(self):
        decision = HOOK_MODULE.decide_staleness(2000.0, [3000.0], 1000.0)
        self.assertTrue(decision.needs_build)
        self.assertEqual('build-file-newer', decision.reason)

    def test_a_source_newer_than_the_distribution_forces_a_build(self):
        decision = HOOK_MODULE.decide_staleness(2000.0, [1000.0], 3000.0)
        self.assertTrue(decision.needs_build)
        self.assertEqual('source-newer', decision.reason)

    def test_a_timestamp_equal_to_the_distribution_is_not_newer(self):
        decision = HOOK_MODULE.decide_staleness(2000.0, [2000.0], 2000.0)
        self.assertFalse(decision.needs_build)
        self.assertEqual('fresh', decision.reason)

    def test_a_missing_build_file_is_not_a_reason_to_build(self):
        decision = HOOK_MODULE.decide_staleness(2000.0, [None], None)
        self.assertFalse(decision.needs_build)
        self.assertEqual('fresh', decision.reason)


class NewestSourceTest(unittest.TestCase):
    """The newest source of the dependency tree of the module."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def write(self, relative: str, stamp: float) -> pathlib.Path:
        """A file with a known modification time.

        @param relative the path below the root.
        @param stamp the modification time.
        @return the file that was written.
        """
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('// source\n', encoding='utf-8')
        os.utime(path, (stamp, stamp))
        return path

    def test_the_newest_source_of_the_tree_is_found(self):
        self.write('adr-cli/src/main/kotlin/A.kt', 1000.0)
        self.write('adr-core/src/main/kotlin/B.kt', 3000.0)
        self.write('core-base/src/main/kotlin/C.kt', 2000.0)
        self.assertEqual(3000.0, HOOK_MODULE.newest_source_mtime(self.root))

    def test_a_file_that_is_not_a_source_does_not_count(self):
        self.write('adr-cli/src/main/kotlin/A.kt', 1000.0)
        self.write('adr-cli/src/main/resources/A.txt', 9000.0)
        self.assertEqual(1000.0, HOOK_MODULE.newest_source_mtime(self.root))

    def test_a_directory_outside_the_tree_does_not_count(self):
        self.write('other/src/main/kotlin/A.kt', 9000.0)
        self.assertIsNone(HOOK_MODULE.newest_source_mtime(self.root))

    def test_a_tree_without_sources_has_no_newest_source(self):
        self.assertIsNone(HOOK_MODULE.newest_source_mtime(self.root))


class HookRunTest(unittest.TestCase):
    """The hook file, run in a throwaway repository."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = pathlib.Path(self._tmp.name) / 'repo'
        self.repo.mkdir()
        self.env = sandbox_env(self.repo)
        git('init', '-q', '-b', 'main', cwd=self.repo, env=self.env)
        git('config', 'user.email', 'fixture@example.com', cwd=self.repo, env=self.env)
        git('config', 'user.name', 'Fixture', cwd=self.repo, env=self.env)
        assert_own_repository(self, self.repo, self.env)

        self.write_stub(self.repo / 'gradlew', GRADLEW_STUB)
        (self.repo / 'dist-template').write_text(DIST_STUB, encoding='utf-8')
        for relative in (
            'adr-cli/src/main/kotlin/A.kt',
            'adr-core/src/main/kotlin/B.kt',
            'core-base/src/main/kotlin/C.kt',
        ):
            self.write_source(relative, 1000.0)
        self.write_source('adr-cli/build.gradle.kts', 1000.0)
        self.write_source('gradle/libs.versions.toml', 1000.0)

    def tearDown(self):
        self._tmp.cleanup()

    def write_stub(self, path: pathlib.Path, text: str) -> None:
        """An executable stub script.

        @param path the file to write.
        @param text the body of the script.
        """
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        path.chmod(0o755)

    def write_source(self, relative: str, stamp: float) -> pathlib.Path:
        """A source file with a known modification time.

        @param relative the path below the repository root.
        @param stamp the modification time.
        @return the file that was written.
        """
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('// source\n', encoding='utf-8')
        os.utime(path, (stamp, stamp))
        return path

    def write_dist(self, stamp: float) -> pathlib.Path:
        """The distribution, with a known modification time.

        @param stamp the modification time.
        @return the file that was written.
        """
        path = self.repo / DIST_RELATIVE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(DIST_STUB, encoding='utf-8')
        path.chmod(0o755)
        os.utime(path, (stamp, stamp))
        return path

    def run_hook(self, *args: str, cwd: pathlib.Path | None = None,
                 env: dict[str, str] | None = None) -> subprocess.CompletedProcess:
        """Run the hook file.

        @param args the arguments ADR-CLI would receive.
        @param cwd the directory to run it in; the fixture repository by default.
        @param env the environment to run it in; the sandbox by default.
        @return the finished process.
        """
        environment = dict(self.env)
        if env:
            environment.update(env)
        return subprocess.run(
            [str(HOOK), *args],
            cwd=cwd or self.repo,
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_a_fresh_distribution_runs_without_a_rebuild(self):
        self.write_dist(2000.0)

        result = self.run_hook('validate', 'stale')

        self.assertEqual(0, result.returncode)
        self.assertIn('DIST validate stale', result.stdout)
        self.assertFalse((self.repo / 'gradle-was-run').exists())

    def test_a_missing_distribution_is_built_first(self):
        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        self.assertTrue((self.repo / 'gradle-was-run').exists())
        self.assertIn('DIST validate', result.stdout)

    def test_a_source_newer_than_the_distribution_triggers_a_rebuild(self):
        self.write_dist(2000.0)
        self.write_source('adr-core/src/main/kotlin/B.kt', 3000.0)

        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        self.assertTrue((self.repo / 'gradle-was-run').exists())

    def test_a_build_file_newer_than_the_distribution_triggers_a_rebuild(self):
        self.write_dist(2000.0)
        self.write_source('gradle/libs.versions.toml', 3000.0)

        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        self.assertTrue((self.repo / 'gradle-was-run').exists())

    def test_the_rebuild_asks_gradle_for_the_install_distribution(self):
        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        called = (self.repo / 'gradle-was-run').read_text(encoding='utf-8')
        self.assertIn(':adr-cli:installDist', called)
        self.assertIn('--quiet', called)

    def test_the_output_of_the_build_does_not_reach_stdout(self):
        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        self.assertIn('GRADLE-STDOUT', result.stderr)
        self.assertNotIn('GRADLE-STDOUT', result.stdout)

    def test_a_rebuild_leaves_a_distribution_that_does_not_rebuild_again(self):
        self.write_dist(2000.0)
        self.write_source('adr-core/src/main/kotlin/B.kt', 3000.0)
        self.run_hook('validate')
        (self.repo / 'gradle-was-run').unlink()

        result = self.run_hook('validate')

        self.assertEqual(0, result.returncode)
        self.assertFalse((self.repo / 'gradle-was-run').exists())

    def test_a_repository_without_gradlew_says_so(self):
        (self.repo / 'gradlew').unlink()

        result = self.run_hook('validate')

        self.assertEqual(127, result.returncode)
        self.assertIn('не найден', result.stderr)

    def test_a_call_outside_a_repository_is_refused(self):
        outside = pathlib.Path(self._tmp.name) / 'outside'
        outside.mkdir()
        env = sandbox_env(outside)

        result = subprocess.run(
            [str(HOOK), 'validate'],
            cwd=outside,
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )

        self.assertEqual(2, result.returncode)
        self.assertIn('не внутри git-репозитория', result.stderr)

    def test_a_foreign_git_environment_cannot_redirect_the_hook(self):
        """The wrapper builds the ADR-CLI of the checkout it was started in.

        The names git exports to a hook name the repository the hook is
        about. A wrapper that inherits them resolves the root of *that*
        repository, rebuilds the distribution there and runs it from there —
        in somebody else's tree, with somebody else's sources.
        """
        outer = pathlib.Path(self._tmp.name) / 'outer'
        outer.mkdir()
        git('init', '-q', '-b', 'main', cwd=outer, env=self.env)
        self.write_dist(2000.0)

        result = self.run_hook(
            'validate',
            env={
                'GIT_DIR': str(outer / '.git'),
                'GIT_WORK_TREE': str(outer),
                'GIT_INDEX_FILE': str(outer / '.git' / 'index'),
                'GIT_COMMON_DIR': str(outer / '.git'),
            },
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('DIST validate', result.stdout)
        self.assertFalse((outer / 'gradle-was-run').exists())


if __name__ == '__main__':
    unittest.main()
