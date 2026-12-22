#!/usr/bin/env python3
"""check-evidence-commit.py — the evidence must name the tree that was tested.

What went wrong
---------------
The merge lane of the migrations checks out the MERGE ref of a pull request — the
tree the merge would produce — and the lane that applies the migrations to a real
PostgreSQL judges that tree. The evidence index of the same run named the HEAD of
the pull request instead:

```yaml
--commit "${{ github.event.pull_request.head.sha }}"
```

So the run measured one tree and the evidence described another: the index said
which commit was tested, and the commit it said was never applied to a database.
An index that names a tree nobody ran anything against is not a record of the run
— it is a record of a different run.

The rule
--------
The commit of the evidence is the commit of the checkout: `github.sha` is the
commit GitHub checked out for the event, and the tree of that commit is the tree
the tests ran on. Two modes of the same rule:

  * the workflows name the commit as `${{ github.sha }}` — the commit of the
    event, which is the commit of the checkout;
  * the lane compares the commit it is about to name with the commit that is
    actually checked out, and refuses to continue when they differ.

The second mode is what catches the first mode being wrong at the moment it is
wrong: a workflow that names a commit the checkout does not hold produces an
index about a tree nobody tested, and the check turns that into a failed step
instead of a green one.

Usage:
    python3 scripts/check-evidence-commit.py                      # the workflows
    python3 scripts/check-evidence-commit.py --expected <sha>    # the checkout
"""

from __future__ import annotations

import pathlib
import re
import subprocess
import sys

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"

#: `--commit "${{ <expression> }}"` — the commit an evidence index is named after.
COMMIT_REFERENCE = re.compile(r'--commit\s+"\$\{\{\s*([A-Za-z0-9_.]+)\s*\}\}"')

#: The commit of an event is the commit of its checkout.
THE_COMMIT_OF_THE_EVENT = "github.sha"


def workflow_findings(workflows: pathlib.Path) -> list[str]:
    """The workflows that name the commit of the evidence as something else."""
    findings: list[str] = []
    for path in sorted(workflows.glob("*.yml")):
        text = path.read_text(encoding="utf-8")
        for expression in COMMIT_REFERENCE.findall(text):
            if expression == THE_COMMIT_OF_THE_EVENT:
                continue
            findings.append(
                f"{path.name}: the evidence names ${{{{ {expression} }}}} — the commit of the "
                f"tree that was tested is ${{{{ {THE_COMMIT_OF_THE_EVENT} }}}}"
            )
    return findings


def head_commit(repository: pathlib.Path) -> str | None:
    """The commit the checkout holds, when it holds one."""
    try:
        result = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=repository,
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        return None
    if result.returncode != 0:
        return None
    return result.stdout.strip() or None


@click.command()
@click.option(
    "--expected",
    default=None,
    help="the commit the evidence is about to name (the runtime check)",
)
@click.option(
    "--repository",
    default=None,
    help="the checkout that was tested (default: the repository this script lives in)",
)
@click.pass_context
def cli(ctx: click.Context, expected: str | None, repository: str | None) -> None:
    if expected is not None:
        tree = pathlib.Path(repository).resolve() if repository else ROOT
        head = head_commit(tree)
        if head is None:
            click.echo(
                f"::error::{tree} holds no commit — the checkout is not a repository", err=True
            )
            raise ctx.exit(IO_ERROR)
        if head != expected:
            click.echo(
                f"::error::the checkout is {head} and the evidence names {expected} — the "
                "evidence would describe a tree that was never tested",
                err=True,
            )
            raise ctx.exit(VALIDATION_FAILURE)
        click.echo(f"check-evidence-commit: OK — the evidence names the checked-out commit {head}")
        raise ctx.exit(CLEAN)

    if not WORKFLOWS.is_dir():
        click.echo(f"::error::no workflows found under {WORKFLOWS}", err=True)
        raise ctx.exit(IO_ERROR)

    findings = workflow_findings(WORKFLOWS)
    if findings:
        for finding in findings:
            click.echo(f"::error::{finding}", err=True)
        click.echo(
            "check-evidence-commit: the evidence of a run must name the commit of the tree "
            "that was tested — the commit of the event is that commit.",
            err=True,
        )
        raise ctx.exit(VALIDATION_FAILURE)
    click.echo("check-evidence-commit: OK — every workflow names the commit of the event")
    raise ctx.exit(CLEAN)


if __name__ == "__main__":
    raise SystemExit(run(cli))
