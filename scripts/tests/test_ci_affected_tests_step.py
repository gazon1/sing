#!/usr/bin/env python3
"""The CI step that selects the affected tests — the four answers it tells apart.

The step is shell, and the shell is where the answer is read. The map prints
its answer on stdout, and the step reads it there: an empty selection is an
ANSWER ("this change claims no test class"), a change that is already in the
base is a different answer, and a comparison that could not be made is an
ERROR — a non-zero exit code that has to fail the job.

The distinction matters because the three look alike to a reader of a green
run: all of them can mean "no test ran". One of them may; the other two may
not — and a broken comparison that reads as an empty selection is a PR whose
tests never ran and whose job is green.

So the step is executed here, with the map replaced by a stub that answers
what the test is about, and the step's own exit code is the assertion.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import stat
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"


def _step_script() -> str:
    """The shell of the step that selects the affected tests."""
    workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}
    for job in workflow.get("jobs", {}).values():
        for step in job.get("steps", []) or []:
            if step.get("name") == "Select the affected tests":
                return step["run"]
    raise AssertionError("the workflow has no step that selects the affected tests")


class AffectedTestsStepTest(unittest.TestCase):
    """The step tells the four answers apart — and fails on the broken one."""

    def setUp(self):
        self.script = _step_script()
        self.workspace = pathlib.Path(tempfile.mkdtemp(prefix="ci-selection-"))
        self.addCleanup(shutil.rmtree, self.workspace, ignore_errors=True)

    def run_step(self, stdout: str = "", exit_code: int = 0) -> tuple[int, str]:
        """The step, with the map replaced by a stub that answers this way."""
        stub_dir = self.workspace / "bin"
        stub_dir.mkdir(parents=True, exist_ok=True)
        stub = stub_dir / "python3"
        stub.write_text(
            "#!/bin/sh\n"
            f"cat <<'ANSWER'\n{stdout}ANSWER\n"
            f"exit {exit_code}\n",
            encoding="utf-8",
        )
        stub.chmod(stub.stat().st_mode | stat.S_IEXEC | stat.S_IXGRP | stat.S_IXOTH)
        output = self.workspace / "github_output"
        output.touch()
        env = dict(os.environ)
        env["PATH"] = f"{stub_dir}{os.pathsep}{env.get('PATH', '')}"
        env["GITHUB_OUTPUT"] = str(output)
        env["SGATE_BASE_REF"] = "origin/dev"
        result = subprocess.run(
            ["bash", "-c", self.script],
            cwd=self.workspace,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        return result.returncode, output.read_text(encoding="utf-8")

    def test_a_selection_that_could_not_be_computed_fails_the_job(self):
        """A comparison that could not be made is not an empty selection.

        The map exits non-zero, and the step turns that into a failed job: a
        broken comparison must never read as a green run that tested nothing.
        """
        code, outputs = self.run_step(stdout="", exit_code=2)
        self.assertNotEqual(0, code)
        self.assertIn("outcome=uncomputable", outputs)

    def test_an_empty_selection_is_an_answer(self):
        """A change that claims no test class is an answer, and the job is green."""
        code, outputs = self.run_step(
            stdout="test-impact-map: the change selects no test class\n",
        )
        self.assertEqual(0, code)
        self.assertIn("outcome=empty", outputs)

    def test_a_change_that_is_already_in_the_base_is_its_own_answer(self):
        """A published change has no difference left to measure."""
        code, outputs = self.run_step(
            stdout="test-impact-map: the change is already contained in the base\n",
        )
        self.assertEqual(0, code)
        self.assertIn("outcome=in-base", outputs)

    def test_a_selection_runs_the_classes_the_map_named(self):
        """A selection is a command, and the step runs it."""
        code, outputs = self.run_step(
            stdout="./gradlew :shared:jvmTest -Ptest.population=fast "
                   "--tests com.singularity.todo.core.network.SafeReadRetryTest\n",
        )
        self.assertEqual(0, code)
        self.assertIn("outcome=selected", outputs)


if __name__ == "__main__":
    unittest.main()
