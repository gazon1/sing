"""Focused tests for the pre-push hook's logic — `scripts/pre-push-hook.py`.

The end-to-end suite (`test_pre_push_hook.py`) drives the hook through real
pushes: it says the hook judges the tree that is being pushed. These tests say
why the individual answers are what they are — the arguments a step is called
with, the environment a command inherits, the ref a push describes, the
fallback when a tree cannot be checked out.

They are unit tests on purpose: the end-to-end suite needs a repository, a
remote and a Gradle stand-in, and a failure inside it says which push failed,
not which rule was wrong.
"""

import importlib.util
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO_ROOT / 'scripts' / 'src'))


def _load_hook_module():
    path = REPO_ROOT / 'scripts' / 'pre-push-hook.py'
    spec = importlib.util.spec_from_file_location('pre_push_hook_module', path)
    module = importlib.util.module_from_spec(spec)
    sys.modules['pre_push_hook_module'] = module
    spec.loader.exec_module(module)
    return module


HOOK_MODULE = _load_hook_module()


class RefReadingTest(unittest.TestCase):
    """The push description on stdin — read once, and read as git writes it."""

    def test_it_reads_the_four_fields_of_a_ref(self):
        hook = HOOK_MODULE.Hook([])
        hook.read_refs = lambda: None  # the method is replaced below
        hook = HOOK_MODULE.Hook([])
        hook.stdin = ('refs/heads/main abc123 refs/heads/main def456\n')
        hook.read_refs()
        self.assertEqual(1, len(hook.refs))
        self.assertEqual('refs/heads/main', hook.refs[0].local_ref)
        self.assertEqual('abc123', hook.refs[0].local_sha)
        self.assertEqual('refs/heads/main', hook.refs[0].remote_ref)
        self.assertEqual('def456', hook.refs[0].remote_sha)

    def test_a_ref_without_a_sha_is_not_a_ref(self):
        hook = HOOK_MODULE.Hook([])
        hook.stdin = 'refs/heads/main\n\n'
        hook.read_refs()
        self.assertEqual([], hook.refs)

    def test_a_deletion_is_a_ref_with_a_zero_sha(self):
        hook = HOOK_MODULE.Hook([])
        hook.stdin = f'refs/heads/main {'0' * 40} refs/heads/main def456\n'
        hook.read_refs()
        self.assertEqual(1, len(hook.refs))
        self.assertEqual(HOOK_MODULE.ZERO_SHA, hook.refs[0].local_sha)


class EnvironmentTest(unittest.TestCase):
    """The environment a command inside the tree being pushed inherits."""

    def test_the_canonical_names_are_dropped_and_the_others_are_kept(self):
        hook = HOOK_MODULE.Hook([])
        hook.gitenv = _load_gitenv()
        saved = dict(os.environ)
        try:
            os.environ['GIT_DIR'] = '/some/worktree/.git'
            os.environ['GIT_WORK_TREE'] = '/some/worktree'
            os.environ['GIT_INDEX_FILE'] = '/some/worktree/index'
            os.environ['GIT_COMMON_DIR'] = '/some/repo/.git'
            os.environ['GIT_OBJECT_DIRECTORY'] = '/some/objects'
            env = hook.tree_env()
        finally:
            os.environ.clear()
            os.environ.update(saved)
        for name in ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_COMMON_DIR'):
            self.assertNotIn(name, env)
        # The objects of the commits being pushed are the ones the verdict
        # has to see, so they stay.
        self.assertEqual('/some/objects', env.get('GIT_OBJECT_DIRECTORY'))

    def test_the_extra_names_are_added(self):
        hook = HOOK_MODULE.Hook([])
        hook.gitenv = _load_gitenv()
        env = hook.tree_env({'PYTHONPATH': '/somewhere'})
        self.assertEqual('/somewhere', env['PYTHONPATH'])


def _load_gitenv():
    path = REPO_ROOT / 'scripts' / 'src' / 'sgate' / 'gatekit' / 'gitenv.py'
    spec = importlib.util.spec_from_file_location('gatekit_gitenv_for_test', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ArgumentTest(unittest.TestCase):
    """The arguments of a step, with the placeholders resolved."""

    def setUp(self):
        self.hook = HOOK_MODULE.Hook([])

    def test_the_tree_placeholder_names_the_tree(self):
        argv = self.hook.expand_args('--root @TREE@', '/tmp/tree', '', [], '')
        self.assertEqual(['--root', '/tmp/tree'], argv)

    def test_the_base_placeholder_is_the_remote_sha(self):
        argv = self.hook.expand_args('--base @BASE@', '/tmp/tree', 'abc', [], '')
        self.assertEqual(['--base', 'abc'], argv)

    def test_the_base_placeholder_is_the_zero_sha_when_there_is_no_remote_sha(self):
        argv = self.hook.expand_args('--base @BASE@', '/tmp/tree', '', [], '')
        self.assertEqual(['--base', HOOK_MODULE.ZERO_SHA], argv)

    def test_the_touched_kotlin_placeholder_expands_into_one_argument_per_file(self):
        argv = self.hook.expand_args(
            '--root @TREE@ @TOUCHED_KT@', '/tmp/tree', '', ['a.kt', 'b.kts'], '',
        )
        self.assertEqual(['--root', '/tmp/tree', 'a.kt', 'b.kts'], argv)

    def test_the_touched_markdown_placeholder_names_the_file(self):
        argv = self.hook.expand_args('--files-from @TOUCHED_MD@', '/tmp/tree', '', [], '/tmp/md')
        self.assertEqual(['--files-from', '/tmp/md'], argv)


class TouchedPatternTest(unittest.TestCase):
    """Did this push touch a path matching the pattern?"""

    def setUp(self):
        self.hook = HOOK_MODULE.Hook([])
        self.touched = ['Maestro/flows/login.yaml', 'shared/src/main/kotlin/A.kt', 'docs/x.md']

    def test_a_prefix_pattern_matches_a_prefix(self):
        self.assertTrue(self.hook.touched_matches(self.touched, 'Maestro/flows/'))
        self.assertTrue(self.hook.touched_matches(self.touched, 'docs/'))

    def test_an_escaped_dot_pattern_is_a_regex(self):
        self.assertTrue(self.hook.touched_matches(self.touched, r'\.kt$'))
        self.assertTrue(self.hook.touched_matches(self.touched, r'\.md$'))
        self.assertTrue(self.hook.touched_matches(self.touched, r'\.yaml$'))


class SuiteScopeTest(unittest.TestCase):
    """The modules of the gate suite a push touches."""

    def test_a_helper_is_not_a_test_module(self):
        hook = HOOK_MODULE.Hook([])
        touched = ['scripts/tests/test_pre_push_hook.py', 'scripts/tests/git_sandbox.py']
        modules = hook.suite_modules(str(REPO_ROOT), touched)
        # The helper is not a test module: it is walked to its importers.
        self.assertIn('test_pre_push_hook', modules)
        self.assertNotIn('git_sandbox', modules)

    def test_a_test_module_the_tree_does_not_hold_is_not_in_scope(self):
        hook = HOOK_MODULE.Hook([])
        self.assertEqual([], hook.suite_modules('/nonexistent', ['scripts/tests/test_gone.py']))


class CoverageGapTest(unittest.TestCase):
    """The modules CI does not name, named out loud."""

    def test_the_judged_modules_are_read_from_the_verdict(self):
        hook = HOOK_MODULE.Hook([])
        hook.collect_judged_modules('modules judged: :shared:detekt, :mvi:detekt')
        self.assertEqual(['shared', 'mvi'], hook.judged_modules)

    def test_a_module_judged_twice_is_named_once(self):
        hook = HOOK_MODULE.Hook([])
        hook.collect_judged_modules('modules judged: :shared:detekt')
        hook.collect_judged_modules('modules judged: :shared:detekt')
        self.assertEqual(['shared'], hook.judged_modules)



class _HookWithoutGit(HOOK_MODULE.Hook):
    """The hook, with git replaced — cleanup() only asks git about worktrees."""

    def git(self, args, cwd=None, check=False, env=None):
        return subprocess.CompletedProcess(args=['git', *args], returncode=0,
                                           stdout='', stderr='')


class TempFileTest(unittest.TestCase):
    """The throwaway files the hook makes, and who removes them."""

    def setUp(self):
        self.hook = _HookWithoutGit([])

    def test_the_file_is_created_and_registered_for_removal(self):
        path = self.hook.temp_file('pre-push-test-', suffix='.log')
        self.assertTrue(os.path.exists(path))
        self.assertIn(path, self.hook.temp_files)

    def test_the_descriptor_is_closed_at_once(self):
        if not os.path.isdir('/proc/self/fd'):
            self.skipTest('no /proc to count the open descriptors')
        before = len(os.listdir('/proc/self/fd'))
        paths = [self.hook.temp_file('pre-push-fd-') for _ in range(50)]
        after = len(os.listdir('/proc/self/fd'))
        self.assertLessEqual(after - before, 1, 'the descriptors of the temporary files stayed open')
        for path in paths:
            self.hook.remove(path)

    def test_cleanup_removes_every_registered_file(self):
        paths = [self.hook.temp_file('pre-push-clean-') for _ in range(3)]
        self.hook.cleanup()
        for path in paths:
            self.assertFalse(os.path.exists(path), path + ' survived the cleanup')

    def test_the_promise_file_is_removed_although_its_path_was_used_earlier(self):
        self.hook.promise_out = self.hook.temp_file('pre-push-promise-')
        path = self.hook.promise_out
        self.hook.promise_out = ''
        self.hook.cleanup()
        self.assertFalse(os.path.exists(path))


class SuiteLogLifecycleTest(unittest.TestCase):
    """The gate suite's log, on the paths where the suite does not run."""

    def setUp(self):
        self.hook = _HookWithoutGit([])
        self.hook.repo_root = str(REPO_ROOT)
        self.ref = HOOK_MODULE.PushRef('refs/heads/main', 'a' * 40,
                                       'refs/heads/main', 'b' * 40)

    def test_a_tree_without_the_suite_leaves_nothing_behind(self):
        with tempfile.TemporaryDirectory() as tree:
            self.hook.run_gate_suite_tests(0, self.ref, tree, '', [])
        self.assertEqual(1, len(self.hook.temp_files))
        log = self.hook.temp_files[0]
        self.assertTrue(log.endswith('.log'))
        self.hook.cleanup()
        self.assertFalse(os.path.exists(log), 'the suite log of a skipped run survived')

    def test_a_push_that_touches_no_test_leaves_nothing_behind(self):
        with tempfile.TemporaryDirectory() as tree:
            os.makedirs(os.path.join(tree, 'scripts', 'tests'))
            self.hook.run_gate_suite_tests(0, self.ref, tree, '', ['README.md'])
        log = self.hook.temp_files[0]
        self.hook.cleanup()
        self.assertFalse(os.path.exists(log), 'the suite log of a skipped run survived')

if __name__ == '__main__':
    unittest.main()

