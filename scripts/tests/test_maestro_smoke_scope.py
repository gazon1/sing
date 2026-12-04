#!/usr/bin/env python3
"""test_maestro_smoke_scope.py - the Maestro bookkeeping runs on its inputs.

The smoke-suite check does not read the flows itself: it reads them through
the runner's own reader, and it reads the shard plan and the timings through
their own readers. So its inputs are not only the flows and the docs - they
are the MODULES that read them. A change to one of those modules changes what
the check sees, and a path filter that does not name it lets that change
through unjudged.

This test computes that dependency set - the checker's own imports, followed
transitively through the project's own packages - and asserts that the
workflow's maestro filter names every one of them. A new import in the check
therefore fails here until the filter names it, which is the whole point: the
filter follows the check instead of guessing at it.

Every assertion is about the repository as it is: the checker's own source is
read, the modules it names are read, and the workflow is read.
"""

from __future__ import annotations

import ast
import pathlib
import re
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/ci.yml"
E2E_WORKFLOW = ROOT / ".github/workflows/e2e.yml"
CHECKER = ROOT / "scripts/check-maestro-smoke-suite.py"
SRC = ROOT / "scripts/src"

#: The marker for the repository root inside a path expression.
ROOT_MARKER = "<root>"


def _filters() -> dict:
    """The paths filter's filters, parsed."""
    workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}
    steps = (workflow.get("jobs", {}).get("changes", {}) or {}).get("steps", []) or []
    for step in steps:
        if not isinstance(step, dict):
            continue
        if "paths-filter" not in str(step.get("uses", "")):
            continue
        raw = (step.get("with") or {}).get("filters")
        return yaml.safe_load(raw) or {}
    raise AssertionError("the changes job runs no paths filter")


def _patterns() -> list[str]:
    """The patterns of the maestro filter."""
    filters = _filters()
    if "maestro" not in filters:
        raise AssertionError(f"the paths filter has no maestro filter: {sorted(filters)}")
    return [str(pattern) for pattern in filters["maestro"]]


def _pattern_regex(pattern: str) -> re.Pattern:
    """A gitignore-style glob as a regular expression.

    The patterns are the ones a paths filter reads: a double star crosses
    directories, a single star does not.
    """
    out: list[str] = []
    index = 0
    while index < len(pattern):
        if pattern.startswith("**/", index):
            out.append("(?:.*/)?")
            index += 3
        elif pattern.startswith("**", index):
            out.append(".*")
            index += 2
        elif pattern[index] == "*":
            out.append("[^/]*")
            index += 1
        elif pattern[index] == "?":
            out.append("[^/]")
            index += 1
        else:
            out.append(re.escape(pattern[index]))
            index += 1
    return re.compile("^" + "".join(out) + "$")


def _covered(patterns: list[str], path: str) -> bool:
    """True when one of the patterns names path (a directory covers its content)."""
    for pattern in patterns:
        regex = _pattern_regex(pattern)
        if regex.match(path):
            return True
        if regex.match(path.rstrip("/") + "/"):
            return True
    return False


def _module_name(path: pathlib.Path) -> str:
    """The dotted name of a module under scripts/src (empty outside it)."""
    try:
        relative = path.relative_to(SRC).with_suffix("")
    except ValueError:
        return ""
    parts = list(relative.parts)
    if parts and parts[-1] == "__init__":
        parts.pop()
    return ".".join(parts)


def _module_file(dotted: str) -> pathlib.Path | None:
    """The file a dotted module name resolves to under scripts/src, if any."""
    parts = dotted.split(".")
    for count in range(len(parts), 0, -1):
        base = SRC.joinpath(*parts[:count])
        candidate = base.with_suffix(".py")
        if candidate.is_file():
            return candidate
        package = base / "__init__.py"
        if package.is_file():
            return package
    return None


def _package_parts(path: pathlib.Path) -> list[str]:
    """The package a module belongs to."""
    parts = _module_name(path).split(".")
    if path.name != "__init__.py" and parts:
        parts.pop()
    return parts


def _imports(path: pathlib.Path) -> set[str]:
    """Every module name a file imports, absolute or relative."""
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    names: set[str] = set()
    package = _package_parts(path)
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            names.update(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            if node.level:
                base = package[: len(package) - (node.level - 1)]
                head = ".".join(base + (node.module.split(".") if node.module else []))
            else:
                head = node.module or ""
            if head:
                names.add(head)
            for alias in node.names:
                names.add(f"{head}.{alias.name}" if head else alias.name)
    return names


def _code_dependencies() -> set[str]:
    """The checker's project-local modules, followed transitively."""
    seen: set[pathlib.Path] = set()
    files: set[str] = set()
    queue: list[pathlib.Path] = [CHECKER]
    while queue:
        path = queue.pop()
        if path in seen:
            continue
        seen.add(path)
        files.add(str(path.relative_to(ROOT)))
        for name in _imports(path):
            resolved = _module_file(name)
            if resolved is None:
                continue
            if SRC in resolved.parents:
                queue.append(resolved)
    return files


def _path_parts(node: ast.AST) -> list[str] | None:
    """The parts of a path expression, when it is one."""
    if isinstance(node, ast.Name) and node.id == "ROOT":
        return [ROOT_MARKER]
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return [node.value]
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Div):
        left = _path_parts(node.left)
        right = _path_parts(node.right)
        if left is not None and right is not None:
            return left + right
    return None


def _root_paths() -> set[str]:
    """The paths the checker names relative to the repository root.

    Only the OUTERMOST expression of each path counts: the path that ends in
    the shard plan is one path, and its ROOT-relative prefix is not a second
    one.
    """
    tree = ast.parse(CHECKER.read_text(encoding="utf-8"), filename=str(CHECKER))
    nested: set[int] = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Div):
            nested.add(id(node.left))
    paths: set[str] = set()
    for node in ast.walk(tree):
        if not isinstance(node, ast.BinOp) or not isinstance(node.op, ast.Div):
            continue
        if id(node) in nested:
            continue
        parts = _path_parts(node)
        if parts and parts[0] == ROOT_MARKER and len(parts) > 1:
            paths.add("/".join(parts[1:]))
    return paths


class MaestroFilterCoversTheCheckInputs(unittest.TestCase):
    """The maestro filter names everything the check reads."""

    def test_the_filter_covers_every_module_the_check_imports(self):
        """Every project-local module the check imports is in the filter.

        The check reads the flows through the runner's reader, so the reader
        is an input: a change to it changes what the check sees. A filter
        that names only the flows would run the check against the OLD
        reader - a verdict about something the pull request did not change.
        """
        patterns = _patterns()
        dependencies = sorted(_code_dependencies())
        self.assertTrue(dependencies, "the check imports no project-local module")

        missing = [path for path in dependencies if not _covered(patterns, path)]
        self.assertEqual(
            [],
            missing,
            "the maestro filter does not name: " + ", ".join(missing),
        )

    def test_the_filter_covers_every_file_the_check_reads(self):
        """Every file the check names is in the filter.

        The shard plan, the timings and the conventions are read by path, and
        a change to any of them changes the verdict.
        """
        patterns = _patterns()
        paths = sorted(_root_paths())
        self.assertTrue(paths, "the check names no path")

        missing = [path for path in paths if not _covered(patterns, path)]
        self.assertEqual(
            [],
            missing,
            "the maestro filter does not name: " + ", ".join(missing),
        )

    def test_the_filter_is_not_the_whole_scripts_tree(self):
        """The filter names the check's inputs, not every script.

        A filter of the whole scripts tree would answer the question the
        gates filter already answers - and it would make this filter
        meaningless: a change to an unrelated script would run the Maestro
        bookkeeping for no reason.
        """
        self.assertNotIn("scripts/**", _patterns())


class BothOwnersRunTheSameAssertion(unittest.TestCase):
    """The static lane and the nightly workflow judge the same thing."""

    def test_both_workflows_run_the_same_check(self):
        """The static lane and the Maestro workflow run the same command.

        Two commands that look alike are two verdicts, and the one nobody
        reads is the one that drifts. The nightly owns the full runs; the
        static lane owns the pull request.
        """
        static = _static_step()
        smoke = _smoke_suite_step()

        self.assertIn("scripts/check-maestro-smoke-suite.py", static.get("run", ""))
        self.assertIn("scripts/check-maestro-smoke-suite.py", smoke.get("run", ""))

    def test_the_static_step_runs_on_the_filter_and_on_a_manual_run(self):
        """The static step runs where the filter fires and on a manual run.

        The trunk is not in the condition: the Maestro workflow checks the
        same relationship there, and a second verdict on the same commit is
        a verdict nobody reads.
        """
        condition = str(_static_step().get("if", ""))
        self.assertIn("needs.changes.outputs.maestro == 'true'", condition)
        self.assertIn("github.event_name == 'workflow_dispatch'", condition)
        self.assertNotIn("refs/heads/main", condition)

    def test_the_maestro_workflow_runs_on_the_trunk(self):
        """The trunk is covered by the workflow that owns the suite.

        The static step drops the trunk, so the push to the trunk has to
        reach the Maestro workflow's own job - otherwise nobody checks the
        smoke/full shard relationship on the trunk at all.
        """
        workflow = yaml.safe_load(E2E_WORKFLOW.read_text(encoding="utf-8")) or {}
        push = (workflow.get("on", workflow.get(True, {})) or {}).get("push", {})
        branches = push.get("branches", []) if isinstance(push, dict) else []
        self.assertIn("main", branches)
        job = (workflow.get("jobs", {}) or {}).get("smoke-suite", {}) or {}
        self.assertIn("plan", (job.get("needs") or []))


def _static_step() -> dict:
    """The static lane's smoke-suite step."""
    workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8")) or {}
    steps = (workflow.get("jobs", {}).get("static", {}) or {}).get("steps", []) or []
    for step in steps:
        if isinstance(step, dict) and "scripts/check-maestro-smoke-suite.py" in str(
            step.get("run", "")
        ):
            return step
    raise AssertionError("the static lane runs no smoke-suite step")


def _smoke_suite_step() -> dict:
    """The Maestro workflow's smoke-suite step."""
    workflow = yaml.safe_load(E2E_WORKFLOW.read_text(encoding="utf-8")) or {}
    steps = (workflow.get("jobs", {}).get("smoke-suite", {}) or {}).get("steps", []) or []
    for step in steps:
        if isinstance(step, dict) and "scripts/check-maestro-smoke-suite.py" in str(
            step.get("run", "")
        ):
            return step
    raise AssertionError("the Maestro workflow runs no smoke-suite step")


if __name__ == "__main__":
    unittest.main()
