"""Tests for scripts/check-evidence-commit.py.

The gate has two modes and each of them has to be able to fail: the workflows
have to be caught naming a commit that is not the commit of the event, and the
runtime comparison has to be caught comparing two different commits. A gate
that cannot fail is a gate that certifies a checkout it never looked at.
"""

import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "check-evidence-commit.py"
spec = importlib.util.spec_from_file_location("check_evidence_commit", MODULE_PATH)
cec = importlib.util.module_from_spec(spec)
sys.modules["check_evidence_commit"] = cec
spec.loader.exec_module(cec)


def _workflow(command: str) -> str:
    return (
        "name: T\n"
        "on: pull_request\n"
        "jobs:\n"
        "  j:\n"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        "      - name: index\n"
        "        run: |\n"
        f"          {command}\n"
    )


class WorkflowFindingsTest(unittest.TestCase):
    """The workflow scan: what it accepts and what it reports."""

    def _scan(self, *texts: str) -> list[str]:
        with tempfile.TemporaryDirectory() as directory:
            workflows = pathlib.Path(directory)
            for index, text in enumerate(texts):
                (workflows / f"w{index}.yml").write_text(text, encoding="utf-8")
            return cec.workflow_findings(workflows)

    def test_the_commit_of_the_event_is_accepted(self):
        findings = self._scan(_workflow('--commit "${{ github.sha }}"'))
        self.assertEqual([], findings)

    def test_the_head_of_a_pull_request_is_reported(self):
        findings = self._scan(_workflow('--commit "${{ github.event.pull_request.head.sha }}"'))
        self.assertEqual(1, len(findings), findings)
        self.assertIn("head.sha", findings[0])

    def test_a_comment_is_not_a_reference(self):
        findings = self._scan(_workflow("# --commit: annotate the matrix with this SHA"))
        self.assertEqual([], findings)

    def test_several_workflows_are_all_scanned(self):
        findings = self._scan(
            _workflow('--commit "${{ github.sha }}"'),
            _workflow('--commit "${{ github.event.pull_request.head.sha }}"'),
        )
        self.assertEqual(1, len(findings), findings)


class HeadCommitTest(unittest.TestCase):
    """The runtime comparison: the commit of the checkout."""

    def _repository(self) -> tuple[pathlib.Path, str]:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        directory = pathlib.Path(temporary.name)
        subprocess.run(["git", "init", "--quiet"], cwd=directory, check=True)
        (directory / "file.txt").write_text("content\n", encoding="utf-8")
        subprocess.run(["git", "add", "file.txt"], cwd=directory, check=True)
        subprocess.run(
            ["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "--quiet", "-m", "c"],
            cwd=directory,
            check=True,
        )
        head = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=directory,
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()
        return directory, head

    def test_the_commit_of_the_checkout_is_read(self):
        directory, head = self._repository()
        self.assertEqual(head, cec.head_commit(directory))

    def test_a_directory_that_is_not_a_repository_has_no_commit(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertIsNone(cec.head_commit(pathlib.Path(directory)))

    def test_the_runtime_check_rejects_a_different_merge_commit(self):
        directory, head = self._repository()
        subprocess.run(
            [
                "git",
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                "commit",
                "--quiet",
                "--allow-empty",
                "-m",
                "merge tree",
            ],
            cwd=directory,
            check=True,
        )
        result = subprocess.run(
            [sys.executable, str(MODULE_PATH), "--repository", str(directory), "--expected", head],
            capture_output=True,
            text=True,
        )
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("the evidence would describe a tree that was never tested", result.stderr)


class MigrationEvidenceTest(unittest.TestCase):
    """Execute the workflow's actual evidence step with simulated step outcomes."""

    def test_evidence_reports_the_migration_outcome(self):
        workflow = yaml.safe_load((ROOT / ".github/workflows/supabase-migrations.yml").read_text())
        steps = workflow["jobs"]["migrations"]["steps"]
        migrations = next(
            step
            for step in steps
            if step.get("name") == "The migrations, applied to a real PostgreSQL"
        )
        index = next(step for step in steps if step.get("name") == "Index the evidence of this run")
        commit = "a" * 40
        for outcome, expected in (
            ("success", "passed"),
            ("failure", "failed"),
            ("cancelled", "cancelled"),
            ("skipped", "not_run"),  # Setup failed before Gradle could start.
            ("", "unknown"),
        ):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as directory:
                root = pathlib.Path(directory)
                (root / "scripts").symlink_to(ROOT / "scripts", target_is_directory=True)
                contexts = {
                    "steps.checkout.outcome": "success",
                    "github.sha": commit,
                    "github.run_id": "123",
                    "github.run_attempt": "1",
                    "runner.os": "Linux",
                    "github.event.pull_request.number": "3690",
                }
                if "id" in migrations:
                    contexts[f"steps.{migrations['id']}.outcome"] = outcome
                command = index["run"]
                for expression, value in contexts.items():
                    command = command.replace("${{ " + expression + " }}", value)
                result = subprocess.run(
                    ["bash", "-e", "-c", command],
                    cwd=root,
                    env={**os.environ, "GITHUB_STEP_SUMMARY": str(root / "summary.md")},
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                manifest = json.loads((root / "build/evidence/manifest.json").read_text())
                self.assertEqual(expected, manifest["task_outcome"])
                self.assertEqual(commit, manifest["commit"])


if __name__ == "__main__":
    unittest.main()
