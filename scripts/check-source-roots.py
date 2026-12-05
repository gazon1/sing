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
  really has, and a root that belongs to that module.

The model arrives as a file, written by the Gradle task
`writeSourceRootsModel`:

    :shared<TAB>shared<TAB>commonMain,androidMain,jvmMain

One line per MODULE: the module, the directory of the module, and the names of
its source sets. A module with no source sets of its own is a line with an
empty third field — it is a module of the build, and the inventory has to say
whether it maps it or excludes it.

The DIRECTORY of a source set is not in the model: it is a fact of the file
system, and the judge reads it from the tree it runs in — a model cached by the
configuration cache cannot go stale that way.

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

    # Every entry of the inventory names something the build has.
    #
    # The file's own facts — the format, the duplicates, the existence of a
    # root, the ownership of a root, whether a source set is a production one
    # — are the LOADER's business (`source_roots.load`), and they are checked
    # before this point: a broken inventory never reaches the comparison. What
    # is left here is what only the BUILD can answer.
    for source_root in inventory.roots:
        label = source_root.label
        module = model.module(source_root.module)
        if module is None:
            report.stale.append(f'{label} — the build has no such module')
            continue
        if not module.has(source_root.source_set):
            report.invalid.append((label, 'The build declares no such source set of that module.'))

    # Every production source set of a mapped module that HAS a directory is
    # in the inventory. A source set without a directory has nothing to map:
    # the build declares it, and nothing is in it.
    for module in model.modules:
        if module.path == ':' or module.path in excluded:
            continue
        for source_set in module.source_sets:
            if not source_roots.is_production(source_set):
                continue
            path = f'{module.directory}/src/{source_set}'
            if not (root / path).is_dir():
                continue
            if (module.path, source_set) not in known:
                report.missing.append(f'{module.path} / {source_set}')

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
