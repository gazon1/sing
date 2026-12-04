"""sgate.commands._registry — single source of truth for gate metadata.

The GATES list is the canonical registry. All gate commands are produced by
``make_command()`` — there are no hand-written shims for generated gates.

Design
------
A GateSpec describes what a gate runs. ``make_command()`` returns a
Click Command that runs the gate. ``register_all()`` registers every command
with the CLI.

Command types
------------
python3 <path>  — run a Python script via sys.executable
bash <path>      — run a shell script via bash
bash -c <func>   — source static-gates.sh and call a named function
PATH command     — run something on PATH (e.g. traceability)
python3 -m <mod> — run a Python module as a script (e.g. unittest discover)

Custom gates (hand-written Click commands) are NOT in GATES; they live in
their own modules and import themselves via the normal Click discovery.
"""
from __future__ import annotations

import re
import sys
from dataclasses import dataclass, field
from enum import StrEnum
from pathlib import Path

import click

from sgate.commands._runner import Result, handle_result, run, run_capture
from sgate.commands.base import INTERNAL_ERROR, IO_ERROR, register
from sgate.gate_manifest import CLUSTERS, NOT_RUN_IN_STATIC, GateMode, Placement
from sgate.log import logger
from sgate.output import gate_fail

# Re-export for convenience
GateCommand = click.Command


# ── Enums ───────────────────────────────────────────────────────────────────────


class CmdType(StrEnum):
    """How the gate is invoked — determines the command construction."""
    PYTHON3 = "python3"          # python3 <script> [args...]
    PYTHON3_M = "python3_m"      # python3 -m <module> [args...]
    SHELL = "shell"              # bash <script> [args...]
    BASH_C = "bash_c"            # bash -c ". {static_gates.sh} && {func}"
    PATH = "path"                # run something on PATH


#: What each module under ``scripts/src/sgate/commands/`` is.
#:
#: A reader of ``sgate --help`` cannot tell a gate from a utility: the CLI
#: lists them side by side, and a command that exists to run another gate's
#: script looks like a gate of its own. One of them was in fact dead —
#: ``unwired_backlog_refs`` was a shim for a script that went with its gate in
#: 2026-10-19, so the command could only fail.
#:
#: The kinds:
#:   gate            — a gate: a line in static-gates.sh names it
#:   utility         — a command that is not a gate (info, the registry doc)
#:   suite           — a group of gates run together
#:   driver          — the runner itself (``run-all``)
#:   infrastructure  — the machinery the others are built from
#:
#: The list is read against the files on disk in both directions: a module
#: nobody classified is a decision nobody made, and a classified module that is
#: gone is a claim about a file that no longer exists.
#:
#: Two commands here were shims for a gate that no longer existed, and could
#: only fail. ``unwired_backlog_refs`` was a shim for a script that went with
#: its gate in 2026-10-19; ``light_adr_modules_stay_light`` was a shim for
#: ``scripts/check-adr-module-boundary.py``, deleted on 2026-10-15 when the
#: owner retired that gate. Both are gone — a command that cannot pass is not
#: a gate, it is a way to run a stack trace.
#: What the pre-push hook runs, declared once.
#:
#: The declaration lives in ``sgate.gatekit.pre_push`` rather than here,
#: because the hook reads it by path, in a tree that carries nothing else of
#: the package, and a module that needed its neighbours could not be read
#: there. This module re-exports it, so every reader that already imported
#: ``PRE_PUSH_SCRIPTS`` from here keeps reading it from here.
#:
#: The hook carried the list of gates in its own code, and the test that
#: drives the hook carried a second list — the scripts it stubs. A gate added
#: to the hook and not to the fixture was a failing test, and the failure was
#: found by the full run rather than by the edit that caused it. One
#: declaration now serves all three sides: the hook reads the steps, the test
#: reads the scripts, and the registry derives the list.
from sgate.gatekit.pre_push import (  # noqa: F401
    PRE_PUSH_MACHINERY,
    PRE_PUSH_STEPS,
    PrePushStep,
    pre_push_step_table,
)

#: The file the declaration lives in.
#:
#: The hook runs it by path, so the path is part of the declaration: the tree
#: being pushed carries the file, and a tree that carries it does not carry
#: the rest of the gate package. The hook reads the table of the steps from
#: here and runs the steps the table names.
PRE_PUSH_DECLARATION = "scripts/src/sgate/gatekit/pre_push.py"

#: The file that drops the git environment a hook exports.
#:
#: It is not a gate either: it is where the list of the names is read from,
#: and the hook calls it instead of writing the names down a fifth time. The
#: hook may name it for the same reason it may name the declaration: both are
#: read by path from the tree being pushed.
PRE_PUSH_ENVIRONMENT = "scripts/git-env.sh"

#: The canon the environment helper reads the list of the names from.
#:
#: The helper asks it rather than carrying a copy, and the hook names it in
#: the message it prints when the answer cannot be read — so it is a path the
#: hook may name, the way the declaration and the helper are.
PRE_PUSH_ENVIRONMENT_CANON = "scripts/src/sgate/gatekit/gitenv.py"

#: Every script the pre-push hook runs.
#:
#: The hook skips a rule the pushed tree does not have, so the list is what the
#: hook *may* run; the tree decides what it does. The test stubs all of them,
#: because a hook that calls a script nobody stubbed fails for a reason that
#: has nothing to do with what the test is about.
#:
#: The list is derived from the steps and the machinery, so it cannot name a
#: script the hook does not run: a gate that is added to the table is a gate
#: the hook runs, and a gate that is removed from the table is a gate that is
#: not run.
PRE_PUSH_SCRIPTS: tuple[str, ...] = tuple(
    dict.fromkeys(
        tuple(step.script for step in PRE_PUSH_STEPS) + PRE_PUSH_MACHINERY
    )
)

COMMAND_MODULES: dict[str, str] = {
    "adr_references_are_valid": "gate",
    "adr_status_policy": "gate",
    "build_output_readers": "gate",
    "decisions_digest_within_budget": "gate",
    "gradle_test_population": "gate",
    "room_schema_integrity": "gate",
    "settings_read_by_a_feature": "gate",
    "test_task_external_inputs_declared": "gate",
    "checkout_state": "utility",
    "device_holders": "utility",
    "host_load": "utility",
    "info": "utility",
    "render_registry": "utility",
    "render_static_gates": "utility",
    "whereami": "utility",
    "run_all": "driver",
    "suite_docs": "suite",
    "suite_lint": "suite",
    "base": "infrastructure",
    "_gate_runner": "infrastructure",
    "_parsers": "infrastructure",
    "_registry": "infrastructure",
    "_runner": "infrastructure",
}


# ── Gradle-derived data ─────────────────────────────────────────────────────────
#
# Data derived from the Gradle build — file-content analysis that must stay
# in sync with the build file contents. These live here so they can be read
# by any consumer, and so there is one source of truth for them.

#: Minimum kover verify bound that counts as a usable floor, expressed as a
#: percentage integer (0–100). The strongest bound in any module must meet
#: this floor, because one rule that can fail is enough to make the task fail.
_KOVER_MIN_FLOOR: int = 60



# ── GateSpec ────────────────────────────────────────────────────────────────────


@dataclass(frozen=True, slots=True)
class ExtraFlag:
    """A boolean flag accepted by a gate command, forwarded as a script argument."""
    param: str          # Click parameter name (without --)
    flag: str           # Click option string, e.g. --self-test
    help: str           # Help text shown in --help
    script_arg: str     # Argument appended to the script when the flag is set


@dataclass(frozen=True, slots=True)
class GateSpec:
    """One gate's metadata, sufficient to produce a Click command."""

    #: Display name (used in --json output, gate_fail annotations, etc.)
    name: str
    #: blocking | advisory
    mode: GateMode
    #: How the gate is invoked.
    cmd_type: CmdType
    #: Script path for python3/shell commands, relative to repo root.
    script: Path = Path()
    #: Extra arguments appended to the script command.
    script_args: tuple[str, ...] = field(default_factory=tuple)
    #: Function name for bash_c commands.
    bash_func: str = ""
    #: Full command list for PATH commands.
    path_cmd: tuple[str, ...] = field(default_factory=tuple)
    #: KIWI_REQUIRED gates skip (exit 4) when the command is not found.
    kiwi_required: bool = False
    #: Extra boolean flags this gate accepts (forwarded as script arguments).
    extra_flags: tuple[ExtraFlag, ...] = field(default_factory=tuple)


def _module_name(display_name: str) -> str:
    """Convert gate display name to Python module filename."""
    s = re.sub(r"[^a-z0-9]+", "_", display_name.lower())
    return re.sub(r"_+", "_", s).strip("_")


# ── GATES registry ─────────────────────────────────────────────────────────────

_REGISTERED: tuple[GateSpec, ...] = (
    # ── Build hygiene ───────────────────────────────────────────────────────────────
    GateSpec(
        name="version catalog has no literals",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/build-version-catalog-gate.py"),
        script_args=("--quiet", "."),
    ),
    GateSpec(
        name="gate scripts' own unit tests",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/tests"),
        script_args=("scripts/tests",),
    ),
    GateSpec(
        name="the edge functions' own tests",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PATH,
        path_cmd=("deno", "test", "infra/supabase/functions/google-oauth-exchange/"),
        # The tool is not on every machine. A gate that cannot run is reported
        # as skipped rather than as passed — and the skip is visible.
        kiwi_required=True,
    ),
    GateSpec(
        name="build-output readers precede the invocations that rewrite them",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-build-output-readers.py"),
    ),
    GateSpec(
        name="the memory budget is one record",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-memory-budget.py"),
    ),
    GateSpec(
        name="the build toolchain matrix is declared",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-build-toolchain-matrix.py"),
    ),
    GateSpec(
        name="gradle invocations keep one test population",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-gradle-test-population.py"),
    ),
    
    
    
    GateSpec(
        name="test-task external inputs declared",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-test-task-inputs.py"),
    ),
    GateSpec(
        name="declared dependencies are used",
        mode=GateMode.BLOCKING,
        # A Gradle run: the gate asks the build which files each configuration
        # resolved and reads the archives for the packages they contribute. The
        # resolution is the Dependency Resolution API, and the comparison lives
        # in `:tools:dependency-usage`.
        cmd_type=CmdType.PATH,
        path_cmd=("./gw", ":tools:dependency-usage:verifyDependencyUsage"),
    ),
    GateSpec(
        name="room schema integrity",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-room-schema-integrity.py"),
    ),
    GateSpec(
        name="tag entity constructions include nameNormalized",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/check-tag-entity-normalized.py"),
    ),
    GateSpec(
        name="migration index names follow convention",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/check-migration-naming.py"),
    ),
    
    GateSpec(
        name="workflow env context resolves",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-workflow-env-context.py"),
    ),
    GateSpec(
        name="maestro flow catalogue is current",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-maestro-flow-catalogue.py"),
    ),
    GateSpec(
        name="maestro flows are qualified for blocking scopes",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-maestro-flow-qualification.py"),
    ),
    GateSpec(
        name="ui wait budgets are consistent",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-ui-wait-budgets.py"),
    ),
    
    
    GateSpec(
        name="a git command that reads a tree controls its environment",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-git-environment.py"),
    ),
    GateSpec(
        name="the checkout can work",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-checkout-invariants.py"),
    ),
    
    GateSpec(
        name="unwired surfaces",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/find-unwired-surfaces.py"),
        script_args=("--quiet",),
    ),
    GateSpec(
        name="settings read by a feature",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-dead-settings.py"),
        script_args=("--quiet",),
    ),
    GateSpec(
        name="coverage task list",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-coverage-task-list.py"),
        script_args=("--quiet",),
    ),
    GateSpec(
        name="coverage floor declaration",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-coverage-floor-declaration.py"),
        script_args=("--quiet",),
    ),
    GateSpec(
        name="coverage timeout",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-coverage-timeout.py"),
        script_args=("--quiet",),
    ),
    GateSpec(
        name="the coverage contract holds",
        # One subject, three facts: the report measures every module in it, the
        # floor is declared where Kover reads it, and the timeout covers the
        # measured run. Each member keeps its own script and its own tests —
        # the cluster changes the surface (one row instead of three), not the
        # checks.
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-coverage-contract.py"),
    ),
    GateSpec(
        name="selectable text coverage",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-selectable-text-coverage.py"),
        script_args=("--quiet", "--check"),
    ),
    
    
    
    
    # ── Lint-rule governance ──────────────────────────────────────────────────────
    GateSpec(
        name="detekt rules config is current",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/gen-detekt-rules-config.py"),
        script_args=("--check",),
    ),
    GateSpec(
        name="detekt rule inventory is current",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/gen-detekt-rule-table.py"),
        script_args=("--check",),
    ),
    
    GateSpec(
        name="detekt rule registry",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.SHELL,
        script=Path("scripts/check-detekt-registrations.sh"),
    ),
    GateSpec(
        name="detekt baseline ratchet",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-baseline-ratchet.py"),
    ),
    GateSpec(
        name="lint rules are declared decisions",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-rule-intent.py"),
    ),
    GateSpec(
        name="file-level suppressions explain themselves",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-suppression-intent.py"),
    ),
    
    
    
    GateSpec(
        name="coverage holes did not grow",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-traceability-ratchet.py"),
    ),
    # ── Server schema ─────────────────────────────────────────────────────────────
    GateSpec(
        name="supabase schema is self-consistent",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-supabase-schema-integrity.py"),
    ),
    GateSpec(
        name="sync allowlist seed matches contract",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-sync-allowlist-regenerated.py"),
    ),
    # ── Workflow semantics ──────────────────────────────────────────────────────────
    GateSpec(
        name="workflow steps keep their exit status",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-workflow-exit-status.py"),
    ),
    # ── Releases ───────────────────────────────────────────────────────────────────
    GateSpec(
        name="releases describe themselves",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-release-tags.py"),
    ),
    # ── Maestro ───────────────────────────────────────────────────────────────────
    GateSpec(
        name="maestro selectors valid",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/validate-maestro-selectors.py"),
    ),
    GateSpec(
        name="maestro keyboard commands have something to hide",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-maestro-keyboard-commands.py"),
    ),
    GateSpec(
        name="maestro flows do not name a pixel",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-maestro-screen-geometry.py"),
    ),
    # The seed replaces the row its title names, so a title holding `${RUN_ID}`
    # names a row that has never existed: the seed creates a new one instead of
    # updating the old, and every run leaves its own behind. The rule lived in
    # the decision record and in the flow configuration; nothing read the flows.
    GateSpec(
        name="maestro seeded titles are stable",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-maestro-seeded-titles.py"),
    ),
    GateSpec(
        name="a pull request carries the review of an agent",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/check-agent-review.py"),
        # It asks GitHub about a pull request, not the tree it sits in, so it
        # runs in the `Agent review` job of ci.yml and nowhere else. The
        # registry carries it so that `sgate` knows the gate exists, and the
        # placement says where it runs.
    ),
    GateSpec(
        name="maestro results are within the floor",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/check-maestro-results.py"),
        # The run's verdict was a number in a CI log that nobody read. This
        # gate turns it into a number in a file — config/docs/maestro-failure-floor.txt
        # — and fails when the debt grows. It runs where the reports are:
        # the `maestro-results` job of e2e.yml, after the shards.
    ),
    GateSpec(
        name="profile reset inventory is true",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/ci/check-profile-reset-inventory.py"),
        # The E2E suite isolates one flow from the next by wiping the app's
        # content between flows. The list of tables that wipe reaches is a list
        # of exceptions, and a list of exceptions rots silently: a table added
        # to the Room schema is not a row in a document, so the document keeps
        # claiming the wipe reaches the whole profile while the code has
        # stopped reaching it. This gate holds the schema, the wipe's own list
        # and the inventory document to each other.
    ),
    
    
    # ── Docs / agent-facing text ───────────────────────────────────────────────────
    GateSpec(
        name="doc dead refs",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-doc-dead-refs.py"),
        # `--strict` makes path drift a failure, not a warning.
        #
        # Drift is what this gate reports when a referenced path does not resolve
        # from the repository root but a file of the same basename exists
        # somewhere else — the leniency that let fifteen broken Markdown links
        # (and the drift behind them) survive to 2026-10-19. A warning does not
        # stop anything: the references it names keep pointing at the wrong
        # place until a reader follows one and finds nothing.
        script_args=("--strict",),
    ),
    
    # doc links: the lychee gate. A shell gate, like `detekt registrations`
    # above — lychee is a Rust binary, not a Python script, and the wrapper
    # carries the flags and the "is it on PATH" check.
    #
    # It does not overlap `doc dead refs`. That gate's PATH_RE matches a path
    # inside backticks and its ADR_SLUG_RE a dated slug; a Markdown link was
    # never in either scope. See the script's header for why the two resolve
    # differently and why that difference mattered.
    GateSpec(
        name="doc links",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.SHELL,
        script=Path("scripts/check-doc-links.sh"),
    ),
    # The navigation doc says what opens what. `doc links` above checks that the
    # links in it resolve; it cannot see that a *claim* about behaviour has
    # stopped being true, because the link is fine and the sentence is wrong.
    #
    # Two rows of `docs/navigation.md` went false on 2026-10-22 and nothing
    # noticed: the deep-link row for `singularity://view/{viewId}` still named
    # `SavedAgendaEdit` after the code moved to `SavedAgendaResults`, and the
    # platform row still said the desktop tasks stack pushes the `Detail` start
    # onto the stack after the code changed to seed the stack with the
    # requested route. The doc is pointed at from the nav3 skill, so an agent
    # that follows the pointer reads both.
    
    # The DI fixture table says what to hand a Koin definition that takes its
    # arguments at runtime. The definition lives in `shared/.../core/di/`, the
    # fixture in `desktopApp/.../jvmTest/`, and nothing kept them in step: on
    # 2026-10-22 `TaskDetailCoordinator` was given a route instead of a
    # `TaskId`, the definition was updated, the fixture was not, and the graph
    # could not be created. The test that catches it lives in the full desktop
    # suite — an hour away on a loaded host, at the very end of the work.
    #
    # This gate reads the same two facts from the sources and compares them
    # without a JVM, so it runs in the static gates and in the pre-push hook.
    GateSpec(
        name="DI fixture matches the definitions",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-di-fixture-sync.py"),
        script_args=("--check",),
    ),
    # The two linters that are not Python scripts. They are named functions in
    # static-gates.sh, because a gate the CLI cannot dispatch is a gate only one
    # surface can run — and the two registries then disagree about what exists.
    GateSpec(
        name="GitHub workflows are valid",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.BASH_C,
        bash_func="github_workflows_valid",
    ),
    GateSpec(
        name="YAML is structurally valid",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.BASH_C,
        bash_func="yaml_is_structurally_valid",
    ),
    # The two clusters.
    #
    # Each of these is one gate that runs several checks over one subject: the
    # CI workflow's Gradle block, and the governance around the detekt rules.
    # The members keep their own registry entries, their own scripts, their own
    # unit tests — a test that plants the defect the check exists to catch
    # proves that the check can fail, and one test for a cluster would prove only
    # that something in it can fail. What the cluster changes is the surface: one
    # CI row instead of nine, and one place to look when one of them fails.
    #
    # The members are run by the wrapper, so the shell registry names the
    # wrapper and the registry checker resolves the rest by delegation.
    
    
    GateSpec(
        name="pro licence boundary",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-pro-licence-boundary.py"),
    ),
    GateSpec(
        name="provenance",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-provenance.py"),
    ),
    # ── ADR governance ─────────────────────────────────────────────────────────────
    GateSpec(
        name="adr references are valid",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-adr-references.py"),
    ),
    # ── spec-kit ──────────────────────────────────────────────────────────────────
    GateSpec(
        name="flaky tests are acknowledged",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-flaky-tests.py"),
    ),
    # ── Backlog ───────────────────────────────────────────────────────────────────
    GateSpec(
        name="rebase compiles",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-rebase-compiles.py"),
    ),
    GateSpec(
        name="test runs",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-test-runs.py"),
        script_args=("--require", "shared:jvmTest,desktopApp:test"),
    ),
    GateSpec(
        name="instrumented test floor",
        mode=GateMode.BLOCKING,
        cmd_type=CmdType.PYTHON3,
        script=Path("scripts/check-instrumented-test-floor.py"),
    ),
    
        GateSpec(
            name="compose stability contract",
            # Blocking: the contract is the only thing that tells the Compose
            # compiler which types are stable. A name in it that resolves to
            # nothing, or a contract no module reads, means every "stable" claim
            # in the repository is a claim about a file the compiler never saw —
            # and nothing else in the build would say so.
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-compose-stability-config.py"),
        ),
        # The external-agent feature is desktop-only — the protocol library needs JDK 21, and this project keeps the Android target at JVM_11 bytecode.
        GateSpec(
            name="the mobile build carries no external-agent code",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-mobile-isolation.py"),
            script_args=("--check",),
        ),
        # The gate reads the spec-kit feature specifications and checks that every requirement is traced and every promised check is a file in the tree.
        GateSpec(
            name="a specification and the tree agree",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-spec-requirement-traceability.py"),
            script_args=("--check",),
        ),
        # The flows are in Maestro/flows; the lint was added with the hideKeyboard fix.
        GateSpec(
            name="hideKeyboard follows an input",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-maestro-hidekeyboard.py"),
            # No `--check`: the flag this script carries is a dry-run, and a
            # dry-run exits zero whatever it found. A gate invoked that way
            # reports success forever.
        ),
        # The conventions carry the number; this gate holds it to the tag, and holds a smoke shard to costing no more than a full-suite shard.
        GateSpec(
            name="maestro smoke suite matches the doc",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-maestro-smoke-suite.py"),
            # No `--check`: the flag this script carries is a dry-run, and a
            # dry-run exits zero whatever it found. A gate invoked that way
            # reports success forever.
        ),
        # A touch target is 48 dp, and the order of the modifier chain decides
        # whether a fixed size caps the hit area or only shapes the picture.
        #
        # The gate was in `scripts/ci/static-gates.sh` from the day it was
        # written, but it was never added to this registry: the two registries
        # did not agree, so `sgate run-all` and `sgate <name>` did not know the
        # gate at all, and no test said the gate could fail.
        GateSpec(
            name="touch targets meet minimum",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-touch-targets.py"),
        ),
        # The profiles file names what a run is, and this compares the name with the tasks the repository actually runs.
        GateSpec(
            name="the test profiles agree with the repository",
            mode=GateMode.BLOCKING,
            cmd_type=CmdType.PYTHON3,
            script=Path("scripts/check-test-profiles.py"),
            # No `--check`: this script's `--check` means "report without failing",
            # the Click house style its sibling gates use. Passing it here would
            # make the gate unable to fail — a gate that always passes is a gate
            # nobody has to read.
        ),
)


GATES: tuple[GateSpec, ...] = _REGISTERED


# ── make_command factory ────────────────────────────────────────────────────────


def make_command(spec: GateSpec) -> click.Command:
    """Build a Click command from a GateSpec."""
    module_name = _module_name(spec.name)
    kiwi_required = spec.kiwi_required

    # Build the Click options
    params = [
        click.Option(["--check"], is_flag=True, help="Dry-run: print result without exiting non-zero"),
        click.Option(["--json", "emit_json"], is_flag=True, help="Emit JSON output to stdout"),
    ]
    for flag in spec.extra_flags:
        params.append(
            click.Option(
                [flag.flag],
                is_flag=True,
                help=flag.help,
            )
        )

    def build_cmd(
        check: bool,
        emit_json: bool,
        **extra: bool,
    ) -> None:
        import sgate
        repo_root = sgate.repo.ROOT
        gate_name = module_name

        # Build the command list based on cmd_type
        if spec.cmd_type == CmdType.PYTHON3:
            script = repo_root / spec.script
            if not script.exists():
                logger.error(f"{script} not found")
                gate_fail(gate_name, None, None, None, None, "script not found")
                raise SystemExit(IO_ERROR)
            cmd = [sys.executable, str(script)]
            cmd.extend(spec.script_args)
            for flag in spec.extra_flags:
                if extra.get(flag.param):
                    cmd.append(flag.script_arg)

        elif spec.cmd_type == CmdType.PYTHON3_M:
            # python3 -m <module> [args...]  — for unittest discover etc.
            cmd = [sys.executable, "-m", str(spec.script)]
            cmd.extend(spec.script_args)
            for flag in spec.extra_flags:
                if extra.get(flag.param):
                    cmd.append(flag.script_arg)

        elif spec.cmd_type == CmdType.SHELL:
            script = repo_root / spec.script
            if not script.exists():
                logger.error(f"{script} not found")
                gate_fail(gate_name, None, None, None, None, "script not found")
                raise SystemExit(IO_ERROR)
            cmd = ["bash", str(script)]
            cmd.extend(spec.script_args)
            for flag in spec.extra_flags:
                if extra.get(flag.param):
                    cmd.append(flag.script_arg)

        elif spec.cmd_type == CmdType.BASH_C:
            static_sh = sgate.repo.ROOT / "scripts" / "ci" / "static-gates.sh"
            if not static_sh.exists():
                logger.error(f"{static_sh} not found")
                gate_fail(gate_name, None, None, None, None, "static-gates.sh not found")
                raise SystemExit(IO_ERROR)
            # STATIC_GATES_SOURCED=1 loads the file's function definitions without
            # running its main() — which is the whole gate suite. Without it,
            # `bash -c ". static-gates.sh && some_func"` would run every gate and
            # then the function, so the gate would cost the suite and report the
            # suite's verdict.
            cmd = [
                "bash",
                "-c",
                f"STATIC_GATES_SOURCED=1 . {static_sh} && {spec.bash_func}",
            ]

        elif spec.cmd_type == CmdType.PATH:
            cmd = list(spec.path_cmd)
        else:
            logger.error(f"unknown cmd_type: {spec.cmd_type}")
            gate_fail(gate_name, None, None, None, None, "internal error")
            raise SystemExit(INTERNAL_ERROR)

        try:
            if emit_json:
                result = run_capture(cmd, gate_name)
                handle_result(result, gate_name)
            run(cmd, gate_name)
        except SystemExit:
            raise
        except Exception:
            logger.exception("unexpected error")
            gate_fail(gate_name, None, None, None, None, "unexpected error")
            raise SystemExit(INTERNAL_ERROR)

    cmd = click.Command(
        name=module_name,
        params=params,
        callback=build_cmd,
    )
    cmd.KIWI_REQUIRED = kiwi_required  # type: ignore[attr-defined]
    return cmd


# ── register_all ────────────────────────────────────────────────────────────────


def register_all() -> None:
    """Register every gate in GATES with the sgate CLI."""
    for spec in GATES:
        cmd = make_command(spec)
        register(cmd)
