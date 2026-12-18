"""source_roots — the inventory of production source roots.

The affected-test selector has to know which directories hold production code:
a change in one of them can break a test, a change outside one cannot. That
list used to be a RULE inside the selector — a source set whose name ends in
`Main` is production — and a rule cannot be checked against the build. A
platform source set added tomorrow was covered by the rule and by nothing
else, and a module the rule did not reach was a module the map did not know.

So the list is a FILE, and the file says four things about every root:

* which Gradle module it belongs to (`:shared`),
* which source set of that module it is (`commonMain`, `androidMain`, …),
* which directory it is (`shared/src/commonMain`),
* which tree of the selector it belongs to (`commonMain`), or `-` for a root
  that belongs to no tree.

Two files, because "not covered" is a fact and not an absence:

* `config/source-roots.tsv` — the production roots;
* `config/source-roots-excluded.tsv` — the modules and conditional directories
  the selector deliberately does not map, each with the reason.

A module that is in neither file is a module the build has and the inventory
does not know — and the Gradle task (`verifySourceRootsInventory`) says so.

The rules live here, and both readers use them: the selector reads the
inventory on its hot path, and `scripts/check-source-roots.py` judges it
against the model the build reports. A rule written down twice is a rule that
can disagree with itself.

And what the build says about itself is in that model: the source sets of
every module, the directories they are compiled from, and which of them hold
production code. The inventory is checked against those facts, so the file
cannot claim a production root the build does not have — and cannot quietly
miss one it has.
"""

from __future__ import annotations

import pathlib
from dataclasses import dataclass

#: The production roots, and the modules that are deliberately not mapped.
ROOTS_FILE = 'config/source-roots.tsv'
EXCLUDED_FILE = 'config/source-roots-excluded.tsv'

#: What a root that belongs to no tree says.
NO_TREE = '-'

#: The fields of a line of the roots file.
ROOT_FIELDS = ('module', 'source set', 'root', 'trees')

#: The fields of a line of the exclusions file.
EXCLUDED_FIELDS = ('module', 'category', 'reason')

#: The categories an exclusion can have.
#:
#: They are not the same kind of gap, and only one of them is a decision:
#:
#:   "not mapped by decision"   the module is deliberately out of the map: it
#:                              is not application code the selector protects.
#:   "no production code"       the module holds no production code of its own
#:                              - and the build says so, so the category is
#:                              CHECKED and not a promise.
#:   "not mapped yet"           the module HAS production code and the map
#:                              should cover it; the mapping is not
#:                              implemented. This is unfinished work, not an
#:                              exclusion: the judge refuses it.
EXCLUSION_CATEGORIES = (
    'not mapped by decision',
    'no production code',
    'not mapped yet',
)

#: The category of an exclusion that is not an exclusion at all: the work is
#: not done, and the gate says so instead of letting the hole pass.
UNFINISHED = 'not mapped yet'


@dataclass(frozen=True)
class ConditionalDirectoryExclusion:
    """An additional compiled directory the selector deliberately does not map."""

    module: str
    source_set: str
    path: str
    when_module: str
    reason: str

    @property
    def key(self) -> tuple[str, str]:
        return self.module, self.source_set


@dataclass(frozen=True)
class SourceRoot:
    """One production source root of one module."""

    module: str
    source_set: str
    path: str
    trees: tuple[str, ...]

    @property
    def key(self) -> tuple[str, str]:
        """What makes two entries the same entry: the module and the set."""
        return (self.module, self.source_set)

    @property
    def label(self) -> str:
        """How a diagnostic names this root: `:core-base / androidMain`."""
        return f'{self.module} / {self.source_set}'


@dataclass(frozen=True)
class Exclusion:
    """A module the selector deliberately does not map, and why."""

    module: str
    category: str
    reason: str

    @property
    def label(self) -> str:
        """How a diagnostic names this exclusion: `:core-base (no production code)`."""
        return f'{self.module} ({self.category})'


@dataclass(frozen=True)
class Inventory:
    """The production roots of the repository, and the modules left out."""

    roots: tuple[SourceRoot, ...] = ()
    excluded: tuple[Exclusion, ...] = ()
    conditional_exclusions: tuple[ConditionalDirectoryExclusion, ...] = ()

    def tree_roots(self, tree: str) -> tuple[str, ...]:
        """The roots that belong to a tree, as paths with a trailing slash."""
        return tuple(
            sorted(
                root.path + '/'
                for root in self.roots
                if tree in root.trees
            )
        )

    def production_paths(self) -> tuple[str, ...]:
        """Every production root, as paths with a trailing slash.

        The trailing slash is what makes the prefix match exact: a root that
        is a PREFIX of another root (`androidApp/src/main` and
        `androidApp/src/maintenance`) must not make the second one production.
        """
        return tuple(sorted(root.path + '/' for root in self.roots))

    def module_of(self, path: str) -> str | None:
        """The module a production path belongs to, or None when it belongs to none.

        The longest root wins: a root of a source set is the directory the
        build compiles, and a root of another source set can sit inside it.

        The selector needs this to answer for a production file it cannot
        narrow — a Java file, a resource: the tests of the module that owns
        it are the ones that know its rules, and the inventory is what says
        which module owns it.
        """
        owners = [
            root
            for root in self.roots
            if path.startswith(root.path + '/')
        ]
        if not owners:
            return None
        return max(owners, key=lambda root: len(root.path)).module


class InventoryError(Exception):
    """The inventory cannot be read — with EVERY problem it has, not the first.

    One broken line is one broken line, and a reader that stops at the first
    problem makes the author fix them one at a time. The problems travel as
    `problems`, so the caller can print them one per line.
    """

    def __init__(self, problems: list[str]) -> None:
        self.problems: tuple[str, ...] = tuple(problems)
        super().__init__('; '.join(self.problems))


def module_dir(module: str) -> str:
    """The directory of a Gradle module: `:tools:unwritten-properties` -> `tools/unwritten-properties`."""
    return module.lstrip(':').replace(':', '/')


def path_problems(root_path: str) -> list[str]:
    """Why this is not a usable root path.

    A root is a plain relative path inside the repository: an absolute path
    names a place outside it, and a `..` leaves it. Either one points the
    inventory at a directory that is not this checkout — a silent hole, and
    the kind that only shows up when a test does not run.
    """
    problems: list[str] = []
    if root_path.startswith('/') or (len(root_path) > 1 and root_path[1] == ':'):
        problems.append('the root must be relative to the repository root')
    if '..' in root_path.split('/'):
        problems.append('the root must not leave the repository')
    if ',' in root_path:
        problems.append(
            'the root must not contain a comma — the model of the build lists '
            'the directories of a source set comma-separated',
        )
    return problems


def root_belongs_to_directory(directory: str, root_path: str) -> bool:
    """Is this root inside the directory of the module it names?

    The directory is the BUILD's answer — the model carries the directory of
    every module — and not a name spelled out of the module path. A module
    whose project directory is not the one its name spells out is a fact of
    the build, and the root has to follow the fact.

    A root of another module is a hole in the map: the selector would treat
    the code of one module as the production code of another, and the gate
    that should have said so is the one that did not run.
    """
    if directory in ('', '.'):
        return True
    return root_path == directory or root_path.startswith(directory + '/')


def data_lines(path: pathlib.Path) -> list[tuple[int, str]]:
    """The lines of a file that carry data: `(number, text)`.

    A comment and a blank line carry no data, and both are allowed anywhere.

    The model of the build is read the same way ` see
    `scripts/check-source-roots.py`.
    """
    lines: list[tuple[int, str]] = []
    for number, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), start=1):
        text = raw.strip()
        if not text or text.startswith('#'):
            continue
        lines.append((number, raw))
    return lines


def _trees_of(field: str, number: int, problems: list[str], known: set[str] | None) -> tuple[str, ...]:
    """The trees a line names, or an empty tuple when it names none."""
    if field == NO_TREE:
        return ()
    trees = tuple(tree.strip() for tree in field.split(',') if tree.strip())
    if not trees:
        problems.append(
            f'line {number}: the trees are empty — use `{NO_TREE}` for a root that belongs to no tree',
        )
        return ()
    if known is not None:
        for tree in trees:
            if tree not in known:
                problems.append(
                    f'line {number}: unknown tree `{tree}` — the trees are: {", ".join(sorted(known))}',
                )
    return trees


def is_module(field: str) -> bool:
    """Is this a Gradle module path? `:shared`, `:tools:unwritten-properties`."""
    return (
        field.startswith(':')
        and len(field) > 1
        and all(part for part in field[1:].split(':'))
    )


def read_roots(
    path: pathlib.Path,
    known_trees: set[str] | None = None,
) -> tuple[list[SourceRoot], list[str]]:
    """The production roots of a file, and the problems it has.

    Every problem is reported: the file is read once, and a reader that stops
    at the first broken line makes the author come back for the next one.
    """
    problems: list[str] = []
    roots: list[SourceRoot] = []
    seen_keys: dict[tuple[str, str], int] = {}
    seen_paths: dict[str, int] = {}

    for number, raw in data_lines(path):
        fields = raw.split('\t')
        if len(fields) != len(ROOT_FIELDS):
            problems.append(
                f'line {number}: expected {len(ROOT_FIELDS)} tab-separated fields '
                f'({", ".join(ROOT_FIELDS)}), got {len(fields)}',
            )
            continue
        module, source_set, root_path, trees_field = (field.strip() for field in fields)

        if not module:
            problems.append(f'line {number}: the module is empty')
            continue
        if not is_module(module):
            problems.append(
                f'line {number}: the module must be a Gradle path like `:shared`, got `{module}`',
            )
            continue
        if not source_set:
            problems.append(f'line {number}: {module} names no source set')
            continue
        if not root_path:
            problems.append(f'line {number}: {module} / {source_set} names no root')
            continue

        trees = _trees_of(trees_field, number, problems, known_trees)

        key = (module, source_set)
        if key in seen_keys:
            problems.append(
                f'line {number}: {module} / {source_set} is declared twice '
                f'(line {seen_keys[key]})',
            )
            continue
        if root_path in seen_paths:
            problems.append(
                f'line {number}: the root `{root_path}` is declared twice '
                f'(line {seen_paths[root_path]})',
            )
            continue

        seen_keys[key] = number
        seen_paths[root_path] = number
        roots.append(SourceRoot(module, source_set, root_path, trees))

    return roots, problems


def read_exclusions(path: pathlib.Path) -> tuple[list[Exclusion], list[ConditionalDirectoryExclusion], list[str]]:
    """Excluded modules and conditional directories, and their declaration problems."""
    problems: list[str] = []
    exclusions: list[Exclusion] = []
    conditional: list[ConditionalDirectoryExclusion] = []
    seen: dict[str, int] = {}
    seen_conditional: set[tuple[str, str]] = set()

    for number, raw in data_lines(path):
        fields = raw.split('\t')
        if len(fields) == 5:
            module, source_set, directory, when_module, reason = (field.strip() for field in fields)
            entry = ConditionalDirectoryExclusion(module, source_set, directory, when_module, reason)
            if not is_module(module) or not source_set or not directory or not is_module(when_module) or not reason:
                problems.append(f'line {number}: incomplete conditional directory exclusion')
            elif entry.key in seen_conditional:
                problems.append(f'line {number}: {module} / {source_set} has two conditional exclusions')
            else:
                seen_conditional.add(entry.key)
                conditional.append(entry)
            continue
        if len(fields) != len(EXCLUDED_FIELDS):
            problems.append(
                f'line {number}: expected {len(EXCLUDED_FIELDS)} tab-separated fields '
                f'({", ".join(EXCLUDED_FIELDS)}), got {len(fields)}',
            )
            continue
        module, category, reason = (field.strip() for field in fields)

        if not module:
            problems.append(f'line {number}: the module is empty')
            continue
        if not is_module(module):
            problems.append(
                f'line {number}: the module must be a Gradle path like `:shared`, got `{module}`',
            )
            continue
        if not category:
            problems.append(f'line {number}: {module} is excluded without a category')
            continue
        if category not in EXCLUSION_CATEGORIES:
            problems.append(
                f'line {number}: {module} is excluded with the category `{category}` '
                f'- it is one of: {", ".join(EXCLUSION_CATEGORIES)}',
            )
            continue
        if not reason:
            problems.append(f'line {number}: {module} is excluded without a reason')
            continue
        if module in seen:
            problems.append(
                f'line {number}: {module} is excluded twice (line {seen[module]})',
            )
            continue

        seen[module] = number
        exclusions.append(Exclusion(module, category, reason))

    return exclusions, conditional, problems


def structural_problems(roots: list[SourceRoot], root: pathlib.Path) -> list[str]:
    """The problems that only the checkout can answer.

    A root that does not exist is a typo, and a typo is a silent hole: the
    selector would look for production code under a directory that is not
    there, and find none. A path that leaves the repository is not a path of
    this checkout at all.

    Whether a root belongs to the module it names is NOT checked here: that
    is a fact of the build, and the build reports it — the model carries the
    directory of every module, and the judge compares the root with it.

    Whether the source set holds PRODUCTION code is NOT checked here either:
    that is the build's answer too. The model carries the production flag,
    and the judge refuses an entry the build does not compile into production
    code. The NAME of a source set says nothing — a name can be production in
    another build, and a rule in Python that guessed it would be a second
    opinion about a fact the build has already answered.

    Whether the root is the root of the source set it names is NOT checked
    here: that is a fact of the build, and the build reports it — the Gradle
    task compares the inventory with the model of the build, directory by
    directory.
    """
    problems: list[str] = []
    for source_root in roots:
        label = source_root.label
        format_problems = path_problems(source_root.path)
        if format_problems:
            problems.extend(
                f'{label} names the root `{source_root.path}`: {problem}'
                for problem in format_problems
            )
            continue
        if not (root / source_root.path).is_dir():
            problems.append(f'{label} names the root `{source_root.path}`, which does not exist')
    return problems


def load(root: pathlib.Path, known_trees: set[str] | None = None) -> Inventory:
    """The inventory of a checkout, or the reasons it cannot be read.

    Both files are MANDATORY. An inventory that is missing is not an empty
    inventory: it is an inventory nobody wrote, and a selector that reads it
    as empty selects fewer tests and says nothing about it.
    """
    problems: list[str] = []

    roots_path = root / ROOTS_FILE
    excluded_path = root / EXCLUDED_FILE

    roots: list[SourceRoot] = []
    exclusions: list[Exclusion] = []
    conditional: list[ConditionalDirectoryExclusion] = []

    if not roots_path.is_file():
        problems.append(f'{ROOTS_FILE} is missing — the production roots are not written down')
    else:
        roots, root_problems = read_roots(roots_path, known_trees)
        problems.extend(root_problems)

    if not excluded_path.is_file():
        problems.append(
            f'{EXCLUDED_FILE} is missing — the modules the selector does not map are not written down',
        )
    else:
        exclusions, conditional, exclusion_problems = read_exclusions(excluded_path)
        problems.extend(exclusion_problems)

    excluded_modules = {exclusion.module for exclusion in exclusions}
    for source_root in roots:
        if source_root.module in excluded_modules:
            problems.append(
                f'{source_root.label} is in the inventory and {source_root.module} is excluded',
            )

    problems.extend(structural_problems(roots, root))
    mapped_roots = {entry.key: entry for entry in roots}
    declared_modules = excluded_modules | {entry.module for entry in roots}
    for exclusion in conditional:
        mapped = mapped_roots.get(exclusion.key)
        label = f'{exclusion.module} / {exclusion.source_set}'
        if mapped is None:
            problems.append(f'{label} excludes a conditional directory but has no mapped root')
        elif any(
            root_belongs_to_directory(entry.path, exclusion.path)
            or root_belongs_to_directory(exclusion.path, entry.path)
            for entry in roots
        ):
            problems.append(f'{label} excludes `{exclusion.path}`, which overlaps a mapped root')
        if exclusion.when_module not in declared_modules:
            problems.append(f'{label} has an exclusion conditional on unknown module {exclusion.when_module}')
        for problem in path_problems(exclusion.path):
            problems.append(f'{label} excludes `{exclusion.path}`: {problem}')
        if not (root / exclusion.path).is_dir():
            problems.append(f'{label} excludes `{exclusion.path}`, which does not exist')

    if problems:
        raise InventoryError(problems)

    return Inventory(tuple(roots), tuple(exclusions), tuple(conditional))
