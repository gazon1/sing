"""Live Gradle controls for the test infrastructure contracts (opt-in)."""

import os
import pathlib
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
WRAPPER = './gradlew' if os.environ.get('CI') else './gw'
sys.path.insert(0, str(ROOT / 'scripts/src'))
sys.path.insert(0, str(ROOT / 'scripts'))
import arch_suite  # noqa: E402
from sgate.gatekit.gradle import (  # noqa: E402
    read_test_outcome,
    read_test_result_manifest,
    read_test_task_model,
    results_in_window,
)


@unittest.skipUnless(os.environ.get('TEST_INFRA_GRADLE') == '1', 'requires the Gradle build')
class GradleTestInfrastructureTest(unittest.TestCase):
    def gradle(self, *args: str, succeeds: bool = True) -> str:
        result = subprocess.run(
            [WRAPPER, '--console=plain', '--configuration-cache', *args],
            cwd=ROOT, capture_output=True, text=True, timeout=900,
        )
        output = result.stdout + result.stderr
        if succeeds:
            self.assertEqual(result.returncode, 0, output)
        else:
            self.assertNotEqual(result.returncode, 0, output)
        return output

    def test_live_contracts_and_source_membership(self):
        args = ('verifyTestMemoryBudget', 'verifyTestExternalInputs', 'writeTestTaskModel')
        self.gradle(*args)
        self.assertIn('Reusing configuration cache', self.gradle(*args))
        model = read_test_task_model(ROOT)
        self.assertIn('shared/src/commonTest/kotlin', model[':shared:jvmTest'].roots)
        self.assertIn('shared/src/commonTest/kotlin', model[':shared:testAndroidHostTest'].roots)
        self.assertEqual(model[':shared:jvmTest'].roots, model[':shared:archTest'].roots)
        self.assertEqual(model[':shared:archTest'].filter_includes, (arch_suite.package() + '.*',))
        self.assertEqual(model[':shared:archTest'].reports, (arch_suite.report_dir(),))
        self.assertIn('desktopApp/src/jvmTest', model[':desktopApp:test'].roots)
        self.assertEqual(model[':androidApp:test'].reports, model[':androidApp:testDebugUnitTest'].reports)
        self.assertEqual(model[':androidApp:connectedDebugAndroidTest'].kind, 'device')
        self.assertIn('androidApp/src/test/kotlin', model[':androidApp:test'].roots)
        self.assertNotIn(':mvi:testAndroidHostTest', model)

    def test_cross_process_classpath_preserves_the_source_set_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            init = pathlib.Path(tmp) / 'classpath.gradle'
            init.write_text('''
import java.lang.reflect.Proxy
import java.lang.reflect.InvocationHandler
import org.gradle.api.internal.file.FileCollectionInternal
import org.gradle.api.tasks.testing.Test

// A FileCollection can expose its unordered Set view in a different order
// from its classpath. Keep the real source-set collection as the delegate.
def reverseSetView = gradle.startParameter.projectProperties.containsKey('reverseClasspathSetView')
gradle.beforeProject { project ->
    if (project.path != ':import-cli') return
    if (reverseSetView) {
        project.pluginManager.withPlugin('java') {
            def sourceSet = project.extensions.getByName('sourceSets').getByName('test')
            def runtime = sourceSet.runtimeClasspath
            sourceSet.runtimeClasspath = Proxy.newProxyInstance(
                FileCollectionInternal.class.classLoader,
                [FileCollectionInternal] as Class[],
                { proxy, method, args ->
                    if (method.name == 'getFiles') {
                        return new LinkedHashSet(runtime.files.toList().reverse())
                    }
                    return method.invoke(runtime, args)
                } as InvocationHandler,
            )
        }
    }
    project.tasks.withType(Test).configureEach { test ->
        if (test.name != 'test') return
        def runtime = project.extensions.getByName('sourceSets').getByName('test').runtimeClasspath
        def expected = runtime.asPath
        def actual = test.systemProperties['synthetic.test.classpath']
        assert expected
        if (reverseSetView) {
            assert runtime.files.collect { it.absolutePath }.join(File.pathSeparator) != expected
        }
        if (actual != expected) {
            throw new GradleException('synthetic.test.classpath differs from runtimeClasspath.asPath')
        }
        assert test.extensions.extraProperties.get('externalTestPath.synthetic.test.classpath') == expected
    }
}
''', encoding='utf-8')
            args = ('verifyTestExternalInputs', '--init-script', str(init))
            self.gradle(*args)
            self.assertIn('Reusing configuration cache', self.gradle(*args))
            # The proxy is a configuration-time control with deliberately
            # independent views. The ordinary invocation above proves cache reuse.
            self.gradle(*args, '-PreverseClasspathSetView=true', '--no-configuration-cache')

    def test_included_build_owns_the_live_verification_tasks(self):
        with tempfile.TemporaryDirectory() as tmp:
            init = pathlib.Path(tmp) / 'ownership.gradle'
            init.write_text('''gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    assert gradle.includedBuilds.any { it.projectDir == rootProject.file('build-logic') }
    assert rootProject.plugins.hasPlugin('sing.test-verification')
    assert rootProject.plugins.hasPlugin('sing.coverage-conventions')
    assert rootProject.allprojects.every { it.plugins.hasPlugin('sing.test-conventions') }
    def expected = [
        verifyTestMemoryBudget: 'com.singularity.build.testing.VerifyTestContract',
        verifyTestExternalInputs: 'com.singularity.build.testing.VerifyTestContract',
        writeTestTaskModel: 'com.singularity.build.testing.WriteTestTaskModel',
        verifyCoverageTaskList: 'com.singularity.build.coverage.VerifyCoverageTaskList',
    ]
    rootProject.tasks.configureEach { task ->
        if (expected.containsKey(task.name)) {
            assert task.class.name.startsWith(expected[task.name])
        }
    }
}
''', encoding='utf-8')
            self.gradle(
                'verifyTestMemoryBudget', 'verifyTestExternalInputs', 'writeTestTaskModel',
                'verifyCoverageTaskList', '--init-script', str(init),
            )


    def test_real_task_overrides_and_undeclared_external_input_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            init = pathlib.Path(tmp) / 'violation.gradle'
            init.write_text('''
gradle.projectsEvaluated {
    if (gradle.rootProject.name != 'singularity-todo') return
    def task = rootProject.project(':tools:unwritten-properties').tasks.named('test').get()
    task.maxHeapSize = '2g'
    task.maxParallelForks = 8
    task.systemProperty('undeclared.external.root', rootProject.file('config').absolutePath)
    task.inputs.dir(rootProject.file('docs'))
    task.systemProperty('sibling.fixture.root', rootProject.file('../external-fixture-corpus').absolutePath)
    def consumer = rootProject.project(':mvi-consumer').tasks.named('jvmTest').get()
    consumer.systemProperty('mvi.consumer.mviSourceRoot', rootProject.file('mvi-consumer/src').absolutePath)
}
''', encoding='utf-8')
            output = self.gradle('verifyTestMemoryBudget', 'verifyTestExternalInputs', '--continue',
                                 '--init-script', str(init), succeeds=False)
            self.assertIn(':tools:unwritten-properties:test: heap 2g, expected 1536m', output)
            self.assertIn('forks exceed budget', output)
            self.assertIn('undeclared.external.root must declare its external input', output)
            self.assertIn('sibling.fixture.root must declare its external input', output)
            self.assertIn('mvi.consumer.mviSourceRoot overrides its declared external test input', output)

    def test_actual_execution_and_reuse_have_distinct_manifest_events(self):
        task = ':tools:unwritten-properties:test'
        with tempfile.TemporaryDirectory() as tmp:
            report = pathlib.Path(tmp) / 'results'
            init = pathlib.Path(tmp) / 'reports.gradle'
            init.write_text(f'''
gradle.projectsEvaluated {{
    if (gradle.rootProject.name != 'singularity-todo') return
    rootProject.project(':tools:unwritten-properties').tasks.named('test').get()
        .reports.junitXml.outputLocation.set(new File('{report.as_posix()}'))
}}
''', encoding='utf-8')
            args = ('--init-script', str(init), task, '--tests', '*UnwrittenPropertyAnalysisTest')
            before = time.time()
            self.gradle(*args)
            first = read_test_result_manifest(report)
            self.assertIsNotNone(first)
            self.assertEqual(first['partial'], 'true')
            self.assertEqual(first['filters'], '*UnwrittenPropertyAnalysisTest')
            self.assertEqual(read_test_outcome(ROOT, task)['outcome'], 'EXECUTED')
            self.assertTrue(results_in_window(ROOT, task, report, before))

            before = time.time()
            output = self.gradle(*args)
            self.assertIn('Reusing configuration cache', output)
            self.assertIn(f'{task} UP-TO-DATE', output)
            self.assertEqual(read_test_result_manifest(report), first)
            self.assertEqual(read_test_outcome(ROOT, task)['outcome'], 'UP-TO-DATE')
            self.assertTrue(results_in_window(ROOT, task, report, before))
            old_report = pathlib.Path(tmp) / 'previous-location'
            old_report.mkdir()
            (old_report / 'run-manifest.properties').write_bytes((report / 'run-manifest.properties').read_bytes())
            self.assertFalse(results_in_window(ROOT, task, old_report, before))

            # A filtered invocation that fails must supersede the older success.
            self.gradle('--init-script', str(init), task, '--tests', 'NoSuchTestClass', succeeds=False)
            self.assertEqual(read_test_outcome(ROOT, task)['outcome'], 'FAILED')
            self.assertFalse(results_in_window(ROOT, task, report, before))

    def test_external_content_invalidates_real_consumer_test(self):
        task = ':mvi-consumer:jvmTest'
        args = (task, '--tests', '*ConsumerApiVisibilityTest')
        self.gradle(*args)
        self.assertIn(f'{task} UP-TO-DATE', self.gradle(*args))
        # This new file is under the consumed source-set root, outside every
        # compiled source directory. The external input alone must invalidate.
        with tempfile.NamedTemporaryFile(dir=ROOT / 'mvi/src', suffix='.kt', mode='w', encoding='utf-8') as probe:
            probe.write('// External test input control\n')
            probe.flush()
            self.gradle(*args)
            self.assertEqual(read_test_outcome(ROOT, task)['outcome'], 'EXECUTED')
        self.gradle(*args)
        self.assertEqual(read_test_outcome(ROOT, task)['outcome'], 'EXECUTED')


if __name__ == '__main__':
    unittest.main()
