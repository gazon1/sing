#!/usr/bin/env python3
"""check-migration-suite-wiring.py — the migration lane is still wired to run.

## Why this exists (2026-12-17)

The lane that applies the migrations to a real PostgreSQL is selected by a
path filter: a pull request that changes nothing the lane reads does not run
it, because the lane is the most expensive check in the quick signal.

A filter is a list, and a list that loses an entry loses the lane — silently.
The migrations themselves are in the list, and the suite is in the list, and
the two together still do not cover everything the lane reads: the lane is a
Gradle module, so the version catalog, the wrapper and the settings decide
which JVM it runs on and which dependencies it has; and the step that runs the
lane lives in the workflow, so a workflow that stopped running it would report
a green lane that checked nothing.

This check holds the filter to the list of inputs the lane depends on. It does
not define the filter — the workflow does, once — it says which inputs the
filter has to name, and a filter that stopped naming one is a finding.

It also holds two things that are easy to lose and hard to notice:

- the step that applies the migrations is guarded by the filter's output, so
  the lane runs when the filter says so and not otherwise;
- the workflow runs the gate that reports the declarations PostgreSQL accepts
  twice, and the lane that runs it is selected by a filter that names the
  migration corpus.

Usage:
    python3 scripts/check-migration-suite-wiring.py
    python3 scripts/check-migration-suite-wiring.py --json

Exit codes:
    0 — the lane is wired to the inputs it reads
    1 — a wiring finding
    2 — the workflow could not be read
"""

from __future__ import annotations

import json
import pathlib
import sys

import click
import yaml

_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"

#: The inputs the migration lane reads. Every one of them has to reach the
#: lane, or the lane reports on a tree it did not read.
REQUIRED_MIGRATION_INPUTS = (
    "infra/supabase/migrations/**",
    "integration-tests/**",
    "gradle/libs.versions.toml",
    "gradle/wrapper/**",
    "settings.gradle.kts",
    ".github/workflows/ci.yml",
)

#: The filter that decides whether the lane that runs the gates runs at all.
GATES_FILTER = "gates"

#: The filter that decides whether the migration lane runs.
MIGRATIONS_FILTER = "migrations"

#: The step that applies the migrations to a real PostgreSQL.
MIGRATION_STEP = "The migrations, applied to a real PostgreSQL"

#: The gate that reports the declarations PostgreSQL accepts twice.
CONFLICT_GATE = "scripts/check-supabase-migration-conflicts.py"


def _filters(workflow: dict) -> dict[str, list[str]]:
    """The path filters of the workflow, by name."""
    changes = workflow.get("jobs", {}).get("changes", {})
    for step in changes.get("steps", []):
        if "paths-filter" not in str(step.get("uses", "")):
            continue
        block = step.get("with", {}).get("filters")
        if not block:
            continue
        parsed = yaml.safe_load(block)
        if isinstance(parsed, dict):
            return {
                str(name): [str(pattern) for pattern in (patterns or [])]
                for name, patterns in parsed.items()
            }
    return {}


def _steps(workflow: dict) -> list[dict]:
    """Every step of every job."""
    steps: list[dict] = []
    for job in workflow.get("jobs", {}).values():
        for step in job.get("steps", []):
            steps.append(step)
    return steps


def check_workflow(workflow: dict) -> list[str]:
    """The wiring findings of a workflow. Empty when the lane is wired."""
    findings: list[str] = []
    filters = _filters(workflow)

    if MIGRATIONS_FILTER not in filters:
        findings.append(
            f"the workflow has no '{MIGRATIONS_FILTER}' path filter — the lane that applies "
            f"the migrations is never selected"
        )
    else:
        patterns = filters[MIGRATIONS_FILTER]
        for required in REQUIRED_MIGRATION_INPUTS:
            if required not in patterns:
                findings.append(
                    f"the '{MIGRATIONS_FILTER}' path filter does not name '{required}' — a "
                    f"change to it does not reach the lane that applies the migrations"
                )

    if GATES_FILTER not in filters:
        findings.append(
            f"the workflow has no '{GATES_FILTER}' path filter — the lane that runs the gates "
            f"is never selected"
        )
    elif "infra/supabase/migrations/**" not in filters[GATES_FILTER]:
        findings.append(
            f"the '{GATES_FILTER}' path filter does not name 'infra/supabase/migrations/**' — "
            f"a change to a migration file does not reach the lane that reads it"
        )

    named = {str(step.get("name", "")): step for step in _steps(workflow)}
    step = named.get(MIGRATION_STEP)
    if step is None:
        findings.append(
            f"the workflow has no step named '{MIGRATION_STEP}' — the migrations are not "
            f"applied to a real PostgreSQL"
        )
    else:
        condition = str(step.get("if", ""))
        if f"needs.changes.outputs.{MIGRATIONS_FILTER}" not in condition:
            findings.append(
                f"the step '{MIGRATION_STEP}' is not guarded by the path filter's output — "
                f"it runs on every pull request, or on none"
            )

    commands = "\n".join(str(step.get("run", "")) for step in _steps(workflow))
    if CONFLICT_GATE not in commands:
        findings.append(
            f"the workflow does not run {CONFLICT_GATE} — the declarations PostgreSQL accepts "
            f"twice are not reported anywhere"
        )

    return findings


def read_workflow(path: pathlib.Path, quiet: bool = False) -> tuple[int, list[str]]:
    """The verdict for one workflow, and the findings behind it."""
    try:
        workflow = yaml.safe_load(path.read_text(encoding="utf-8"))
    except OSError as error:
        click.echo(f"::error::the workflow could not be read: {error}", err=True)
        return IO_ERROR, []
    except yaml.YAMLError as error:
        click.echo(f"::error::the workflow is not valid YAML: {error}", err=True)
        return IO_ERROR, []
    findings = check_workflow(workflow if isinstance(workflow, dict) else {})
    if findings:
        click.echo(f"migration suite wiring: {len(findings)} finding(s)", err=True)
        for finding in findings:
            click.echo(f"  {finding}", err=True)
        return VALIDATION_FAILURE, findings
    if not quiet:
        click.echo("migration suite wiring: the lane is wired to the inputs it reads")
    return CLEAN, findings


def main_for(path: pathlib.Path) -> int:
    """The verdict for one workflow. Zero when the lane is wired."""
    verdict, _ = read_workflow(path)
    return verdict


@click.command()
@click.option("--workflow", "workflow", default=str(WORKFLOW), help="The workflow to read.")
@click.option("--json", "emit_json", is_flag=True, help="Emit the verdict as JSON.")
@click.option("--quiet", is_flag=True, help="Print the findings only.")
@click.pass_context
def cli(ctx: click.Context, workflow: str, emit_json: bool, quiet: bool) -> None:
    """Hold the migration lane to the inputs it reads."""
    verdict, findings = read_workflow(pathlib.Path(workflow), quiet=quiet)
    if emit_json:
        click.echo(
            json.dumps(
                {
                    "passed": verdict == CLEAN,
                    "blocking_errors": findings,
                    "violations": [
                        {"rule": "migration-suite-wiring", "message": finding}
                        for finding in findings
                    ],
                },
                ensure_ascii=False,
            )
        )
    raise ctx.exit(verdict)


if __name__ == "__main__":
    raise SystemExit(run(cli))
