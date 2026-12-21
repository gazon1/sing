"""The legacy CLI delegates the verdict to Gradle's live model."""

import importlib.util
import json
import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from click.testing import CliRunner

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / 'check-test-task-inputs.py'
spec = importlib.util.spec_from_file_location('check_test_task_inputs', SCRIPT)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)


class TestTaskInputsAdapterTest(unittest.TestCase):
    def test_success_and_failure_are_the_gradle_verdict(self):
        for code in (0, 1):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as tmp, patch.object(mod, 'ROOT', pathlib.Path(tmp)):
                report = mod.ROOT / 'build/test-task-model/external-inputs-verdict.json'
                report.parent.mkdir(parents=True)

                def gradle_result(*_args, **_kwargs):
                    report.write_text(json.dumps({
                        'passed': code == 0, 'blocking_errors': [] if not code else ['live model finding'],
                        'checked_roots': 7, 'path_properties': 9,
                    }), encoding='utf-8')
                    return subprocess.CompletedProcess([], code, 'live model verdict', '')

                with patch.object(mod.subprocess, 'run', side_effect=gradle_result) as gradle:
                    result = CliRunner().invoke(mod.cli, ['--json'])
                self.assertEqual(result.exit_code, code, result.output)
                verdict = json.loads(result.output)
                self.assertEqual(verdict['passed'], code == 0)
                self.assertEqual(verdict['blocking_errors'], [] if not code else ['live model finding'])
                self.assertEqual(verdict['checked_roots'], 7)
                self.assertEqual(verdict['path_properties'], 9)
                self.assertIn('verifyTestExternalInputs', gradle.call_args.args[0])
                self.assertEqual(gradle.call_args.kwargs['cwd'], mod.ROOT)

    def test_missing_current_verdict_cannot_pass(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(mod, 'ROOT', pathlib.Path(tmp)), patch.object(mod.subprocess, 'run') as gradle:
            gradle.return_value = subprocess.CompletedProcess([], 0, '', '')
            result = CliRunner().invoke(mod.cli, ['--json'])
            self.assertEqual(result.exit_code, 1, result.output)
            self.assertFalse(json.loads(result.output)['passed'])


if __name__ == '__main__':
    unittest.main()
