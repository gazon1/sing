"""Tests for scripts/check-migration-suite-wiring.py.

The lane that applies the migrations to a real PostgreSQL is selected by a path
filter. A filter that loses an input loses the lane, and a lane that stopped
running reports nothing at all — so the check has to hold the filter to the
inputs the lane reads.

The tests plant each way the wiring can break — a filter that lost an input,
a step that lost its guard, a gate that is no longer run — and assert that the
check reports it. The first test is the other direction: the workflow this
repository ships has to pass.
"""

import importlib.util
import pathlib
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "check-migration-suite-wiring.py"
spec = importlib.util.spec_from_file_location("check_migration_suite_wiring", MODULE_PATH)
wiring = importlib.util.module_from_spec(spec)
sys.modules["check_migration_suite_wiring"] = wiring
spec.loader.exec_module(wiring)


def _workflow(
    *,
    migrations_filter: str | None = None,
    gates_filter: str | None = None,
    step_guard: str | None = "needs.changes.outputs.migrations == 'true'",
    with_step: bool = True,
    with_gate: bool = True,
) -> str:
    """A workflow with the shape the check reads."""
    if migrations_filter is None:
        migrations_filter = "\n".join(
            f"              - '{pattern}'" for pattern in wiring.REQUIRED_MIGRATION_INPUTS
        )
    if gates_filter is None:
        gates_filter = "              - 'scripts/**'\n              - 'infra/supabase/migrations/**'"
    filters = ""
    if migrations_filter is not False:  # noqa: SIM210 — the sentinel is the empty filter
        filters += f"            migrations:\n{migrations_filter}\n"
    if gates_filter is not False:  # noqa: SIM210
        filters += f"            gates:\n{gates_filter}\n"
    step = ""
    if with_step:
        guard = f"        if: {step_guard}\n" if step_guard else ""
        step += (
            f"      - name: {wiring.MIGRATION_STEP}\n"
            f"{guard}"
            "        run: ./gradlew :integration-tests:test\n"
        )
    if with_gate:
        step += (
            "      - name: the migrations declare every name once\n"
            f"        run: python3 {wiring.CONFLICT_GATE}\n"
        )
    return (
        "name: T\n"
        "on: push\n"
        "jobs:\n"
        "  changes:\n"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        "      - uses: actions/checkout@v7\n"
        "      - uses: dorny/paths-filter@v3\n"
        "        id: filter\n"
        "        with:\n"
        "          filters: |\n"
        f"{filters}"
        "  quick:\n"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        f"{step}"
    )


class TheShippedWorkflowTest(unittest.TestCase):
    """The workflow this repository ships has to pass."""

    def test_the_workflow_is_wired(self):
        verdict = wiring.main_for(wiring.WORKFLOW)
        self.assertEqual(wiring.CLEAN, verdict)


class FilterFindingsTest(unittest.TestCase):
    """The filter has to name every input the lane reads."""

    def _findings(self, text: str) -> list[str]:
        import yaml

        return wiring.check_workflow(yaml.safe_load(text))

    def test_a_filter_that_lost_an_input_is_reported(self):
        text = _workflow().replace("              - 'gradle/wrapper/**'\n", "")
        findings = self._findings(text)
        self.assertEqual(1, len(findings), findings)
        self.assertIn("gradle/wrapper/**", findings[0])

    def test_a_filter_that_lost_the_workflow_is_reported(self):
        text = _workflow().replace("              - '.github/workflows/ci.yml'\n", "")
        findings = self._findings(text)
        self.assertEqual(1, len(findings), findings)
        self.assertIn(".github/workflows/ci.yml", findings[0])

    def test_a_workflow_without_the_migrations_filter_is_reported(self):
        text = _workflow(migrations_filter="")
        findings = self._findings(text)
        self.assertTrue(any("migrations" in finding for finding in findings), findings)

    def test_a_gates_filter_that_lost_the_corpus_is_reported(self):
        text = _workflow(gates_filter="              - 'scripts/**'")
        findings = self._findings(text)
        self.assertEqual(1, len(findings), findings)
        self.assertIn("infra/supabase/migrations/**", findings[0])


class StepFindingsTest(unittest.TestCase):
    """The step that applies the migrations has to be there, and guarded."""

    def _findings(self, text: str) -> list[str]:
        import yaml

        return wiring.check_workflow(yaml.safe_load(text))

    def test_a_step_without_the_guard_is_reported(self):
        findings = self._findings(_workflow(step_guard=None))
        self.assertTrue(any("not guarded" in finding for finding in findings), findings)

    def test_a_missing_step_is_reported(self):
        findings = self._findings(_workflow(with_step=False))
        self.assertTrue(any(wiring.MIGRATION_STEP in finding for finding in findings), findings)

    def test_a_gate_that_is_no_longer_run_is_reported(self):
        findings = self._findings(_workflow(with_gate=False))
        self.assertTrue(any(wiring.CONFLICT_GATE in finding for finding in findings), findings)


class FailClosedTest(unittest.TestCase):
    """A workflow that could not be read is not a wired workflow."""

    def test_a_missing_workflow_is_not_a_wired_workflow(self):
        with tempfile.TemporaryDirectory() as directory:
            verdict = wiring.main_for(pathlib.Path(directory) / "nowhere.yml")
        self.assertEqual(wiring.IO_ERROR, verdict)

    def test_a_workflow_that_is_not_yaml_is_not_a_wired_workflow(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "ci.yml"
            path.write_text("jobs: [\n", encoding="utf-8")
            verdict = wiring.main_for(path)
        self.assertEqual(wiring.IO_ERROR, verdict)


if __name__ == "__main__":
    unittest.main()
