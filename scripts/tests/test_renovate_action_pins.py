"""The real Renovate CLI proof of the action-pin update path.

The workflows are generated from Pkl, and the commit every third-party action
runs at lives in one registry: `.github/pkl/actions.lock.yml`. Renovate owns
that registry, and the generated workflows are a projection of it.

The claim this file proves is about the FILES Renovate reads:

  - the lock file is read, and every action in it is extracted;
  - the local Composite Actions are read, because their pins are source and
    have to agree with the registry;
  - the generated workflows are NOT read, because they are a projection: a
    bot that edited them would edit a file the generator owns.

The proof runs the pinned Renovate CLI in `--dry-run=extract` mode against a
throwaway git fixture (see the sibling module for why extraction and not
lookup is the instrument that answers this question). It does not re-implement
Renovate's matching in Python: Renovate itself reports what it extracted.
"""

from __future__ import annotations

import importlib.util
import json
import pathlib
import shutil
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
RENOVATE_JSON = ROOT / "renovate.json"
LOCK_FILE = ROOT / ".github" / "pkl" / "actions.lock.yml"
COMPOSITE_ACTION = ROOT / ".github" / "actions" / "setup-jvm-gradle" / "action.yml"
GENERATED_WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"


def _sibling_helpers():
    """The helpers of the sibling Renovate test, loaded by path.

    The two files drive the same pinned Renovate image; the helpers that do
    it live in one place, and the second file loads them from there.
    """
    path = pathlib.Path(__file__).with_name("test_renovate_gradle_properties_managers.py")
    spec = importlib.util.spec_from_file_location("renovate_helpers", path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


HELPERS = _sibling_helpers()


class RenovateActionPinsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        HELPERS._require_renovate_runtime()

    def test_renovate_reads_the_lock_file_and_not_the_generated_workflows(self) -> None:
        config = json.loads(RENOVATE_JSON.read_text(encoding="utf-8"))

        with tempfile.TemporaryDirectory() as td:
            fixture = HELPERS._make_fixture_dir(td)
            HELPERS._write_fixture_file(fixture / "renovate.json", json.dumps(config))
            HELPERS._write_fixture_file(
                fixture / ".github" / "pkl" / "actions.lock.yml",
                LOCK_FILE.read_text(encoding="utf-8"),
            )
            HELPERS._write_fixture_file(
                fixture / ".github" / "actions" / "setup-jvm-gradle" / "action.yml",
                COMPOSITE_ACTION.read_text(encoding="utf-8"),
            )
            HELPERS._write_fixture_file(
                fixture / ".github" / "workflows" / "ci.yml",
                GENERATED_WORKFLOW.read_text(encoding="utf-8"),
            )
            HELPERS._init_git_repo(fixture)

            parsed = HELPERS._run_renovate_local(
                fixture, enabled_managers=["github-actions"], dry_run="extract"
            )

        extracted = parsed["extracted"] or {}
        by_file: dict[str, list[dict]] = {}
        for manager_files in extracted.values():
            for entry in manager_files:
                by_file[entry.get("packageFile", "")] = entry.get("deps", [])

        self.assertIn(".github/pkl/actions.lock.yml", by_file)
        self.assertIn(".github/actions/setup-jvm-gradle/action.yml", by_file)
        self.assertNotIn(
            ".github/workflows/ci.yml",
            by_file,
            "the generated workflows are a projection of the lock file; Renovate must not edit them",
        )

        lock_deps = by_file[".github/pkl/actions.lock.yml"]
        self.assertGreater(len(lock_deps), 0)
        runners = []
        for dep in lock_deps:
            if dep.get("depType") == "github-runner":
                runners.append(dep)
                continue
            self.assertEqual("action", dep.get("depType"))
            self.assertRegex(dep.get("currentDigest") or "", r"^[0-9a-f]{40}$")
            self.assertRegex(dep.get("currentValue") or "", r"^v\d")
        for runner in runners:
            # A runner image that is pinned to a version never asks for an
            # update; `latest` would.
            self.assertNotEqual("latest", runner.get("currentValue"))

    def test_the_generated_workflows_are_readable_by_everybody(self) -> None:
        """A workflow that only its writer can read is a workflow nobody can check.

        The generator writes through a temporary file, and a temporary file
        belongs to its creator alone. The committed workflows have to be
        readable by the tools that read them, which run as another user.
        """
        for path in sorted((ROOT / ".github" / "workflows").glob("*.yml")):
            self.assertEqual(
                0o644,
                path.stat().st_mode & 0o777,
                f"{path.name} must be readable by everybody",
            )


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
