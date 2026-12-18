"""The full local formatting gate and the explicit-file CLI have distinct owners."""

import os
import pathlib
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
