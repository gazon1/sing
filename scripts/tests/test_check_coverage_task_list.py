"""Functional controls of the coverage list against the actual Gradle build."""

import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
WRAPPER = './gradlew' if os.environ.get('CI') else './gw'


@unittest.skipUnless(os.environ.get('COVERAGE_MODEL_GRADLE') == '1', 'requires the Gradle build')
class CoverageTaskListTest(unittest.TestCase):
    def gradle(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [WRAPPER, 'verifyCoverageTaskList', '--console=plain', *args],
            cwd=ROOT, capture_output=True, text=True, timeout=900,
        )

    def test_correct_model_and_configuration_cache_reuse(self):
        for _ in range(2):
            result = self.gradle()
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('Reusing configuration cache', result.stdout)
        self.assertIn('Coverage task list: measured', result.stdout)
        measured = next(line for line in result.stdout.splitlines() if line.startswith('Coverage task list: measured'))
        self.assertNotIn(':pro', measured)

    def test_pro_model_measures_the_pro_suite_and_reuses_configuration_cache(self):
        for _ in range(2):
            result = self.gradle('-PwithPro=true')
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('Reusing configuration cache', result.stdout)
        measured = next(line for line in result.stdout.splitlines() if line.startswith('Coverage task list: measured'))
        self.assertIn(':pro:testDebugUnitTest', measured)

    def test_pro_model_rejects_a_missing_pro_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'omit-pro.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    def report = gradle.rootProject.tasks.named('koverReport').get()
    report.setDependsOn(report.dependsOn.findAll { it != ':pro:testDebugUnitTest' })
}
''', encoding='utf-8')
            result = self.gradle('-PwithPro=true', '--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':pro:testDebugUnitTest', result.stdout + result.stderr)

    def test_report_missing_a_measured_dependency_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'omit.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    def report = gradle.rootProject.tasks.named('koverReport').get()
    report.setDependsOn(report.dependsOn.findAll { it != ':adr-core:jvmTest' })
}
''', encoding='utf-8')
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)

    def test_disabled_report_test_task_is_not_measurement(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'disabled.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    gradle.rootProject.project(':adr-core').tasks.named('jvmTest').get().enabled = false
}
''', encoding='utf-8')
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)

    def test_each_shared_suite_must_run(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'suite.gradle'
            for missing, replacement in (
                (':shared:jvmTest', None),
                (':shared:testAndroidHostTest', None),
                (':shared:jvmTest', ':shared:archTest'),
            ):
                with self.subTest(missing=missing, replacement=replacement):
                    init.write_text(f'''
gradle.projectsEvaluated {{
    if (gradle.rootProject.name != 'singularity-todo') return
    def report = gradle.rootProject.tasks.named('koverReport').get()
    report.setDependsOn(report.dependsOn.findAll {{ it != '{missing}' }})
    {f"report.dependsOn('{replacement}')" if replacement else ''}
}}
''', encoding='utf-8')
                    result = self.gradle('--init-script', str(init))
                    self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
                    self.assertIn(missing, result.stdout + result.stderr)

    def test_disabled_xml_report_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'disable-xml.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    gradle.rootProject.tasks.named('koverXmlReport').get().enabled = false
}
''', encoding='utf-8')
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not write the XML report', result.stdout + result.stderr)

    def test_the_actual_kover_exclusions_define_the_denominator(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'exclude.gradle'
            init.write_text('''
gradle.settingsEvaluated { settings ->
    if (settings.rootProject.name != 'singularity-todo') return
    settings.extensions.getByName('kover').skipProjects(':adr-core')
}
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    def report = gradle.rootProject.tasks.named('koverReport').get()
    report.setDependsOn(report.dependsOn.findAll { it != ':adr-core:jvmTest' })
}
''', encoding='utf-8')
            result = self.gradle('--init-script', str(init))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_missing_report_task_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            init = pathlib.Path(directory) / 'missing.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    gradle.rootProject.tasks.named('koverReport').get().setDependsOn([':missing:tests'])
}
''', encoding='utf-8')
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn(':missing', result.stdout + result.stderr)

    def _filter_init(self, directory, name, statement):
        init = pathlib.Path(directory) / name
        init.write_text(f'''
gradle.projectsEvaluated {{
    if (gradle.rootProject.name != 'singularity-todo') return
    def task = gradle.rootProject.project(':adr-core').tasks.named('jvmTest').get()
    {statement}
}}
''', encoding='utf-8')
        return init

    def test_filter_exclude_patterns_does_not_replace_full_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            init = self._filter_init(directory, 'exclude-patterns.gradle',
                                    "task.filter.excludePatterns = ['com.example.FooTest']")
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)

    def test_includes_does_not_replace_full_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            init = self._filter_init(directory, 'includes.gradle',
                                    "task.includes = ['com.example.FooTest']")
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)

    def test_excludes_does_not_replace_full_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            init = self._filter_init(directory, 'excludes.gradle',
                                    "task.excludes = ['com.example.FooTest']")
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)

    def test_filter_include_patterns_does_not_replace_full_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            init = self._filter_init(directory, 'include-patterns.gradle',
                                    "task.filter.includePatterns = ['com.example.FooTest']")
            result = self.gradle('--init-script', str(init))
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('koverReport does not run tests', result.stdout + result.stderr)
            self.assertIn(':adr-core', result.stdout + result.stderr)
