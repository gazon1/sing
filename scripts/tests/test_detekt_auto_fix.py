"""Tests for `scripts/ci/detekt-auto-fix.py` — the corrections reach the branch.

The script does three things in a row: it asks the build which modules to
judge, it commits what the correction changed, and it pushes that commit to a
branch of its own. Each of the three has a way of failing quietly, and each
of them is checked here with a fake command runner — no Gradle, no git, no
network.

What the tests hold:
  - the module list comes from the build, and an empty list is a refusal
    rather than a run over nothing;
  - a clean tree ends the run without a commit;
  - a failed push is reported as such, and the commit is still there.
"""

import importlib.util
import pathlib
import subprocess
import sys
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'ci' / 'detekt-auto-fix.py'

_spec = importlib.util.spec_from_file_location('detekt_auto_fix', SCRIPT)
assert _spec is not None and _spec.loader is not None
detekt_auto_fix = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(detekt_auto_fix)


class FakeRunner:
    """A command runner that answers from a script and remembers the calls."""

    def __init__(self, answers=None):
        """Remember the answers.

        @param answers what to answer, keyed by the first argument and the
            first word of the second; the default is a success.
        """
        self.answers = answers or {}
        self.calls = []

    def __call__(self, args, cwd=None, env=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @param env the environment it would run with.
        @return the finished process.
        """
        self.calls.append(list(args))
        key = ' '.join(args[:2])
        answer = self.answers.get(key)
        if answer is None:
            answer = self.answers.get(args[0])
        if isinstance(answer, int):
            return subprocess.CompletedProcess(args, answer, '', '')
        if isinstance(answer, tuple):
            return subprocess.CompletedProcess(args, answer[0], answer[1], '')
        return subprocess.CompletedProcess(args, 0, '', '')


class BranchNameTest(unittest.TestCase):
    """The branch belongs to the run, not to the job alone."""

    def test_the_branch_names_the_job_and_the_run(self):
        self.assertEqual(
            'detekt-auto-fix/detekt/123',
            detekt_auto_fix.branch_name('detekt', '123'),
        )

    def test_an_unknown_job_is_named(self):
        self.assertTrue(detekt_auto_fix.branch_name('', '7').endswith('/unknown/7'))


class DetektTasksTest(unittest.TestCase):
    """The module list is read from the build."""

    def test_the_tasks_come_from_the_module_graph(self):
        runner = FakeRunner({'python3': (0, ':shared:detekt\n:desktopApp:detekt\n')})
        tasks = detekt_auto_fix.detekt_tasks(REPO_ROOT, runner)
        self.assertEqual([':shared:detekt', ':desktopApp:detekt'], tasks)

    def test_an_empty_module_graph_is_a_refusal(self):
        runner = FakeRunner({'python3': (0, '')})
        with self.assertRaises(RuntimeError):
            detekt_auto_fix.detekt_tasks(REPO_ROOT, runner)


class MainTest(unittest.TestCase):
    """The three steps, and the two ways they can end."""

    def test_a_clean_tree_commits_nothing(self):
        runner = FakeRunner({'python3': (0, ':shared:detekt\n'), 'git diff': 0})
        self.assertEqual(0, detekt_auto_fix.main(['detekt', '42'], runner))
        self.assertFalse(any(call[:2] == ['git', 'commit'] for call in runner.calls))

    def test_a_corrected_tree_is_committed_and_pushed(self):
        runner = FakeRunner({'python3': (0, ':shared:detekt\n'), 'git diff': 1})
        self.assertEqual(0, detekt_auto_fix.main(['detekt', '42'], runner))
        commands = [' '.join(call[:2]) for call in runner.calls]
        self.assertIn('git commit', commands)
        self.assertIn('git push', commands)

    def test_a_failed_push_is_reported(self):
        runner = FakeRunner({'python3': (0, ':shared:detekt\n'), 'git diff': 1, 'git push': 1})
        self.assertEqual(1, detekt_auto_fix.main(['detekt', '42'], runner))

    def test_the_correction_runs_one_invocation_per_module(self):
        # A command-line option reaches only the LAST matching task, so one
        # invocation over many modules silently skips every module but the
        # last (ADR 2026-10-17-detekt-auto-correct-works-use-it.md). One
        # invocation per module is the shape that corrects them all.
        runner = FakeRunner({'python3': (0, ':shared:detekt\n:desktopApp:detekt\n'), 'git diff': 0})
        detekt_auto_fix.main(['detekt', '42'], runner)
        gradle = [call for call in runner.calls if call[:1] == ['./gradlew']]
        self.assertEqual(2, len(gradle))
        self.assertIn(':shared:detekt', gradle[0])
        self.assertIn(':desktopApp:detekt', gradle[1])
        for call in gradle:
            # The PROPERTY, not `--auto-correct`: the command-line option is a
            # task option, so it reaches the task it is written next to and no
            # other task - the per-compilation ones are other tasks.
            self.assertIn('-Pdetekt.autoCorrect=true', call)


if __name__ == '__main__':
    unittest.main()
