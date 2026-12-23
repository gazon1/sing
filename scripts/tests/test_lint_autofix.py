"""Tests for `scripts/lint-autofix.py` — the corrections land in the tree.

The script asks the build which modules to correct, corrects them one Gradle
invocation at a time, and reports the files that changed. Each of those can
fail quietly — a module list that comes back empty, a base that judges
nothing, a task that never ran — and each is checked here with a fake command
runner: no Gradle, no git, no network.

What the tests hold:
  - the module list comes from the build, and an empty list is a refusal
    rather than a run over nothing;
  - a base with no changed module files ends the run without a Gradle call;
  - a changed file selects only its module, a build change selects all;
  - a task that did not run is an error, not a silent success;
  - the snapshot comparison reports the files the linters corrected.
"""

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'lint-autofix.py'

_spec = importlib.util.spec_from_file_location('lint_autofix', SCRIPT)
assert _spec is not None and _spec.loader is not None
lint_autofix = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(lint_autofix)


class FakeRunner:
    """A command runner that answers from a script and remembers the calls."""

    def __init__(self, answers=None):
        """Remember the answers.

        @param answers what to answer, keyed by the command and its first
            words; the default is a success with no output.
        """
        self.answers = answers or {}
        self.calls = []
        self._counts = {}

    def _key(self, args):
        """The answer key that matches this command, if any."""
        for candidate in (
            ' '.join(args),
            ' '.join(args[:4]),
            ' '.join(args[:2]),
            args[0],
        ):
            if candidate in self.answers:
                return candidate
        return None

    def __call__(self, args, cwd=None, env=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @param env the environment it would run with.
        @return the finished process.
        """
        args = list(args)
        self.calls.append(args)
        key = self._key(args)
        answer = None
        if key is not None:
            answer = self.answers[key]
            if isinstance(answer, list):
                index = self._counts.get(key, 0)
                self._counts[key] = index + 1
                answer = answer[min(index, len(answer) - 1)]
        if answer is None:
            answer = 0
        if callable(answer):
            answer = answer(args)
        if isinstance(answer, int):
            return subprocess.CompletedProcess(args, answer, '', '')
        if isinstance(answer, str):
            return subprocess.CompletedProcess(args, 0, answer, '')
        return subprocess.CompletedProcess(args, answer[0], answer[1], '')

    def gradle_calls(self):
        """The Gradle invocations that were made."""
        return [call for call in self.calls if call[:1] == ['./gw']]


def build_runner(**answers):
    """A runner with the answers of a checkout that has no base to diff against.

    Both modules are answered by default: a Gradle call that answers nothing
    is a task that did not run, and that is a case of its own.

    @param answers the extra answers, keyed as in `FakeRunner`.
    @return the runner.
    """
    script = {
        'git rev-parse': 1,
        'python3': (0, ':shared:detekt\n:desktopApp:detekt\n'),
        './gw --no-daemon --console=plain :shared:detekt': (0, '> Task :shared:detekt\n'),
        './gw --no-daemon --console=plain :desktopApp:detekt': (
            0,
            '> Task :desktopApp:detekt\n',
        ),
    }
    script.update(answers)
    return FakeRunner(script)


class ModuleListTest(unittest.TestCase):
    """The module list comes from the build, and it has to be there."""

    def test_the_modules_come_from_the_build(self):
        runner = build_runner()
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, lint_autofix.main([], runner, root=REPO_ROOT, env={}))
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt', ':desktopApp:detekt'], tasks)
        for call in runner.gradle_calls():
            # The PROPERTY, not `--auto-correct`: the command-line option is a
            # task option, so it reaches the task it is written next to and no
            # other task -- the typed tasks are other tasks.
            self.assertIn('-Pdetekt.autoCorrect=true', call)

    def test_an_empty_module_list_is_a_refusal(self):
        runner = build_runner(python3=(0, ''))
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={})
        self.assertEqual(1, code)
        self.assertIn('no detekt tasks found', err.getvalue())
        self.assertEqual([], runner.gradle_calls())


class SelectionTest(unittest.TestCase):
    """A base narrows the run to the modules that changed."""

    def _runner(self, changed):
        return build_runner(
            **{'git rev-parse': 0, 'git merge-base': 'basesha', 'git diff': (0, changed)}
        )

    def test_a_base_with_no_changed_module_files_corrects_nothing(self):
        runner = self._runner('docs/architecture/readme.md\n')
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        self.assertEqual(0, code)
        self.assertIn('nothing to correct', out.getvalue())
        self.assertEqual([], runner.gradle_calls())

    def test_a_changed_file_selects_only_its_module(self):
        runner = self._runner('shared/src/commonMain/kotlin/Foo.kt\n')
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt'], tasks)

    def test_a_build_config_change_keeps_every_module(self):
        runner = self._runner('build.gradle.kts\n')
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt', ':desktopApp:detekt'], tasks)

    def test_a_change_of_the_detekt_configuration_keeps_every_module(self):
        runner = self._runner('config/detekt/detekt.yml\n')
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt', ':desktopApp:detekt'], tasks)

    def test_the_build_file_of_a_module_reaches_that_module(self):
        # The build file of a MODULE is an input of that module. The root build
        # file is the one that reaches every module.
        runner = self._runner('shared/build.gradle.kts\n')
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt'], tasks)

    def test_the_application_configuration_reaches_the_module_that_consumes_it(self):
        # The application configuration is an input of ONE module. A change of it
        # is not a change of the build: the auto-fix run stays on the module
        # that consumes it, and the job does not walk over every module.
        runner = self._runner(
            'config/app-config/AppConfig.pkl\nshared/src/commonMain/kotlin/Foo.kt\n'
        )
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt'], tasks)

    def test_the_application_configuration_alone_reaches_its_consumer(self):
        # The configuration lives OUTSIDE every module directory, so the
        # ownership of the path is what decides the module — and the ownership
        # is a fact of the graph, not of the files that changed alongside it.
        # The test changes ONLY the configuration: a file of the module next to
        # it would prove nothing about the external ownership.
        runner = self._runner('config/app-config/AppConfig.pkl\n')
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt'], tasks)

    def test_several_configuration_paths_select_the_module_once(self):
        # The configuration is a tree of modules, and a change of several of
        # them is still a change of ONE consumer.
        runner = self._runner(
            'config/app-config/AppConfig.pkl\nconfig/app-config/parts/Llm.pkl\n'
        )
        with contextlib.redirect_stdout(io.StringIO()):
            lint_autofix.main([], runner, root=REPO_ROOT, env={'BASE_REF': 'main'})
        tasks = [call[3] for call in runner.gradle_calls()]
        self.assertEqual([':shared:detekt'], tasks)


class CorrectionTest(unittest.TestCase):
    """What a Gradle invocation says decides what is reported."""

    def test_a_task_that_did_not_run_is_an_error(self):
        runner = build_runner(
            **{
                './gw --no-daemon --console=plain :shared:detekt': (
                    0,
                    'BUILD SUCCESSFUL\n',
                )
            }
        )
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={})
        self.assertEqual(1, code)
        self.assertIn(':shared:detekt did not run', err.getvalue())

    def test_a_clean_run_reports_that_nothing_changed(self):
        runner = build_runner(
            **{
                './gw --no-daemon --console=plain :shared:detekt': (
                    0,
                    '> Task :shared:detekt\n',
                )
            }
        )
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={})
        self.assertEqual(0, code)
        self.assertIn('nothing to correct', out.getvalue())
        self.assertIn('the linters changed nothing', out.getvalue())

    def test_findings_are_reported_without_failing_the_run(self):
        runner = build_runner(
            **{
                './gw --no-daemon --console=plain :shared:detekt': (
                    1,
                    '> Task :shared:detekt\n  UnusedImport - Foo.kt:3\n',
                )
            }
        )
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={})
        self.assertEqual(0, code)
        self.assertIn('reported findings (exit 1)', out.getvalue())
        self.assertIn('UnusedImport - Foo.kt:3', out.getvalue())


class SnapshotTest(unittest.TestCase):
    """The report names the files the linters changed."""

    def test_the_snapshot_reports_the_corrected_files(self):
        runner = build_runner(
            **{
                'git ls-files': [
                    (0, ''),
                    (0, 'shared/src/commonMain/kotlin/Foo.kt\0'),
                ],
                './gw --no-daemon --console=plain :shared:detekt': (
                    0,
                    '> Task :shared:detekt\n',
                ),
            }
        )
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = lint_autofix.main([], runner, root=REPO_ROOT, env={})
        self.assertEqual(0, code)
        self.assertIn('the linters corrected 1 file(s)', out.getvalue())
        self.assertIn('shared/src/commonMain/kotlin/Foo.kt', out.getvalue())


if __name__ == '__main__':
    unittest.main()
