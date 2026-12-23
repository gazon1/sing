"""Real pinned Gradle cache and run-manifest contracts in isolated homes (#3633, #3830)."""

from __future__ import annotations

import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
GRADLE_ENV = 'GRADLE_CACHE_CONTRACT'

# Built-in Gradle APIs only: no plugin portal, Maven dependencies or Android SDK.
BUILD = '''
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test

@CacheableTask
abstract class CopyFixture extends DefaultTask {
    @InputFile @PathSensitive(PathSensitivity.RELATIVE)
    abstract RegularFileProperty getSourceFile()

    @OutputFile
    abstract RegularFileProperty getDestinationFile()

    @TaskAction
    void copyBytes() {
        destinationFile.get().asFile.bytes = sourceFile.get().asFile.bytes
    }
}

tasks.register('copyFixture', CopyFixture) {
    sourceFile.set(layout.projectDirectory.file('input.txt'))
    destinationFile.set(layout.buildDirectory.file('output.txt'))
}

// A Test task without a test framework keeps the fixture dependency-free; the
// override still exercises Gradle's real Test-task up-to-date and output contract.
abstract class ManifestFixtureTest extends Test {
    @OutputFile
    abstract RegularFileProperty getExecutionMarker()

    @TaskAction
    void executeTests() {
        def marker = executionMarker.get().asFile
        marker.parentFile.mkdirs()
        marker.text = "executed ${System.currentTimeMillis()}\\n"
    }
}

tasks.register('manifestFixture', ManifestFixtureTest) {
    testClassesDirs = files('fixture-classes')
    classpath = files()
    scanForTestClasses = false
    failOnNoDiscoveredTests = false
    binaryResultsDirectory = layout.buildDirectory.dir("test-results/$name/binary")
    reports.junitXml.outputLocation = layout.buildDirectory.dir("test-results/$name")
    reports.html.outputLocation = layout.buildDirectory.dir("reports/tests/$name")
    executionMarker.set(layout.buildDirectory.file('executed.txt'))
}

tasks.withType(Test).configureEach {
    def runDir = layout.buildDirectory.dir("test-results/$name")
    def selectedPopulation = project.findProperty('test.population')?.toString() ?: ""
    def selectedTags = project.findProperty('test.tags')?.toString() ?: ""
    inputs.property('runManifest.population', selectedPopulation)
    inputs.property('runManifest.tags', selectedTags)
    outputs.doNotCacheIf('Test reports and run manifests are fresh-execution evidence') { true }
    doLast {
        def filters = filter.includePatterns
        def partial = !filters.isEmpty()
        def directory = runDir.get().asFile
        directory.mkdirs()
        new File(directory, 'run-manifest.properties').text = """# Written by the fixture.
task=${name}
partial=${partial}
filters=${filters.join(',')}
population=${selectedPopulation}
tags=${selectedTags}
executedClasses=0
finishedAt=${System.currentTimeMillis()}
"""
    }
}
'''


@unittest.skipUnless(os.environ.get(GRADLE_ENV) == '1', f'set {GRADLE_ENV}=1 to run real Gradle')
class GradleCacheContractTest(unittest.TestCase):
    """Populate, restore, invalidate and bypass the same local cache."""

    def isolated_environment(self, sandbox: pathlib.Path) -> tuple[dict[str, str], pathlib.Path]:
        home = sandbox / 'home'
        shared = home / '.gradle'
        shared.mkdir(parents=True)
        env = dict(os.environ)
        # Both the wrapper and daemon must use temporary user homes. Do not
        # inherit developer/CI JVM options, init scripts or cache settings.
        for name in ('GRADLE_USER_HOME', 'GRADLE_OPTS', 'JAVA_OPTS', 'JDK_JAVA_OPTIONS',
                     '_JAVA_OPTIONS', 'GW_SKIP_HEAVY', 'GW_GRADLEW_ENTRY', 'GW_AUTO_GRADLE_HOME',
                     'GRADLE_ENCRYPTION_KEY', 'GRADLE_RO_DEP_CACHE'):
            env.pop(name, None)
        env.update(HOME=str(home), JAVA_TOOL_OPTIONS=f'-Duser.home={home}')
        # Resolve the local semaphore in the real checkout. A mise shim
        # cannot select its pinned executable from the temporary project.
        mise = shutil.which('mise')
        if not env.get('CI') and mise:
            resolved = subprocess.run([mise, 'which', 'heavy'], cwd=ROOT,
                                      capture_output=True, text=True, timeout=15)
            if resolved.returncode == 0 and resolved.stdout.strip():
                env['PATH'] = str(pathlib.Path(resolved.stdout.strip()).parent) + os.pathsep + env['PATH']
        return env, shared

    def read_manifest(self, project: pathlib.Path) -> dict[str, str]:
        path = project / 'build/test-results/manifestFixture/run-manifest.properties'
        fields = {}
        for line in path.read_text(encoding='utf-8').splitlines():
            if line and not line.startswith('#') and '=' in line:
                key, _, value = line.partition('=')
                fields[key] = value
        return fields

    def read_marker_ms(self, project: pathlib.Path) -> int:
        text = (project / 'build/executed.txt').read_text(encoding='utf-8').split()
        self.assertEqual('executed', text[0])
        return int(text[1])

    def assert_task_ran(self, output: str) -> None:
        self.assertRegex(output, r'(?m)^> Task :manifestFixture\s*$')
        self.assertNotIn('FROM-CACHE', output)

    def test_cross_worktree_cache_and_private_keystores(self):
        with tempfile.TemporaryDirectory(prefix='gradle-cache-contract-') as tmp:
            sandbox = pathlib.Path(tmp)
            env, shared = self.isolated_environment(sandbox)
            projects = [self.create_project(sandbox / name) for name in ('first', 'second')]
            first, second = projects
            bootstrap = self.create_project(sandbox / 'bootstrap')
            # Only provisioning the pinned distribution may access the network.
            version_output = self.gradle(bootstrap, shared, env, '--version', offline=False)
            version = re.search(r'^Gradle (\S+)$', version_output, re.MULTILINE)
            self.assertIsNotNone(version, version_output)
            gradle_version = version.group(1)
            # Initialise Gradle's own shared cache directories, just as an existing
            # developer Gradle home has them. No fixture task has run yet.
            self.gradle(bootstrap, shared, env, 'help')
            shared_cache = shared / 'caches' / 'build-cache-1'
            self.assertTrue(shared_cache.is_dir(), 'Gradle did not initialise its local Build Cache')

            homes = [self.setup_home(project, env) for project in projects]
            first_home, second_home = homes
            expected = b'first input\n'
            self.assert_executed(self.gradle(first, first_home, env, 'copyFixture'))
            self.assertEqual(expected, (first / 'build/output.txt').read_bytes())
            restored = self.gradle(second, second_home, env, 'copyFixture')
            self.assertIn('> Task :copyFixture FROM-CACHE', restored)
            self.assertEqual(expected, (second / 'build/output.txt').read_bytes())

            changed = b'changed input\n'
            (second / 'input.txt').write_bytes(changed)
            self.assert_executed(self.gradle(second, second_home, env, 'copyFixture'))
            self.assertEqual(changed, (second / 'build/output.txt').read_bytes())

            # With the task output absent and caching disabled, Gradle must
            # regenerate the same bytes even though the original entry exists.
            (first / 'build/output.txt').unlink()
            self.assert_executed(self.gradle(first, first_home, env, 'copyFixture', '--no-build-cache'))
            self.assertEqual(expected, (first / 'build/output.txt').read_bytes())

            keystores = []
            registries = []
            for private in homes:
                cache = private / 'caches' / shared_cache.name
                self.assertTrue(cache.is_symlink())
                self.assertEqual(shared_cache.resolve(), cache.resolve())
                keystore = private / 'caches' / gradle_version / 'cc-keystore'
                self.assertTrue(keystore.is_dir())
                self.assertFalse(keystore.is_symlink())
                self.assertTrue(any(keystore.iterdir()), f'no configuration-cache keystore in {keystore}')
                keystores.append(keystore.resolve())
                registry = private / 'daemon' / gradle_version / 'registry.bin'
                self.assertTrue(registry.is_file())
                registries.append(registry.resolve())
            self.assertNotEqual(*keystores)
            self.assertNotEqual(*registries)
            self.assertFalse(keystores[0].is_relative_to(shared))
            self.assertFalse(keystores[1].is_relative_to(shared))

    def test_manifest_selection_inputs_rerun_without_filter_changes(self):
        """Real Gradle Test task: selection properties invalidate UP-TO-DATE."""
        with tempfile.TemporaryDirectory(prefix='gradle-manifest-contract-') as tmp:
            sandbox = pathlib.Path(tmp)
            env, shared = self.isolated_environment(sandbox)
            project = self.create_project(sandbox / 'manifest')
            bootstrap = self.create_project(sandbox / 'bootstrap')
            version_output = self.gradle(bootstrap, shared, env, '--version', offline=False)
            version = re.search(r'^Gradle (\S+)$', version_output, re.MULTILINE)
            self.assertIsNotNone(version, version_output)
            self.gradle(bootstrap, shared, env, 'help')
            home = self.setup_home(project, env)

            before = int(time.time() * 1000)
            first_output = self.gradle(
                project, home, env, 'manifestFixture',
                '-Ptest.population=fast', '-Ptest.tags=fast',
            )
            after = int(time.time() * 1000)
            self.assert_task_ran(first_output)
            first = self.read_manifest(project)
            first_finished = int(first['finishedAt'])
            first_marker = self.read_marker_ms(project)
            self.assertEqual('fast', first['population'])
            self.assertEqual('fast', first['tags'])
            self.assertEqual('false', first['partial'])
            self.assertEqual('', first.get('filters', ''))
            self.assertGreaterEqual(first_finished, before)
            self.assertLessEqual(first_finished, after)
            self.assertGreaterEqual(first_marker, before)
            self.assertLessEqual(first_marker, after)
            self.assertGreaterEqual(first_finished, first_marker)

            up_to_date = self.gradle(
                project, home, env, 'manifestFixture',
                '-Ptest.population=fast', '-Ptest.tags=fast',
            )
            self.assertIn('> Task :manifestFixture UP-TO-DATE', up_to_date)
            self.assertEqual(first_finished, int(self.read_manifest(project)['finishedAt']))
            self.assertEqual(first_marker, self.read_marker_ms(project))

            # The fixture's JUnit filters stay empty in every run, so only the
            # run-manifest selection inputs can invalidate the task.
            before = int(time.time() * 1000)
            population_output = self.gradle(
                project, home, env, 'manifestFixture',
                '-Ptest.population=full', '-Ptest.tags=fast',
            )
            after = int(time.time() * 1000)
            self.assert_task_ran(population_output)
            population = self.read_manifest(project)
            population_finished = int(population['finishedAt'])
            population_marker = self.read_marker_ms(project)
            self.assertEqual('full', population['population'])
            self.assertEqual('fast', population['tags'])
            self.assertEqual('false', population['partial'])
            self.assertEqual('', population.get('filters', ''))
            self.assertGreater(population_finished, first_finished)
            self.assertGreater(population_marker, first_marker)
            self.assertGreaterEqual(population_finished, before)
            self.assertLessEqual(population_finished, after)
            self.assertGreaterEqual(population_marker, before)
            self.assertLessEqual(population_marker, after)
            self.assertGreaterEqual(population_finished, population_marker)

            before = int(time.time() * 1000)
            tags_output = self.gradle(
                project, home, env, 'manifestFixture',
                '-Ptest.population=full', '-Ptest.tags=slow',
            )
            after = int(time.time() * 1000)
            self.assert_task_ran(tags_output)
            tags = self.read_manifest(project)
            tags_finished = int(tags['finishedAt'])
            tags_marker = self.read_marker_ms(project)
            self.assertEqual('full', tags['population'])
            self.assertEqual('slow', tags['tags'])
            self.assertEqual('false', tags['partial'])
            self.assertEqual('', tags.get('filters', ''))
            self.assertGreater(tags_finished, population_finished)
            self.assertGreater(tags_marker, population_marker)
            self.assertGreaterEqual(tags_finished, before)
            self.assertLessEqual(tags_finished, after)
            self.assertGreaterEqual(tags_marker, before)
            self.assertLessEqual(tags_marker, after)
            self.assertGreaterEqual(tags_finished, tags_marker)

    def create_project(self, project: pathlib.Path) -> pathlib.Path:
        project.mkdir()
        for name in ('gw', 'gradlew', 'gradle/wrapper/gradle-wrapper.jar',
                     'gradle/wrapper/gradle-wrapper.properties', 'scripts/setup-gradle-home.py'):
            destination = project / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, destination)
        (project / 'settings.gradle').write_text("rootProject.name = 'cache-contract'\n")
        (project / 'build.gradle').write_text(BUILD)
        (project / 'fixture-classes').mkdir()
        (project / 'fixture-classes' / 'PlaceholderTest.class').write_text('placeholder\n')
        properties = (ROOT / 'gradle.properties').read_text().splitlines()
        cache_policy = ['org.gradle.caching=true', 'org.gradle.configuration-cache=true',
                        'org.gradle.configuration-cache.problems=fail']
        for setting in cache_policy:
            self.assertIn(setting, properties)
        (project / 'gradle.properties').write_text('\n'.join([
            *cache_policy, 'org.gradle.jvmargs=-Xmx512m', 'org.gradle.workers.max=1', '',
        ]))
        (project / 'input.txt').write_bytes(b'first input\n')
        return project

    def setup_home(self, project: pathlib.Path, env: dict[str, str]) -> pathlib.Path:
        result = subprocess.run(
            [sys.executable, str(project / 'scripts/setup-gradle-home.py')], cwd=project, env=env,
            capture_output=True, text=True, timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        private = pathlib.Path(result.stdout.strip())
        self.assertEqual(project / '.gradle-user-home', private)
        return private

    def gradle(self, project: pathlib.Path, home: pathlib.Path, env: dict[str, str],
               *args: str, offline: bool = True) -> str:
        invocation = [str(project / 'gw'), '--no-daemon', '--console=plain']
        if offline:
            invocation.append('--offline')
        process = subprocess.Popen(
            [*invocation, *args], cwd=project, env=dict(env, GRADLE_USER_HOME=str(home)),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True,
        )
        # CI bypasses local admission. A local fixture may legitimately wait
        # for gw's 30-minute queue before the same five-minute build budget.
        timeout = 300 if env.get('CI') else 1800 + 300
        try:
            output, _ = process.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            # Signal the launcher and client together, so a forcibly stopped
            # heavy holder cannot leave a Gradle build running without its slot.
            os.killpg(process.pid, signal.SIGTERM)
            try:
                output, _ = process.communicate(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                output, _ = process.communicate()
            self.fail(f'Gradle fixture timed out: {output}')
        self.assertEqual(0, process.returncode, output)
        return output

    def assert_executed(self, output: str) -> None:
        self.assertRegex(output, r'(?m)^> Task :copyFixture\s*$')
        self.assertNotIn('> Task :copyFixture FROM-CACHE', output)
        self.assertNotIn('> Task :copyFixture UP-TO-DATE', output)
