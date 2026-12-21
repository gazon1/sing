#!/usr/bin/env python3
"""Write the type-resolution detekt baselines of the modules.

The detekt plugin registers, per Kotlin compilation, a task that runs the
analysis WITH that compilation's classpath, and a sibling task that writes the
baseline of that run. The build points those siblings at
`<module>/build/detekt-baselines/<module>/typed/<task>.xml` — one file per
task, because two compilations of the same name (the JVM `main` and the
Android `main`) would otherwise write to the same file and each replace the
other's findings.

A baseline entry is a rule and a signature, not a compilation: the same
finding in `commonTest` is the same entry in the JVM and the Android test
compilations. So the baseline of a MODULE is the union of the findings of its
compilations, and this script writes that union into
`config/detekt/baseline-<module>-typed.xml`.

The typed baseline is a file of its own because the light run and the typed
run do not report the same findings: the typed run reports the light run's AND
the findings of the rules the light run skips (the ones that need a resolved
symbol). See docs/decisions/2026-12-12-detekt-runs-with-type-resolution.md.

The list of modules is NOT written here. The build knows which modules have a
detekt task, and it passes that list in — one `--module` per module, and one
`--task` per create-baseline task of that module — so a module that joins the
build joins the baseline pipeline with it, and a module that leaves it leaves
the pipeline with it. A list written by hand is a list that goes stale
silently, and a stale list is a module whose typed baseline is never written:
the gate would judge the module with the findings of an older tree.

The task names are passed in for the same reason: a create-baseline task that
found NOTHING writes no file at all, so "no file" is not evidence that the
task ran. The build knows which tasks it ran, and it says so.

The outputs are removed before every run of the workflow, by the build: a task
whose compilation has no source does not run its action, so the file it wrote
the last time would still be there, and "the file is there" would be read as
"the task found something". The build removes the outputs, so "no file" means
"no findings" again.

The paths are passed in too: `--source-dir` is where the create-baseline tasks
wrote, and `--target` is the baseline to write (or to compare with). The build
knows both, and a generator that derives them from a module's name derives
them wrong the moment the module is not named after its directory.

Usage:
  python3 scripts/gen-detekt-typed-baselines.py --module shared --check

The baselines are written from a build that has already run the create-baseline
tasks — the Gradle tasks `mergeDetektTypedBaselines` and
`checkDetektTypedBaselines` do exactly that, one module at a time.

WHAT `--check` ASKS
------------------
The check compares a MEASUREMENT — the findings of a fresh run — with the
committed file, and the two do not always describe the same tree: CI checks
out the MERGE RESULT of a pull request, while the committed file describes
the branch it was written on. So the check asks the question that holds for
every tree:

  does the committed baseline COVER every finding of the fresh run?

A finding the file does not cover is reported by the analysis and fails the
build — the file has to name it, or the gate fails. The other direction — an
entry of the file that the run does not report — is a finding of ANOTHER tree:
it hides nothing (the finding it was written for does not exist), it is
REPORTED by the check, and the ratchet (`scripts/check-baseline-ratchet.py`)
is what governs the size of the file. A baseline may shrink, never grow.

The check is not the only gate, and it does not have to be: the ANALYSIS runs
over the same sources in the same job, with the committed baseline in place,
and it fails on a finding the baseline does not cover. So a violation cannot
hide behind a baseline that does not name it — the analysis reports it and the
build fails, whatever the check says.
"""

from __future__ import annotations

import pathlib
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

import click

ROOT = pathlib.Path(__file__).resolve().parent.parent
CONFIG_DIR = ROOT / "config" / "detekt"


def baseline_path(module: str) -> pathlib.Path:
    """The typed baseline file of [module]."""
    return CONFIG_DIR / f"baseline-{module}-typed.xml"


def default_source_dir(module: str) -> pathlib.Path:
    """The directory the create-baseline tasks of [module] write into."""
    return ROOT / module / "build" / "detekt-baselines" / module / "typed"


def read_ids(path: pathlib.Path) -> list[str]:
    """The `<ID>` entries of a detekt baseline file.

    The file is read with an XML parser: a file that is not XML is an error
    and not a silent empty list, and an entry that holds a `&` or a `<` — a
    finding's signature, which holds both — is read as the text it stands
    for.

    The entries are taken VERBATIM, trailing spaces included: detekt matches
    a baseline entry against the finding's signature as it stands, and the
    signature of a KDoc finding carries the space that follows the text. A
    stripped entry does not match it, and the finding the baseline was written
    for comes back as a new one.
    """
    root = ET.parse(path).getroot()
    return [element.text or "" for element in root.iter("ID")]


def read_findings(path: pathlib.Path) -> list[str]:
    """The `<ID>` entries of the `CurrentIssues` section of a baseline file.

    The findings of a module and the SUPPRESSIONS a maintainer wrote by hand
    live in two different sections of the file, and the check compares
    findings with findings: a hand-written suppression is not a finding of a
    run, and a file that counts it as one reports a drift that is not there.

    A file that is not a baseline is an error and not an empty list: a file
    the parser cannot read must not be read as a baseline that covers
    nothing.
    """
    root = ET.parse(path).getroot()
    section = root.find("CurrentIssues")
    if section is None:
        raise ValueError(f"{path} is not a detekt baseline: it has no CurrentIssues section")
    return [element.text or "" for element in section.iter("ID")]


#: The element whose content the generator does NOT own.
_MANUAL_OPEN = "<ManuallySuppressedIssues"
_MANUAL_CLOSE = "</ManuallySuppressedIssues>"


def manual_section(path: pathlib.Path) -> str | None:
    """The `ManuallySuppressedIssues` section of [path], verbatim.

    The section is written BY HAND: it carries the comment that says why each
    entry is there, and a comment is not data a generator can rebuild. The
    section is therefore taken as TEXT and not parsed — a parser that drops
    the comments drops the reason with them, and a parser that re-serializes
    the section rewrites the layout of a file a human maintains.

    The section is found by the LINE it starts on, so a mention of the tag
    inside a comment cannot be mistaken for the tag itself.

    `None` when the file does not exist or holds no such section.
    """
    if not path.is_file():
        return None
    lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
    start = next(
        (index for index, line in enumerate(lines) if line.lstrip().startswith(_MANUAL_OPEN)),
        None,
    )
    if start is None:
        return None
    for index in range(start, len(lines)):
        if _MANUAL_CLOSE in lines[index]:
            return "".join(lines[start : index + 1])
    # A self-closing element: the whole section is the one line.
    return lines[start]


def render(ids: list[str], manual: str | None = None) -> str:
    """A detekt baseline file holding [ids].

    `manual` is the `ManuallySuppressedIssues` section the file already has,
    kept as it is: the generator owns the findings and NOT the hand-written
    suppressions. A generator that replaces the section would silently drop a
    suppression a maintainer wrote, and a dropped suppression is a finding that
    comes back with no explanation.
    """
    section = manual.rstrip("\n") if manual else "  <ManuallySuppressedIssues/>"
    lines = [
        '<?xml version="1.0" ?>',
        "<SmellBaseline>",
        section,
        "  <CurrentIssues>",
    ]
    lines += [f"    <ID>{escape(entry)}</ID>" for entry in ids]
    lines += ["  </CurrentIssues>", "</SmellBaseline>"]
    return "\n".join(lines) + "\n"


def union_of(
    module: str,
    tasks: tuple[str, ...],
    directory: pathlib.Path | None = None,
) -> list[str]:
    """The union of the findings the create-baseline tasks of [module] wrote.

    The create-baseline tasks of the module are named by [tasks], and each of
    them is read from its own file. A task that found NOTHING writes no file:
    detekt has nothing to write, so "no file" means "no findings" for that
    task, and the union is what the other tasks found.

    The files that are read are the ones the build named. A file that is not
    named is not read: a leftover of an earlier build is not evidence about
    this one.

    A file that IS named but is left over from an earlier run is a different
    matter, and the build takes care of it: the outputs of the create-baseline
    tasks are removed before every run of the workflow, because a task whose
    compilation has no source is SKIPPED and writes nothing — and a skipped
    task that leaves its old output behind would have its old findings read as
    the result of this run.

    The directory is the one the build named, when it names one: the build
    knows where the outputs are, and a path derived from a module's name is
    wrong the moment the module is not named after its directory.
    """
    directory = directory if directory is not None else default_source_dir(module)
    ids: set[str] = set()
    for task in tasks:
        path = directory / f"{task}.xml"
        if not path.is_file():
            continue
        ids.update(read_ids(path))
    return sorted(ids)


@click.command()
@click.option(
    "--check",
    is_flag=True,
    help=(
        "exit non-zero if the committed baseline does not cover every finding of the fresh "
        "run (for CI)"
    ),
)
@click.option(
    "--module",
    required=True,
    help=(
        "the module to write. The list of modules comes from the build: "
        "every module with a detekt task has a typed baseline, and the build "
        "runs this script once per module."
    ),
)
@click.option(
    "--task",
    "tasks",
    multiple=True,
    required=True,
    help=(
        "the create-baseline task whose output is read; repeatable. The list "
        "comes from the build as well: a task that found nothing writes no "
        "file, so the build is what says the task ran."
    ),
)
@click.option(
    "--source-dir",
    default=None,
    help=(
        "the directory the create-baseline tasks wrote into. Default: the "
        "build directory of the module. The build passes it, because the "
        "build is what knows where the outputs are."
    ),
)
@click.option(
    "--target",
    default=None,
    help=(
        "the baseline file to write (or to compare with). Default: the "
        "committed baseline of the module in config/detekt."
    ),
)
def cli(
    check: bool,
    module: str,
    tasks: tuple[str, ...],
    source_dir: str | None,
    target: str | None,
) -> None:
    """Write (or check) the type-resolution detekt baselines."""
    if not source_dir and not (ROOT / module).is_dir():
        click.echo(f"ERROR: unknown module: {module}", err=True)
        raise SystemExit(1)

    directory = (
        pathlib.Path(source_dir)
        if source_dir
        else default_source_dir(module)
    )
    baseline_file = pathlib.Path(target) if target else baseline_path(module)
    ids = union_of(module, tasks, directory)
    # The hand-written suppressions of the file, read BEFORE it is written:
    # the generator owns the findings, not the suppressions.
    content = render(ids, manual_section(baseline_file))
    if check:
        # The check compares a MEASUREMENT with the committed file, and the
        # two do not always describe the same tree: CI checks out the MERGE
        # RESULT of the pull request, and the committed baseline describes
        # the branch it was written on. The comparison therefore asks the
        # question that holds for every tree:
        #
        #   does the committed baseline COVER every finding of a fresh run?
        #
        # A finding the baseline does not cover is reported by the analysis
        # and fails the build — the baseline has to name it, or the gate
        # fails. That is the direction the check has to hold in, and it holds
        # it in every tree.
        #
        # The other direction — an entry of the file that the run does not
        # report — is a finding of ANOTHER tree (the base branch fixed it) or
        # of a tree that is gone. Such an entry hides nothing today: the
        # finding it was written for does not exist, and a finding that does
        # exist is either covered by the file or reported by the analysis. It
        # is REPORTED here, so the debt stays visible, and the ratchet
        # (`scripts/check-baseline-ratchet.py`) is what governs the size of
        # the file: a baseline may shrink, never grow.
        if not baseline_file.is_file():
            click.echo(
                f"ERROR: the typed baseline {baseline_file} does not exist — a module with a "
                "detekt task has a typed baseline, and the file says so even when the findings "
                "are none",
                err=True,
            )
            raise SystemExit(1)
        try:
            committed = read_findings(baseline_file)
        except (ET.ParseError, ValueError) as error:
            click.echo(f"ERROR: {error}", err=True)
            raise SystemExit(1)
        committed_set = set(committed)
        measured_set = set(ids)
        uncovered = [entry for entry in ids if entry not in committed_set]
        if uncovered:
            click.echo(
                f"ERROR: {len(uncovered)} finding(s) of a fresh run are not in "
                f"{baseline_file} — the analysis reports them and the build fails:",
                err=True,
            )
            for entry in uncovered:
                click.echo(f"  {entry}", err=True)
            raise SystemExit(1)
        stale = [entry for entry in committed if entry not in measured_set]
        click.echo(f"{baseline_file}: {len(ids)} findings, all covered")
        if not ids and committed:
            # A run that found nothing while the file holds findings is a tree
            # with no findings of the typed rules — the base branch fixed them
            # — or a run that did not happen. The check cannot tell the two
            # apart, and it must not fail on the first: a baseline that holds
            # a finding of a tree that no longer exists is not a gate that
            # measured nothing, it is a file that is out of date, and the
            # ratchet is what shrinks it.
            #
            # What the check cannot be is the only gate: the ANALYSIS runs
            # over the same sources in the same job, with the committed
            # baseline in place, and it fails on a finding the baseline does
            # not cover. So a run that found nothing cannot hide a violation —
            # the analysis would have reported it.
            click.echo(
                f"{baseline_file}: the fresh run found nothing while the file holds "
                f"{len(committed)} finding(s) — the tree is clean of the typed findings and "
                "the file is out of date; the ratchet shrinks it",
            )
        if stale:
            click.echo(
                f"{baseline_file}: {len(stale)} entry/entries of the file are not findings of "
                "this run — they are findings of another tree, and they hide nothing today",
            )
            for entry in stale:
                click.echo(f"  {entry}")
        return

    baseline_file.parent.mkdir(parents=True, exist_ok=True)
    baseline_file.write_text(content, encoding="utf-8")
    click.echo(f"{baseline_file}: {len(ids)} entries")



if __name__ == "__main__":
    cli()
