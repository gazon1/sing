"""Tests for `scripts/acp-bridge-probe.py` — three answers, three exit codes.

The probe drives the application's ACP client against somebody else's bridge.
Three different things can happen and they must not be confused: the build
failed (nothing was probed), the probe ran and printed no verdict (it did not
finish), and the probe ran and connected (the verdict). Only the third is a
success, and the build's own failure code is not the probe's verdict.

The tests here use a fake command runner, a fake PATH and a scratch directory:
no npx, no network, no Gradle.

What the tests hold:
  - the caller's bridge arguments stay arguments, and travel into the command
    file one per line;
  - a bridge that is an npx invocation is refused when npx is not installed,
    and a bridge that is not is not;
  - a failed build exits with the build's own code;
  - a probe with no verdict is not a success;
  - 'connected: false' is not a success either.
"""

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'acp-bridge-probe.py'

_spec = importlib.util.spec_from_file_location('acp_bridge_probe', SCRIPT)
assert _spec is not None and _spec.loader is not None
acp_bridge_probe = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(acp_bridge_probe)

CONNECTED_LOG = """bridge: npx -y @agentclientprotocol/claude-agent-acp
working directory: /home/user/project
connected: true
agent: claude-agent-acp
methods: initialize, session/new
"""

NOT_CONNECTED_LOG = """bridge: npx -y @agentclientprotocol/claude-agent-acp
connected: false
failure: the bridge closed the stream
"""


class FakeRunner:
    """A command runner that answers from a script and watches the command file."""

    def __init__(self, returncode=0, output='', capture_command_file=False):
        """Remember the answer.

        @param returncode what the command exits with.
        @param output what it printed.
        @param capture_command_file whether to read the command file the
            command names, at the moment the command runs.
        """
        self.returncode = returncode
        self.output = output
        self.capture_command_file = capture_command_file
        self.calls = []
        self.command_file_lines = None

    def __call__(self, args, cwd=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @return the finished process.
        """
        self.calls.append(list(args))
        if self.capture_command_file:
            for arg in args:
                if arg.startswith('-PacpBridgeFile='):
                    path = pathlib.Path(arg.split('=', 1)[1])
                    self.command_file_lines = path.read_text(
                        encoding='utf-8'
                    ).splitlines()
        return subprocess.CompletedProcess(
            list(args), self.returncode, self.output, ''
        )


class BridgeCommandTest(unittest.TestCase):
    """The bridge the caller named, and the one the script defaults to."""

    def test_the_default_bridge_is_the_claude_one(self):
        self.assertEqual(
            ['npx', '-y', '@agentclientprotocol/claude-agent-acp'],
            acp_bridge_probe.bridge_command([]),
        )

    def test_the_caller_s_bridge_wins(self):
        self.assertEqual(
            ['npx', '-y', '@agentclientprotocol/codex-acp'],
            acp_bridge_probe.bridge_command(['npx', '-y', '@agentclientprotocol/codex-acp']),
        )

    def test_only_an_npx_bridge_needs_node(self):
        self.assertTrue(acp_bridge_probe.needs_npx(['npx', '-y', 'x']))
        self.assertFalse(acp_bridge_probe.needs_npx(['node', 'bridge.js']))


class ProbeTest(unittest.TestCase):
    """The three answers, and the exit code each one gets."""

    def run_main(self, argv, runner, which=None):
        """Run the script and capture what it printed.

        @param argv the arguments for the script.
        @param runner the fake command runner.
        @param which how a program is looked up on PATH.
        @return the exit code, stdout and stderr.
        """
        out = io.StringIO()
        err = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = acp_bridge_probe.main(
                    argv,
                    runner=runner,
                    which=which if which is not None else (lambda name: None),
                    tmp_dir=pathlib.Path(tmp),
                    root=REPO_ROOT,
                )
        return code, out.getvalue(), err.getvalue()

    def test_a_missing_npx_is_a_refusal_and_nothing_runs(self):
        runner = FakeRunner(output=CONNECTED_LOG)
        code, _, err = self.run_main([], runner, which=lambda name: None)
        self.assertEqual(1, code)
        self.assertIn(
            "acp-bridge-probe: node is not installed — the bridge is an 'npx' "
            'invocation, so there is nothing to drive.',
            err,
        )
        self.assertEqual([], runner.calls)

    def test_a_bridge_that_is_not_npx_does_not_need_node(self):
        runner = FakeRunner(output=CONNECTED_LOG)
        code, _, _ = self.run_main(
            ['node', 'bridge.js'], runner, which=lambda name: None
        )
        self.assertEqual(0, code)
        self.assertEqual(1, len(runner.calls))

    def test_the_probe_task_is_the_one_that_runs(self):
        runner = FakeRunner(output=CONNECTED_LOG)
        self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        call = runner.calls[0]
        self.assertEqual('./gw', call[0])
        self.assertIn(':shared:acpBridgeProbe', call)
        self.assertIn('--console=plain', call)
        self.assertIn('--quiet', call)

    def test_the_caller_s_arguments_stay_arguments(self):
        runner = FakeRunner(output=CONNECTED_LOG, capture_command_file=True)
        self.run_main(
            ['node', '/opt/bridge.js', '--flag', 'two words'],
            runner,
            which=lambda name: None,
        )
        self.assertEqual(
            ['node', '/opt/bridge.js', '--flag', 'two words'],
            runner.command_file_lines,
        )

    def test_the_default_bridge_travels_into_the_command_file(self):
        runner = FakeRunner(output=CONNECTED_LOG, capture_command_file=True)
        self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        self.assertEqual(
            ['npx', '-y', '@agentclientprotocol/claude-agent-acp'],
            runner.command_file_lines,
        )

    def test_a_failed_build_exits_with_the_build_s_own_code(self):
        runner = FakeRunner(returncode=7, output='FAILURE: Build failed')
        code, _, err = self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        self.assertEqual(7, code)
        self.assertIn(
            'acp-bridge-probe: the probe did not run — the build failed, or the '
            'task was stopped. The log says:',
            err,
        )
        self.assertIn('FAILURE: Build failed', err)

    def test_a_probe_with_no_verdict_is_not_a_success(self):
        runner = FakeRunner(output='> Task :shared:acpBridgeProbe\nBUILD SUCCESSFUL\n')
        code, _, err = self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        self.assertEqual(1, code)
        self.assertIn(
            'acp-bridge-probe: the probe did not print a verdict — it did not '
            'finish. The log says:',
            err,
        )

    def test_a_connected_probe_is_the_verdict(self):
        runner = FakeRunner(output=CONNECTED_LOG)
        code, out, _ = self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        self.assertEqual(0, code)
        self.assertIn('=== the client completed the handshake against the real bridge ===', out)
        self.assertIn('connected: true', out)

    def test_a_probe_that_says_it_did_not_connect_is_not_a_success(self):
        runner = FakeRunner(output=NOT_CONNECTED_LOG)
        code, out, err = self.run_main([], runner, which=lambda name: '/usr/bin/npx')
        self.assertEqual(1, code)
        self.assertIn(
            '=== the client did not complete the handshake against the real bridge ===',
            err,
        )
        self.assertNotIn('completed the handshake', out)

    def test_the_log_path_is_printed_and_the_log_stays(self):
        runner = FakeRunner(output=CONNECTED_LOG)
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
                acp_bridge_probe.main(
                    [],
                    runner=runner,
                    which=lambda name: '/usr/bin/npx',
                    tmp_dir=pathlib.Path(tmp),
                    root=REPO_ROOT,
                )
            printed = out.getvalue()
            log_line = [line for line in printed.splitlines() if line.startswith('log: ')][0]
            log_path = pathlib.Path(log_line[len('log: '):])
            self.assertTrue(log_path.exists())
            self.assertIn('connected: true', log_path.read_text(encoding='utf-8'))

    def test_the_command_file_goes_when_the_script_does(self):
        runner = FakeRunner(output=CONNECTED_LOG, capture_command_file=True)
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                acp_bridge_probe.main(
                    [],
                    runner=runner,
                    which=lambda name: '/usr/bin/npx',
                    tmp_dir=pathlib.Path(tmp),
                    root=REPO_ROOT,
                )
            command_files = list(pathlib.Path(tmp).glob('acp-bridge-command.*'))
            self.assertEqual([], command_files)


if __name__ == '__main__':
    unittest.main()
