#!/usr/bin/env python3
"""Unit tests for verify-consumer-boundary.py.

The check is the consumer fixture's architectural guarantee, and its failure
modes are the ones a reader of the build script cannot see: a dependency that
does not resolve, a project dependency nobody wrote down, an Android-only
artifact the common graph never mentions, a metadata-only platform dependency
that produces no artifact and is therefore invisible to an artifact-based
inventory, a graph that resolved to nothing at all, and — the one that must
stay silent — a legitimate transitive dependency.

Each of those is a fixture here. The rules are read from the same module the
Gradle task calls, so a rule that stops being enforced fails a test rather than
a build somebody has to break on purpose to notice.

Run with: python3 -m unittest discover -s scripts/tests
"""

from __future__ import annotations

import importlib.util
import io
import json
import pathlib
import re
import sys
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "verify-consumer-boundary.py"
spec = importlib.util.spec_from_file_location("check_consumer_boundary", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)

REPO = pathlib.Path(__file__).resolve().parent.parent.parent


def _without_comments(script: str) -> str:
    """The build script's code, with its comments removed.

    A comment may *name* the call it warns against — that is how the warning
    stays in the file — so the wiring test has to read the code, not the prose.
    """
    without_block = re.sub(r"/\*.*?\*/", "", script, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


#: What the fixture is allowed to reach: the library itself, and the coordinates
#: `:mvi`'s own graph pulls in.
ALLOWED_COORDINATES = [
    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
    "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel",
    "org.jetbrains.kotlinx:atomicfu",
    "org.jetbrains.kotlin:kotlin-stdlib",
]
ALLOWED_PROJECTS = [":mvi"]


def graph(
    coordinates: list[str] | None = None,
    failures: list[str] | None = None,
    source_set: str = "commonMain",
) -> dict:
    """A resolved graph, as the Gradle task writes it."""
    return {
        "allowedCoordinates": list(ALLOWED_COORDINATES),
        "allowedProjectPaths": list(ALLOWED_PROJECTS),
        "sourceSets": [
            {
                "name": source_set,
                "coordinates": list(coordinates or []),
                "failures": list(failures or []),
            }
        ],
    }


class ConsumerBoundaryTest(unittest.TestCase):
    """The failure modes of the boundary check, one fixture each."""

    def _run(self, payload: dict) -> tuple[int, str, str]:
        """Judge a graph the way the Gradle task does, and read the verdict."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            graph_file = root / "graph.json"
            report_file = root / "report.txt"
            graph_file.write_text(json.dumps(payload), encoding="utf-8")

            stderr = sys.stderr
            captured = io.StringIO()
            sys.stderr = captured
            try:
                code = mod.main(
                    [
                        "--graph",
                        str(graph_file),
                        "--report",
                        str(report_file),
                    ]
                )
            finally:
                sys.stderr = stderr

            return code, captured.getvalue(), report_file.read_text(encoding="utf-8")

    def test_an_unresolved_transitive_dependency_is_a_finding(self) -> None:
        code, message, _ = self._run(
            graph(
                coordinates=["project :mvi", "org.jetbrains.kotlinx:kotlinx-coroutines-core"],
                failures=["Could not resolve org.example:missing:1.0."],
            )
        )

        self.assertEqual(1, code, "a graph that did not fully resolve must fail the check")
        self.assertIn("did not resolve", message)
        self.assertIn("org.example:missing:1.0", message)

    def test_an_additional_project_dependency_is_a_finding(self) -> None:
        code, message, _ = self._run(
            graph(
                coordinates=[
                    "project :mvi",
                    "project :shared",
                    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
                ]
            )
        )

        self.assertEqual(1, code, "a project dependency nobody wrote down must fail the check")
        self.assertIn("project :shared", message)
        self.assertIn("not in the allowed set", message)

    def test_an_unexpected_android_only_dependency_is_a_finding(self) -> None:
        code, message, _ = self._run(
            graph(
                coordinates=["project :mvi", "androidx.compose.ui:ui:1.12.2"],
                source_set="androidMain",
            )
        )

        self.assertEqual(
            1, code, "a dependency the common graph never mentions must fail the check"
        )
        self.assertIn("androidMain", message)
        self.assertIn("androidx.compose.ui:ui:1.12.2", message)

    def test_an_empty_resolved_graph_is_a_finding(self) -> None:
        code, message, _ = self._run(graph(coordinates=[]))

        self.assertEqual(1, code, "a graph that resolved to nothing must fail the check")
        self.assertIn("resolved to no component at all", message)

    def test_a_metadata_only_platform_dependency_is_a_finding(self) -> None:
        """A platform/BOM produces no artifact and is therefore invisible to an
        artifact-based inventory.

        `implementation(platform("org.example:dependency-platform:1.0"))` puts a
        component in the graph that `artifactView.artifacts` never mentions, so a
        check built on artifacts passes over a dependency the fixture has. The
        inventory is the component graph, so the platform is named like any other
        coordinate and rejected like any other coordinate.
        """
        code, message, report = self._run(
            graph(
                coordinates=[
                    "project :mvi",
                    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
                    "org.example:dependency-platform",
                ]
            )
        )

        self.assertEqual(1, code, "a metadata-only platform dependency must fail the check")
        self.assertIn("org.example:dependency-platform", message)
        self.assertIn("not in the allowed set", message)
        self.assertIn(
            "org.example:dependency-platform",
            report,
            "the report must name the platform the artifact list could not see",
        )

    def test_a_legitimate_transitive_dependency_is_accepted(self) -> None:
        code, message, report = self._run(
            graph(
                coordinates=[
                    "project :mvi",
                    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
                    "org.jetbrains.kotlinx:atomicfu",
                    "org.jetbrains.kotlin:kotlin-stdlib",
                ]
            )
        )

        self.assertEqual(
            0, code, f"a legitimate transitive dependency must not fail the check: {message}"
        )
        self.assertEqual("", message)
        self.assertIn("org.jetbrains.kotlinx:atomicfu", report)

    def test_a_graph_without_any_source_set_is_a_finding(self) -> None:
        payload = graph(coordinates=["project :mvi"])
        payload["sourceSets"] = []

        code, message, _ = self._run(payload)

        self.assertEqual(1, code, "a graph that names no source set must fail the check")
        self.assertIn("no production source set", message)

    def test_the_report_is_written_before_the_verdict(self) -> None:
        _, _, report = self._run(graph(coordinates=["project :mvi", "project :shared"]))

        self.assertIn("project :shared", report, "a failing run must leave the evidence behind")


class TaskWiringTest(unittest.TestCase):
    """The task's verdict is the tested rules' verdict."""

    def test_the_gradle_task_judges_with_the_script(self) -> None:
        script = (REPO / "mvi-consumer" / "build.gradle.kts").read_text(encoding="utf-8")

        self.assertIn(
            "verify-consumer-boundary.py",
            script,
            "the consumer boundary task must judge the graph with the tested rules — a task "
            "that keeps its own copy of them has rules nobody can test",
        )

    def test_the_judge_actually_runs(self) -> None:
        """The judge must be executed, not merely named.

        The task once ran the judge through `providers.exec` and never queried the
        provider it got back. The provider was lazy, so the process never started:
        no report was written, no verdict was spoken, and the task reported green
        over a graph nobody had looked at. A check that passes because it did not
        run is worse than no check, so the eager call is pinned here.
        """
        script = (REPO / "mvi-consumer" / "build.gradle.kts").read_text(encoding="utf-8")
        code = _without_comments(script)

        self.assertNotIn(
            "providers.exec",
            code,
            "the boundary task must not run the judge through `providers.exec`: the "
            "provider is lazy, so a judge nobody queries never runs and the task "
            "reports green over a graph nobody looked at",
        )
        self.assertIn(
            "org.gradle.process.ExecOperations",
            code,
            "the boundary task must run the judge through `ExecOperations`, which runs "
            "the process now and fails the task when the judge fails",
        )

    def test_the_inventory_is_the_component_graph(self) -> None:
        """The inventory must be the resolved component graph, not the artifacts.

        An artifact view enumerates *artifacts*, and a component that produces no
        artifact is invisible to it. A platform/BOM is exactly such a component: it
        contributes constraints and no artifact, so

            implementation(platform("org.example:dependency-platform:1.0"))

        puts a dependency in the graph that the artifact list never mentions — and a
        check built on the artifact list passes over it. The component graph names
        every component that was resolved, the platform included.

        Both modules carry the check, so both are pinned: the consumer's and the
        library's own.
        """
        for module in ("mvi-consumer", "mvi"):
            script = (REPO / module / "build.gradle.kts").read_text(encoding="utf-8")
            code = _without_comments(script)

            self.assertIn(
                "resolutionResult",
                code,
                f":{module} must build its dependency inventory from the resolved "
                f"component graph — a component that produces no artifact (a platform/BOM) "
                f"is invisible to an artifact-based inventory, and the check would pass "
                f"over a dependency the module has",
            )
            self.assertNotIn(
                "artifactView",
                code,
                f":{module} must not build its dependency inventory from an artifact "
                f"view — it enumerates artifacts, not components, so a metadata-only "
                f"dependency would be missing from the inventory",
            )


if __name__ == "__main__":
    unittest.main()
