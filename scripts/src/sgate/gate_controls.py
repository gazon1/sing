"""sgate.gate_controls — the control machinery: appliers, gate records, tables.

Data and the appliers that execute it, in one place, so a control is declared
once. A control used to be declared twice — as data in `_registry.py` and as a
hand-written twin in `check-gate-wiring.py` — and the two copies drifted: the
registry's `rule-intent` control named a `detekt.yml` pattern that had not
been in the file since the rules were reorganised, and the copy that rotted was
never the one that ran, so nothing said so.

The registry is now the only place a control is declared. This module holds
the machinery that executes a declaration: the appliers for each edit kind,
the records the harness keeps, and the tables the harness runs.

Nothing here imports `sgate`: the module is loaded by `check-gate-wiring.py`,
which owns the path discipline that decides which checkout's registry is read.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

#: The repository root, derived from this file's own location. This module
#: imports nothing from the project on purpose — it is loaded by
#: `check-gate-wiring.py`, which owns the path discipline that decides which
#: checkout's registry is read — so the root has to come from here.
_REPO_ROOT = Path(__file__).resolve().parents[3]

#: A sabotage: a callable that changes the tree so a gate must fail.
Control = Callable[[Path], None]

def _replace(old: str, new: str, *, count: int = -1) -> Control:
    """Substitute `old` → `new`, refusing when `old` is not in the file.

    The refusal is the point. Four controls in this registry once matched
    nothing after their target moved on (the test-runs floor, the Room schema
    version, an unwired-backlog anchor, a README schema claim): `replace`
    changed nothing, the gate read an untouched file, correctly passed, and the
    harness reported a control that had proved nothing. A no-op control is
    worse than no control — it is reported as a passing one.
    """

    def control(p: Path) -> None:
        text = p.read_text(encoding="utf-8")
        assert old in text, f"sabotage would be a no-op: {old[:60]!r} not in {p}"
        p.write_text(text.replace(old, new, count), encoding="utf-8")

    return control

def _regex_sub(pattern: str, repl: str, *, count: int = 1, flags: int = 0) -> Control:
    """`re.subn` with the match asserted, so a value that moved cannot no-op."""

    def control(p: Path) -> None:
        text = p.read_text(encoding="utf-8")
        new, n = re.subn(pattern, repl, text, count=count, flags=flags)
        assert n >= 1, f"sabotage would be a no-op: {pattern!r} matched nothing in {p}"
        p.write_text(new, encoding="utf-8")

    return control

def _append(text: str) -> Control:
    """Append text — the shape for "introduce the thing this gate hunts"."""

    def control(p: Path) -> None:
        p.write_text(p.read_text(encoding="utf-8") + text, encoding="utf-8")

    return control

def _drop_lines(needle: str) -> Control:
    """Delete every line containing `needle`; at least one must exist."""

    def control(p: Path) -> None:
        lines = p.read_text(encoding="utf-8").splitlines()
        kept = [ln for ln in lines if needle not in ln]
        assert len(kept) < len(lines), f"sabotage would be a no-op: no line with {needle!r} in {p}"
        p.write_text("\n".join(kept) + "\n", encoding="utf-8")

    return control

def _add_then_remove_backlog_field(p: Path) -> None:
    """backlog-issue-refs sabotage: add a Backlog field to one OPEN issue, then remove it.

    The snapshot has 94 OPEN issues and none carry a Backlog field — the gate is
    already failing on a clean tree. A plain "remove Backlog field" sabotage fails
    with "no OPEN issue has a Backlog field to remove".

    The fix: the sabotage adds a Backlog field to the first OPEN issue that lacks
    one. This changes the gate's verdict from "94 issues missing Backlog" to
    "93 issues missing Backlog" — still failing, but measurably different.
    A subsequent sabotage run (or restore) removes that same field, returning to
    the 94-missing state. The control is the delta in the gate's error count.
    """
    import json as _json

    data = _json.loads(p.read_text(encoding="utf-8"))
    for item in data:
        if item.get("state") != "OPEN":
            continue
        body = item.get("body") or ""
        if _BACKLOG_FIELD_RE.search(body):
            continue  # already has one — skip
        # Add a Backlog field at the end of the body.
        item["body"] = body.rstrip("\n") + "\n\nBacklog: gazon-sabotage-probe\n"
        p.write_text(_json.dumps(data, indent=2) + "\n", encoding="utf-8")
        return
    raise AssertionError("sabotage would be a no-op: no OPEN issue without a Backlog: field")

def _age_directory(days: int) -> Control:
    """Set a directory's mtime into the past — for gates that read staleness."""

    def control(p: Path) -> None:
        old = time.time() - days * 86400
        os.utime(p, (old, old))

    return control

def _git_dir_of(repo: Path) -> Path:
    """The git dir of a checkout, resolved WITHOUT git.

    `git rev-parse --absolute-git-dir` would answer the question, but it is a
    git command that names a tree, and the gate that watches those commands
    reads a `cwd=` argument as "this command works on that tree" — a tree it
    cannot verify is this checkout. The `.git` file or directory says the same
    thing without asking git anything.
    """
    dot_git = repo / ".git"
    if dot_git.is_dir():
        return dot_git
    if dot_git.is_file():
        text = dot_git.read_text(encoding="utf-8").strip()
        if text.startswith("gitdir:"):
            target = Path(text.split(":", 1)[1].strip())
            return target if target.is_absolute() else (repo / target)
    return dot_git


def _hooks_path_state_file(repo: Path) -> Path:
    """Where the hooks-path sabotage keeps the worktree config it replaced."""
    return _git_dir_of(repo) / "sgate-sabotage" / "hooks-config-previous"


def _hooks_path_shared_state_file(repo: Path) -> Path:
    """Where the hooks-path sabotage keeps the shared `core.hooksPath` it replaced."""
    return _git_dir_of(repo) / "sgate-sabotage" / "hooks-path-previous"


#: The `core.hooksPath` the sabotage installs in the SHARED config: absolute,
#: and pointing at a checkout that is not this one. That is the defect the
#: gate names — hooks installed in the shared config, running out of another
#: checkout — and it is the one the gate reports in every environment. The
#: worktree-hook part of the sabotage is skipped in CI (a CI clone installs
#: no worktree hooks), so a control that relied on it alone would look like
#: it proved nothing there.
FOREIGN_HOOKS_PATH = "/nonexistent/another-checkout/.githooks"


def _git_dir_path(repo: Path) -> Path:
    proc = subprocess.run(
        ["git", "rev-parse", "--git-dir"],
        cwd=repo,
        capture_output=True,
        text=True,
    )
    git_dir = Path(proc.stdout.strip() or str(repo / ".git"))
    if not git_dir.is_absolute():
        git_dir = (repo / git_dir).resolve()
    return git_dir


def _git_common_dir_path(repo: Path) -> Path:
    """The shared git dir: the config every worktree of this clone reads."""
    proc = subprocess.run(
        ["git", "rev-parse", "--git-common-dir"],
        cwd=repo,
        capture_output=True,
        text=True,
    )
    common = Path(proc.stdout.strip() or str(repo / ".git"))
    if not common.is_absolute():
        common = (repo / common).resolve()
    return common


def _hooks_path_sabotage(p: Path) -> None:
    """Remove worktree hook config; hooks must be installed in config.worktree."""
    repo = p.parent.parent
    wt_config = _git_dir_path(repo) / "config.worktree"
    shared_config = _git_common_dir_path(repo) / "config"
    state = _hooks_path_state_file(repo)
    state.parent.mkdir(parents=True, exist_ok=True)
    previous = wt_config.read_bytes() if wt_config.exists() else b""
    state.write_bytes(previous)
    # The shared `core.hooksPath` this sabotage installs, and the value it
    # replaces, so the restore puts the shared config back exactly.
    shared_state = _hooks_path_shared_state_file(repo)
    read_shared = subprocess.run(
        ["git", "config", "--file", str(shared_config), "--get", "core.hooksPath"],
        cwd=repo,
        capture_output=True,
        text=True,
    )
    shared_state.write_text(read_shared.stdout.strip() if read_shared.returncode == 0 else "")
    subprocess.run(
        ["git", "config", "--file", str(shared_config), "core.hooksPath", FOREIGN_HOOKS_PATH],
        cwd=repo,
        check=False,
    )
    subprocess.run(
        ["git", "config", "--file", str(wt_config), "--unset-all", "extensions.worktreeConfig"],
        cwd=repo,
        check=False,
    )
    for event in ("pre-commit", "post-checkout", "post-merge", "pre-push"):
        # Remove hk-* hook names for these events.
        proc = subprocess.run(
            ["git", "config", "--file", str(wt_config), "--get-regexp", r"^hook\.hk-.*\.event$"],
            cwd=repo,
            capture_output=True,
            text=True,
        )
        for line in proc.stdout.splitlines():
            parts = line.split(None, 1)
            if len(parts) != 2 or parts[1] != event:
                continue
            name = parts[0].removeprefix("hook.").removesuffix(".event")
            subprocess.run(
                ["git", "config", "--file", str(wt_config), "--unset-all", f"hook.{name}.command"],
                cwd=repo,
                check=False,
            )
            subprocess.run(
                ["git", "config", "--file", str(wt_config), "--unset-all", f"hook.{name}.event"],
                cwd=repo,
                check=False,
            )
    # Also leave the old shared hooksPath absent/harmful state untouched; the
    # gate must fail because this worktree has no installed config hooks.
    if wt_config.exists() and wt_config.stat().st_size == 0:
        wt_config.unlink()

def _hooks_path_restore(p: Path) -> None:
    """Restore the worktree hook config the sabotage removed."""
    repo = p.parent.parent
    wt_config = _git_dir_path(repo) / "config.worktree"
    shared_config = _git_common_dir_path(repo) / "config"
    state = _hooks_path_state_file(repo)
    shared_state = _hooks_path_shared_state_file(repo)
    if shared_state.is_file():
        previous_shared = shared_state.read_text(encoding="utf-8").strip()
        shared_state.unlink()
        if previous_shared:
            subprocess.run(
                ["git", "config", "--file", str(shared_config), "core.hooksPath", previous_shared],
                cwd=repo,
                check=False,
            )
        else:
            subprocess.run(
                ["git", "config", "--file", str(shared_config), "--unset-all", "core.hooksPath"],
                cwd=repo,
                check=False,
            )
    if not state.is_file():
        return
    previous = state.read_bytes()
    state.unlink()
    if previous:
        wt_config.write_bytes(previous)
    elif wt_config.exists():
        wt_config.unlink()

def _strip_suppression_reason(p: Path) -> None:
    """suppression-intent: remove the comment justification under `@file:Suppress`."""
    lines = p.read_text(encoding="utf-8").splitlines(keepends=True)
    assert lines[0].startswith("@file:Suppress"), "unexpected file shape"
    assert lines[1].lstrip().startswith("//"), "no reason line to strip"
    out, dropped = [lines[0]], 0
    for line in lines[1:]:
        if line.lstrip().startswith("//"):
            dropped += 1
            continue
        if dropped and not line.strip():
            continue
        out.append(line)
    assert dropped >= 2, f"expected a multi-line reason, found {dropped}"
    p.write_text("".join(out), encoding="utf-8")

@dataclass(frozen=True)
class ScriptGate:
    """A script gate plus the single input change that must make it fail."""

    name: str
    cmd: list[str]
    # The file the control changes, and the change itself. Both come from the
    # registry: a control is declared once, in `_registry.py`, and the harness
    # fills them from there. The defaults are empty because the twin does not
    # know them — a twin that carried its own copy is how the two drifted.
    sabotage_path: str = ""
    sabotage: Control | None = None
    why: str = ""
    # A directory target is restored by mtime, not by content: `check-openspec-stale`
    # reads staleness from `stat().st_mtime`, so a content comparison would report
    # a failed restore for a mutation that was correct.
    target_is_dir: bool = False
    # When True, this control is skipped on a dirty tree (partial test results
    # on disk from a filtered --tests run). The sabotage raises the floor above
    # any plausible count, so it can only fail on a tree with a full-suite XML.
    sabotage_requires_clean_tree: bool = False
    # True when the gate has a meaningful clean-tree invocation. When False, the
    # clean-tree guard is waived — use for gates that are known to fail on a clean
    # tree due to un-triaged real state (e.g. open entries tracking closed issues).
    needs_clean_run: bool = True
    # Extra restoration, run after the content is put back.
    #
    # The default restore is `write_text(original)` and that restores *content* only.
    # A sabotage that also changes git state — `git rm --cached` is the one that
    # mattered — therefore left the index describing a different tree than the files
    # on disk, and the residue survived into the next run: `.githooks/pre-push` came
    # back as "deleted in index, present untracked", which is exactly the condition
    # check-hooks-path.py is supposed to report. The control was breaking the gate it
    # was proving.
    #
    # So a sabotage that touches anything but file content must say how to put it
    # back. Leaving this empty for such a sabotage is the bug this field exists for.
    sabotage_restore: Control | None = None

SCRIPT_GATES = [
    ScriptGate(
        name="text-field-transformations-table",
        cmd=[sys.executable, "scripts/check-text-field-transformations-table.py"],
        why=(
            "a transformation's rule is a promise about what the field accepts, "
            "and a table that is wrong about it sends an agent to write a field "
            "that takes three digits where the code takes two"
        ),
    ),
    ScriptGate(
        name="platform-reference-ports",
        cmd=[sys.executable, "scripts/check-platform-reference-ports.py"],
        why=(
            "the platform reference is the map of the seam, and a map that names "
            "a port the code deleted sends a reader to a type that is not there"
        ),
    ),
    ScriptGate(
        name="profile-reset-inventory",
        cmd=[sys.executable, "scripts/ci/check-profile-reset-inventory.py"],
        why=(
            "a table added to the Room schema is not a row in a document, so the "
            "document that says the profile reset reaches the whole profile stays "
            "true in the prose while the code has stopped reaching it — and the next "
            "E2E flow finds the leftover row and blames the test"
        ),
    ),
    ScriptGate(
        name="detekt-registrations",
        cmd=["./scripts/check-detekt-registrations.sh"],
        why="a RuleSetId with no detekt.yml block never loads, so the rule never runs",
    ),
    # The baseline ratchet is not here: its control is a fixture, and a fixture
    # that builds a repository of its own is in FIXTURE_GATES below.
    # The app coverage floor, declared where Kover reads it.
    #
    # The floors were declared in the root build script for months, in a
    # `plugins.withId("org.jetbrains.kotlinx.kover")` block that never executed
    # — probed with a `println`, the line never appeared. The root project has
    # no Kover extension of its own to configure, so the floors it declared
    # were evaluated by no task. The CI step that reads them was green no
    # matter what the coverage was.
    #
    # The sabotage is in the registry (`_registry.GATE_CONTROLS`), and this
    # entry is its twin: the harness fills the edit from there, and Part J
    # fails when the two disagree about the file or the command.
    # The coverage report measures every module that is in it.
    #
    # The list of test tasks that feed the aggregated report is written by
    # hand, in the root build script. A module added to the build is not added
    # to that list, so its tests never run in the coverage job.
    #
    # The sabotage is in the registry (`_registry.GATE_CONTROLS`), and this
    # entry is its twin: the harness fills the edit from there, and Part J
    # fails when the two disagree about the file or the command.
    ScriptGate(
        name="coverage-task-list",
        cmd=[sys.executable, "scripts/check-coverage-task-list.py", "--quiet"],
        sabotage_path="build.gradle.kts",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a module whose classes are in the coverage denominator but whose "
            "tests never run is scored as 0% covered, and the number reads "
            "like a coverage problem rather than a measurement one"
        ),
    ),
    ScriptGate(
        name="coverage-floor-declaration",
        cmd=[sys.executable, "scripts/check-coverage-floor-declaration.py", "--quiet"],
        sabotage_path="build.gradle.kts",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a floor that is declared where nothing reads it is a floor nobody "
            "enforces, and the step that reports it stays green"
        ),
    ),
    # The CI timeout covers the instrumented run.
    #
    # The cost of the instrumented run is measured, and the timeout that has to
    # cover it was a literal. The two are compared here, so that a timeout too
    # small for the measurement is a finding rather than a killed job.
    #
    # The sabotage is in the registry (`_registry.GATE_CONTROLS`), and this
    # entry is its twin: the harness fills the edit from there, and Part J
    # fails when the two disagree about the file or the command.
    #
    # A published coverage number is compared with the measurement it was
    # read from.
    ScriptGate(
        name="published-measurements",
        cmd=[sys.executable, "scripts/check-published-measurements.py"],
        sabotage_path="docs/decisions/2026-10-22-the-app-coverage-floor-lives-in-the-settings.md",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a published number is a claim about a measurement, and the claim "
            "outlives the measurement it was read from: \"2.82M instructions\" "
            "survived a real measurement because the percentages are a ratio, and "
            "a ratio is the same at every level of the report"
        ),
    ),
    # Every test task runs with the heap the record holds.
    ScriptGate(
        name="memory-budget",
        cmd=[sys.executable, "scripts/check-memory-budget.py", "--quiet"],
        sabotage_path="shared/build.gradle.kts",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a heap that nobody checks is a claim made six times over: the "
            "measurement behind 1536 MB lived in an ADR that no build read"
        ),
    ),
    ScriptGate(
        name="build-toolchain-matrix",
        cmd=[sys.executable, "scripts/check-build-toolchain-matrix.py"],
        sabotage_path="docs/architecture/build-toolchain-matrix.md",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a pinned Kotlin/Gradle/AGP combination outside a published "
            "compatibility range must stay an explicit, evidence-backed "
            "exception rather than silently reading as upstream support"
        ),
    ),
    ScriptGate(
        name="coverage-timeout",
        cmd=[sys.executable, "scripts/check-coverage-timeout.py", "--quiet"],
        sabotage_path=".github/workflows/ci.yml",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "a timeout that fires on a healthy instrumented run reports a failure "
            "that says nothing about the code"
        ),
    ),
    ScriptGate(
        name="coverage-contract",
        cmd=[sys.executable, "scripts/check-coverage-contract.py"],
        sabotage_path=".github/workflows/ci.yml",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "the cluster reports every member that fails, so breaking one member "
            "must make the cluster fail — a cluster that swallowed a member failure "
            "would be one green row over three red checks"
        ),
    ),
    ScriptGate(
        name="recorded-ci-jobs",
        cmd=[sys.executable, "scripts/check-recorded-ci-jobs.py"],
        sabotage_path=".github/workflows/ci.yml",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "the published price of the CI loop is a record of one run, and it goes "
            "stale when the workflow's jobs change: a job renamed leaves the record "
            "pricing a loop that no longer exists, and the page keeps publishing the "
            "old structure until somebody re-records it"
        ),
    ),
    ScriptGate(
        name="issue-registry",
        cmd=[sys.executable, "scripts/check-issue-registry.py", "--quiet"],
        why=(
            "a record that points at another change is a record of something else, and it "
            "looks like coverage: the next session reads the record, believes the change "
            "is known, and never learns what the change actually was. Four changes reached "
            "main with no entry at all, which is the same defect one step further from the "
            "surface"
        ),
    ),
    ScriptGate(
        name="agents-pointers",
        cmd=[sys.executable, "scripts/check-agents-pointers.py", "--quiet"],
        why=(
            "a pointer that does not resolve sends the next session looking for a file that "
            "is not there: the note that was written to remove the stop becomes the stop. "
            "The pointer that started it named the harness file for exemptions that live "
            "in the conventions test"
        ),
    ),
    ScriptGate(
        name="review-verdicts",
        cmd=[sys.executable, "scripts/check-review-verdicts.py", "--quiet"],
        why=(
            "a review that leaves no trace is a promise with nothing behind it: the next "
            "session cannot tell whether the change was reviewed, what was found, or "
            "whether the findings were fixed. The review of the issue-registry gate found "
            "four real defects, and the tree said nothing about it"
        ),
    ),
    ScriptGate(
        name="test-tags-catalogue",
        cmd=[sys.executable, "scripts/check-test-tags-catalog.py", "--check"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        #
        # Without this twin the gate had a control in the registry and nothing
        # that ran: Part J asks "does every registered gate have a positive
        # control?", and it looked for the answer among the twins. A control
        # that no twin names is a control nobody executes — the gate is
        # registered, the probe is written, and the two never meet.
        why=(
            "the catalogue is the promise about which ids a flow may address, and a tag "
            "whose value was renamed in the code leaves the promise describing the old "
            "world: the flow keeps using an id that no screen answers to, and the failure "
            "lands on a device rather than in a gate"
        ),
    ),
    ScriptGate(
        name="hooks-path",
        cmd=[sys.executable, "scripts/check-hooks-path.py", "--quiet"],
        # Remove the worktree's config-hook installation: a checkout with no
        # hooks installed in config.worktree silently runs no hooks.
        sabotage_restore=_hooks_path_restore,
        why=(
            "hooks must be installed in this worktree's own config.worktree. "
            "A worktree with no installed config hooks is a checkout that silently runs no hooks"
        ),
    ),
    ScriptGate(
        name="hook-gates",
        cmd=[sys.executable, "scripts/check-hook-gates.py"],
        # The sabotage is declared in the registry (config/hooks/pre-push.json
        # loses one detekt module) and filled in from there: the file the
        # control changes and the command it runs are the registry's, so the
        # two copies cannot drift apart.
        why=(
            "the hook judges three gates of forty-one and the modules a change reaches; the CI "
            "judges every module. That difference is written down in config/hooks/pre-push.json, "
            "and the record is the only place it can be read. A module the CI judges and the "
            "record does not mention is a difference nobody can see"
        ),
    ),
    ScriptGate(
        name="skill-drift",
        cmd=[sys.executable, "scripts/check-skill-drift.py"],
        # A wrong command name *inside* the generated block. Editing it by hand is
        # exactly the mistake the gate exists to catch, and it is a content change
        # the default restore puts back — no index games, no custom restore.
        why=(
            "a skill that lists commands the tool does not have sends an agent to run "
            "something that does not exist"
        ),
    ),
    ScriptGate(
        name="dead-settings",
        cmd=[sys.executable, "scripts/check-dead-settings.py", "--quiet"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        #
        # It used to remove a baseline entry, so the field it exempts became
        # reportable. That was a good control while the baseline carried one —
        # it exercised the whole chain, waiver to report — and it became a
        # control that proved nothing twice: first when `Notifications.reminderDefault`
        # got wired (#657) and the baseline no longer needed it, then when
        # `Notifications.sound` stopped being dead because `PLUMBING` was
        # narrowed to file kinds. Both times the match went stale and the
        # control raised "sabotage would be a no-op".
        #
        # Then the weekend flags were wired and their waivers were removed, and
        # the baseline became empty — which left the control matching a line
        # that only existed in a *comment* and changing that, while the gate
        # correctly stayed green. A control that edits a file without changing
        # what the gate reads is not a control.
        #
        # So the sabotage now goes at the gate's own promise: a persisted
        # setting that no feature reads. It adds a field to the settings model,
        # and the gate must report it.
        why="a persisted setting rendered in Settings and read by no feature is a " +
            "control that looks like it works; every baseline line is a claim that " +
            "needs its own justification",
    ),
    ScriptGate(
        name="sync-allowlist-regenerated",
        cmd=[sys.executable, "scripts/check-sync-allowlist-regenerated.py"],
        why="the seed is generated from the derived lists, and the derived lists are "
            "the models' own field names — so a field that gets into the seed and not "
            "into any model is a name nobody sends, and it reads like a rule. The gate "
            "also reads the rows the migrations hold for the server's table, so a field "
            "the server may write that no model has is caught there, and a row the "
            "reader cannot make sense of is reported rather than passed over",
    ),
    ScriptGate(
        name="provenance",
        cmd=[sys.executable, "scripts/check-provenance.py"],
        # The registry, not a source file. Sabotaging a source file would prove the
        # wrong direction: every PORTED file already carries a marker, so removing
        # one would test nothing. Removing a *row* is the honest control — it
        # leaves a file naming an upstream with no registry entry, which is the
        # exact state the gate was written to reject.
        why="a GPL upstream named in production code with no registry row is a licence claim nobody is tracking",
    ),
    ScriptGate(
        name="pro-licence-boundary",
        cmd=[sys.executable, "scripts/check-pro-licence-boundary.py"],
        # The vendor dependency, reintroduced into a free build file. That is the exact
        # regression this gate exists to catch: `ru.ok.tracer` was a direct `implementation`
        # dependency of `:shared` and `:androidApp` until 2026-10-05, so it is a change
        # that has already happened once and can happen again by copy-paste.
        why="proprietary code in an Apache-2.0 module makes the published licence a claim the project cannot honour",
    ),
    ScriptGate(
        name="traceability-ratchet",
        cmd=[sys.executable, "scripts/check-traceability-ratchet.py"],
        # A spec, not the floor file. The floor is the gate's own configuration,
        # so raising it is a legitimate edit that must not be read as a
        # regression — the control has to make the *corpus* worse instead. This
        # is the shape of the change the gate exists for: claiming one more
        # target on a scenario that has no carrier for it. The `assert` is what
        # stops the control silently becoming a no-op if the spec is ever
        # reformatted — the failure this file was written for, and it already
        # happened once to the test-runs control.
        why="a scenario claiming a target nothing verifies is the one hole count that grows without anyone reading the diff",
    ),
    ScriptGate(
        name="workflow-exit-status",
        cmd=[sys.executable, "scripts/check-workflow-exit-status.py"],
        # The defect this gate exists for, restored exactly: four CI steps piped their
        # output into `tee`/`tail` and inherited that command's exit status, so a failing
        # `./gradlew` — 109 detekt findings on main — reported success. The sabotage puts
        # the pipe back on the step that runs every test and detekt task.
        why=(
            "a step whose status is the pipeline's last command cannot fail on its "
            "producer; the JVM job stayed green through 109 detekt findings for that reason"
        ),
    ),
    ScriptGate(
        name="workflow-env-context",
        cmd=[sys.executable, "scripts/check-workflow-env-context.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "the `env` context holds the variables a workflow defines, not the "
            "runner's environment, so `${{ env.ANDROID_HOME }}` expands to the empty "
            "string and a path built from it names nothing — silently, with no warning"
        ),
    ),
    ScriptGate(
        name="gate-registry-is-current",
        cmd=[sys.executable, "-m", "sgate", "render-registry", "--check"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        #
        # The probe edits the *generated* table, which is the only thing this gate
        # reads. A gate that only compared the file against itself would pass on
        # any file; the sabotage is what makes the comparison mean something.
        why=(
            "a catalogue of the gates that no longer matches the registry is a "
            "catalogue that answers questions about a gate set nobody runs — and the "
            "reader has no way to tell, because the file looks exactly as authoritative "
            "as the registry it drifted from"
        ),
    ),
    ScriptGate(
        name="maestro-flow-catalogue",
        cmd=[sys.executable, "scripts/check-maestro-flow-catalogue.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "a flow removed from the tree without a word leaves the suite smaller "
            "and the run green — the run reports the flows that are left, so the "
            "one that is gone is only visible in a diff nobody reads"
        ),
    ),
    ScriptGate(
        name="maestro-flow-qualification",
        cmd=[sys.executable, "scripts/check-maestro-flow-qualification.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "a flow that leaves the manual scope enters a blocking automated scope "
            "with nothing qualified it and nothing baselined it — the gate must "
            "refuse it rather than let the suite run it as if it had been shown to pass"
        ),
    ),
    ScriptGate(
        name="maestro-keyboard-commands",
        cmd=[sys.executable, "scripts/check-maestro-keyboard-commands.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "a `hideKeyboard` with nothing to hide is a BACK keypress: the editors "
            "are dialogs, so BACK dismisses them and the flow fails on an element "
            "the editor was holding — a red run that blames the app for a command "
            "the flow itself got wrong"
        ),
    ),
    ScriptGate(
        name="maestro-screen-geometry",
        cmd=[sys.executable, "scripts/check-maestro-screen-geometry.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "a flow that names a pixel is a claim about one display - the swipe "
            "only happens on a screen at least that tall, so the flow is green on "
            "the CI emulator and meaningless on a phone"
        ),
    ),
    ScriptGate(
        name="ui-wait-budgets",
        cmd=[sys.executable, "scripts/check-ui-wait-budgets.py"],
        # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
        # this entry exists so Part B proves the gate can actually fail.
        why=(
            "the instrumented suite and the Maestro flows wait for the same screen "
            "from two runners that cannot share a constant, and they drifted apart "
            "until the instrumented suite's 8 s made `android-device-tests` red on "
            "every run of `main` — one written budget is what keeps them honest"
        ),
    ),
    ScriptGate(
        name="release-tags",
        cmd=[sys.executable, "scripts/check-release-tags.py"],
        # A tag that produced no release is the failure this gate was written after:
        # `meta` proved the tag was on main with a green CI run, `publish` still did
        # not run, and the run ended with a red X that nobody read as "no release
        # exists". Three tags had already done it. Appending an unreleased tag to the
        # snapshot reproduces exactly that state — recorded as neither released nor
        # excused in `tags_without_release`.
        why=(
            "a tag whose pipeline ran to green `meta` and produced no release leaves "
            "the version tagged but unshipped, and nothing in the pipeline says so"
        ),
    ),
    ScriptGate(
        name="room-schema-integrity",
        cmd=[sys.executable, "scripts/check-room-schema-integrity.py"],
        # The exact defect this gate was written after: `SyncColumns.server_version`
        # was added to `sync_shadow`, the export moved to 37, and `SCHEMA_VERSION`
        # stayed at 36. Room's identity-hash check then failed for every user with
        # an existing database — an `IllegalStateException` at first query, invisible
        # to a suite whose tests each create their own database. Sabotaging the
        # annotation reproduces that state, so the control is the real bug rather
        # than a convenient one.
        # The value is matched by regex and the match is asserted, never replaced by
        # a literal. This entry had `SCHEMA_VERSION = 37` hardcoded; the schema moved
        # to 38, `replace` silently found nothing, the gate was handed an unmodified
        # file and correctly passed — and the control reported "it cannot detect
        # this", which reads like a broken gate rather than a broken control. A
        # control that quietly stops sabotaging is worse than no control, because it
        # is reported as a passing one. The `assert` makes the no-op loud instead.
        why="an entity change without a version bump passes every test and crashes every existing install on upgrade",
    ),
    ScriptGate(
        name="dependency-usage",
        cmd=[sys.executable, "scripts/check-dependency-usage.py", "--quiet"],
        # The gate runs against the repository, so the control can use the same
        # invocation and the same target every time — no fabricated resolution,
        # no Gradle, and no second input format to keep honest. Dropping one
        # allowlist line turns that dependency into a finding the gate must
        # report, which is exactly the moment the list stops matching reality.
        why="a dependency declared, resolved and imported by nothing costs a full release's build time and ships undetected — material-kolor sat on the classpath for one",
    ),
    ScriptGate(
        name="supabase-schema-integrity",
        cmd=[sys.executable, "scripts/check-supabase-schema-integrity.py"],
        # A migration, not a source file. The gate's subject is the agreement between a
        # file's header and its body, so the control has to move the body: appending a
        # function with no fingerprint is exactly what an edit to the schema looks like
        # before anyone re-derives the md5s, and it is the failure the gate exists for.
        #
        # Corrupting a fingerprint's *value* would have proved nothing. The gate has no
        # database, so it cannot know the correct md5; a control asserting a value it cannot
        # verify would be asserting the gate's own limit rather than testing the rule.
        why="a function added without a fingerprint makes the header understate the schema, and the "
             "header is the part a reader trusts; the live half of #221 needs credentials and stays "
             "manual, so this is the half that can be a gate",
    ),
    # doc-dead-refs: sabotage is in GATE_CONTROLS, filled by _prefer_registry_controls.
    # Part J requires a ScriptGate entry here so the control is recognised as present.
    #
    # `--strict` in the command, because the gate itself runs strict (the registry
    # passes it as a script argument). A control whose clean run is more lenient
    # than the gate it proves would pass on a tree the gate rejects — the control
    # would certify a state the build never accepts.
    ScriptGate(
        name="doc-dead-refs",
        cmd=[sys.executable, "scripts/check-doc-dead-refs.py", "--strict"],
        why="a new dead reference must fail until baselined",
    ),
    # The two cluster gates. Their members keep their own entries below, each
    # with its own control — a control proves that a check can fail, and one
    # control for a cluster of six would prove only that something in it can
    # fail. These two entries prove that the aggregate reports a member's
    # failure rather than swallowing it.
    ScriptGate(
        name="ci-workflow-shape",
        cmd=[sys.executable, "scripts/check-ci-workflow-shape.py"],
        why="a cluster that swallowed a member's failure would be one green row over three red checks",
    ),
    ScriptGate(
        name="detekt-governance",
        cmd=[sys.executable, "scripts/check-detekt-governance.py"],
        why="a cluster that swallowed a member's failure would be one green row over six red checks",
    ),
    # gate-registries: the gate that compares the two registries against each
    # other. Its input is the shell registry, so the sabotage adds a gate line
    # the Python registry does not know — the exact shape of drift the gate
    # exists to report. A control that broke the Python side instead would
    # prove the same property, but this one breaks the side the gate reads.
    ScriptGate(
        name="gate-registries",
        cmd=[sys.executable, "scripts/check-gate-registries.py", "--strict"],
        why="a gate line the Python registry does not know is drift the gate must report",
    ),
    # doc-links: the lychee gate. The command is the wrapper script, so
    # `_control_identity` resolves it to the same path the registry knows and
    # Part J can join the two. The sabotage appends a *markdown link* to a file
    # that does not exist, which is what this gate and only this gate looks at
    # — `check-doc-dead-refs.py` matches backticked paths, so the same text
    # would pass it. That is the point: the two gates cover different shapes of
    # reference, and a control that only one of them can fail proves nothing
    # about the other.
    ScriptGate(
        name="doc-links",
        cmd=["./scripts/check-doc-links.sh"],
        why="a documentation link that points at a file which is not there is a dead reference the reader follows and finds nothing",
    ),
    # ai-write-tools: removed — the invariant it policed ("a tool that writes a
    # user's data without saying so") is a test now, not a file: the tools are
    # called and the user's data is found unchanged, and the tools' own source is
    # scanned for a reach to a write repository. A registry of exceptions kept in
    # a file is a second thing to keep in step with the code, and the code can
    # change without it. See the 2026-10-23 ADR on the invariant being a test.
    #
    # backlog-issue-refs: removed — the gate and its script are gone, and the
    # snapshot it policed (94 OPEN issues, none with a Backlog field) was the
    # failure state it detected, so no control could tell "clean run" from
    # "sabotaged run": both exited 1. See the 2026-10-19 ADR on the three
    # removed gates.
    #
    # The two gates below were added on 2026-10-22, and both were written
    # because a commit of that day made something false and nothing said so.
    #
    # di-fixture-sync: a ViewModel that takes a route and a fixture table that
    # hands it a task id is a Koin graph that cannot be built. The probe puts
    # the wrong type back into the table — the drift that was committed — and
    # the gate has to name the mismatch.
    ScriptGate(
        name="di-fixture-sync",
        cmd=[sys.executable, "scripts/check-di-fixture-sync.py", "--check"],
        why="a definition and a fixture that disagree about their type crash the graph on the first screen that uses it, and the only test that says so is an hour away",
    ),
    # navigation-doc-sync: the navigation doc is a pointer — it is what an agent
    # reads to learn what opens what. The probe restores the row that went
    # false on 2026-10-22, so the gate has to catch a claim the code does not
    # support.
    ScriptGate(
        name="navigation-doc-sync",
        cmd=[sys.executable, "scripts/check-navigation-doc-sync.py", "--check"],
        why="a row that names a type the code does not name sends every agent that follows the pointer the wrong way",
    ),
        # a catalogue that lost a tool is a catalogue that sends a reader to a tool that is not there
        ScriptGate(
            name="tools-catalog",
            cmd=[sys.executable, "scripts/check-tools-catalog.py", "--check"],
            why=(
                'a catalogue that lost a tool is a catalogue that sends a reader to a tool that is not there'
            ),
        ),
        # The catalogue of the skills, generated from the frontmatter of every
        # SKILL.md. The command is `bash` because the generator is a shell
        # script — and it must run with `--check`, or the probe would rewrite
        # the catalogue instead of failing on it.
        ScriptGate(
            name="skills-catalog",
            cmd=["bash", "scripts/regen-skills-catalog.sh", "--check"],
            why=(
                'the catalogue is the index an agent chooses a skill from, and a stale '
                'line count or a stale description sends it to the wrong file'
            ),
        ),
        # The three controls below are declared in the registry (`_registry.GATE_CONTROLS`)
        # and the twins that ran them were never written: the gate was registered, the
        # probe was declared, and nothing ever broke the file the gate reads. The
        # registry holds the edit, so a twin is the name and the command, and the
        # harness fills in the rest.
        #
        # git-environment: a git command that reads a tree inherits the GIT_DIR a hook
        # exported and then reads the wrong tree — on 2026-10-23 one run of the test
        # suite wrote four values into the shared repository config. The probe appends
        # such a command to the gate's own source: the smallest change that makes the
        # rule find a violation.
        ScriptGate(
            name="git-environment",
            cmd=[sys.executable, "scripts/check-git-environment.py"],
            why=(
                'a git command that reads a tree inherits the GIT_DIR a hook exported, and '
                'then reads the tree the hook runs in instead of the tree it was pointed at'
            ),
        ),
        # agents-size: AGENTS.md is read by every session, in one go, and every line of
        # it is paid for whether the session needs it or not. The probe appends the
        # kind of prose that grew the file to 517 lines.
        ScriptGate(
            name="agents-size",
            cmd=[sys.executable, "scripts/check-agents-size.py"],
            why=(
                'the cheat sheet is read in one go by every session, so a file that grows '
                'past that point stops being read at all'
            ),
        ),
        # checkout-invariants: a bare checkout refuses every command, a lost hooks path
        # runs no hooks at all, and a lost keepalive kills the push after the hook said
        # the tree was clean. The probe changes the declared hooks path, so the live
        # checkout no longer matches the promise it is held to.
        ScriptGate(
            name="checkout-invariants",
            cmd=[sys.executable, "scripts/check-checkout-invariants.py"],
            why=(
                'a bare checkout refuses every command, a lost hooks path runs no hooks at '
                'all, and a lost keepalive kills the push after the hook said the tree was '
                'clean'
            ),
        ),
        ScriptGate(
            name="compose-stability-contract",
            cmd=[sys.executable, "scripts/check-compose-stability-config.py"],
            # The sabotage is declared in the registry (see _registry.GATE_CONTROLS);
            # this entry exists so Part J proves the gate can actually fail.
            #
            # Without this twin the gate would have a control in the registry and
            # nothing that runs it: Part J asks "does every registered gate have a
            # positive control?", and it looks for the answer among the twins.
            why=(
                "the stability contract is the only thing that tells the Compose compiler "
                "which types are stable; a name in it that resolves to nothing, or a "
                "contract no module reads, leaves every 'stable' claim in the repository "
                "a claim about a file the compiler never saw"
            ),
        ),
    # SC-011 promised an automated check that did not exist: the guarantee that the mobile build carries no external-agent code held only by nobody having moved a file yet
    ScriptGate(
        name="mobile-isolation",
        cmd=[sys.executable, "scripts/check-mobile-isolation.py", "--check"],
        why=(
            'SC-011 promised an automated check that did not exist: the guarantee that the mobile build carries no external-agent code held only by nobody having moved a file yet'
        ),
    ),
    # a traceability table is prose: a requirement can drop out of it, and a promised check can name a file nobody wrote, and neither fails anything
    ScriptGate(
        name="spec-requirement-traceability",
        cmd=[sys.executable, "scripts/check-spec-requirement-traceability.py", "--check"],
        why=(
            'a traceability table is prose: a requirement can drop out of it, and a promised check can name a file nobody wrote, and neither fails anything'
        ),
    ),
    # A seeded title that carries the run id names a row the seed can never
    # replace: the runner mints a fresh id on every attempt, so the row the
    # title names has never existed, each run creates a fresh row instead of
    # updating the old one, and the rows of earlier runs stay behind.
    ScriptGate(
        name="maestro-seeded-titles",
        cmd=[sys.executable, "scripts/check-maestro-seeded-titles.py"],
        why=(
            "a seeded title that carries the run id names a row the seed can never "
            "replace — each run creates a fresh row instead of updating the old one, "
            "and the rows of earlier runs stay behind"
        ),
    ),
        # a dismissal that precedes the input saves an empty draft and closes the editor — the flow passes and the user's words are gone
        ScriptGate(
            name="maestro-hidekeyboard",
            cmd=[sys.executable, "scripts/check-maestro-hidekeyboard.py"],
            why=(
                "a dismissal that precedes the input saves an empty draft and closes the editor — the flow passes and the user's words are gone"
            ),
        ),
        # The sabotage is in the registry (`_registry.GATE_CONTROLS`), and this
        # entry is its twin: the harness fills the edit from there, and Part J
        # fails when the two disagree about the file or the command.
    ScriptGate(
        name="tag-entity-normalized",
        cmd=[sys.executable, "scripts/ci/check-tag-entity-normalized.py"],
        why=(
            "a tag row that carries no normalized name cannot be found by the "
            "name a person typed, and the lookup goes by the normalized form"
        ),
    ),
    # The sabotage is in the registry (`_registry.GATE_CONTROLS`), and this
    # entry is its twin: the harness fills the edit from there, and Part J
    # fails when the two disagree about the file or the command.
    ScriptGate(
        name="migration-index-naming",
        cmd=[sys.executable, "scripts/ci/check-migration-naming.py"],
        why=(
            "an index whose name does not say what it indexes is a name nobody "
            "can reason about later: the convention is the only map from a query "
            "plan to an index"
        ),
    ),
        # the size of the suite a pull request runs was fiction: the conventions said six flows, four of them did not exist, and the tag had spread to 45 — and nobody noticed, because the tag is what selects and the prose is what people plan against
        ScriptGate(
            name="maestro-smoke-suite",
            cmd=[sys.executable, "scripts/check-maestro-smoke-suite.py"],
            why=(
                'the size of the suite a pull request runs was fiction: the conventions said six flows, four of them did not exist, and the tag had spread to 45 — and nobody noticed, because the tag is what selects and the prose is what people plan against'
            ),
        ),
    # The touch-target gate: an interactive node whose size is fixed below
    # 48 dp is a control a finger cannot hit, and the order of the chain
    # decides whether the size caps the hit area or only shapes the picture.
    #
    # The control plants the violation in the file that defines the correct
    # control — `core/ui/TouchTarget.kt` — because that is where the two
    # meet: a file that uses the helper and still breaks the rule. The first
    # version of the gate skipped every file that mentioned `touchTarget`, so
    # the helper's own file was the one place a violation could hide.
    #
    # The gate also had no control at all, which is how its blindness
    # survived: it was registered, blocking, and green on a corpus that
    # contains every shape it claimed to catch.
    ScriptGate(
        name="touch-targets",
        cmd=[sys.executable, "scripts/check-touch-targets.py"],
        sabotage_path="shared/src/commonMain/kotlin/com/singularity/todo/core/ui/TouchTarget.kt",
        sabotage=None,  # filled from _registry.GATE_CONTROLS by _prefer_registry_controls
        why=(
            "an interactive target below 48 dp is a control a finger cannot hit, and "
            "the expansion has to come before the size: applied after it, the size "
            "caps the hit area and the target stays small however the chain is read"
        ),
    ),
        # the profiles are the vocabulary every test run reports itself in: a profile that declares a task nobody runs reports every run as incomplete, and a task that runs and is declared in no profile is evidence the report ignores
        ScriptGate(
            name="test-profiles",
            # No `--check` here either: this script's `--check` is the Click
            # house style, "report without failing". The control has to see the
            # gate FAIL, so it runs the gate the way the shell registry runs it.
            cmd=[sys.executable, "scripts/check-test-profiles.py"],
            why=(
                'the profiles are the vocabulary every test run reports itself in: a profile that declares a task nobody runs reports every run as incomplete, and a task that runs and is declared in no profile is evidence the report ignores'
            ),
        ),
]

@dataclass(frozen=True)
class FixtureGate:
    """A gate whose input is synthesised rather than mutated.

    `setup` writes whatever the gate reads into a temporary directory — a
    directory of JUnit XML, a captured Gradle log, a Kover report — and
    `cmd` is then run with `{tmp}` substituted, and must exit non-zero.
    It is a function rather than source text for the same reason controls
    are: written once, parsed once, at import.

    `needs_clean_run` records whether the gate can be run at all without its
    input. One of the three here cannot: `check-flaky-tests.py` requires
    `--current`, so there is no invocation that means "the clean repository" to it. The clean-run
    guard is not weakened for them — it is *inapplicable*, and saying so
    explicitly is the point. A guard that is silently skipped for an unstated
    reason is the same defect one level up: a check that cannot run, reported
    as a check that passed.

    `clean_cmd` is the command that *does* mean "the clean repository": the
    gate's own command, run against the real input instead of the synthesised
    one. It cannot be derived from `cmd`, because `cmd` is a **template** — it
    carries `{tmp}`, and a template run literally asks a command to read a path
    that does not exist. The answer is "failed", which says nothing about the
    gate, and the harness reads it as "this gate is already red" — a verdict
    about a path that was never there. So a control that declares a clean run
    has to say which command that is.
    """

    name: str
    cmd: list[str]
    setup: Callable[[Path], None]
    why: str
    # True when the gate has a meaningful clean-tree invocation, i.e. the
    # "already red would mask the sabotage" guard applies.
    needs_clean_run: bool = True
    #: The command that means "the clean repository" for this gate: the gate's
    #: own command, run on the real input. Required when `needs_clean_run` is
    #: true — see the class docstring for why it cannot be derived from `cmd`.
    clean_cmd: list[str] | None = None

    def __post_init__(self) -> None:
        if self.needs_clean_run and self.clean_cmd is None:
            raise ValueError(
                f"{self.name}: a control with a clean run needs `clean_cmd` — the "
                "command that means 'the clean repository'. The fixture command "
                "carries a {tmp} placeholder, and running it literally asks a "
                "command to read a path that does not exist: the answer is "
                "'failed', which says nothing about the gate."
            )

def _setup_agent_review(root: Path) -> None:
    """A pull request whose comments carry no review.

    The input of this gate is a pull request, and a pull request does not
    exist in a clean checkout — so the control synthesises it. The fixture
    holds the two ways the check could be fooled: a comment that is not a
    review at all, and a comment that quotes the review format (the format is
    written down in the script, the pull request template and AGENTS.md, so a
    comment that quotes it is the cheapest way to fake a review).

    Both have to leave the check red. A check that a copy of the format can
    satisfy is a check that reports success forever.
    """
    comments = [
        {
            "body": "Looks good to me.",
            "html_url": "https://example.com/comment-1",
        },
        {
            "body": (
                "The review has to carry `<!-- agent-review -->` and a verdict.\n\n"
                "**Verdict:** pass\n"
            ),
            "html_url": "https://example.com/comment-2",
        },
    ]
    (root / "comments.json").write_text(json.dumps(comments), encoding="utf-8")


def _setup_agent_review_pointer(root: Path) -> None:
    """A verdict file that points at a pull request carrying no such change.

    The pull request carries a real review — a marked comment with a verdict —
    and a verdict file that names this pull request while reviewing a change
    the pull request does not carry. The pointer points at nothing, and a
    check that lets it through is a check that reads a registry without
    reading what the registry is about.
    """
    comments = [
        {
            "body": "<!-- agent-review -->\n## Agent review\n\n**Verdict:** pass\n",
            "html_url": "https://example.com/comment-1",
        },
    ]
    (root / "comments.json").write_text(json.dumps(comments), encoding="utf-8")
    (root / "files.json").write_text(
        json.dumps(["scripts/ci/check-agent-review.py"]), encoding="utf-8"
    )
    reviews = root / "reviews"
    reviews.mkdir()
    (reviews / "the-change.md").write_text(
        "---\n"
        "change: the-change\n"
        "verdict: pass\n"
        "date: 2026-10-23\n"
        "pr: 1040\n"
        "reviewed: " + "a" * 40 + "\n"
        "documents: sha256:" + "b" * 64 + "\n"
        "---\n\n## What was reviewed\n\nThe change.\n",
        encoding="utf-8",
    )


def _setup_flaky_tests(root: Path) -> None:
    """One test failing now that passed in the previous run."""
    suite = ('<testsuite name="{n}" tests="1" failures="{f}">'
             '<testcase classname="A" name="{n}">{b}</testcase></testsuite>')
    for sub, state in (("cur", "fail"), ("prev", "pass")):
        d = root / sub
        d.mkdir(parents=True, exist_ok=True)
        body = '<failure message="boom"/>' if state == "fail" else ""
        (d / "TEST-A.xml").write_text(
            suite.format(n="one", f=1 if state == "fail" else 0, b=body)
        )

def _setup_measure_flake_rate(root: Path) -> None:
    """Two runs that flip status plus an empty baseline: an unacknowledged flake.

    run-01 passes, run-02 fails — a status flip (Flake A). An empty baseline
    means the flip is unacknowledged, so the gate must report it and exit
    non-zero. A regression that swallows the flip would exit 0 and this probe
    would fail.
    """
    suite = ('<testsuite name="{n}" tests="1">'
             '<testcase classname="A" name="{n}">{b}</testcase></testsuite>')
    for sub, state in (("run-01", "pass"), ("run-02", "fail")):
        d = root / sub
        d.mkdir(parents=True, exist_ok=True)
        body = '<failure message="boom"/>' if state == "fail" else ""
        (d / "TEST-A.xml").write_text(suite.format(n="one", b=body))
    (root / "empty-baseline.txt").write_text("", encoding="utf-8")

def _setup_gate_tooling_origin(root: Path) -> None:
    """A foreign `sgate` package within the gate's reach.

    The gate asks where the importable `sgate` comes from, and a script's own
    directory is the first entry on `sys.path` — so the fixture is a copy of
    the gate standing next to a package named `sgate`. The copy asks the
    question with the foreign package in reach, and the answer has to be
    FOREIGN: a gate run whose CLI serves another checkout measures that
    other tree, and it reports about it as if it were this one.

    The copy is what makes this a fixture rather than a sabotage: the input is
    the interpreter's import path, not a committed file, so there is nothing in
    the tree to mutate.
    """
    foreign = root / "foreign"
    (foreign / "sgate").mkdir(parents=True)
    (foreign / "sgate" / "__init__.py").write_text("", encoding="utf-8")
    shutil.copy2(
        _REPO_ROOT / "scripts" / "check-gate-tooling-origin.py",
        foreign / "check-gate-tooling-origin.py",
    )

def _setup_slow_tests_ran(root: Path) -> None:
    """A `slow` class in the tree, and a report that does not mention it.

    The gate reads the JUnit report of the full run and asks whether every
    `@Tag("slow")` class is in it. This fixture writes the class and leaves it
    out of the report — the state a default local run produces, where the
    slow classes never execute — so the gate has to report it and exit
    non-zero. A gate that only ever sees a report that lists everything proves
    nothing about the case that matters.
    """
    source = root / "shared" / "src" / "commonTest" / "kotlin"
    source.mkdir(parents=True, exist_ok=True)
    (source / "SlowTest.kt").write_text(
        "package com.singularity.todo\n\n"
        "import org.junit.jupiter.api.Tag\n\n"
        '@Tag("slow")\nclass SlowTest {\n    @Test\n    fun it_runs() = Unit\n}\n',
        encoding="utf-8",
    )
    results = root / "shared" / "build" / "test-results" / "jvmTest"
    results.mkdir(parents=True, exist_ok=True)


def _setup_maestro_results(root: Path) -> None:
    """A Maestro run that failed a flow, and a flow that never reported at all.

    The input of this gate does not exist in a clean checkout — the JUnit XML
    is written by a run on an emulator — so the control synthesises it. The
    fixture holds both ways the measurement can lie: a flow that failed while
    the floor allows no failure, and a flow the run produced no report for.

    The registry and the environment come with it, because the gate reads both
    now: a control that tripped the gate for a reason the gate did not mean to
    check would prove nothing about the rule it claims to prove. The cause the
    fixture produces is *registered*, so the fixture fails for the reason it
    says it fails — the floor — and not because the registry was missing.
    """
    flows = [
        "Maestro/flows/smoke/01-launch-today.yaml",
        "Maestro/flows/tasks/create-task.yaml",
    ]
    results = root / "results"
    results.mkdir(parents=True, exist_ok=True)
    (root / "catalogue.txt").write_text("\n".join(flows) + "\n", encoding="utf-8")
    (root / "floor.txt").write_text("full 0\n", encoding="utf-8")
    (root / "debt.yaml").write_text(
        "environment:\n"
        "  kind: emulator\n"
        "  api: 36\n"
        "causes:\n"
        "- key: 'No visible element found: id: attachments_add_file_row'\n"
        "  issue: 818\n"
        "  owner: product\n"
        "  status: accepted\n"
        "  flows: 5\n",
        encoding="utf-8",
    )
    (results / "environment.json").write_text(
        '{"kind": "emulator", "api": 36, "device": "sdk_gphone64_x86_64"}\n',
        encoding="utf-8",
    )
    suite = (
        '<testsuite name="Test Suite" tests="1" failures="{f}">'
        '<testcase classname="{n}" name="{n}" file="{flow}" status="{s}">{b}</testcase>'
        "</testsuite>"
    )
    # One flow failed ...
    (results / "01-launch-today.xml").write_text(
        suite.format(
            n="01-launch-today",
            flow=flows[0],
            f=1,
            s="ERROR",
            b="<failure>No visible element found: id: attachments_add_file_row</failure>",
        ),
        encoding="utf-8",
    )
    # ... and the second flow produced no report at all.

def _setup_edge_function_tests(root: Path) -> None:
    """The Edge Function, with its refusal of a mismatched redirect URI undone.

    The function is the server half of the Google OAuth exchange: a client
    secret, a one-time code and a refresh token. The tests are the only thing
    that says a mismatched redirect URI is refused, a spent code is answered as
    spent, and a call that never comes back is a timeout.

    The copy answers 200 to the refusal instead of 400 — the failure the tests
    exist to catch, and the one that reaches the device as "everything is
    fine".
    """
    function = root / "function"
    function.mkdir(parents=True)
    source = _REPO_ROOT / "infra" / "supabase" / "functions" / "google-oauth-exchange"
    for name in ("index.ts", "index_test.ts"):
        shutil.copy2(source / name, function / name)

    handler = (function / "index.ts").read_text(encoding="utf-8")
    broken = handler.replace(
        """        { error: `${what}: the redirect URI does not match the one Google saw`, reason: error.reason },
        400,""",
        """        { error: `${what}: the redirect URI does not match the one Google saw`, reason: error.reason },
        200,""",
    )
    if broken == handler:
        # A fixture that did not change anything would prove nothing: the copy
        # would pass, and the control would look like a gate that cannot fail.
        raise RuntimeError(
            "the fixture did not change the function — the copy would pass the tests"
        )
    (function / "index.ts").write_text(broken, encoding="utf-8")


def _setup_baseline_ratchet(root: Path) -> None:
    """A repository whose branch grew the detekt baseline.

    The ratchet compares the baseline in the working tree with the baseline at
    the **merge-base** with the base branch — the common ancestor, which is
    what a pull request's diff is measured against. That is the only revision
    that can see the branch's own growth: on a pull request the working tree
    *is* `HEAD`, so a comparison with `HEAD` is the file against itself.

    The fixture is a repository of its own, because the comparison needs a
    history: a branch that forks from `main` and grows the baseline by one
    entry. The gate copy stands in that repository's `scripts/`, so its own
    root is the fixture's root, and it reads the fixture's baseline and the
    fixture's git.

    A sabotage in the real tree could not do this. The real tree's baseline
    was *shrunk* by the branch that renamed the calendar-sync package, and a
    net comparison against the merge-base says "still smaller than what it
    inherited" — which is true, and which is also the gate working. The
    fixture asks the question the gate exists to answer: a branch that grows
    the baseline must be caught.
    """
    repo = root / "repo"
    (repo / "scripts").mkdir(parents=True)
    (repo / "config" / "detekt").mkdir(parents=True)
    (repo / "mcp-server").mkdir(parents=True)

    shutil.copy2(
        _REPO_ROOT / "scripts" / "check-baseline-ratchet.py",
        repo / "scripts" / "check-baseline-ratchet.py",
    )
    # A detekt config with nothing switched off: the gate's phantom invariant
    # would otherwise fail the run for a reason that has nothing to do with the
    # growth the fixture is about.
    (repo / "config" / "detekt" / "detekt.yml").write_text(
        "style:\n  active: true\n  MagicNumber:\n    active: true\n",
        encoding="utf-8",
    )
    (repo / "config" / "detekt" / "baseline-shared.xml").write_text(
        _baseline_xml(2),
        encoding="utf-8",
    )
    (repo / "config" / "detekt" / "baseline-desktopApp.xml").write_text(
        _baseline_xml(0),
        encoding="utf-8",
    )
    (repo / "mcp-server" / "detekt-baseline.xml").write_text(
        _baseline_xml(0),
        encoding="utf-8",
    )

    env = _sandbox_env(repo)
    _git(repo, "init", "-b", "main", env=env)
    _git(repo, "add", "-A", env=env)
    _git(repo, "commit", "-m", "the base", env=env)
    _git(repo, "checkout", "-b", "feature", env=env)
    (repo / "config" / "detekt" / "baseline-shared.xml").write_text(
        _baseline_xml(3),
        encoding="utf-8",
    )
    _git(repo, "add", "-A", env=env)
    _git(repo, "commit", "-m", "the branch grows the baseline", env=env)


def _baseline_xml(entries: int) -> str:
    """A detekt baseline with `entries` suppressed findings."""
    body = "\n".join(
        f"    <ID>Probe{i}:Probe.kt:Fqcn$member{i}</ID>" for i in range(entries)
    )
    return (
        '<?xml version="1.0" ?>\n'
        "<SmellBaseline>\n"
        "  <ManuallySuppressedIssues/>\n"
        "  <CurrentIssues>\n"
        f"{body}\n"
        "  </CurrentIssues>\n"
        "</SmellBaseline>\n"
    )


def _sandbox_env(root: Path) -> dict[str, str]:
    """An environment in which git means the repository it discovers.

    Git exports `GIT_DIR` and `GIT_WORK_TREE` for the hooks it runs, and a
    fixture that inherits them writes its commits into somebody else's
    repository.
    """
    env = dict(os.environ)
    for name in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR"):
        env.pop(name, None)
    env["GIT_CEILING_DIRECTORIES"] = str(root)
    env.update(
        {
            "GIT_AUTHOR_NAME": "Sandbox Fixture",
            "GIT_AUTHOR_EMAIL": "sandbox@example.com",
            "GIT_COMMITTER_NAME": "Sandbox Fixture",
            "GIT_COMMITTER_EMAIL": "sandbox@example.com",
        }
    )
    return env


def _git(repo: Path, *args: str, env: dict[str, str]) -> None:
    """A git command in the fixture's repository, which must succeed."""
    result = subprocess.run(
        ["git", *args],
        cwd=str(repo),
        capture_output=True,
        text=True,
        check=False,
        env=env,
    )
    if result.returncode != 0:
        raise RuntimeError(
            f"git {' '.join(args)} failed in the fixture: {result.stderr.strip()}"
        )


FIXTURE_GATES = [
    FixtureGate(
        name="baseline-ratchet",
        cmd=[sys.executable, "{tmp}/repo/scripts/check-baseline-ratchet.py"],
        setup=_setup_baseline_ratchet,
        why=(
            "a baseline that can grow silently stops being a ratchet and becomes a sink — "
            "and the gate that watches it measures the branch's own growth against the "
            "merge-base, so the fixture has to be a branch that really grew one"
        ),
        needs_clean_run=False,
    ),
    FixtureGate(
        name="edge-function-tests",
        cmd=["deno", "test", "{tmp}/function"],
        setup=_setup_edge_function_tests,
        why=(
            "the server half of the OAuth exchange is the part nobody can see, and its "
            "failures used to reach the device as one answer — the tests are what tells "
            "a mismatched redirect URI from a spent code from a call that never came back"
        ),
        # The clean run is the gate's own command on the real function — the one
        # `static-gates.sh` registers ("deno test infra/supabase/functions/
        # google-oauth-exchange/"). It is the only clean run that means anything
        # here: the fixture command carries `{tmp}`, and running it literally
        # asks deno about a path that was never there.
        clean_cmd=["deno", "test", "infra/supabase/functions/google-oauth-exchange/"],
    ),
    FixtureGate(
        name="flaky-tests",
        cmd=[sys.executable, "scripts/check-flaky-tests.py", "--current", "{tmp}/cur", "--previous", "{tmp}/prev"],
        setup=_setup_flaky_tests,
        why="a test that passed yesterday and fails today must be reported until it is acknowledged",
        needs_clean_run=False,
    ),
    FixtureGate(
        name="measure-flake-rate",        cmd=[
            sys.executable,
            "scripts/measure-flake-rate.py",
            "--current", "{tmp}/run-01", "{tmp}/run-02",
            "--runs", "2",
            "--baseline", "{tmp}/empty-baseline.txt",
            "--max-flaky-rate", "0.0",
        ],
        setup=_setup_measure_flake_rate,
        why=(
            "a status flip between two runs must be reported as an unacknowledged "
            "flake until it is baselined — the same property check-flaky-tests.py "
            "is probed for, but here it is the N-run aggregator's own gate logic "
            "(rate ceiling + baseline acknowledgement) that must not be swallows"
        ),
        needs_clean_run=False,
    ),
    # The detekt-rule-coverage fixture that used to close this list was retired
    # when the branch-coverage floor moved into the build and the gate became
    # `:detekt-rules:koverVerify` (ci.yml + check.sh). The floor itself moved on
    # again on 2026-10-23 — it is declared in settings.gradle.kts now, with the
    # module binding it. Its two
    # halves live elsewhere now: the *declaration* is held by Part C's
    # `kover_verify_rules_without_usable_floor`, and the *run* by the SABOTAGE
    # control `detekt-rule-coverage-floor`, which raises the constant and
    # requires the Gradle task to fail — see the note at the top of Part C.
    FixtureGate(
        name="agent-review",
        cmd=[
            sys.executable,
            "scripts/ci/check-agent-review.py",
            "--comments-file",
            "{tmp}/comments.json",
        ],
        setup=_setup_agent_review,
        why=(
            "a pull request that carries no review is a pull request nobody looked at, and "
            "nothing in the tree, in the pull request or in the workflow could tell it from "
            "one that was reviewed — the rule was a sentence, and a sentence cannot fail"
        ),
        needs_clean_run=False,
    ),
    FixtureGate(
        name="agent-review-pointer",
        cmd=[
            sys.executable,
            "scripts/ci/check-agent-review.py",
            "--comments-file",
            "{tmp}/comments.json",
            "--files-file",
            "{tmp}/files.json",
            "--pr",
            "1040",
            "--reviews-dir",
            "{tmp}/reviews",
        ],
        setup=_setup_agent_review_pointer,
        why=(
            "a verdict file names the pull request whose review it records, and a pointer "
            "that names a pull request carrying no such change points at nothing — the "
            "registry reads as if the change were reviewed there, and it was not"
        ),
        needs_clean_run=False,
    ),
    FixtureGate(
        name="slow-tests-ran",
        cmd=[sys.executable, "scripts/check-slow-tests-ran.py", "--root", "{tmp}"],
        setup=_setup_slow_tests_ran,
        why=(
            "a test the local loop never runs is a test whose breakage nobody local ever "
            "sees: McpServerEndToEndTest was tagged slow, sat broken on main since the read "
            "surface changed the shape of its answer, and was found by CI rather than by "
            "anyone holding the tree"
        ),
        needs_clean_run=False,
    ),
    FixtureGate(
        name="maestro-results",
        cmd=[
            sys.executable,
            "scripts/ci/check-maestro-results.py",
            "--scope", "full",
            "--results-dir", "{tmp}/results",
            "--catalogue", "{tmp}/catalogue.txt",
            "--floor", "{tmp}/floor.txt",
        ],
        setup=_setup_maestro_results,
        why=(
            "a Maestro run that failed a flow the floor does not allow, and a flow "
            "the run produced no report for — the two ways a run can quietly stop "
            "being the run the repository promised"
        ),
        needs_clean_run=False,
    ),
    # The gate the origin check needs: it was added in 2026-10-23 (#981) with
    # no positive control, and every checkout that inherited it inherited the
    # failure too — a gate nobody has tried to break is a gate nobody knows can
    # fail, and this one cannot fail on anything in the tree.
    FixtureGate(
        name="gate-tooling-origin",
        cmd=[sys.executable, "{tmp}/foreign/check-gate-tooling-origin.py"],
        setup=_setup_gate_tooling_origin,
        why=(
            "a gate run whose CLI serves another checkout measures that other tree — "
            "it reads that checkout's registry and reports about code this one does "
            "not contain, and the run looks green while saying nothing about the "
            "tree in front of it"
        ),
        needs_clean_run=False,
    ),
]

def control_from_edit(edit) -> Control:
    """Build a sabotage callable from a registry `Edit`.

    The registry's edit kinds and this file's builders describe the same
    mutations, so a control declared as data can be executed here without a
    hand-copied twin. An unrecognised kind raises rather than falling back to
    "no control": a control that silently disappeared is exactly what this file
    exists to report, and it would report it as green.
    """
    kind = str(getattr(edit, "kind", ""))
    if kind == "replace":
        return _replace(edit.old, edit.new, count=getattr(edit, "count", -1))
    if kind == "append":
        return _append(edit.new)
    if kind == "drop_lines":
        return _drop_lines(edit.old)
    if kind == "regex":
        flags = re.MULTILINE if "MULTILINE" in str(getattr(edit, "flags", "")) else 0
        return _regex_sub(edit.pattern, edit.repl, count=1, flags=flags)
    if kind == "age_dir":
        return _age_directory(edit.days)
    if kind == "strip_suppression_reason":
        # The comment block under an `@file:Suppress` is removed, and nothing
        # is substituted: the gate looks for a justification that is no longer
        # there. There is no text to match, so there is nothing to parameterise.
        return _strip_suppression_reason
    if kind == "hooks_path":
        # Not a content edit: it moves git state (`core.hooksPath`, and the
        # hooks leave the index), and the twin carries the restore that puts
        # them back. The registry says what the sabotage is; the twin says how
        # it is undone.
        return _hooks_path_sabotage
    raise ValueError(
        f"registry control edit kind {kind!r} has no builder in this file; the "
        f"control for {getattr(edit, 'path', '?')} would be silently dropped"
    )

#: The tables, in the order the harness runs them: the script gates first, then
#: the fixtures. `check-gate-wiring.py` fills the sabotage from the registry.
