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

Usage:
  python3 scripts/gen-detekt-typed-baselines.py --module shared --check

The baselines are written from a build that has already run the create-baseline
tasks — the Gradle tasks `mergeDetektTypedBaselines` and
`checkDetektTypedBaselines` do exactly that, one module at a time.
"""

from __future__ import annotations

import pathlib
import xml.etree.ElementTree as ElementTree
from xml.sax.saxutils import escape

import click

ROOT = pathlib.Path(__file__).resolve().parent.parent
CONFIG_DIR = ROOT / "config" / "detekt"


def baseline_path(module: str) -> pathlib.Path:
    """The typed baseline file of [module]."""
    return CONFIG_DIR / f"baseline-{module}-typed.xml"


def source_dir(module: str) -> pathlib.Path:
    """The directory the create-baseline tasks of [module] wrote into."""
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
    root = ElementTree.parse(path).getroot()
    return [element.text or "" for element in root.iter("ID")]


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


def union_of(module: str, tasks: tuple[str, ...]) -> list[str]:
    """The union of the findings of the compilations of [module].

    The create-baseline tasks of the module are named by [tasks], and each of
    them is read from its own file. A task that found NOTHING writes no file:
    detekt has nothing to write, so "no file" means "no findings" for that
    task, and the union is what the other tasks found.

    The files that are read are the ones the build named. A file that is not
    named is not read: a leftover of an earlier build is not evidence about
    this one.
    """
    directory = source_dir(module)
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
    help="exit non-zero if a committed baseline is stale (for CI)",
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
def cli(check: bool, module: str, tasks: tuple[str, ...]) -> None:
    """Write (or check) the type-resolution detekt baselines."""
    if not (ROOT / module).is_dir():
        click.echo(f"ERROR: unknown module: {module}", err=True)
        raise SystemExit(1)

    ids = union_of(module, tasks)
    target = baseline_path(module)
    # The hand-written suppressions of the file, read BEFORE it is written:
    # the generator owns the findings, not the suppressions.
    content = render(ids, manual_section(target))
    if check:
        current = target.read_text(encoding="utf-8") if target.is_file() else ""
        if current != content:
            click.echo(
                f"ERROR: the typed baseline of {module} is stale — regenerate it with "
                "scripts/gen-detekt-typed-baselines.py",
                err=True,
            )
            raise SystemExit(1)
        click.echo(f"{target.relative_to(ROOT)}: {len(ids)} entries")
        return

    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")
    click.echo(f"{target.relative_to(ROOT)}: {len(ids)} entries")



if __name__ == "__main__":
    cli()
