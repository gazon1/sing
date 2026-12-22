#!/usr/bin/env python3
"""check-action-pins.py — every third-party action is pinned to a commit.

A tag is a name that can be moved. `actions/checkout@v7` says which release
the workflow meant when it was written, and nothing about what it will run
tomorrow: the tag can be moved to a different commit, and the workflow runs
the new commit without anybody reviewing it. Pinning to a commit SHA says
exactly what runs, and the version next to it keeps the pin readable.

The rule
--------

Every `uses:` in a generated workflow and in a local Composite Action that
names a third-party action is `owner/repository@<40 hex characters>`, and
the base of that reference is in the lock file
(`.github/pkl/actions.lock.yml`). Two kinds of references are exempt:

  - a local action (`./.github/actions/...`): it is code in this
    repository, pinned by the commit the workflow runs from;
  - a container image (`docker://...`): it is not an action reference.

How the YAML is read
--------------------

The documents are read by the Pantry package `pkl.pipe`, through the module
`.github/pkl/lib/WorkflowDocuments.pkl`: the files go into the command on
standard input and come back as JSON. The parser that reads the generated
YAML is therefore the parser that wrote it, at the version the generator
pins — and the script holds no YAML parser of its own.

What this gate does not check
-----------------------------

Whether the commit is the one the release points at. That is the job of the
lock file, which Renovate updates; this gate only makes sure that every
reference is a commit, and that every reference is one the lock file knows.

Usage:
    python3 scripts/check-action-pins.py
    python3 scripts/check-action-pins.py --quiet
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
ACTIONS_DIR = REPO_ROOT / ".github" / "actions"
LOCK_FILE = REPO_ROOT / ".github" / "pkl" / "actions.lock.yml"
PKL_PROJECT_DIR = REPO_ROOT / ".github"
DOCUMENTS_MODULE = PKL_PROJECT_DIR / "pkl" / "lib" / "WorkflowDocuments.pkl"
GENERATOR = REPO_ROOT / "scripts" / "pkl-workflows.py"

SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
LOCK_ENTRY_PATTERN = re.compile(
    r"^\s*- uses: (?P<base>\S+)@(?P<sha>[0-9a-f]{40}) # (?P<version>\S+)\s*$"
)
MARKER = "__action_reference_file__"


class PinError(RuntimeError):
    """A failure that stops the gate before it reports anything."""


def load_generator():
    """The generator module, imported for its CLI lookup.

    The lookup of the pinned Pkl CLI is the generator's business: it is the
    command that has to agree with `mise.toml`, and there is one place that
    knows how to find it.
    """
    spec = importlib.util.spec_from_file_location("pkl_workflows", GENERATOR)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def yaml_files() -> list[Path]:
    """Every file that can name a third-party action."""
    files = sorted(WORKFLOWS_DIR.glob("*.yml"))
    files.extend(sorted(ACTIONS_DIR.glob("*/action.yml")))
    return files


def stream(files: list[Path]) -> str:
    """The files as one YAML stream, each behind a marker document.

    The marker names the file, so that a document that fails a check can be
    reported with the file it came from.

    Every file contributes two documents: the marker, and the file itself.
    A `---` opens each of them, so that the marker of a file is a document
    of its own and not a key of the document before it — without it the
    parser merges the marker into the previous mapping, and the file the
    document came from is lost.
    """
    parts: list[str] = []
    for path in files:
        relative = path.relative_to(REPO_ROOT)
        parts.append(f"---\n{MARKER}: {relative}\n---\n")
        parts.append(path.read_text(encoding="utf-8"))
        parts.append("\n")
    return "".join(parts)


def documents(binary: str, files: list[Path]) -> list[tuple[str, dict]]:
    """The documents of the files, with the name of the file they came from."""
    result = subprocess.run(
        [
            binary,
            "eval",
            "--project-dir",
            str(PKL_PROJECT_DIR),
            "-f",
            "json",
            str(DOCUMENTS_MODULE),
        ],
        cwd=REPO_ROOT,
        input=stream(files),
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise PinError(
            "the Pkl evaluation of the workflows failed.\n"
            + (result.stdout or "")
            + (result.stderr or "")
        )
    try:
        parsed = json.loads(result.stdout or "[]")
    except json.JSONDecodeError as error:
        raise PinError(f"the Pkl evaluation did not render JSON: {error}") from error

    documents_with_names: list[tuple[str, dict]] = []
    current = "<unknown>"
    for document in parsed:
        if not isinstance(document, dict):
            continue
        if MARKER in document:
            current = str(document[MARKER])
            continue
        documents_with_names.append((current, document))
    return documents_with_names


def references(document: dict) -> list[str]:
    """Every `uses:` value of a document, at any depth."""
    found: list[str] = []

    def walk(node: object) -> None:
        if isinstance(node, dict):
            for key, value in node.items():
                if key == "uses" and isinstance(value, str):
                    found.append(value)
                else:
                    walk(value)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(document)
    return found


def locked_bases() -> dict[str, str]:
    """The bases the lock file knows, with the commit each is pinned to."""
    if not LOCK_FILE.is_file():
        raise PinError(f"{LOCK_FILE} does not exist.")
    entries: dict[str, str] = {}
    for line in LOCK_FILE.read_text(encoding="utf-8").splitlines():
        match = LOCK_ENTRY_PATTERN.match(line)
        if match is not None:
            entries[match.group("base")] = match.group("sha")
    return entries


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--quiet",
        action="store_true",
        help="report only the failures",
    )
    args = parser.parse_args(argv)

    files = yaml_files()
    if not files:
        print("error: there are no workflow files to check.", file=sys.stderr)
        return 1

    try:
        generator = load_generator()
        binary, version = generator.pkl_binary()
        expected = generator.pinned_pkl_version()
        if version != expected:
            raise PinError(
                f"The Pkl CLI is {version}, but mise.toml pins {expected}. "
                "Install the pinned version with 'mise install pkl'."
            )
        locked = locked_bases()
        loaded = documents(binary, files)
    except PinError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1

    failures: list[str] = []
    checked = 0
    for name, document in loaded:
        for value in references(document):
            if value.startswith("./") or value.startswith("docker://"):
                continue
            checked += 1
            base, _, reference = value.partition("@")
            if not reference or not SHA_PATTERN.match(reference):
                failures.append(f"{name}: '{value}' is not pinned to a commit")
                continue
            if base not in locked:
                failures.append(
                    f"{name}: '{base}' is not in the lock file "
                    f"({LOCK_FILE.relative_to(REPO_ROOT)})"
                )
                continue
            if locked[base] != reference:
                failures.append(
                    f"{name}: '{base}' is pinned to {reference}, but the lock "
                    f"file says {locked[base]}"
                )

    if failures:
        print("Unpinned third-party actions:", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        print(
            "Pin the action with 'python3 scripts/update-actions-lock.py "
            "<owner>/<repository>@<version>' and regenerate.",
            file=sys.stderr,
        )
        return 1

    if not args.quiet:
        print(f"OK — {checked} third-party action reference(s), all pinned to a commit")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
