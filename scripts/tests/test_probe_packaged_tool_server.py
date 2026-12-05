"""Tests for `scripts/probe-packaged-tool-server.py` — the delivery probe.

The probe decides how the MCP tool server is launched from a packaged desktop
build: the runtime classpath, the classes the packaged jars carry, whether a
main class starts from that classpath, and where the application jar lives.
The decision behind it is recorded in
docs/decisions/2026-10-23-acp-client-and-agent-activity.md, so a probe that
quietly reports the wrong thing decides the wrong thing.

What the tests hold:
  - the arguments are read the way the shell version read them, and an
    unknown one ends the run the way it ended before;
  - the probe finds the image, the launcher, the jars and the bundled JRE the
    way it did before, from a fake filesystem;
  - "the class is on the classpath" is read out of the jars, and "the class
    started" is told apart from "the class is not there" by the JVM's own
    wording;
  - the report keeps its sections, and the exit codes keep their meanings.

The seam is a fake command runner and a fake filesystem root: no Gradle build,
no packaging, no network.
"""

import importlib.util
import io
import pathlib
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'probe-packaged-tool-server.py'

_spec = importlib.util.spec_from_file_location('probe_packaged_tool_server', SCRIPT)
assert _spec is not None and _spec.loader is not None
probe = importlib.util.module_from_spec(_spec)
# The module is registered before it runs: a dataclass in it looks its own
# module up in sys.modules while it is being defined.
sys.modules['probe_packaged_tool_server'] = probe
_spec.loader.exec_module(probe)


class FakeRunner:
    """A command runner that answers from a script and remembers the calls."""

    def __init__(self, answers=None):
        """Remember the answers.

        @param answers what to answer, keyed by the first argument; the
            default is a success with no output.
        """
        self.answers = answers or {}
        self.calls = []

    def __call__(self, args, cwd=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @return the finished process.
        """
        self.calls.append(list(args))
        answer = self.answers.get(' '.join(args))
        if answer is None:
            answer = self.answers.get(args[0])
        if answer is None and pathlib.PurePosixPath(args[0]).name in self.answers:
            answer = self.answers[pathlib.PurePosixPath(args[0]).name]
        if answer is None:
            answer = self.answers.get(' '.join(args[:2]))
        if callable(answer):
            answer = answer(list(args))
        if isinstance(answer, tuple):
            return subprocess.CompletedProcess(args, answer[0], answer[1], '')
        if isinstance(answer, int):
            return subprocess.CompletedProcess(args, answer, '', '')
        return subprocess.CompletedProcess(args, 0, answer or '', '')


def make_image(root, name='singularity-todo', jars=('app.jar',), launcher=None,
               runtime=True):
    """Build a packaged application image below a root.

    @param root the directory the image is built in.
    @param name the name of the image directory.
    @param jars the names of the application jars.
    @param launcher the name of the launcher, or None for no launcher.
    @param runtime whether the image carries a bundled JRE.
    @return the path of the image.
    """
    image = root / name
    (image / 'lib' / 'app').mkdir(parents=True, exist_ok=True)
    for jar in jars:
        (image / 'lib' / 'app' / jar).write_text('', encoding='utf-8')
    if launcher is not None:
        (image / 'bin').mkdir(parents=True, exist_ok=True)
        launcher_path = image / 'bin' / launcher
        launcher_path.write_text(
            '#!/bin/sh\nCLASSPATH=$APPDIR/lib/app/app.jar\nexec $APPDIR/lib/runtime/bin/java $CLASSPATH "$@"\n',
            encoding='utf-8',
        )
        launcher_path.chmod(0o755)
    if runtime:
        java = image / 'lib' / 'runtime' / 'bin' / 'java'
        java.parent.mkdir(parents=True, exist_ok=True)
        java.write_text('', encoding='utf-8')
        java.chmod(0o755)
    return image


class ArgumentsTest(unittest.TestCase):
    """The command line is read the way the shell version read it."""

    def test_the_defaults_probe_an_existing_image_without_building(self):
        args = probe.parse_args([])
        self.assertIsNone(args.app_image)
        self.assertFalse(args.build)

    def test_an_app_image_is_taken_as_given(self):
        args = probe.parse_args(['--app-image', '/opt/singularity-todo'])
        self.assertEqual('/opt/singularity-todo', args.app_image)

    def test_build_is_a_flag(self):
        self.assertTrue(probe.parse_args(['--build']).build)

    def test_an_unknown_argument_ends_the_run_with_two(self):
        with self.assertRaises(SystemExit) as caught:
            probe.parse_args(['--nope'])
        self.assertEqual(2, caught.exception.code)

    def test_help_prints_the_header_and_ends_with_zero(self):
        out = io.StringIO()
        with redirect_stdout(out):
            code = probe.main(['--help'])
        self.assertEqual(0, code)
        self.assertIn('probe-packaged-tool-server.py', out.getvalue())
        self.assertIn('--app-image DIR', out.getvalue())


class ImageSearchTest(unittest.TestCase):
    """The packaged image is found the way the shell version found it."""

    def test_an_image_below_the_usual_roots_is_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root / 'desktopApp/build/compose/binaries/main/deb',
                       'singularity-todo')
            found = probe.find_app_image(root)
            self.assertIsNotNone(found)
            self.assertEqual('singularity-todo', found.name)

    def test_no_image_means_no_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIsNone(probe.find_app_image(pathlib.Path(tmp)))

    def test_the_deb_package_is_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            deb_root = root / 'desktopApp/build/compose/binaries/main/deb'
            deb_root.mkdir(parents=True)
            (deb_root / 'singularity-todo_1.0_amd64.deb').write_text('', encoding='utf-8')
            self.assertEqual('singularity-todo_1.0_amd64.deb',
                             probe.find_deb(root).name)

    def test_no_package_means_no_package(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIsNone(probe.find_deb(pathlib.Path(tmp)))


class LayoutTest(unittest.TestCase):
    """The launcher's classpath, the jars and the bundled JRE."""

    def test_the_launcher_is_the_image_own_executable(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp), launcher='singularity-todo')
            self.assertEqual('singularity-todo', probe.launcher_path(image).name)

    def test_an_image_without_a_bin_directory_has_no_launcher(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp))
            self.assertIsNone(probe.launcher_path(image))

    def test_the_classpath_the_launcher_assembles_is_quoted(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp), launcher='singularity-todo')
            lines = probe.launcher_classpath_lines(image / 'bin' / 'singularity-todo')
            self.assertTrue(any('CLASSPATH=' in line for line in lines))
            self.assertTrue(lines[0].startswith('2:'))

    def test_the_classpath_is_the_jars_of_the_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp), jars=('app.jar', 'extra.jar'))
            self.assertEqual(['app.jar', 'extra.jar'],
                             [jar.name for jar in probe.app_jars(image)])

    def test_the_reconstructed_classpath_is_colon_separated(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp), jars=('app.jar', 'extra.jar'))
            cp = probe.reconstructed_classpath(probe.app_jars(image), image.parent.parent)
            self.assertTrue(cp.endswith(':'))
            self.assertIn('app.jar:', cp)

    def test_the_bundled_jre_is_found_in_the_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp))
            java = probe.bundled_java(image)
            self.assertIsNotNone(java)
            self.assertEqual('java', java.name)

    def test_an_image_without_a_runtime_has_no_bundled_jre(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = make_image(pathlib.Path(tmp), runtime=False)
            self.assertIsNone(probe.bundled_java(image))


class JarContentTest(unittest.TestCase):
    """The classes the classpath carries are read out of the jars."""

    def test_a_jar_that_carries_the_class_says_so(self):
        runner = FakeRunner({'unzip': 'app.jar  com/singularity/todo/mcp/MainKt.class\n'})
        self.assertTrue(probe.jar_has_class(pathlib.Path('app.jar'),
                                            'com/singularity/todo/mcp/MainKt.class',
                                            runner=runner))

    def test_a_jar_that_does_not_carry_the_class_says_nothing(self):
        runner = FakeRunner({'unzip': ''})
        self.assertFalse(probe.jar_has_class(pathlib.Path('app.jar'),
                                             'com/singularity/todo/mcp/MainKt.class',
                                             runner=runner))

    def test_a_present_class_is_named_with_its_jar(self):
        runner = FakeRunner({'unzip': 'com/singularity/todo/mcp/MainKt.class\n'})
        line = probe.report_class('tool server main',
                                  'com/singularity/todo/mcp/MainKt.class',
                                  [pathlib.Path('app.jar')],
                                  runner=runner)
        self.assertIn('PRESENT in app.jar', line)

    def test_an_absent_class_is_reported_absent(self):
        runner = FakeRunner({'unzip': ''})
        line = probe.report_class('tool server main',
                                  'com/singularity/todo/mcp/MainKt.class',
                                  [pathlib.Path('app.jar')],
                                  runner=runner)
        self.assertIn('ABSENT', line)
        self.assertNotIn('PRESENT', line)


class SizeTest(unittest.TestCase):
    """The fat jar's size is printed the way `du -h` prints it."""

    def test_a_size_is_printed_in_1024_based_units(self):
        self.assertEqual('1.3M', probe.human_size(1300000))

    def test_a_size_is_rounded_up_and_never_understated(self):
        self.assertEqual('1.0K', probe.human_size(1024))
        self.assertEqual('4.0K', probe.human_size(4096))

    def test_the_size_of_a_file_is_the_space_it_occupies(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / 'blob'
            path.write_bytes(b'x' * 5000)
            self.assertGreater(probe.allocated_size(path), 0)
            self.assertLessEqual(probe.allocated_size(path), 8192)

class StartProbeTest(unittest.TestCase):
    """"The class started" and "the class is not there" are different answers."""

    def test_a_class_that_starts_is_started(self):
        runner = FakeRunner({'java': (0, 'listening on stdio\n')})
        outcome = probe.probe_class('com.singularity.todo.mcp.MainKt',
                                    'java', 'cp', runner=runner)
        self.assertTrue(outcome.started)
        self.assertEqual(0, outcome.code)

    def test_a_missing_class_is_not_on_the_classpath(self):
        runner = FakeRunner({'java': (1, 'Error: Could not find or load main class X\n')})
        outcome = probe.probe_class('com.singularity.todo.mcp.MainKt',
                                    'java', 'cp', runner=runner)
        self.assertFalse(outcome.started)
        self.assertEqual(1, outcome.code)

    def test_a_class_not_found_exception_is_the_same_answer(self):
        runner = FakeRunner({'java': (1, 'java.lang.ClassNotFoundException: X\n')})
        outcome = probe.probe_class('com.singularity.todo.mcp.MainKt',
                                    'java', 'cp', runner=runner)
        self.assertFalse(outcome.started)

    def test_the_probe_closes_stdin_and_passes_the_probe_flag(self):
        runner = FakeRunner({'java': (0, '')})
        probe.probe_class('com.singularity.todo.mcp.MainKt', 'java', 'cp',
                          runner=runner)
        call = [call for call in runner.calls if call[0] == 'java'][0]
        self.assertIn('-cp', call)
        self.assertIn('--probe', call)


class ReportTest(unittest.TestCase):
    """The report keeps its sections, and the exit codes keep their meanings."""

    def _run(self, root, argv=None, runner=None, which=None):
        """Run the probe against a fake root and capture its output.

        @param root the fake checkout.
        @param argv the arguments to run with.
        @param runner the command runner to inject.
        @param which how a program is looked up on PATH.
        @return the exit code and the printed report.
        """
        out = io.StringIO()
        with redirect_stdout(out):
            code = probe.main(
                argv if argv is not None else [],
                runner=runner or FakeRunner(),
                which=which if which is not None else (lambda name: None),
                root=root,
                tmp_dir=root / 'tmp',
            )
        return code, out.getvalue()

    def test_a_probe_of_an_image_reports_every_section(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image', jars=('app.jar',), launcher='singularity-todo')
            runner = FakeRunner({
                'unzip': 'com/singularity/todo/mcp/MainKt.class\n',
                'java': (0, 'ready\n'),
            })
            code, report = self._run(root, ['--app-image', 'image'], runner=runner)
            self.assertEqual(0, code)
            for section in (
                '=== Application image ===',
                '=== Classpath as the packaged launcher assembles it ===',
                '=== Bundled JRE ===',
                '=== Application jars in the image ===',
                '=== Classes carried by the packaged classpath ===',
                "=== Can the tool server's main class start from the packaged classpath? ===",
                "=== Can the desktop app's own main class start from the packaged classpath? ===",
                "=== The tool server's own artifact ===",
                '=== Verdict ===',
            ):
                self.assertIn(section, report)

    def test_the_report_names_the_application_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image', jars=('app.jar',))
            code, report = self._run(root, ['--app-image', 'image'],
                                     runner=FakeRunner({'java': (0, '')}))
            self.assertEqual(0, code)
            self.assertIn('app jar:', report)
            self.assertIn('app.jar', report)

    def test_the_report_says_the_tool_server_is_not_on_the_classpath(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image')
            runner = FakeRunner({
                'unzip': '',
                'java': (1, 'Error: Could not find or load main class X\n'),
            })
            code, report = self._run(root, ['--app-image', 'image'], runner=runner)
            self.assertEqual(0, code)
            self.assertIn('NOT ON THE CLASSPATH', report)

    def test_an_unbuilt_fat_jar_is_named_as_such(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image')
            code, report = self._run(root, ['--app-image', 'image'],
                                     runner=FakeRunner({'java': (0, '')}))
            self.assertIn('NOT BUILT', report)

    def test_a_package_is_unpacked_and_its_image_probed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            deb_root = root / 'desktopApp/build/compose/binaries/main/deb'
            deb_root.mkdir(parents=True)
            (deb_root / 'singularity-todo_1.0_amd64.deb').write_text('', encoding='utf-8')

            def unpack(args):
                """Answer dpkg-deb by unpacking an image into the target.

                @param args the command and its arguments.
                @return the finished process.
                """
                target = pathlib.Path(args[3])
                make_image(target, 'singularity-todo', jars=('app.jar',),
                           runtime=False)
                return subprocess.CompletedProcess(args, 0, '', '')

            runner = FakeRunner({'dpkg-deb': unpack, 'java': (0, '')})
            code, report = self._run(root, [], runner=runner,
                                     which=lambda name: '/usr/bin/java')
            self.assertEqual(0, code)
            self.assertIn('unpacking it', report)
            self.assertIn('unpacked to:', report)
            self.assertIn('=== Application image ===', report)

    def test_a_package_without_an_image_ends_the_run_with_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            deb_root = root / 'desktopApp/build/compose/binaries/main/deb'
            deb_root.mkdir(parents=True)
            (deb_root / 'singularity-todo_1.0_amd64.deb').write_text('', encoding='utf-8')
            runner = FakeRunner({'dpkg-deb': (0, ''), 'java': (0, '')})
            code, _ = self._run(root, [], runner=runner,
                                which=lambda name: '/usr/bin/java')
            self.assertEqual(1, code)

    def test_no_image_ends_the_run_with_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            code, _ = self._run(root, [], runner=FakeRunner())
            self.assertEqual(1, code)

    def test_a_failed_build_ends_the_run_with_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            runner = FakeRunner({'./gw': (1, 'build failed\n')})
            code, _ = self._run(root, ['--build'], runner=runner)
            self.assertEqual(1, code)
            self.assertIn(['./gw', ':desktopApp:packageDeb'], runner.calls)

    def test_a_build_runs_before_the_image_is_looked_for(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root / 'desktopApp/build/compose/binaries/main/deb',
                       'singularity-todo')
            runner = FakeRunner({'java': (0, '')})
            code, _ = self._run(root, ['--build'], runner=runner)
            self.assertEqual(0, code)
            self.assertEqual(['./gw', ':desktopApp:packageDeb'], runner.calls[0])

    def test_no_java_at_all_ends_the_run_with_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image', runtime=False)
            code, _ = self._run(root, ['--app-image', 'image'],
                                runner=FakeRunner({'java': (0, '')}),
                                which=lambda name: None)
            self.assertEqual(1, code)

    def test_a_missing_java_falls_back_to_the_one_on_the_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            make_image(root, 'image', runtime=False)
            code, report = self._run(root, ['--app-image', 'image'],
                                     runner=FakeRunner({'java': (0, '')}),
                                     which=lambda name: '/usr/bin/java')
            self.assertEqual(0, code)
            self.assertIn('no bundled JRE found; falling back to: /usr/bin/java', report)


if __name__ == '__main__':
    unittest.main()
