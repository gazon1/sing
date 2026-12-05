#!/usr/bin/env python3
"""check-source-roots.py — the source roots inventory against the build.

The affected-test selector reads the production source roots from a file
(`config/source-roots.tsv`), and not from a rule: a rule cannot be checked
against the build. This gate is the other half of that file — it compares it
with the model the build reports:

* every module of the build is either mapped by the inventory or excluded from
  it on purpose (`config/source-roots-excluded.tsv`);
* every production source set of a mapped module that has a directory is in
  the inventory;
* every entry of the inventory names a module and a source set the build
  really has, a source set the build calls production, and a root that holds
  the directories the build compiles that source set from — and nothing else.

The model arrives as a file, written by the Gradle task
`writeSourceRootsModel`:

    :shared<TAB>shared<TAB>commonMain<TAB>yes<TAB>shared/src/commonMain/kotlin

One line per SOURCE SET: the module, the directory of the module, the source
set, whether the build calls it production, and the directories it is
compiled from. A module with no source sets of its own is a line with `-` in
the source set field — it is a module of the build, and the inventory has to
say whether it maps it or excludes it.

The DIRECTORIES are the build's own answer: the judge does not guess where
the code of a source set lives, and it does not read the file system for it
either. A source set whose directories are not there holds no code, so the
inventory does not have to map it.

The split is the point: the task REPORTS what the build has, and this script
JUDGES it. A rule that lives inside a `doLast` block cannot be tested at all —
the only way to see it work is to break the build on purpose and read the
failure. This script has a test of its own:
`scripts/tests/test_check_source_roots.py`.

Usage:
    python3 scripts/check-source-roots.py [--model <file>] [--quiet]

Exit codes: 0 clean, 1 findings, 2 the model could not be read.
"""

from __future__ import annotations

import pathlib
import sys

# `scripts/src` on sys.path, and it has to be there *before* the first import
# that uses it: this gate must resolve `source_roots` against *this* checkout,
# not against whatever happens to be installed.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / 'src')
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

import click  # noqa: E402

import source_roots  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent

DEFAULT_MODEL = ROOT / source_roots.MODEL_FILE

CLEAN = 0
FINDINGS = 1
UNREADABLE = 2


class Report:
    """The findings, grouped the way a reader reads them."""

    def __init__(self) -> None:
        self.missing: list[str] = []
        self.stale: list[str] = []
        self.invalid: list[tuple[str, str]] = []

    @property
    def empty(self) -> bool:
        return not (self.missing or self.stale or self.invalid)

    def render(self) -> str:
        lines = ['Source roots inventory is inconsistent:', '']
        if self.missing:
            lines.append('Missing:')
            lines.extend(f'  {entry}' for entry in self.missing)
            lines.append('')
        if self.stale:
            lines.append('Stale:')
            lines.extend(f'  {entry}' for entry in self.stale)
            lines.append('')
        if self.invalid:
            lines.append('Invalid:')
            for entry, why in self.invalid:
                lines.append(f'  {entry}')
                if why:
                    lines.append(f'  {why}')
            lines.append('')
        return '\n'.join(lines).rstrip() + '\n'


def _inside(root_path: str, directory: str) -> bool:
    """Is this directory the root itself, or a directory inside it?"""
    return directory == root_path or directory.startswith(root_path + '/')


def _foreign_directories(
    module: source_roots.BuildModule,
    source_set: str,
    root_path: str,
) -> str:
    """Whose code the root holds besides the source set it names.

    A root that holds the code of two source sets maps both of them at once,
    and the selector would treat a change in one of them as a change in the
    other.
    """
    foreign: list[str] = []
    for other in module.source_sets:
        if other.name == source_set:
            continue
        for directory in other.directories:
            if _inside(root_path, directory):
                foreign.append(f'{other.name} ({directory})')
    return ', '.join(sorted(foreign))


def compare(
    inventory: source_roots.Inventory,
    model: source_roots.BuildModel,
    root: pathlib.Path,
) -> Report:
    """The inventory against the build: what is missing, stale, or invalid."""
    report = Report()
    excluded = {exclusion.module for exclusion in inventory.excluded}
    covered = {source_root.module for source_root in inventory.roots}
    known = {entry.key for entry in inventory.roots}

    # Every module of the build is mapped or excluded on purpose. A module
    # that is neither is a module the build has and nobody wrote down.
    for module in model.modules:
        if module.path == ':':
            continue
        if module.path not in covered and module.path not in excluded:
            report.missing.append(
                f'{module.path} — the build declares it, and the inventory '
                'neither maps it nor excludes it',
            )

    # Every entry of the inventory names something the build has, and the root
    # it names holds the code the build compiles.
    #
    # The file's own facts — the format, the duplicates, the existence of a
    # root, the ownership of a root, the shape of a path — are the LOADER's
    # business (`source_roots.load`), and they are checked before this point:
    # a broken inventory never reaches the comparison. What is left here is
    # what only the BUILD can answer.
    for source_root in inventory.roots:
        label = source_root.label
        module = model.module(source_root.module)
        if module is None:
            report.stale.append(f'{label} — the build has no such module')
            continue
        build_set = module.source_set(source_root.source_set)
        if build_set is None:
            report.stale.append(f'{label} — the build declares no such source set')
            continue
        if not build_set.production:
            report.invalid.append(
                (label, 'The build does not compile it into production code.'),
            )
            continue
        if not build_set.has_directories:
            report.invalid.append(
                (label, 'The build compiles it from no directory that is there.'),
            )
            continue
        outside = [
            directory
            for directory in build_set.directories
            if not _inside(source_root.path, directory)
        ]
        if outside:
            report.invalid.append(
                (
                    label,
                    f'The build compiles it from {", ".join(outside)}, '
                    f'which is not inside `{source_root.path}`.',
                ),
            )
            continue
        foreign = _foreign_directories(module, source_root.source_set, source_root.path)
        if foreign:
            report.invalid.append(
                (label, f'`{source_root.path}` also holds the code of {foreign}.'),
            )

    # Every production source set of a mapped module that HAS a directory is
    # in the inventory. A source set without a directory has nothing to map:
    # the build declares it, and nothing is in it.
    for module in model.modules:
        if module.path == ':' or module.path in excluded:
            continue
        for build_set in module.production_source_sets():
            if not build_set.has_directories:
                continue
            if (module.path, build_set.name) not in known:
                report.missing.append(f'{module.path} / {build_set.name}')

    # An exclusion of a module the build does not have is stale — unless the
    # module is behind a flag (`:pro`), which this build does not take by
    # default and whose directory is still in the tree.
    for exclusion in inventory.excluded:
        if model.module(exclusion.module) is not None:
            continue
        if (root / source_roots.module_dir(exclusion.module)).is_dir():
            continue
        report.stale.append(f'{exclusion.module} — excluded, but the build has no such module')

    return report


@click.command()
@click.option(
    '--model',
    'model_path',
    type=click.Path(path_type=pathlib.Path),
    default=DEFAULT_MODEL,
    help='The model of the build, written by the Gradle task.',
)
@click.option('--quiet', is_flag=True, help='Print only the findings.')
@click.pass_context
def cli(ctx: click.Context, model_path: pathlib.Path, quiet: bool) -> None:
    """Check the source roots inventory against the build."""
    if not model_path.is_file():
        click.echo(
            f'check-source-roots: the build model {model_path} is missing — '
            'run the Gradle task `verifySourceRootsInventory` first',
            err=True,
        )
        raise ctx.exit(UNREADABLE)

    try:
        model = source_roots.read_model(model_path)
    except source_roots.InventoryError as error:
        click.echo('The build model cannot be read:', err=True)
        for problem in error.problems:
            click.echo(f'  {problem}', err=True)
        raise ctx.exit(UNREADABLE)

    try:
        inventory = source_roots.load(ROOT)
    except source_roots.InventoryError as error:
        report = Report()
        report.invalid.extend((problem, '') for problem in error.problems)
        click.echo(report.render(), nl=False)
        raise ctx.exit(FINDINGS)

    report = compare(inventory, model, ROOT)
    if report.empty:
        if not quiet:
            click.echo('The source roots inventory matches the build.')
        raise ctx.exit(CLEAN)

    click.echo(report.render(), nl=False)
    raise ctx.exit(FINDINGS)


if __name__ == '__main__':
    cli()
