"""source_roots — the inventory of production source roots.

The affected-test selector has to know which directories hold production code:
a change in one of them can break a test, a change outside one cannot. That
list used to be a RULE inside the selector — a source set whose name ends in
`Main` is production — and a rule cannot be checked against the build. A
platform source set added tomorrow was covered by the rule and by nothing
else, and a module the rule did not reach was a module the map did not know.

So the list is a FILE, and the file says three things about every root:

* which Gradle module it belongs to (`:shared`),
* which source set of that module it is (`commonMain`, `androidMain`, …),
* which tree of the selector it belongs to (`commonMain`), or `-` for a root
  that belongs to no tree.

Two files, because "not covered" is a fact and not an absence:

* `config/source-roots.tsv` — the production roots;
* `config/source-roots-excluded.tsv` — the modules the selector deliberately
  does not map, each with the reason.

A module that is in neither file is a module the build has and the inventory
does not know — and the Gradle task (`verifySourceRootsInventory`) says so.

The rules live here, and both readers use them: the selector reads the
inventory on its hot path, and `scripts/check-source-roots.py` judges it
against the model the build reports. A rule written down twice is a rule that
can disagree with itself.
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
EXCLUDED_FIELDS = ('module', 'reason')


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
    reason: str


@dataclass(frozen=True)
class Inventory:
    """The production roots of the repository, and the modules left out."""

    roots: tuple[SourceRoot, ...] = ()
    excluded: tuple[Exclusion, ...] = ()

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


class InventoryError(Exception):
    """The inventory cannot be read — with EVERY problem it has, not the first.

    One broken line is one broken line, and a reader that stops at the first
    problem makes the author fix them one at a time. The problems travel as
    `problems`, so the caller can print them one per line.
    """

    def __init__(self, problems: list[str]) -> None:
        self.problems: tuple[str, ...] = tuple(problems)
        super().__init__('; '.join(self.problems))


def is_production(source_set: str) -> bool:
    """Is this source set a production one?

    The rule is the naming the build uses: a multiplatform production source
    set ends in `Main` — `commonMain`, `androidMain`, `jvmMain` — and a
    plain JVM or Android module keeps its production code in `main`. A source
    set that holds tests ends in `Test`, and a build type or a variant is
    neither: `debug` and `pro` are configurations of the app, not the
    production source sets of a library.
    """
    return source_set.endswith('Main') or source_set == 'main'


def module_dir(module: str) -> str:
    """The directory of a Gradle module: `:tools:unwritten-properties` -> `tools/unwritten-properties`."""
    return module.lstrip(':').replace(':', '/')


def expected_root(module: str, source_set: str) -> str:
    """The directory a source root of that module has to live in.

    The layout is the build's: a source set of a module lives in
    `<module>/src/<source set>`. It is the correspondence the inventory has to
    keep — a root that belongs to another module, or that sits under another
    source set, is a root the build does not have.
    """
    return f'{module_dir(module)}/src/{source_set}'


def _data_lines(path: pathlib.Path) -> list[tuple[int, str]]:
    """The lines of a file that carry data: `(number, text)`.

    A comment and a blank line carry no data, and both are allowed anywhere.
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


def _is_module(field: str) -> bool:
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

    for number, raw in _data_lines(path):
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
        if not _is_module(module):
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


def read_exclusions(path: pathlib.Path) -> tuple[list[Exclusion], list[str]]:
    """The modules a file excludes, and the problems it has."""
    problems: list[str] = []
    exclusions: list[Exclusion] = []
    seen: dict[str, int] = {}

    for number, raw in _data_lines(path):
        fields = raw.split('\t')
        if len(fields) != len(EXCLUDED_FIELDS):
            problems.append(
                f'line {number}: expected {len(EXCLUDED_FIELDS)} tab-separated fields '
                f'({", ".join(EXCLUDED_FIELDS)}), got {len(fields)}',
            )
            continue
        module, reason = (field.strip() for field in fields)

        if not module:
            problems.append(f'line {number}: the module is empty')
            continue
        if not _is_module(module):
            problems.append(
                f'line {number}: the module must be a Gradle path like `:shared`, got `{module}`',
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
        exclusions.append(Exclusion(module, reason))

    return exclusions, problems


def structural_problems(roots: list[SourceRoot], root: pathlib.Path) -> list[str]:
    """The problems that only the tree can answer.

    A root that does not exist is a typo, and a typo is a silent hole: the
    selector would look for production code under a directory that is not
    there, and find none. A root that belongs to another module is the same
    hole with a different spelling.
    """
    problems: list[str] = []
    for source_root in roots:
        if not is_production(source_root.source_set):
            problems.append(
                f'{source_root.label} is not a production source set — '
                'the inventory names the roots that hold production code',
            )
            continue
        if not (root / source_root.path).is_dir():
            problems.append(f'{source_root.label} names the root `{source_root.path}`, which does not exist')
            continue
        expected = expected_root(source_root.module, source_root.source_set)
        if source_root.path != expected:
            problems.append(
                f'{source_root.label} names the root `{source_root.path}`, '
                f'but the root of that source set is `{expected}`',
            )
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
        exclusions, exclusion_problems = read_exclusions(excluded_path)
        problems.extend(exclusion_problems)

    excluded_modules = {exclusion.module for exclusion in exclusions}
    for source_root in roots:
        if source_root.module in excluded_modules:
            problems.append(
                f'{source_root.label} is in the inventory and {source_root.module} is excluded',
            )

    problems.extend(structural_problems(roots, root))

    if problems:
        raise InventoryError(problems)

    return Inventory(tuple(roots), tuple(exclusions))


#: Where the Gradle task writes the model of the build.
MODEL_FILE = 'build/source-roots/model.tsv'


@dataclass(frozen=True)
class BuildModule:
    """What the build says about one module."""

    path: str
    directory: str
    source_sets: tuple[str, ...] = ()

    def has(self, source_set: str) -> bool:
        """Does the build declare this source set of this module?"""
        return source_set in self.source_sets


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

    The model names the source sets and NOT their directories: a directory is
    a fact of the file system, and the judge reads it from the tree it runs
    in. A model cached by the configuration cache cannot go stale that way.

    One line per module: the module, the directory of the module, and the
    source sets of the module, comma separated. A module with no source sets
    of its own is a line with an empty third field — it is a module of the
    build, and the inventory has to say whether it maps it or excludes it.
    """
    problems: list[str] = []
    directories: dict[str, str] = {}
    source_sets: dict[str, list[str]] = {}

    for number, raw in _data_lines(path):
        fields = raw.split('\t')
        if len(fields) != 3:
            problems.append(
                f'line {number}: expected 3 tab-separated fields '
                f'(module, directory, source set), got {len(fields)}',
            )
            continue
        module, directory, source_set_field = (field.strip() for field in fields)
        if not module:
            problems.append(f'line {number}: the module is empty')
            continue
        directories.setdefault(module, directory)
        source_sets.setdefault(module, []).extend(
            name.strip() for name in source_set_field.split(',') if name.strip()
        )

    if problems:
        raise InventoryError(problems)

    return BuildModel(tuple(
        BuildModule(
            path=module,
            directory=directories[module],
            source_sets=tuple(source_sets[module]),
        )
        for module in sorted(source_sets)
    ))
