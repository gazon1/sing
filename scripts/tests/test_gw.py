"""The local Gradle launcher holds a single machine-wide heavy slot (#3829)."""

import json
import os
import pathlib
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import tomllib
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
HEAVY_CONTRACT = 'GRADLE_HEAVY_CONTRACT'
# The production gw may legitimately queue for 30 minutes. The stubs need
# seconds once admitted, but a busy host must not turn the queue into a failure.
# CI's isolated static job has no other local Gradle clients.
ADMITTED_CLIENT_TIMEOUT = 60 if os.environ.get('CI') else 1800 + 60

# Stand in for a Gradle client. Independent files give the observed execution
# intervals without introducing another lock or relying on scheduling order.
CLIENT = '''
import json, os, pathlib, subprocess, sys, time
output = pathlib.Path(sys.argv[1])
slot = os.environ.get('HEAVY_SLOT')
start = time.monotonic_ns()
output.with_suffix('.ready').write_text(str(os.getpid()))
if len(sys.argv) > 2 and sys.argv[2] == 'nested':
    subprocess.run([sys.argv[3], str(output.with_suffix('.nested'))], check=True)
else:
    time.sleep(float(sys.argv[2]) if len(sys.argv) > 2 else 0.5)
output.write_text(json.dumps([start, time.monotonic_ns(), slot, os.environ.get('GRADLE_USER_HOME')]))
sys.exit(7 if len(sys.argv) > 3 and sys.argv[3] == 'fail' else 0)
'''


class GradleLauncherTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.heavy_dir = None
        if os.environ.get(HEAVY_CONTRACT) == '1':
            # CI installs mise shims. Resolve the pinned executable in the real
            # checkout before the fixture changes cwd or HOME, where a shim
            # would have no mise.toml to select its version.
            binary = shutil.which('heavy')
            mise = shutil.which('mise')
            if mise:
                resolved = subprocess.run([mise, 'which', 'heavy'], cwd=ROOT,
                                          capture_output=True, text=True, timeout=15)
                if resolved.returncode == 0 and resolved.stdout.strip():
                    binary = resolved.stdout.strip()
            if not binary:
                raise RuntimeError('heavy is required for the launcher contract tests')
            version = subprocess.check_output([binary, '--version'], cwd=ROOT, text=True, timeout=15)
            pin = tomllib.loads((ROOT / 'mise.toml').read_text())['tools']['github:mokevnin/heavy']
            if version.strip() != f'heavy {pin}':
                raise RuntimeError(f'expected heavy {pin}, got {version.strip()}')
            cls.heavy_dir = str(pathlib.Path(binary).parent)

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='gw-contract-')
        self.addCleanup(temporary.cleanup)
        self.root = pathlib.Path(temporary.name)
        self.env = dict(os.environ)
        for key in ('CI', 'HEAVY_HELD', 'HEAVY_SLOT', 'GW_HEAVY_WRAPPED',
                    'GW_GRADLEW_ENTRY', 'GW_SKIP_HEAVY', 'GW_AUTO_GRADLE_HOME',
                    'HEAVY_NO_SKIP_CI', 'HEAVY_LOG'):
            self.env.pop(key, None)
        self.env['GRADLE_USER_HOME'] = str(self.root / 'unused-gradle-home')
        if self.heavy_dir:
            self.env['PATH'] = self.heavy_dir + os.pathsep + self.env['PATH']

    def project(self, name: str) -> pathlib.Path:
        project = self.root / name
        project.mkdir()
        shutil.copy2(ROOT / 'gw', project / 'gw')
        (project / 'scripts').mkdir()
        shutil.copy2(ROOT / 'scripts/setup-gradle-home.py', project / 'scripts/setup-gradle-home.py')
        client = project / 'gradlew'
        client.write_text(f'#!{sys.executable}\n' + CLIENT)
        client.chmod(0o755)
        return project

    def run_client(self, project: pathlib.Path, output: pathlib.Path, env: dict[str, str],
                   timeout: int = 15):
        return subprocess.run([str(project / 'gw'), str(output)], cwd=project,
                              env=env, capture_output=True, text=True, timeout=timeout)

    def fake_identity_env(self, identity: str) -> tuple[dict[str, str], pathlib.Path]:
        bin_dir = self.root / f'bin-{identity.replace("/", "-")}'
        bin_dir.mkdir()
        fake_id = bin_dir / 'id'
        fake_id.write_text(f'#!/bin/sh\nprintf "%s\\n" "{identity}"\n')
        fake_id.chmod(0o755)
        env = dict(self.env, PATH=str(bin_dir) + os.pathsep + self.env['PATH'])
        return env, pathlib.Path('/tmp') / f'singularity-heavy-{identity}'

    def cleanup_pool(self, identity: str) -> None:
        path = pathlib.Path('/tmp') / f'singularity-heavy-{identity}'
        if path.is_symlink() or path.is_file():
            path.unlink(missing_ok=True)
        elif path.is_dir():
            shutil.rmtree(path, ignore_errors=True)
        parent = path.parent
        if parent.name.startswith('singularity-heavy-gw-test-') and parent.is_dir():
            shutil.rmtree(parent, ignore_errors=True)

    def test_missing_heavy_fails_closed_but_ci_and_explicit_opt_out_work(self):
        project = self.project('worktree')
        empty_path = self.root / 'bin'
        empty_path.mkdir()
        for name in ('bash', 'dirname', 'id'):
            (empty_path / name).symlink_to(shutil.which(name))
        env = dict(self.env, PATH=str(empty_path))
        output = self.root / 'result'
        refused = self.run_client(project, output, env)
        self.assertNotEqual(0, refused.returncode)
        self.assertIn('heavy is required', refused.stderr)
        self.assertFalse(output.exists())
        for setting in ({'CI': 'true'}, {'GW_SKIP_HEAVY': '1'}):
            result = self.run_client(project, output, dict(env, **setting))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIsNone(json.loads(output.read_text())[2])
            if 'GW_SKIP_HEAVY' in setting:
                self.assertIn('running without the local semaphore', result.stderr)
            output.unlink()

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_existing_pool_directory_is_accepted_and_repaired(self):
        project = self.project('pool-directory')
        identity = f'gw-test-{os.getpid()}-existing'
        env, pool_dir = self.fake_identity_env(identity)
        self.addCleanup(self.cleanup_pool, identity)
        pool_dir.mkdir(mode=0o700)
        output = self.root / 'result'
        for mode in (0o700, 0o755):
            pool_dir.chmod(mode)
            result = self.run_client(project, output, env, timeout=ADMITTED_CLIENT_TIMEOUT)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(0o700, pool_dir.stat().st_mode & 0o777)
            self.assertTrue(output.exists())
            output.unlink()

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_unusable_pool_directory_fails_before_the_client_starts(self):
        project = self.project('pool-unusable')
        for name in ('file', 'symlink', 'missing-parent'):
            identity = f'gw-test-{os.getpid()}-{name}'
            if name == 'missing-parent':
                identity += '/child'
            env, pool_dir = self.fake_identity_env(identity)
            self.addCleanup(self.cleanup_pool, identity)
            if name == 'file':
                pool_dir.write_text('not a directory')
            elif name == 'symlink':
                target = self.root / 'pool-target'
                target.mkdir()
                pool_dir.symlink_to(target)
            output = self.root / f'{name}-must-not-run'
            result = self.run_client(project, output, env, timeout=10)
            self.assertNotEqual(0, result.returncode, name)
            self.assertIn('cannot use private semaphore directory', result.stderr, name)
            self.assertFalse(output.exists(), name)
            self.assertFalse(output.with_suffix('.ready').exists(), name)

    def test_bare_posix_wrapper_delegates_to_gw_locally(self):
        project = self.project('worktree')
        shutil.copy2(ROOT / 'gradlew', project / 'gradlew')
        (project / 'gw').write_text('#!/bin/bash\nprintf "%s\\n" "$@"\n')
        result = subprocess.run([str(project / 'gradlew'), ':shared:jvmTest', '--tests', 'A B'],
                                env=dict(self.env, GW_GRADLEW_ENTRY=str(self.root / 'another-worktree')),
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([':shared:jvmTest', '--tests', 'A B'], result.stdout.splitlines())

    def test_launcher_only_changes_select_the_ci_regression_tests(self):
        workflow = yaml.safe_load((ROOT / '.github/workflows/ci.yml').read_text())
        changes = workflow['jobs']['changes']
        filter_step = next(step for step in changes['steps'] if step.get('id') == 'filter')
        filters = yaml.safe_load(filter_step['with']['filters'])
        self.assertIn('gw', filters['gates'])
        self.assertIn('gradlew', filters['gates'])
        self.assertIn('gradlew', filters['build'])
        self.assertIn("needs.changes.outputs.gates == 'true'", workflow['jobs']['static']['if'])

    def test_failed_home_setup_does_not_launch_gradle_with_the_default_home(self):
        project = self.project('worktree')
        setup = project / 'scripts/setup-gradle-home.py'
        setup.write_text('#!/bin/bash\nexit 4\n')
        env = dict(self.env, GW_SKIP_HEAVY='1')
        env.pop('GRADLE_USER_HOME')
        output = self.root / 'must-not-run'
        result = self.run_client(project, output, env)
        self.assertEqual(4, result.returncode, result.stderr)
        self.assertFalse(output.exists())

    def test_direnv_home_is_reassigned_for_another_worktree(self):
        outer = self.project('outer')
        inner = self.project('inner')
        shutil.copy2(ROOT / '.envrc', outer / '.envrc')
        env = dict(self.env, GW_SKIP_HEAVY='1', HOME=str(self.root))
        env['PATH'] = str(pathlib.Path(sys.executable).parent) + os.pathsep + env['PATH']
        env.pop('GRADLE_USER_HOME')
        result_path = self.root / 'result'
        result = subprocess.run(
            ['bash', '-c', 'source .envrc && exec "$@"', 'direnv-fixture',
             str(inner / 'gw'), str(result_path)], cwd=outer, env=env,
            capture_output=True, text=True, timeout=15,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((outer / '.gradle-user-home').is_dir())
        self.assertEqual(str(inner / '.gradle-user-home'), json.loads(result_path.read_text())[3])

        (outer / 'scripts/setup-gradle-home.py').write_text('#!/bin/bash\nexit 4\n')
        result_path.unlink()
        failed = subprocess.run(
            ['bash', '-c', 'source .envrc && exec "$@"', 'direnv-fixture',
             str(inner / 'gw'), str(result_path)], cwd=outer, env=env,
            capture_output=True, text=True, timeout=15,
        )
        self.assertNotEqual(0, failed.returncode, failed.stderr)
        self.assertFalse(result_path.exists())

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_independent_worktrees_share_slots_with_distinct_tmpdirs(self):
        projects = [self.project(f'worktree-{i}') for i in range(6)]
        status = subprocess.run([str(projects[0] / 'gw'), '--heavy-status'], env=self.env,
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(0, status.returncode, status.stderr)
        self.assertRegex(status.stdout, r'(?m)^slot 0:')
        self.assertRegex(status.stdout, r'(?m)^slot 1:')
        self.assertNotRegex(status.stdout, r'(?m)^slot 2:')
        processes = []
        for project in projects:
            tmpdir = project / 'scratch'
            tmpdir.mkdir()
            env = dict(self.env, TMPDIR=str(tmpdir), HEAVY_DIR=str(tmpdir),
                       HEAVY_POOL='unrelated', HEAVY_SLOTS='99', HEAVY_ON_TIMEOUT='run',
                       HEAVY_HELD='unrelated', HEAVY_SLOT='98', GW_HEAVY_WRAPPED='1',
                       GRADLE_USER_HOME=str(project / '.gradle-user-home'))
            processes.append(subprocess.Popen(
                [str(project / 'gw'), str(project / 'result')], cwd=project, env=env,
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            ))
        try:
            intervals = []
            for project, process in zip(projects, processes):
                stdout, stderr = process.communicate(timeout=ADMITTED_CLIENT_TIMEOUT)
                self.assertEqual(0, process.returncode, stdout + stderr)
                start, end, slot, gradle_home = json.loads((project / 'result').read_text())
                self.assertIn(slot, ('0', '1'))
                self.assertEqual(str(project / '.gradle-user-home'), gradle_home)
                intervals.append((start, end))
            peak = max(sum(start <= instant < end for start, end in intervals)
                       for instant, _ in intervals)
            self.assertLessEqual(peak, 2, intervals)
        finally:
            for process in processes:
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=10)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_nested_and_failed_invocations_release_the_slot(self):
        outer = self.project('outer')
        inner = self.project('inner')
        result_path = self.root / 'result'
        env = dict(self.env, HEAVY_HELD='singularity-gradle', HEAVY_SLOT='99', HOME=str(self.root))
        env['PATH'] = str(pathlib.Path(sys.executable).parent) + os.pathsep + env['PATH']
        env.pop('GRADLE_USER_HOME')
        result = subprocess.run([str(outer / 'gw'), str(result_path), 'nested', str(inner / 'gw')],
                                cwd=outer, env=env, capture_output=True, text=True,
                                timeout=ADMITTED_CLIENT_TIMEOUT)
        self.assertEqual(0, result.returncode, result.stderr)
        outer_slot = json.loads(result_path.read_text())[2]
        inner_slot = json.loads(result_path.with_suffix('.nested').read_text())[2]
        self.assertIn(outer_slot, ('0', '1'))
        self.assertEqual(outer_slot, inner_slot)
        self.assertEqual(str(outer / '.gradle-user-home'), json.loads(result_path.read_text())[3])
        self.assertEqual(str(inner / '.gradle-user-home'), json.loads(result_path.with_suffix('.nested').read_text())[3])
        self.assertEqual(1, result.stderr.count('gw: pool singularity-gradle'))
        failed = subprocess.run([str(outer / 'gw'), str(result_path), '0', 'fail'], env=self.env,
                                capture_output=True, text=True, timeout=ADMITTED_CLIENT_TIMEOUT)
        self.assertEqual(7, failed.returncode, failed.stderr)
        self.assertEqual(0, self.run_client(inner, result_path, self.env,
                                            timeout=ADMITTED_CLIENT_TIMEOUT).returncode)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_failed_nested_invocation_releases_the_parent_slot(self):
        outer = self.project('nested-fail-outer')
        inner = self.project('nested-fail-inner')
        (inner / 'gradlew').write_text('#!/bin/sh\nexit 7\n')
        (inner / 'gradlew').chmod(0o755)
        result_path = self.root / 'result'
        env = dict(self.env, HEAVY_HELD='singularity-gradle', HEAVY_SLOT='99', HOME=str(self.root))
        env['PATH'] = str(pathlib.Path(sys.executable).parent) + os.pathsep + env['PATH']
        env.pop('GRADLE_USER_HOME')
        failed = subprocess.run(
            [str(outer / 'gw'), str(result_path), 'nested', str(inner / 'gw')],
            cwd=outer, env=env, capture_output=True, text=True,
            timeout=ADMITTED_CLIENT_TIMEOUT,
        )
        self.assertNotEqual(0, failed.returncode, failed.stderr)
        self.assertEqual(1, failed.stderr.count('gw: pool singularity-gradle'))
        self.assertFalse(result_path.exists())
        fresh = self.run_client(outer, result_path, self.env, timeout=ADMITTED_CLIENT_TIMEOUT)
        self.assertEqual(0, fresh.returncode, fresh.stderr)

    def assert_signal_cancels_gradle_client(self, signal_number: signal.Signals, expected_code: int):
        project = self.project(f'signal-{signal_number.name.lower()}')
        result = self.root / 'result'
        process = subprocess.Popen([str(project / 'gw'), str(result), '60'], env=self.env,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            deadline = time.monotonic() + ADMITTED_CLIENT_TIMEOUT
            while (process.poll() is None and not result.with_suffix('.ready').exists()
                   and time.monotonic() < deadline):
                time.sleep(0.05)
            self.assertTrue(result.with_suffix('.ready').exists(), 'Gradle client never started')
            process.send_signal(signal_number)
            stdout, stderr = process.communicate(timeout=10)
            self.assertEqual(expected_code, process.returncode, stdout + stderr)
            self.assertFalse(result.exists())
            status = subprocess.run([str(project / 'gw'), '--heavy-status'], env=self.env,
                                    capture_output=True, text=True, timeout=15)
            self.assertEqual(0, status.returncode, status.stderr)
            self.assertNotIn(f'pid {process.pid} ', status.stdout)
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=10)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_signal_to_heavy_cancels_gradle_client(self):
        self.assert_signal_cancels_gradle_client(signal.SIGTERM, 143)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_sigint_to_heavy_cancels_gradle_client(self):
        self.assert_signal_cancels_gradle_client(signal.SIGINT, 130)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_signal_to_waiting_gw_does_not_start_a_client_or_hold_a_slot(self):
        project = self.project('waiting')
        identity = f'gw-test-{os.getpid()}-waiting'
        env, pool_dir = self.fake_identity_env(identity)
        self.addCleanup(self.cleanup_pool, identity)
        holders = []
        waiter = None
        try:
            for index in range(2):
                output = self.root / f'holder-{index}'
                holders.append((
                    subprocess.Popen(
                        [str(project / 'gw'), str(output), '60'], cwd=project, env=env,
                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                    ),
                    output,
                ))
            deadline = time.monotonic() + ADMITTED_CLIENT_TIMEOUT
            for process, output in holders:
                while not output.with_suffix('.ready').exists() and time.monotonic() < deadline:
                    self.assertIsNone(process.poll(), 'holder exited before acquiring a slot')
                    time.sleep(0.05)
                self.assertTrue(output.with_suffix('.ready').exists(), 'holder never acquired a slot')

            waiter_output = self.root / 'waiter'
            waiter = subprocess.Popen(
                [str(project / 'gw'), str(waiter_output)], cwd=project, env=env,
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=False, bufsize=0,
            )
            stderr_data = b''
            deadline = time.monotonic() + 10
            while b'waiting for one' not in stderr_data and time.monotonic() < deadline:
                if waiter_output.with_suffix('.ready').exists():
                    self.fail('waiter started a client without a slot')
                ready, _, _ = select.select([waiter.stderr], [], [], 0.05)
                if ready:
                    chunk = os.read(waiter.stderr.fileno(), 4096)
                    if not chunk:
                        break
                    stderr_data += chunk
            self.assertIn(b'waiting for one', stderr_data, stderr_data)
            waiter.send_signal(signal.SIGTERM)
            stdout, stderr = waiter.communicate(timeout=10)
            self.assertIn(waiter.returncode, (-signal.SIGTERM, 128 + signal.SIGTERM), (stdout, stderr, stderr_data))
            self.assertFalse(waiter_output.exists())
            self.assertFalse(waiter_output.with_suffix('.ready').exists())
            status = subprocess.run(
                ['heavy', '--dir', str(pool_dir), '--pool', 'singularity-gradle',
                 '--slots', '2', '--status'],
                env=env, capture_output=True, text=True, timeout=15,
            )
            self.assertEqual(0, status.returncode, status.stderr)
            self.assertEqual(2, status.stdout.count('held by pid'))
            self.assertNotIn(f'pid {waiter.pid} ', status.stdout)
        finally:
            if waiter is not None and waiter.poll() is None:
                waiter.terminate()
                waiter.communicate(timeout=10)
            for process, _ in holders:
                if process.poll() is None:
                    process.terminate()
                    process.communicate(timeout=10)
        status = subprocess.run(
            ['heavy', '--dir', str(pool_dir), '--pool', 'singularity-gradle',
             '--slots', '2', '--status'],
            env=env, capture_output=True, text=True, timeout=15,
        )
        self.assertEqual(0, status.returncode, status.stderr)
        self.assertNotIn('held by pid', status.stdout)

    @unittest.skipUnless(os.environ.get(HEAVY_CONTRACT) == '1', f'set {HEAVY_CONTRACT}=1 for real heavy')
    def test_pinned_heavy_timeout_fails_without_starting_client(self):
        project = self.project('timeout')
        result = self.root / 'result'
        pool = ['heavy', '--dir', str(self.root / 'locks'), '--pool', 'timeout', '--slots', '1']
        process = subprocess.Popen([*pool, '--', str(project / 'gradlew'), str(result), '60'],
                                   env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            deadline = time.monotonic() + 10
            while not result.with_suffix('.ready').exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            self.assertTrue(result.with_suffix('.ready').exists(), 'holder did not start')
            timed_out = subprocess.run(
                [*pool, '--timeout', '0', '--on-timeout', 'fail', '--',
                 str(project / 'gradlew'), str(self.root / 'must-not-run')],
                env=self.env, capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(75, timed_out.returncode, timed_out.stderr)
            self.assertFalse((self.root / 'must-not-run.ready').exists())
        finally:
            process.terminate()
            process.communicate(timeout=10)
