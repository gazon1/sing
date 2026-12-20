#!/usr/bin/env python3
"""check-source-roots.py — the source roots inventory against the build.

The affected-test selector reads the production source roots from a file
(`config/source-roots.tsv`), and not from a rule: a rule cannot be checked
against the build. This gate is the other half of that file — it compares it
with the model the build reports:

* every module of the build is either mapped by the inventory or excluded from
  it on purpose (`config/source-roots-excluded.tsv`);
* every production source set of a mapped module that HOLDS CODE is in the
  inventory;
* every entry of the inventory names a module and a source set the build
  really has, a source set the build calls production, a root that belongs to
  the module the build says it belongs to, and a root that holds the
  directories the build compiles that source set from — and nothing else.

The model arrives as a file, written by the Gradle task
`writeSourceRootsModel`:

    :shared<TAB>shared<TAB>commonMain<TAB>yes<TAB>shared/src/commonMain/kotlin

One line per SOURCE SET: the module, the directory of the module, the source
set, whether the build calls it production, and the directories it is
compiled from. A module with no source sets of its own is a line with `-` in
the source set field — it is a module of the build, and the inventory has to
say whether it maps it or excludes it.

The DIRECTORIES are the build's own answer: the judge does not guess where
the code of a source set lives. What the judge does ask the checkout is
whether those directories are THERE — a source set the build declares and
the checkout does not hold holds no code, and the inventory does not have to
map it. The verdict says so out loud, because the absence of a root has to
be a checked fact and not a silence.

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
from dataclasses import dataclass

# `scripts/src` on sys.path, and it has to be there *before* the first import
# that uses it: this gate must resolve `source_roots` against *this* checkout,
# not against whatever happens to be installed.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / 'src')
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

import click  # noqa: E402

import source_roots  # noqa: E402

# ---------------------------------------------------------------------------
# The model of the build
# ---------------------------------------------------------------------------
#
# What Gradle reports: the modules of the build, the source sets of each,
# the directories those source sets are compiled from, and which of them
# hold production code. The judge reads it and compares it with the
# inventory; nothing else in the repository needs to know what a Gradle
# model is.
#: Where the Gradle task writes the model of the build.
MODEL_FILE = 'build/source-roots/model.tsv'

#: What the model says about a module that has no source sets of its own.
NO_SOURCE_SET = '-'

#: What the model says about a source set that declares no directory.
NO_DIRECTORY = '-'


@dataclass(frozen=True)
class BuildSourceSet:
    """What the build says about one source set of one module."""

    name: str
    production: bool
    directories: tuple[str, ...] = ()

    def existing(self, root: pathlib.Path) -> tuple[str, ...]:
        """The declared directories that are there in this checkout.

        A source set the build DECLARES is not a source set that holds code:
        `:mvi` declares `androidMain`, and the directory is not there, so
        there is no code to map. The build says where the code would be; the
        checkout says whether it is.
        """
        return tuple(
            directory
            for directory in self.directories
            if (root / directory).is_dir()
        )

    def has_code(self, root: pathlib.Path) -> bool:
        """Does this source set hold code in this checkout?"""
        return bool(self.existing(root))


@dataclass(frozen=True)
class BuildModule:
    """What the build says about one module."""

    path: str
    directory: str
    source_sets: tuple[BuildSourceSet, ...] = ()

    def source_set(self, name: str) -> BuildSourceSet | None:
        """The source set of that name, or None when the build has no such one."""
        for source_set in self.source_sets:
            if source_set.name == name:
                return source_set
        return None

    def production_source_sets(self) -> tuple[BuildSourceSet, ...]:
        """The source sets the build compiles into production code."""
        return tuple(
            source_set for source_set in self.source_sets if source_set.production
        )


@dataclass(frozen=True)
class BuildModel:
    """The modules of the build, and the source sets of each."""

    modules: tuple[BuildModule, ...] = ()

    def module(self, path: str) -> BuildModule | None:
        """The module of that path, or None when the build has no such module."""
        for module in self.modules:
            if module.path == path:
                return module
        return None


def read_model(path: pathlib.Path) -> BuildModel:
    """The model the build reported, and the problems it has.

    The model is written by the Gradle task `writeSourceRootsModel`, so a
    broken model is a broken build script. It is read with the same
    strictness as the inventory: every problem is reported, not only the
    first one.

    The model names the source sets, the directories they are compiled from,
    and whether the build calls them production: those are the BUILD's facts,
    and the judge does not guess them. A source set the build declares but
    that holds no code in this checkout is not a hole in the inventory —
    there is nothing to map — and the judge says so instead of passing over
    it in silence.

    One line per source set:

        :shared<TAB>shared<TAB>commonMain<TAB>yes<TAB>shared/src/commonMain/kotlin

    The fields are the module, the directory of the module, the source set,
    the production flag, and the directories of the source set, comma
    separated. A module with no source sets of its own is a line with `-` in
    the source set field — it is a module of the build, and the inventory has
    to say whether it maps it or excludes it.
    """
    problems: list[str] = []
    directories_of: dict[str, str] = {}
    source_sets: dict[str, dict[str, BuildSourceSet]] = {}
    sentinel_lines: dict[str, int] = {}
    seen: dict[tuple[str, str], int] = {}

    for number, raw in source_roots.data_lines(path):
        fields = raw.split('\t')
        if len(fields) != 5:
            problems.append(
                f'line {number}: expected 5 tab-separated fields '
                f'(module, directory, source set, production, directories), got {len(fields)}',
            )
            continue
        module, directory, source_set, production, directories = (
            field.strip() for field in fields
        )
        if not module:
            problems.append(f'line {number}: the module is empty')
            continue
        if module != ':' and not source_roots.is_module(module):
            problems.append(
                f'line {number}: the module must be a Gradle path like `:shared`, got `{module}`',
            )
            continue
        if not directory:
            problems.append(f'line {number}: {module} names no directory')
            continue
        directory_problems = source_roots.path_problems(directory)
        if directory_problems:
            problems.extend(
                f'line {number}: {module} names the directory `{directory}`: {problem}'
                for problem in directory_problems
            )
            continue
        known_directory = directories_of.setdefault(module, directory)
        if known_directory != directory:
            problems.append(
                f'line {number}: {module} is declared with the directory `{directory}` '
                f'and with `{known_directory}` — a module has one directory',
            )
            continue
        source_sets.setdefault(module, {})
        if source_set == NO_SOURCE_SET:
            if production != NO_SOURCE_SET:
                problems.append(
                    f'line {number}: {module} has no source set, so it has no production flag either',
                )
            if directories != NO_SOURCE_SET:
                problems.append(
                    f'line {number}: {module} has no source set, so it has no directory either',
                )
            if module in sentinel_lines:
                problems.append(
                    f'line {number}: {module} is declared twice without a source set '
                    f'(line {sentinel_lines[module]})',
                )
                continue
            sentinel_lines[module] = number
            continue
        if not source_set:
            problems.append(f'line {number}: {module} names no source set')
            continue
        if production not in ('yes', 'no'):
            problems.append(
                f'line {number}: the production flag of {module} / {source_set} '
                f'must be `yes` or `no`, got `{production}`',
            )
            continue
        if directories == NO_DIRECTORY:
            listed: tuple[str, ...] = ()
        else:
            parts = directories.split(',')
            listed = tuple(part for part in parts if part)
            if len(listed) != len(parts):
                problems.append(
                    f'line {number}: {module} / {source_set} names an empty directory',
                )
                continue
            for directory_of_set in listed:
                problems.extend(
                    f'line {number}: {module} / {source_set} names the directory '
                    f'`{directory_of_set}`: {problem}'
                    for problem in source_roots.path_problems(directory_of_set)
                )
        key = (module, source_set)
        if key in seen:
            problems.append(
                f'line {number}: {module} / {source_set} is declared twice (line {seen[key]})',
            )
            continue
        seen[key] = number
        source_sets[module][source_set] = BuildSourceSet(
            name=source_set,
            production=production == 'yes',
            directories=listed,
        )

    for module in sorted(sentinel_lines):
        if source_sets.get(module):
            problems.append(
                f'{module} is declared both with source sets and with a row without one',
            )

    if problems:
        raise source_roots.InventoryError(problems)

    return BuildModel(tuple(
        BuildModule(
            path=module,
            directory=directories_of[module],
            source_sets=tuple(
                source_sets[module][name] for name in sorted(source_sets[module])
            ),
        )
        for module in sorted(source_sets)
    ))

ROOT = pathlib.Path(__file__).resolve().parent.parent

DEFAULT_MODEL = ROOT / MODEL_FILE

CLEAN = 0
FINDINGS = 1
UNREADABLE = 2


class Report:
    """The findings, grouped the way a reader reads them."""

    def __init__(self) -> None:
        self.missing: list[str] = []
        self.stale: list[str] = []
        self.invalid: list[tuple[str, str]] = []
        #: The production source sets that hold no code - checked, and they
        #: need no root. This is the proof that an absent root is a fact.
        self.without_code: list[tuple[str, str]] = []
        #: The modules the inventory leaves out ON PURPOSE. They are not a
        #: finding, but they are not a silence either: the verdict names them,
        #: so a reader sees which production code the selector does not map.
        self.by_decision: list[tuple[str, str]] = []
        self.excluded_directories: list[tuple[str, str]] = []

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
        lines.extend(self._without_code_lines())
        return '\n'.join(lines).rstrip() + '\n'

    def verdict(self) -> str:
        """The lines that say what was checked, when nothing was found."""
        lines = ['The source roots inventory matches the build.']
        lines.extend(self._without_code_lines())
        lines.extend(self._by_decision_lines())
        if self.excluded_directories:
            lines.append('Conditional compiled directories excluded from the selector:')
            lines.extend(f'  {label} - {reason}' for label, reason in self.excluded_directories)
        return '\n'.join(lines) + '\n'

    def _by_decision_lines(self) -> list[str]:
        """The modules the selector does not map, and why.

        A module left out on purpose is not a hole in the map - it is a
        decision, and the decision is written down. The verdict names it
        anyway: a reader of a green gate has to see WHICH production code the
        selector does not protect, without having to open the file.
        """
        if not self.by_decision:
            return []
        lines = [
            f'{len(self.by_decision)} modules the selector does not map, on purpose:',
        ]
        lines.extend(f'  {label} - {why}' for label, why in self.by_decision)
        lines.append('')
        return lines

    def _without_code_lines(self) -> list[str]:
        if not self.without_code:
            return []
        lines = [
            f'{len(self.without_code)} production source sets hold no code in this '
            'checkout and need no root:',
        ]
        lines.extend(f'  {label} — {why}' for label, why in self.without_code)
        lines.append('')
        return lines


def _inside(root_path: str, directory: str) -> bool:
    """Is this directory the root itself, or a directory inside it?"""
    return directory == root_path or directory.startswith(root_path + '/')


def _foreign_directories(
    module: BuildModule,
    source_set: str,
    root_path: str,
    root: pathlib.Path,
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
        for directory in other.existing(root):
            if _inside(root_path, directory):
                foreign.append(f'{other.name} ({directory})')
    return ', '.join(sorted(foreign))


def _nested_directories(
    module: BuildModule,
    source_set: str,
    root_path: str,
    root: pathlib.Path,
) -> str:
    """Whose code the root lies inside.

    The other way round: the root is not a parent of the code of another
    source set, it is INSIDE it. A root that reaches into the code of
    another source set maps that code as well — and a root of one source set
    that is a directory of another is the same hole from the other side.
    """
    nested: list[str] = []
    for other in module.source_sets:
        if other.name == source_set:
            continue
        for directory in other.existing(root):
            if _inside(directory, root_path):
                nested.append(f'{other.name} ({directory})')
    return ', '.join(sorted(nested))


def compare(
    inventory: source_roots.Inventory,
    model: BuildModel,
    root: pathlib.Path,
) -> Report:
    """The inventory against the build: what is missing, stale, or invalid."""
    report = Report()
    excluded = {exclusion.module for exclusion in inventory.excluded}
    covered = {source_root.module for source_root in inventory.roots}
    known = {entry.key for entry in inventory.roots}
    conditional = {entry.key: entry for entry in inventory.conditional_exclusions}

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
    # root, the shape of a path — are the LOADER's business
    # (`source_roots.load`), and they are checked before this point: a
    # broken inventory never reaches the comparison. What is left here is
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
        if not source_roots.root_belongs_to_directory(module.directory, source_root.path):
            report.invalid.append(
                (
                    label,
                    f'The root `{source_root.path}` belongs to another module — '
                    f'{module.path} is `{module.directory}`.',
                ),
            )
            continue
        existing = build_set.existing(root)
        if not existing:
            report.invalid.append(
                (
                    label,
                    f'The build compiles it from '
                    f'{", ".join(build_set.directories)}, and that directory is not there.',
                ),
            )
            continue
        exclusion = conditional.get(source_root.key)
        if exclusion is not None:
            active = model.module(exclusion.when_module) is not None
            declared = exclusion.path in build_set.directories
            if not source_roots.root_belongs_to_directory(module.directory, exclusion.path):
                report.invalid.append((label, f'Excluded directory `{exclusion.path}` belongs to another module.'))
            elif active != declared:
                report.invalid.append((
                    label,
                    f'Conditional directory `{exclusion.path}` must be declared exactly when '
                    f'{exclusion.when_module} is present in the build.',
                ))
            elif active:
                if exclusion.path not in existing:
                    report.invalid.append((label, f'Conditional directory `{exclusion.path}` does not exist.'))
                report.excluded_directories.append((f'{label}: {exclusion.path}', exclusion.reason))
                existing = [directory for directory in existing if directory != exclusion.path]
        outside = [
            directory
            for directory in existing
            if not _inside(source_root.path, directory)
        ]
        if not any(_inside(source_root.path, directory) for directory in existing):
            report.invalid.append((label, f'The mapped root `{source_root.path}` holds no compiled directory.'))

        if outside:
            report.invalid.append(
                (
                    label,
                    f'The build compiles it from {", ".join(outside)}, '
                    f'which is not inside `{source_root.path}`.',
                ),
            )
            continue
        foreign = _foreign_directories(
            module, source_root.source_set, source_root.path, root,
        )
        if foreign:
            report.invalid.append(
                (label, f'`{source_root.path}` also holds the code of {foreign}.'),
            )
            continue
        nested = _nested_directories(
            module, source_root.source_set, source_root.path, root,
        )
        if nested:
            report.invalid.append(
                (label, f'`{source_root.path}` lies inside the code of {nested}.'),
            )

    # Every production source set of a mapped module that HOLDS CODE is in
    # the inventory. A source set the build declares and the checkout does
    # not hold has nothing to map — and that is said out loud, because an
    # absent root has to be a checked fact and not a silence.
    for module in model.modules:
        if module.path == ':' or module.path in excluded:
            continue
        for build_set in module.production_source_sets():
            if not build_set.has_code(root):
                report.without_code.append(
                    (
                        f'{module.path} / {build_set.name}',
                        f'the build compiles it from '
                        f'{", ".join(build_set.directories)}, and that directory is not there',
                    ),
                )
                continue
            if (module.path, build_set.name) not in known:
                report.missing.append(f'{module.path} / {build_set.name}')

    # Every exclusion is a CLAIM about a module, and the build is the answer
    # to that claim. The three categories are not the same kind of claim:
    #
    #   'not mapped by decision'  a decision. The build cannot argue with it,
    #                                 and the verdict NAMES it, so the reader
    #                                 sees which production code the
    #                                 selector does not protect.
    #   'no production code'      a fact of the build, and the build is
    #                                 checked for it: a module the build
    #                                 compiles into production code cannot
    #                                 hide behind the claim.
    #   'not mapped yet'          unfinished work. It is NOT an exclusion:
    #                                 the module holds production code and
    #                                 the map has to cover it. A hole that
    #                                 is written down is still a hole.
    for exclusion in inventory.excluded:
        module = model.module(exclusion.module)
        if module is None:
            # A module behind a flag (`:pro`, the fixtures) is
            # not in this build, and its directory is still in the tree: this
            # build cannot judge it, and the one that has it will.
            if (root / source_roots.module_dir(exclusion.module)).is_dir():
                continue
            report.stale.append(
                f'{exclusion.module} — excluded, but the build has no such module',
            )
            continue
        if exclusion.category == source_roots.UNFINISHED:
            report.invalid.append(
                (
                    exclusion.label,
                    'It is not an exclusion: it is work that is not done. The '
                    'module holds production code, so the map has to cover it '
                    '— or the decision to leave it out has to be written down '
                    'as one.',
                ),
            )
            continue
        if exclusion.category == 'no production code':
            production = [
                build_set
                for build_set in module.production_source_sets()
                if build_set.has_code(root)
            ]
            if production:
                report.invalid.append(
                    (
                        exclusion.label,
                        'The build compiles '
                        + ', '.join(build_set.name for build_set in production)
                        + ' into production code, so the module holds some.',
                    ),
                )
            continue
        report.by_decision.append((exclusion.label, exclusion.reason))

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
        model = read_model(model_path)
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
            click.echo(report.verdict(), nl=False)
        raise ctx.exit(CLEAN)

    click.echo(report.render(), nl=False)
    raise ctx.exit(FINDINGS)


if __name__ == '__main__':
    cli()
