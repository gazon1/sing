"""The full local formatting gate and the explicit-file CLI have distinct owners."""

import contextlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
HK_PKL = ROOT / 'hk.pkl'
COSTS_PAGE = ROOT / 'docs/testing/gate-costs.md'
BASELINE = ROOT / 'config/docs/gate-benchmarks.json'
STEP_NAME = 'ktlint (formatting)'
WRAPPER = './gradlew' if os.environ.get('CI') else './gw'
CLI = ROOT / 'scripts/ktlint-files.py'
DEFECT = 'package probe\n\nval answer = 42 \n'


def _step_block(text: str) -> str:
    """The `{ ... }` block of the ktlint step in `hk.pkl`."""
    key = f'["{STEP_NAME}"]'
    start = text.index(key) + len(key)
    depth = 0
    for index in range(start, len(text)):
        char = text[index]
        if char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return text[start:index + 1]
    raise AssertionError(f"the block after {key!r} is not closed")


class FormatStepTest(unittest.TestCase):
    def test_the_format_check_is_required_in_every_lane(self):
        block = _step_block(HK_PKL.read_text(encoding='utf-8'))
        self.assertIn('./gw ktlintCheck --continue', block)
        self.assertNotIn('profiles', block)

    def test_the_step_is_in_the_published_cost_report(self):
        self.assertIn(f'Step: {STEP_NAME}', COSTS_PAGE.read_text(encoding='utf-8'))
        self.assertIn(STEP_NAME, BASELINE.read_text(encoding='utf-8'))

    def test_empty_selection_never_falls_back_to_a_full_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            env = dict(os.environ, KTLINT_BIN=str(pathlib.Path(directory) / 'missing'))
            result = subprocess.run([sys.executable, str(CLI)], env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('no Kotlin files', result.stdout)

    def test_missing_cli_fails_for_a_nonempty_selection(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            source = root / 'Example.kt'
            source.write_text(DEFECT, encoding='utf-8')
            env = dict(os.environ, KTLINT_BIN=str(root / 'missing'))
            result = subprocess.run(
                [sys.executable, str(CLI), str(source)], env=env, capture_output=True, text=True,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('mise install', result.stderr)


@unittest.skipUnless(os.environ.get('KTLINT_GRADLE_FIXTURES') == '1', 'requires Gradle and the pinned CLI')
class KtlintGradleTest(unittest.TestCase):
    def gradle(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [WRAPPER, *args, '--console=plain', '--continue'], cwd=ROOT,
            capture_output=True, text=True, timeout=900,
        )

    def test_live_check_and_format_inputs_match_git_exactly(self):
        expected = subprocess.run(
            ['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard', '--', '*.kt', '*.kts'],
            cwd=ROOT, capture_output=True, text=True, check=True,
        ).stdout.split('\0')
        expected = {path for path in expected if path and (ROOT / path).is_file()}
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'inventory.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    gradle.rootProject.tasks.register('inspectKtlintInputs') {
        doLast {
            gradle.rootProject.allprojects.each { project ->
                project.tasks.names.findAll { it.startsWith('runKtlint') }.each { name ->
                    def task = project.tasks.named(name).get()
                    task.source.files.each { file ->
                        def path = gradle.rootProject.projectDir.toPath().relativize(file.toPath())
                        def mode = name.startsWith('runKtlintCheck') ? 'check' : 'format'
                        println("KTLINT_INPUT ${mode} ${path}")
                    }
                }
            }
        }
    }
}
''', encoding='utf-8')
            result = self.gradle('inspectKtlintInputs', '--init-script', str(init), '--no-configuration-cache')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        rows = [line.split(' ', 2)[1:] for line in result.stdout.splitlines() if line.startswith('KTLINT_INPUT ')]
        for mode in ('check', 'format'):
            files = [path for kind, path in rows if kind == mode]
            self.assertEqual(set(files), expected)
            self.assertEqual(len(files), len(expected), f'{mode} has duplicated inputs')

    def test_check_format_scope_rules_and_configuration_cache(self):
        with tempfile.TemporaryDirectory(prefix='ktlint-probe-', dir=ROOT / 'scripts') as directory:
            fixture = pathlib.Path(directory)
            script = fixture / 'Ünïcode name.kts'
            script.write_text('val answer = 42 \n', encoding='utf-8')
            ignored = fixture / 'build' / 'Ignored.kt'
            ignored.parent.mkdir()
            ignored.write_text(DEFECT, encoding='utf-8')
            nested = fixture / 'nested'
            nested.mkdir()
            (nested / '.editorconfig').write_text(
                '[*.kt]\nktlint_standard_no-trailing-spaces = disabled\n', encoding='utf-8',
            )
            exception = nested / 'Exception.kt'
            exception.write_text(DEFECT, encoding='utf-8')
            sources = [script]
            for source_set in ('commonMain', 'androidMain', 'jvmMain'):
                probe = tempfile.TemporaryDirectory(prefix='ktlint-probe-', dir=ROOT / 'shared/src' / source_set / 'kotlin')
                self.addCleanup(probe.cleanup)
                source = pathlib.Path(probe.name) / f'{source_set}Probe.kt'
                source.write_text(DEFECT, encoding='utf-8')
                sources.append(source)
            cli = subprocess.run(
                [sys.executable, str(CLI), *map(str, sources), str(exception)],
                cwd=ROOT, capture_output=True, text=True,
            )
            self.assertNotEqual(cli.returncode, 0, cli.stdout + cli.stderr)
            check = self.gradle('ktlintCheck')
            output = check.stdout + check.stderr
            self.assertNotEqual(check.returncode, 0, output)
            for source in sources:
                self.assertIn(source.name, output)
                self.assertIn(source.name, cli.stdout + cli.stderr)
            for excluded in (ignored, exception):
                self.assertNotIn(excluded.name, output)
            self.assertNotIn(exception.name, cli.stdout + cli.stderr)
            self.assertRegex(output, r'Configuration cache entry (stored|reused)')

            # A project-qualified format checks precisely that project's partition.
            formatted = self.gradle(':ktlintFormat')
            self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
            self.assertEqual(script.read_text(encoding='utf-8'), 'val answer = 42\n')
            formatted = self.gradle(':ktlintFormat')
            self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
            self.assertIn('Reusing configuration cache', formatted.stdout)
            for source in sources[1:]:
                self.assertEqual(source.read_text(encoding='utf-8'), DEFECT)
            formatted = self.gradle(':shared:ktlintFormat')
            self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
            for source in sources[1:]:
                self.assertEqual(source.read_text(encoding='utf-8'), DEFECT.replace(' \n', '\n'))
            for excluded in (ignored, exception):
                self.assertEqual(excluded.read_text(encoding='utf-8'), DEFECT)
            for _ in range(2):
                check = self.gradle('ktlintCheck')
                self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn('Reusing configuration cache', check.stdout)

            # A new untracked source belongs to the next task input even when
            # Gradle reuses the configuration; Git is queried lazily.
            late = fixture / 'Late.kt'
            late.write_text(DEFECT, encoding='utf-8')
            check = self.gradle('ktlintCheck')
            self.assertNotEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn('Reusing configuration cache', check.stdout)
            self.assertIn(late.name, check.stdout + check.stderr)
            late.unlink()
            check = self.gradle('ktlintCheck')
            self.assertEqual(check.returncode, 0, check.stdout + check.stderr)

    def test_newly_ignored_files_cannot_keep_findings_or_be_formatted(self):
        with tempfile.TemporaryDirectory(prefix='ktlint-membership-', dir=ROOT / 'scripts') as directory:
            root = pathlib.Path(directory)
            deleted = root / 'Removed.kt'
            deleted.write_text(DEFECT, encoding='utf-8')
            check = self.gradle(':ktlintCheck')
            self.assertNotEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn(deleted.name, check.stdout + check.stderr)
            deleted.unlink()
            check = self.gradle(':ktlintCheck')
            self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn('Reusing configuration cache', check.stdout)

            source = root / 'Excluded.kt'
            ignore = root / '.gitignore'
            source.write_text(DEFECT, encoding='utf-8')
            check = self.gradle(':ktlintCheck')
            self.assertNotEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn(source.name, check.stdout + check.stderr)
            ignore.write_text(source.name + '\n', encoding='utf-8')
            check = self.gradle(':ktlintCheck')
            self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn('Reusing configuration cache', check.stdout)

            ignore.unlink()
            formatted = self.gradle(':ktlintFormat')
            self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
            self.assertEqual(source.read_text(encoding='utf-8'), DEFECT.replace(' \n', '\n'))
            source.write_text(DEFECT, encoding='utf-8')
            ignore.write_text(source.name + '\n', encoding='utf-8')
            formatted = self.gradle(':ktlintFormat')
            self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
            self.assertEqual(source.read_text(encoding='utf-8'), DEFECT)

    def test_a_baseline_cannot_silence_findings(self):
        baseline = ROOT / 'config/ktlint/baseline.xml'
        self.assertFalse(baseline.exists())
        if not baseline.parent.exists():
            baseline.parent.mkdir()
            self.addCleanup(baseline.parent.rmdir)
        self.addCleanup(baseline.unlink)
        baseline.write_text('<baseline/>', encoding='utf-8')
        check = self.gradle(':ktlintCheck')
        self.assertNotEqual(check.returncode, 0, check.stdout + check.stderr)
        self.assertIn('ktlint baselines are not part', check.stdout + check.stderr)

    def test_a_module_cannot_override_the_baseline_path(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            baseline = root / 'custom-baseline.xml'
            baseline.write_text('<baseline/>', encoding='utf-8')
            init = root / 'baseline.gradle'
            init.write_text(f'''
gradle.projectsEvaluated {{
    if (gradle.rootProject.name != 'singularity-todo') return
    gradle.rootProject.extensions.getByName('ktlint').baseline.set(new File('{baseline.as_posix()}'))
}}
''', encoding='utf-8')
            check = self.gradle(':ktlintCheck', '--init-script', str(init))
            self.assertNotEqual(check.returncode, 0, check.stdout + check.stderr)
            self.assertIn('ktlint baselines are not part', check.stdout + check.stderr)

    def test_build_cache_restores_checks_but_never_format_mutations(self):
        intermediate = ROOT / 'build/intermediates/ktLint'
        reports = ROOT / 'build/reports/ktlint'

        def remove_check_outputs():
            (intermediate / 'runKtlintCheckOverKotlinScripts_errors.bin').unlink()
            shutil.rmtree(reports / 'ktlintKotlinScriptCheck')

        with tempfile.TemporaryDirectory(prefix='ktlint-cache-', dir=ROOT / 'scripts') as directory:
            root = pathlib.Path(directory)
            left = root / 'left'
            right = root / 'right'
            left.mkdir()
            right.mkdir()
            source = left / 'Probe.kt'
            source.write_text(DEFECT.replace(' \n', '\n'), encoding='utf-8')
            (right / 'Probe.kt').write_text('package probe\n\nval other = 43\n', encoding='utf-8')
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(':runKtlintCheckOverKotlinScripts UP-TO-DATE', checked.stdout)
            remove_check_outputs()
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(':runKtlintCheckOverKotlinScripts FROM-CACHE', checked.stdout)
            self.assertIn(':ktlintKotlinScriptCheck FROM-CACHE', checked.stdout)
            self.assertIn('Reusing configuration cache', checked.stdout)

            # A worker with findings can be restored, but its report must still fail.
            source.write_text(DEFECT, encoding='utf-8')
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertNotEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(str(source), checked.stdout + checked.stderr)

            remove_check_outputs()
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertNotEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(':runKtlintCheckOverKotlinScripts FROM-CACHE', checked.stdout)
            self.assertIn(str(source), checked.stdout + checked.stderr)

            # The same editorconfig bytes at another path change which file is linted.
            config = left / '.editorconfig'
            config.write_text('[*.kt]\nktlint_standard_no-trailing-spaces = disabled\n', encoding='utf-8')
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            config.rename(right / config.name)
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertNotEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(str(source), checked.stdout + checked.stderr)

            # Two individual file roots with the same basename can exchange bytes.
            # The rule override belongs to the right directory, not to those bytes.
            other = right / 'Probe.kt'
            good = other.read_text(encoding='utf-8')
            source.write_text(good, encoding='utf-8')
            other.write_text(DEFECT, encoding='utf-8')
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            source.write_text(DEFECT, encoding='utf-8')
            other.write_text(good, encoding='utf-8')
            checked = self.gradle(':ktlintCheck', '--build-cache')
            self.assertNotEqual(checked.returncode, 0, checked.stdout + checked.stderr)
            self.assertIn(str(source), checked.stdout + checked.stderr)

            for attempt in range(2):
                if attempt:
                    shutil.rmtree(reports / 'ktlintKotlinScriptFormat')
                source.write_text(DEFECT, encoding='utf-8')
                formatted = self.gradle(':ktlintFormat', '--build-cache')
                self.assertEqual(formatted.returncode, 0, formatted.stdout + formatted.stderr)
                self.assertNotIn(':runKtlintFormatOverKotlinScripts FROM-CACHE', formatted.stdout)
                if attempt:
                    self.assertIn(':ktlintKotlinScriptFormat FROM-CACHE', formatted.stdout)
                self.assertEqual(source.read_text(encoding='utf-8'), DEFECT.replace(' \n', '\n'))

            source.unlink()
            checked = self.gradle(':ktlintCheck', '--no-build-cache')
            self.assertEqual(checked.returncode, 0, checked.stdout + checked.stderr)


@unittest.skipUnless(os.environ.get('WORKTREE_BUILD_CACHE') == '1', 'requires two fresh worktrees and Gradle')
class WorktreeBuildCacheTest(unittest.TestCase):
    def test_real_tasks_have_independent_local_build_caches(self):
        # Each fixture owns its daemon registry even when the caller supplied a
        # Gradle user home. Stop those daemons before removing their worktrees.
        gradle_env = dict(os.environ)
        gradle_env.pop('GRADLE_USER_HOME', None)
        with contextlib.ExitStack() as stack:
            directory = stack.enter_context(tempfile.TemporaryDirectory(prefix='sing-build-cache-', dir=ROOT.parent))
            for name in ('first', 'second'):
                tree = pathlib.Path(directory) / name
                subprocess.run(['git', 'worktree', 'add', '--detach', str(tree), 'HEAD'], cwd=ROOT, check=True)
                stack.callback(subprocess.run, ['git', 'worktree', 'remove', '--force', str(tree)], cwd=ROOT, check=True)
                stack.callback(subprocess.run, ['./gw', '--stop'], cwd=tree, env=gradle_env, check=True, timeout=1800)

            first = pathlib.Path(directory) / 'first'
            second = pathlib.Path(directory) / 'second'
            # Use the actual project's root check and cacheable Pkl evaluation.
            tasks = (':ktlintCheck', ':shared:evaluateAppConfig')
            report = 'shared/build/generated/pkl/appConfig/AppConfig.json'

            def execute(tree, label):
                result = subprocess.run(
                    ['./gw', *tasks, '--build-cache', '--info', '--console=plain'],
                    cwd=tree, env=gradle_env, capture_output=True, text=True, timeout=1800,
                )
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                lines = [line for line in result.stdout.splitlines() if line.startswith('> Task ') or 'local directory build cache' in line]
                print(f'\n{tree} [{label}]\n' + '\n'.join(lines), flush=True)
                self.assertTrue((tree / 'build-cache').is_dir())
                self.assertIn(str(tree / 'build-cache'), result.stdout)
                return result.stdout

            def clear_outputs(tree):
                shutil.rmtree(tree / 'build/intermediates/ktLint')
                shutil.rmtree(tree / 'build/reports/ktlint')
                (tree / report).unlink()

            for tree in (first, second):
                self.assertFalse((tree / 'build-cache').exists())
                initial = execute(tree, 'cold')
                self.assertNotIn('FROM-CACHE', initial)
                subprocess.run(['git', 'check-ignore', 'build-cache/'], cwd=tree, check=True)
                repeated = execute(tree, 'unchanged')
                self.assertIn(':runKtlintCheckOverKotlinScripts UP-TO-DATE', repeated)
                clear_outputs(tree)
                restored = execute(tree, 'outputs removed')
                for task in (':runKtlintCheckOverKotlinScripts', ':ktlintKotlinScriptCheck', ':loadKtlintReporters', ':shared:evaluateAppConfig'):
                    self.assertIn(f'{task} FROM-CACHE', restored)

            original = (first / report).read_bytes()
            self.assertEqual((second / report).read_bytes(), original)
            probe = second / 'scripts/worktree-cache-probe.kt'
            probe.write_text(DEFECT, encoding='utf-8')
            bad = subprocess.run(
                ['./gw', ':ktlintCheck', '--build-cache', '--info', '--console=plain'],
                cwd=second, env=gradle_env, capture_output=True, text=True, timeout=1800,
            )
            self.assertNotEqual(bad.returncode, 0, bad.stdout + bad.stderr)
            self.assertIn(str(probe), bad.stdout + bad.stderr)
            self.assertNotIn(':runKtlintCheckOverKotlinScripts FROM-CACHE', bad.stdout)
            print(f'\n{second} [new invalid Kotlin input] detected {probe.name}', flush=True)
            probe.unlink()
            pkl = second / 'config/app-config/parts/Llm.pkl'
            content = pkl.read_text(encoding='utf-8')
            self.assertIn('"gpt-4o-mini"', content)
            pkl.write_text(content.replace('"gpt-4o-mini"', '"worktree-cache-probe"', 1), encoding='utf-8')
            changed = execute(second, 'changed Pkl input')
            self.assertNotIn(':shared:evaluateAppConfig FROM-CACHE', changed)
            self.assertIn(b'worktree-cache-probe', (second / report).read_bytes())
            self.assertEqual((first / report).read_bytes(), original)

            def git_status(tree):
                return subprocess.check_output(['git', 'status', '--porcelain'], cwd=tree)

            status = git_status(second)
            shutil.rmtree(second / 'build-cache')
            self.assertEqual(git_status(second), status)
            self.assertTrue((first / 'build-cache').is_dir())
            clear_outputs(second)
            rebuilt = execute(second, 'local cache removed')
            self.assertNotIn('FROM-CACHE', rebuilt)
            self.assertIn(b'worktree-cache-probe', (second / report).read_bytes())
            self.assertEqual(git_status(second), status)
            self.assertEqual(git_status(first), b'')
        self.assertFalse(pathlib.Path(directory).exists())
