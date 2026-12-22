#!/usr/bin/env python3
"""changed-modules.py — which checks a change makes worth running.

Why
---
The local verification loop costs about thirteen minutes, and one step of it —
`:shared:jvmTest` — costs seven of them. The measurement is published
(`docs/testing/gate-costs.md`), so the question it was taken to answer is the
obvious one: *what does this change actually require?*

Answering it with "everything" is safe and useless. Answering it with a guess is
worse. So the answer is computed from the module graph the build files declare:

* a change in a module can break the modules that compile against it, and those
  are read out of the build files, not guessed — that is the change's REACH, and
  the reach is what the local verdict judges;
* a change in the build itself can break everything, and that is a separate case;
* a change under `scripts/`, `docs/` or `config/` is a change to the *gates*, so
  the tree checks are what has to run. They are declared in `hk.pkl`, so the plan
  names the lane that runs them and not a script of its own (#3351).

Two questions live in this graph, and they are not the same question. The REACH of
a change — what it can break — is `DOWNSTREAM`, and the detekt lanes read it. The
modules a change TOUCHES — what the change is made of — is `COMPILE_TASKS`, and
the commit gate reads it. The commit gate compiles the modules the change
touches, not the ones it can break: the reach is judged by CI, which is the
compiler's verdict.

The module list is read, not written
------------------------------------
The modules used to be a table in this file, and the table and the build
drifted apart: `settings.gradle.kts` declares ten modules, and the table knew
eight. The two it did not know were the two nobody judged —

* `:tools:unwritten-properties`, a nested module. Its directory is
  `tools/unwritten-properties` — two segments deep, which is also why the CI
  annotation glob `*/build/test-results/**/*.xml` skipped its JUnit XML;
* `:pro`, which the build includes only behind `-PwithPro`.

A module the graph does not know is a module nothing runs, and nothing says
so. The list is therefore READ from `settings.gradle.kts` now:

* every `include("…")` is a module, nested ones included. The directory a
  module owns is derived from its path the way Gradle maps it: `:a:b` lives in
  `a/b`, so a change under `a/b/` is a change in `:a:b`;
* an include inside a condition is a module the build declares CONDITIONALLY.
  It is known — the graph does not pretend it is not there — and the decision
  about judging it is written down (see `CONDITIONAL_POLICY`) instead of
  falling out of a lookup.

What is still written here is what a module OWES: the tasks that judge it.
Those are facts about the build scripts rather than about the build's shape,
and the one that matters is whether a module has a detekt task at all —
`:tools:unwritten-properties` applies the plain `kotlin("jvm")` plugin, so its
verdict is its test suite and not a detekt run.

`TASKS` is therefore a mapping with two views, and the difference is
deliberate: `keys()` and `items()` see every judged module, while iterating it
yields the modules that HAVE a detekt verdict — the list
the detekt lane turns into detekt tasks (`f":{module}:detekt"`).
A module without a detekt task would make that synthesis name a task the build
does not have, and the lane would fail on every wide change.

Usage:
    python3 scripts/changed-modules.py                 # the tasks to run, one per line
    python3 scripts/changed-modules.py --explain       # the same, with the reasons
    python3 scripts/changed-modules.py --base origin/main
"""

from __future__ import annotations

import argparse
import pathlib
import re
import subprocess
import sys
from functools import lru_cache
from typing import Iterator, NamedTuple

ROOT: pathlib.Path = pathlib.Path(__file__).resolve().parent.parent

# The settings reader uses the same Kotlin lexical boundary as the other
# source scanners. This file is also loaded by path by the detekt lanes, so
# the checkout package is made importable explicitly.
_SCRIPTS_SRC = str(ROOT / "scripts" / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from scanners.source_text import literal_end, strip_comments  # noqa: E402

#: How a path that is not valid UTF-8 is read.
#:
#: A filename is a byte string, and git will store a filename whose bytes are
#: not valid UTF-8. Reading such a path strictly raises, and the reader that
#: raises takes the whole module graph with it. `surrogateescape` maps the
#: undecodable bytes to lone surrogates and back again, so the path survives
#: the round trip and can still be compared with the path git reports. The
#: output is read as bytes and decoded here for exactly this reason: a
#: text-mode subprocess also rewrites a carriage return in a filename into a
#: newline, which changes the path rather than merely failing to read it.
PATH_DECODE = "surrogateescape"


def decode_path(raw: bytes) -> str:
    """A path, as the bytes git wrote it.

    @param raw the bytes of one path.
    """
    return raw.decode("utf-8", PATH_DECODE)


#: The build file that declares the modules. It is the definition of what the
#: build contains, so it is the definition of what the graph knows.
SETTINGS: pathlib.Path = ROOT / "settings.gradle.kts"


class Module(NamedTuple):
    """One module the build declares.

    A named tuple and not a dataclass: the detekt lanes load this
    file by path WITHOUT registering it in `sys.modules`, and a dataclass
    resolves its own annotations through `sys.modules` — which is not there.
    The graph is loaded that way by the lanes, so the graph has to load that way.
    """

    #: The module's name in the graph: `shared`, `tools:unwritten-properties`.
    #: It is the Gradle path without the leading colon, so a task of the module
    #: is `:name:task` — one spelling for the module and its tasks.
    name: str

    #: The Gradle path: `:shared`, `:tools:unwritten-properties`.
    gradle_path: str

    #: The directory the module owns: `shared`, `tools/unwritten-properties`.
    #: Gradle maps a project path to a directory this way unless the build says
    #: otherwise, and the build does not say otherwise here.
    directory: str

    #: True when the build includes the module only behind a condition.
    conditional: bool

    #: Why this module has no trustworthy project directory, when ownership is
    #: ambiguous or the two sources disagree. A conflicted module owns no path.
    ownership_problem: str | None = None

    #: The include-path directory, kept only to notice a path that MIGHT belong
    #: to a module whose trustworthy directory is missing. It is never used as
    #: ownership and never schedules a check.
    candidate_directory: str = ""


class ModuleGraphError(RuntimeError):
    """The ownership data cannot produce a trustworthy plan."""


class LoadedModuleGraph(NamedTuple):
    """The modules a settings file declares, and ownership-read failures."""

    modules: dict[str, Module]
    errors: tuple[str, ...]


class OwnershipData(NamedTuple):
    """Project directories from the two supported ownership sources."""

    hints: dict[str, str]
    errors: tuple[str, ...]
    ambiguous: frozenset[str]


# ── reading the build file ───────────────────────────────────────────────────

#: An identifier in the settings file. The graph is interested in two of them:
#: `include` and `if`.
_IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


def _read_string(text: str, index: int) -> tuple[str, int]:
    """The string literal at *index*, and the index after it.

    Kotlin strings may not span lines, so an unterminated one ends the scan.
    """
    assert text[index] == '"'
    raw = text.startswith('"""', index)
    end = literal_end(text, index)
    if end is None:
        return "", index
    delimiter = 3 if raw else 1
    start = index + delimiter
    content_end = (
        end - delimiter if text[max(start, end - delimiter) : end] == '"' * delimiter else end
    )
    return text[start:content_end], end


def _skip_space(text: str, index: int) -> int:
    """The first index at or after *index* that is not whitespace."""
    while index < len(text) and text[index].isspace():
        index += 1
    return index


def _skip_parens(text: str, index: int) -> int:
    """The index after the parenthesis group that starts at or after *index*.

    The condition of an `if` may hold anything, including a parenthesis of its
    own, so the group is counted rather than assumed to end at the first `)`.
    """
    index = _skip_space(text, index)
    if index >= len(text) or text[index] != "(":
        return index
    depth = 0
    while index < len(text):
        char = text[index]
        if char == '"':
            _value, index = _read_string(text, index)
            continue
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return index + 1
        index += 1
    return index


def _include_argument(text: str, index: int) -> tuple[str | None, int]:
    """The path an `include` names, and the index after the call.

    The argument is a string literal in every build file that matters. When it
    is something else — a variable, a concatenation — the path is unknown and
    the include is not recorded: a module the graph cannot name is a module it
    cannot judge, and saying so beats guessing.
    """
    index = _skip_space(text, index)
    if index >= len(text) or text[index] != "(":
        return None, index
    index = _skip_space(text, index + 1)
    if index >= len(text) or text[index] != '"':
        end = text.find(")", index)
        return None, len(text) if end < 0 else end + 1
    value, index = _read_string(text, index)
    index = _skip_space(text, index)
    if index < len(text) and text[index] == ")":
        index += 1
    return value, index


def _tokens(text: str) -> Iterator[tuple[str, str]]:
    """The structural tokens of a settings file.

    Three kinds matter to the module graph: an `include("…")` call, a block
    that opens and a block that closes. Everything else — plugins, versions,
    repositories — is the build's business.

    The scan skips comments and string literals, and it has to: the settings
    file holds a Maven URL, and a `//` inside that string is not a comment. A
    scanner that stripped comments naively would cut the line in half, lose
    the closing brace of the block around it, and then read every module after
    that point as being inside an `if`.
    """
    masked = strip_comments(text)
    index = 0
    length = len(masked)
    while index < length:
        char = masked[index]
        if char == '"':
            _value, index = _read_string(masked, index)
            continue
        if char == "{":
            yield ("open", "plain")
            index += 1
            continue
        if char == "}":
            yield ("close", "")
            index += 1
            continue
        match = _IDENTIFIER.match(masked, index)
        if match:
            word = match.group(0)
            index = match.end()
            if word == "include":
                argument, index = _include_argument(masked, index)
                if argument is not None:
                    yield ("include", argument)
                continue
            if word == "if":
                index = _skip_parens(masked, index)
                cursor = _skip_space(masked, index)
                if cursor < length and masked[cursor] == "{":
                    # A block that opens on a condition is a conditional block,
                    # and everything inside it is conditional.
                    yield ("open", "conditional")
                    index = cursor + 1
                continue
            continue
        index += 1


def parse_modules(text: str) -> list[Module]:
    """The modules a settings file declares, in the order it declares them.

    A module is an `include("…")` call. An include inside a conditional block
    is a module the build declares only sometimes, and it is reported as
    such: the graph knows it, and the decision about judging it is taken
    explicitly (see `CONDITIONAL_POLICY`), not by the accident of a lookup
    that happens to miss it.
    """
    blocks: list[bool] = []
    modules: list[Module] = []
    for kind, value in _tokens(text):
        if kind == "open":
            blocks.append(value == "conditional")
        elif kind == "close":
            if blocks:
                blocks.pop()
        else:
            segments = [segment for segment in value.strip(":").split(":") if segment]
            if not segments:
                continue
            name = ":".join(segments)
            modules.append(
                Module(
                    name=name,
                    gradle_path=f":{name}",
                    directory="/".join(segments),
                    conditional=any(blocks),
                )
            )
    return modules


_MODEL_FIELDS = 5
_INVENTORY_FIELDS = 4


def _module_path_problem(module: str, *, allow_root: bool) -> str | None:
    """Why a table field is not a Gradle module path, or None when it is."""
    if module == ":" and allow_root:
        return None
    if not module.startswith(":"):
        return "the module must be a Gradle path like `:shared`"
    if not all(module[1:].split(":")):
        return "the module path has an empty segment"
    if not all(re.fullmatch(r"[A-Za-z_][A-Za-z0-9_-]*", part) for part in module[1:].split(":")):
        return f"{module!r} is not a valid Gradle module path"
    return None


def _declares_or_contains(module: str, declared: set[str]) -> bool:
    """Whether a model module is declared, or is an automatic parent container."""
    name = module.lstrip(":")
    return name in declared or any(candidate.startswith(name + ":") for candidate in declared)


def _project_directory_problem(directory: str, *, module: str) -> str | None:
    """Why a project directory is not a safe normalized checkout-relative path."""
    if directory == ".":
        return (
            None if module == ":" else "only the root Gradle project may use `.` as its directory"
        )
    if not directory:
        return "the project directory is empty"
    if "\\" in directory:
        return "the project directory must use `/`, not `\\`"
    if directory.startswith("/") or re.match(r"^[A-Za-z]:", directory):
        return "the project directory must be relative to the repository root"
    path = pathlib.PurePosixPath(directory)
    if path.is_absolute() or ".." in path.parts:
        return "the project directory must not leave the repository"
    if path.as_posix() != directory:
        return f"the project directory is not normalized; write {path.as_posix()!r}"
    return None


def _record_directory(
    records: dict[str, str],
    conflicted: set[str],
    module: str,
    directory: str,
    errors: list[str],
    source: str,
    line: int,
) -> None:
    """Record one module directory, refusing a conflicting second answer."""
    if module in conflicted:
        return
    previous = records.get(module)
    if previous is not None and previous != directory:
        errors.append(
            f"{source}:{line}: :{module.lstrip(':')} is declared in both "
            f"{previous!r} and {directory!r}; ownership has one answer"
        )
        records.pop(module, None)
        conflicted.add(module)
        return
    records[module] = directory


def _read_generated_ownership(
    path: pathlib.Path,
    declared: set[str],
) -> tuple[dict[str, str], list[str]]:
    """Read and validate the build-generated source-root model."""
    records: dict[str, str] = {}
    conflicted: set[str] = set()
    errors: list[str] = []
    if not path.is_file():
        return records, errors
    seen_source_sets: dict[tuple[str, str], int] = {}
    for number, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        fields = raw.split("\t")
        if len(fields) != _MODEL_FIELDS:
            errors.append(
                f"{path}:{number}: expected {_MODEL_FIELDS} tab-separated fields, got {len(fields)}"
            )
            continue
        module, directory, source_set, production, directories = (f.strip() for f in fields)
        module_problem = _module_path_problem(module, allow_root=True)
        if module_problem:
            errors.append(f"{path}:{number}: {module_problem}, got {module!r}")
            continue
        name = module.lstrip(":")
        if name and not _declares_or_contains(module, declared):
            errors.append(f"{path}:{number}: :{name} is not declared by settings.gradle.kts")
        directory_problem = _project_directory_problem(directory, module=module)
        if directory_problem:
            errors.append(f"{path}:{number}: :{name}: {directory_problem}")
            continue
        if source_set == "-":
            if production != "-" or directories != "-":
                errors.append(
                    f"{path}:{number}: :{name} has no source set, so it has no production flag or directories"
                )
        else:
            if not source_set:
                errors.append(f"{path}:{number}: :{name} names no source set")
                continue
            if production not in ("yes", "no"):
                errors.append(f"{path}:{number}: :{name}/{source_set} production must be yes or no")
            if directories != "-":
                parts = directories.split(",")
                if any(not part for part in parts):
                    errors.append(f"{path}:{number}: :{name}/{source_set} has an empty directory")
                for source_directory in parts:
                    problem = _project_directory_problem(source_directory, module=module)
                    if problem:
                        errors.append(
                            f"{path}:{number}: :{name}/{source_set} directory {source_directory!r}: {problem}"
                        )
                    elif directory != "." and not (
                        source_directory == directory
                        or source_directory.startswith(directory + "/")
                    ):
                        errors.append(
                            f"{path}:{number}: :{name}/{source_set} directory {source_directory!r} "
                            f"is outside the module directory {directory!r}"
                        )
        key = (name, source_set)
        if key in seen_source_sets:
            errors.append(
                f"{path}:{number}: :{name}/{source_set} is declared twice "
                f"(line {seen_source_sets[key]})"
            )
            continue
        seen_source_sets[key] = number
        if name and directory != ".":
            _record_directory(records, conflicted, name, directory, errors, str(path), number)
    return records, errors


def _read_committed_ownership(
    path: pathlib.Path,
    declared: set[str],
) -> tuple[dict[str, str], list[str]]:
    """Read and validate the committed source-root inventory."""
    records: dict[str, str] = {}
    conflicted: set[str] = set()
    errors: list[str] = []
    if not path.is_file():
        return records, errors
    seen_source_sets: dict[tuple[str, str], int] = {}
    for number, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        fields = raw.split("\t")
        if len(fields) != _INVENTORY_FIELDS:
            errors.append(
                f"{path}:{number}: expected {_INVENTORY_FIELDS} tab-separated fields, got {len(fields)}"
            )
            continue
        module, source_set, source_root, trees = (field.strip() for field in fields)
        module_problem = _module_path_problem(module, allow_root=False)
        if module_problem:
            errors.append(f"{path}:{number}: {module_problem}, got {module!r}")
            continue
        name = module.lstrip(":")
        if not _declares_or_contains(module, declared):
            errors.append(f"{path}:{number}: :{name} is not declared by settings.gradle.kts")
        if not source_set:
            errors.append(f"{path}:{number}: :{name} names no source set")
            continue
        if not trees or (trees != "-" and any(not tree.strip() for tree in trees.split(","))):
            errors.append(f"{path}:{number}: :{name}/{source_set} has an invalid trees field")
        root_problem = _project_directory_problem(source_root, module=module)
        if root_problem:
            errors.append(
                f"{path}:{number}: :{name}/{source_set} root {source_root!r}: {root_problem}"
            )
            continue
        key = (name, source_set)
        if key in seen_source_sets:
            errors.append(
                f"{path}:{number}: :{name}/{source_set} is declared twice "
                f"(line {seen_source_sets[key]})"
            )
            continue
        seen_source_sets[key] = number
        marker = "/src/"
        if marker not in source_root:
            errors.append(
                f"{path}:{number}: :{name}/{source_set} root {source_root!r} does not contain {marker!r}"
            )
            continue
        directory = source_root.split(marker, 1)[0]
        problem = _project_directory_problem(directory, module=module)
        if problem:
            errors.append(f"{path}:{number}: :{name}: derived directory {directory!r}: {problem}")
            continue
        _record_directory(records, conflicted, name, directory, errors, str(path), number)
    return records, errors


def _ownership_for(root: pathlib.Path, declared: set[str]) -> OwnershipData:
    """Merge the generated and committed ownership sources without guessing."""
    generated, generated_errors = _read_generated_ownership(
        root / "build" / "source-roots" / "model.tsv", declared
    )
    committed, committed_errors = _read_committed_ownership(
        root / "config" / "source-roots.tsv", declared
    )
    errors = [*generated_errors, *committed_errors]
    hints: dict[str, str] = {}
    ambiguous: set[str] = set()
    for name in sorted(set(generated) | set(committed)):
        generated_directory = generated.get(name)
        committed_directory = committed.get(name)
        if generated_directory and committed_directory:
            if generated_directory != committed_directory:
                errors.append(
                    f":{name} ownership disagrees: generated {generated_directory!r}, "
                    f"committed {committed_directory!r}"
                )
                ambiguous.add(name)
                continue
            hints[name] = generated_directory
        elif generated_directory or committed_directory:
            hints[name] = generated_directory or committed_directory

    by_directory: dict[str, list[str]] = {}
    for name, directory in hints.items():
        by_directory.setdefault(directory, []).append(name)
    for directory, names in by_directory.items():
        if len(names) < 2:
            continue
        errors.append(
            f"{directory!r} is claimed by several modules: "
            f"{', '.join(':' + name for name in sorted(names))}"
        )
        ambiguous.update(names)
    for name in ambiguous:
        hints.pop(name, None)
    return OwnershipData(hints, tuple(errors), frozenset(ambiguous))


@lru_cache(maxsize=8)
def load_module_graph(settings: pathlib.Path | None = None) -> LoadedModuleGraph:
    """The build's modules and every ownership error found while loading them."""
    source = SETTINGS if settings is None else settings
    try:
        text = source.read_text(encoding="utf-8")
    except OSError as exc:
        if settings is None:
            return LoadedModuleGraph(
                {},
                (f"cannot read the build declaration {source}: {exc}",),
            )
        modules = {
            name: Module(
                name=name,
                gradle_path=f":{name}",
                directory="",
                conditional=False,
                candidate_directory=name.replace(":", "/"),
            )
            for name in TASKS.keys()
        }
    else:
        modules = {
            module.name: Module(
                name=module.name,
                gradle_path=module.gradle_path,
                directory="",
                conditional=module.conditional,
                candidate_directory=module.directory,
            )
            for module in parse_modules(text)
        }

    ownership = _ownership_for(source.parent, set(modules))
    errors = list(ownership.errors)
    for name, module in modules.items():
        directory = ownership.hints.get(name, "")
        problem = None
        if name in ownership.ambiguous:
            problem = f":{name} has no trustworthy project directory"
        modules[name] = module._replace(directory=directory, ownership_problem=problem)
    return LoadedModuleGraph(modules, tuple(errors))


def load_modules(settings: pathlib.Path | None = None) -> dict[str, Module]:
    """The modules the build declares, keyed by their name."""
    return load_module_graph(settings).modules


#: The paths that are a production INPUT of a module and live OUTSIDE the
#: directory of that module.
#:
#: `config/app-config/` holds the Pkl modules of the application
#: configuration: the build evaluates them, generates the Kotlin of them, and
#: `commonMain` compiles the result — so the directory is an input of
#: `:shared` and not of the gates, even though it lives under `config/`.
#: Without this mapping a change of the configuration owns NO module: the
#: auto-fix run that follows the owners corrects nothing, and the run reads as
#: a tree nobody touched.
#:
#: The mapping is an EXPLICIT fact about this repository, and it is read by
#: the same mechanism that reads the module directories: one answer to "who
#: owns this path", and not a second one that a lane has to know about.
EXTERNAL_INPUT_AREAS: dict[str, str] = {
    "config/app-config/": "shared",
}


def path_modules(modules: dict[str, Module]) -> dict[str, str]:
    """Which module owns which path prefix, longest prefix first.

    A module with no trustworthy directory owns no path. Duplicate prefixes
    are a graph error; one path must never silently belong to the last module
    a dictionary happened to visit.

    The prefixes of the EXTERNAL INPUTS are added here too: a path that
    lives outside every module directory and is still an input of one is
    owned by that module, and the owner of a path is what the lanes read.
    """
    prefixes: dict[str, str] = {}
    for name, module in modules.items():
        if not module.directory:
            continue
        prefix = f"{module.directory}/"
        previous = prefixes.get(prefix)
        if previous is not None and previous != name:
            raise ModuleGraphError(f"{prefix!r} is owned by both :{previous} and :{name}")
        prefixes[prefix] = name
    for prefix, name in EXTERNAL_INPUT_AREAS.items():
        if name not in modules:
            continue
        previous = prefixes.get(prefix)
        if previous is not None and previous != name:
            raise ModuleGraphError(f"{prefix!r} is owned by both :{previous} and :{name}")
        prefixes[prefix] = name
    return dict(sorted(prefixes.items(), key=lambda item: len(item[0]), reverse=True))


def path_owner(modules: dict[str, Module], path: str) -> str | None:
    """The module whose trustworthy directory contains `path`."""
    return next(
        (module for prefix, module in path_modules(modules).items() if path.startswith(prefix)),
        None,
    )


def ownership_gap_for_path(modules: dict[str, Module], path: str) -> str | None:
    """Why an unowned path cannot be dismissed while ownership is incomplete."""
    if path_owner(modules, path) is not None:
        return None
    possible = sorted(
        name
        for name, module in modules.items()
        if not module.directory
        and module.candidate_directory
        and path.startswith(module.candidate_directory + "/")
    )
    if not possible:
        return None
    names = ", ".join(f":{name}" for name in possible)
    return (
        f"{path!r} may belong to {names}, but no generated or committed "
        f"ownership directory makes that module a trustworthy owner"
    )


# ── what a module owes ───────────────────────────────────────────────────────


class ModuleChecks(dict):
    """The checks every judged module owes, keyed by the module's name.

    Two views, and the difference is deliberate:

    * `keys()` and `items()` see EVERY judged module, including one whose
      verdict is a test suite rather than a detekt run;
    * iteration yields only the modules that HAVE a detekt verdict, because
      that is the list the detekt lane turns into detekt tasks
      (`f":{module}:detekt"`). A module without a detekt task in its build
      script would make that synthesis name a task the build does not have,
      and the lane would fail on every wide change.

    The distinction is the reason the graph reads the build: `:tools:unwritten-properties`
    applies the plain `kotlin("jvm")` plugin, so it has no detekt task, and a
    graph that invented one would be wrong in a way that only shows up as a
    failed build.
    """

    def __iter__(self) -> Iterator[str]:
        return iter(self.detekt_modules())

    def detekt_modules(self) -> list[str]:
        """The modules that have a detekt verdict, in name order."""
        return sorted(
            name
            for name, checks in dict.items(self)
            if any(check.endswith(":detekt") for check in checks)
        )

    def all_modules(self) -> list[str]:
        """Every judged module, in name order."""
        return sorted(dict.keys(self))


#: What has to run for a module that changed.
#:
#: The tests, because the module's own behaviour may have changed; the detekt
#: run, because the rules are the same rules everywhere.
#:
#: `:tools:unwritten-properties` has a test task and NO detekt task: its build
#: script applies the plain `kotlin("jvm")` plugin, and a detekt rule run is
#: not something the build can do for it. Its checks are its tests.
TASKS: ModuleChecks = ModuleChecks(
    {
        "shared": [":shared:jvmTest", ":shared:testAndroidHostTest", ":shared:detekt"],
        "core-domain": [":core-domain:jvmTest", ":core-domain:detekt"],
        "core-database": [":core-database:detekt"],
        "desktopApp": [":desktopApp:test", ":desktopApp:detekt"],
        "androidApp": [":androidApp:assembleDebug", ":androidApp:detekt"],
        "mcp-server": [":mcp-server:test", ":mcp-server:detekt"],
        "adr-core": [":adr-core:jvmTest", ":adr-core:detekt"],
        "adr-cli": [":adr-cli:test", ":adr-cli:detekt"],
        "core-base": [":core-base:detekt"],
        "mvi": [
            ":mvi:jvmTest",
            ":mvi:detekt",
            ":mvi:checkKotlinAbi",
            ":mvi:verifyDependencyBoundary",
        ],
        "mvi-consumer": [
            ":mvi-consumer:jvmTest",
            ":mvi-consumer:detekt",
            ":mvi-consumer:verifyConsumerBoundary",
        ],
        "detekt-rules": [
            ":detekt-rules:test",
            ":detekt-rules:koverVerify",
            ":detekt-rules:detekt",
        ],
        "tools:unwritten-properties": [":tools:unwritten-properties:test"],
        "import-cli": [":import-cli:test", ":import-cli:detekt"],
        # The migration suite: it applies the repository's own migrations to a
        # real PostgreSQL. Its test task is NOT here — it is the MERGE lane's
        # verdict, and it runs on the pull request that merges `dev` into `main`
        # and nowhere else
        # (ADR
        # docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md). The
        # affected lane is the everyday lane, and a lane that carries the suite
        # pays for it — Docker, a 2.9 GB image, five containers — on every pull
        # request that touches the suite. The detekt run is the same rules every
        # other module gets, and it is cheap.
        "integration-tests": [":integration-tests:detekt"],
        # The Protobuf toolchain spike (#3753). A leaf module: nothing compiles
        # against it, so its own tests and its detekt run are the whole verdict.
        # The Android host test is there because the spike's claim is that the
        # generated code compiles AND behaves the same on Android — a JVM-only
        # suite would not demonstrate the second half.
        "spike:protobuf": [
            ":spike:protobuf:jvmTest",
            ":spike:protobuf:testAndroidHostTest",
            ":spike:protobuf:detekt",
        ],
        # The fixtures have no suite of their own: the modules that use them run the
        # tests. The detekt run is there because the module holds Kotlin, and a module
        # whose findings nobody reads is a module whose defects accumulate in silence.
        "shared-test-fixtures": [":shared-test-fixtures:detekt"],
        # The Protobuf contract of the sync protocol (#3755). A leaf of the build
        # graph, so its own tests and its detekt run are the whole verdict. The
        # Android host test is there because the contract's claim is that the
        # generated code compiles AND behaves the same on Android.
        "sync-proto": [
            ":sync-proto:jvmTest",
            ":sync-proto:testAndroidHostTest",
            ":sync-proto:detekt",
        ],
        # The binary sync ingress (#3756): a service, and its suite is the contract
        # test that proves the two transports ask the database the same question.
        "sync-ingress": [":sync-ingress:test", ":sync-ingress:detekt"],
        # The PostgreSQL proof for the Protobuf transport (#3757). Its suite is NOT
        # here on purpose: it needs a database, and a task that needs a database the
        # local loop does not have would fail in every run that touched this module.
        # The detekt run is what the local loop judges.
        "sync-integration": [":sync-integration:detekt"],
    }
)

#: What a change in a module can break.
#:
#: The edges are the ones the build files declare: `:core-base` is consumed by
#: `:adr-core`, `:adr-core` by `:shared`, and `:shared` by the four modules that
#: compile against it. `:adr-cli` depends on `:adr-core` and on nothing else —
#: it was deliberately cut off from `:shared`, so a change in `:shared` does not
#: reach it.
#:
#: `:mvi-consumer` depends on `:mvi` and on nothing else, so a change in the
#: library reaches the consumer and nothing else reaches the consumer. The
#: consumer's API scan reads the library's sources — in every production source
#: set, `commonMain` and the platform roots alike — so a change in any of them
#: has to re-run it.
#:
#: A module that is not named here reaches nothing but itself, and that is the
#: natural reading for a leaf: `:tools:unwritten-properties` is a KSP processor
#: that no module compiles against, so a change in it breaks it and nothing
#: else. The nested path makes no difference to that rule — what a change
#: reaches is a fact about the dependency edges, not about how deep the module
#: sits in the directory tree.
DOWNSTREAM: dict[str, list[str]] = {
    "core-base": [
        "core-base",
        "adr-core",
        "adr-cli",
        "shared",
        "androidApp",
        "desktopApp",
        "mcp-server",
    ],
    "adr-core": ["adr-core", "adr-cli", "shared", "androidApp", "desktopApp", "mcp-server"],
    "core-domain": [
        "core-domain",
        "core-database",
        "shared",
        "androidApp",
        "desktopApp",
        "mcp-server",
    ],
    "core-database": ["core-database", "shared", "androidApp", "desktopApp", "mcp-server"],
    "mvi": ["mvi", "mvi-consumer", "shared", "androidApp", "desktopApp", "mcp-server"],
    "mvi-consumer": ["mvi-consumer"],
    "shared": [
        "shared",
        "shared-test-fixtures",
        "androidApp",
        "desktopApp",
        "mcp-server",
        "import-cli",
        "sync-ingress",
        "sync-integration",
    ],
    # The fixtures are doubles of the application's own types, so a change in the
    # application can break them - and a change in them breaks the tests of the two
    # modules that use them.
    "shared-test-fixtures": ["shared-test-fixtures", "shared", "desktopApp"],
    "desktopApp": ["desktopApp"],
    "androidApp": ["androidApp"],
    "mcp-server": ["mcp-server"],
    "adr-cli": ["adr-cli"],
    "import-cli": ["import-cli"],
    "core-base-only": ["core-base"],
    "detekt-rules": ["detekt-rules"],
    # The spike is a leaf: nothing in the product compiles against it, so a
    # change in it breaks it and nothing else.
    "spike:protobuf": ["spike:protobuf"],
    # The contract is a leaf of its own, but `:shared` compiles against it, and
    # the ingress and the proof compile against `:shared`.
    "sync-proto": ["sync-proto", "shared", "sync-ingress", "sync-integration"],
    "sync-ingress": ["sync-ingress", "sync-integration"],
    "sync-integration": ["sync-integration"],
}

#: The detekt runs of the modules that use the custom rules. A change in the
#: rules changes what those modules report, so their detekt runs are what has to
#: be repeated — not their tests, which do not read the rules.
DETEKT_CONSUMERS: list[str] = [
    ":shared:detekt",
    ":core-domain:detekt",
    ":core-database:detekt",
    ":desktopApp:detekt",
    ":androidApp:detekt",
    ":core-base:detekt",
    ":mvi:detekt",
    ":mvi-consumer:detekt",
    ":adr-core:detekt",
    ":adr-cli:detekt",
    ":shared-test-fixtures:detekt",
    ":spike:protobuf:detekt",
    ":sync-proto:detekt",
    ":sync-ingress:detekt",
    ":sync-integration:detekt",
]

#: What the plan does with a module the build includes CONDITIONALLY.
#:
#: `'exclude'` — the plan does not schedule the module's checks, because they
#: do not exist in the configuration the plan runs in: `:pro` only exists in
#: the `-PwithPro` build, and a plan that named `:pro:detekt` in the free
#: build would hand the developer a task that cannot resolve. The module is
#: still KNOWN — a change under `pro/` is recognized as a change in a module
#: and says so — and the CI judges that module in the configuration that has
#: it (see the `pro` matrix leg in `.github/workflows/ci.yml`).
#:
#: `'include'` — the plan schedules the module's checks and the run needs the
#: configuration that has them.
CONDITIONAL_POLICY = "exclude"

#: Paths that change the build itself. Everything downstream of them is affected.
BUILD_AREAS = (
    "gradle/",
    "build-logic/",
    "gradlew",
    "gradlew.bat",
    "gradle.properties",
    "build.gradle.kts",
    "settings.gradle.kts",
)

#: What has to COMPILE for a module that changed.
#:
#: The tasks above answer "what has to run to know the change is good" — the
#: tests and the detekt run. These answer a different question: "what has to
#: compile for the commit to be a commit that compiles". A commit gate wants
#: the second, and it wants it for the module the change TOUCHES — not for the
#: modules that compile against it: the reach of a change is judged by CI,
#: which is the compiler's verdict.
#: The pre-push verdict that used to read the reach is gone (#3643).
#:
#: Every module in `PATH_MODULES` has an entry here, and every entry names
#: either the tasks that compile it or nothing at all — an empty list means
#: "this module is not compiled locally", and the reason is in
#: `NOT_COMPILED_LOCALLY`. A module with NO entry is a graph that has fallen
#: behind the build, and the commit gate says so instead of compiling nothing
#: and calling it a pass.
#:
#: Only the JVM targets are here. The Android target of `:shared` is compiled
#: by `:androidApp`, and `:androidApp` itself needs the Android SDK — the
#: Android toolchain is CI's, and the local loop says so rather than
#: pretending it checked. The caller holds that policy.
COMPILE_TASKS: dict[str, list[str]] = {
    "shared": [":shared:compileKotlinJvm", ":shared:compileTestKotlinJvm"],
    "core-domain": [":core-domain:compileKotlinJvm", ":core-domain:compileTestKotlinJvm"],
    "core-database": [":core-database:compileKotlinJvm"],
    "core-base": [":core-base:compileKotlinJvm", ":core-base:compileTestKotlinJvm"],
    "mvi": [":mvi:compileKotlinJvm", ":mvi:compileTestKotlinJvm"],
    "mvi-consumer": [":mvi-consumer:compileKotlinJvm", ":mvi-consumer:compileTestKotlinJvm"],
    "adr-core": [":adr-core:compileKotlinJvm", ":adr-core:compileTestKotlinJvm"],
    "adr-cli": [":adr-cli:compileKotlin", ":adr-cli:compileTestKotlin"],
    "detekt-rules": [":detekt-rules:compileKotlin", ":detekt-rules:compileTestKotlin"],
    "desktopApp": [":desktopApp:compileKotlin", ":desktopApp:compileTestKotlin"],
    "mcp-server": [":mcp-server:compileKotlin", ":mcp-server:compileTestKotlin"],
    "androidApp": [":androidApp:compileDebugKotlin"],
    "tools:unwritten-properties": [
        ":tools:unwritten-properties:compileKotlin",
        ":tools:unwritten-properties:compileTestKotlin",
    ],
    "import-cli": [":import-cli:compileKotlin", ":import-cli:compileTestKotlin"],
    "integration-tests": [":integration-tests:compileTestKotlin"],
    "shared-test-fixtures": [":shared-test-fixtures:compileKotlin"],
    "spike:protobuf": [":spike:protobuf:compileKotlinJvm", ":spike:protobuf:compileTestKotlinJvm"],
    "sync-proto": [":sync-proto:compileKotlinJvm", ":sync-proto:compileTestKotlinJvm"],
    "sync-ingress": [":sync-ingress:compileKotlin", ":sync-ingress:compileTestKotlin"],
    "sync-integration": [":sync-integration:compileTestKotlin"],
    "pro": [],
    # The fixtures of the source roots collector are in the build only behind
    # -PsourceRootsFixtures=true, so the tasks above do not exist in the free
    # build the local loop runs.
    "scripts:source-roots-fixtures:android": [],
    "scripts:source-roots-fixtures:kmp": [],
    "scripts:source-roots-fixtures:jvm": [],
    "scripts:source-roots-fixtures:orphan": [],
    "scripts:source-roots-fixtures:ambiguous": [],
    "scripts:source-roots-fixtures:javasonly": [],
    # The fixtures of the typed detekt wiring are in the build only behind
    # -PdetektTypedFixtures=true, so the tasks above do not exist in the free
    # build the local loop runs.
    "scripts:detekt-typed-fixtures:android": [],
    "scripts:detekt-typed-fixtures:kmp": [],
    "scripts:detekt-typed-fixtures:jvm": [],
    "scripts:detekt-typed-fixtures:native": [],
}

#: The modules the local loop does not compile, and why.
#:
#: An empty list in `COMPILE_TASKS` means "not compiled here", and this is
#: where the reason lives. A change in such a module is not a silent skip: the
#: commit gate prints the reason.
NOT_COMPILED_LOCALLY: dict[str, str] = {
    "pro": (
        "the pro catalogue exists only in the -PwithPro build — CI compiles it, "
        "and a free clone has no pro sources to compile"
    ),
    "scripts:source-roots-fixtures:android": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:source-roots-fixtures:kmp": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:source-roots-fixtures:jvm": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:source-roots-fixtures:orphan": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:source-roots-fixtures:ambiguous": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:source-roots-fixtures:javasonly": (
        "the fixtures of the source roots collector exist only in the "
        "-PsourceRootsFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:detekt-typed-fixtures:android": (
        "the fixtures of the typed detekt wiring exist only in the "
        "-PdetektTypedFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:detekt-typed-fixtures:kmp": (
        "the fixtures of the typed detekt wiring exist only in the "
        "-PdetektTypedFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:detekt-typed-fixtures:jvm": (
        "the fixtures of the typed detekt wiring exist only in the "
        "-PdetektTypedFixtures build — the gate that uses them runs them itself"
    ),
    "scripts:detekt-typed-fixtures:native": (
        "the fixtures of the typed detekt wiring exist only in the "
        "-PdetektTypedFixtures build — the gate that uses them runs them itself"
    ),
}

#: The local lane that runs the tree checks when a change is a change to the
#: gates. The checks themselves are declared in `hk.pkl`; this is the command
#: that runs them, and the fast profile is the one that runs the checks a
#: change can break and nothing else.
GATE_LANE = "hk check --all --profile fast"

#: The areas where a change is a change to the *gates* rather than to the app.
GATE_AREAS = (
    "scripts/",
    ".github/",
    "docs/",
    "config/",
    ".specify/",
    "openspec/",
)

#: The configuration directories that are production INPUTS of a module.
#:
#: `config/app-config/` holds the Pkl modules of the application
#: configuration: the build evaluates them, generates the Kotlin of them, and
#: `commonMain` compiles the result. A change there is a change to the
#: application, and a plan that treats it as a change to the gates alone
#: would select no consumer check at all — the change would look harmless and
#: the compile that would have said otherwise never ran.
#:
#: The rule is NARROW on purpose: the other files under `config/` are the
#: tools' own configuration, and they keep the gate-only routing they have.
#:
#: The areas are the EXTERNAL INPUTS of [EXTERNAL_INPUT_AREAS]: one fact, read
#: in two places — the routing of the plan and the ownership of a path — and
#: not two facts that can drift apart.
PRODUCTION_CONFIG_AREAS = tuple(EXTERNAL_INPUT_AREAS)

#: The paths that change the Pkl codegen plugin (#3798).
#:
#: The plugin is an INCLUDED build, and a change in it changes the build of
#: every module that applies it. The plugin's own tests are the guarantee that
#: it still does what it says — and a plugin that is applied but never tested
#: is a plugin that breaks the build of everybody who applies it.
PLUGIN_AREAS = (
    "build-logic/",
    "settings.gradle.kts",
)

#: The task that runs the tests of the Pkl codegen plugin.
#:
#: The plugin's test task is `:test` of the INCLUDED build, and a task of an
#: included build is not addressable as `:pkl:test` from this one. The root
#: build holds a bridge task — `:pklPluginTest` — and the bridge is the one
#: name the plan, the CI and the developer use.
PLUGIN_TASKS = (":pklPluginTest",)

#: The tasks that produce the application configuration.
#:
#: They are named in the plan when the configuration changes, because the plan
#: is what the developer reads: a Pkl edit that generates different Kotlin has
#: to say that the generation is part of the answer, and not only the tests
#: that happen to compile the result.
APP_CONFIG_TASKS = (
    ":shared:generateAppConfig",
    ":shared:evaluateAppConfig",
    ":shared:generateAppConfigValues",
)

#: The modules the build declares, and the paths they own.
#:
#: Read once, at import, so that a reader of this file sees the module list
#: the plan works with — and so that the consistency check below has something
#: to compare the build against.
MODULE_GRAPH: LoadedModuleGraph = load_module_graph()
MODULES: dict[str, Module] = MODULE_GRAPH.modules
MODULE_GRAPH_ERRORS: tuple[str, ...] = MODULE_GRAPH.errors
PATH_MODULES: dict[str, str] = path_modules(MODULES)


def consistency_errors(
    modules: dict[str, Module] | None = None,
    checks: ModuleChecks | None = None,
    ownership_errors: tuple[str, ...] | None = None,
) -> list[str]:
    """Where the graph and the build disagree.

    A module the build declares and the graph does not judge is a module
    nobody runs — the defect this graph was rebuilt to end, and the one that
    left `:tools:unwritten-properties` without a verdict. A module the graph
    judges and the build does not declare is a module that cannot be built at
    all. Both are stated rather than absorbed: a graph that quietly forgets a
    module is a graph that quietly judges nothing.
    """
    declared = MODULES if modules is None else modules
    owed = TASKS if checks is None else checks
    errors: list[str] = list(
        MODULE_GRAPH_ERRORS
        if ownership_errors is None and modules is None
        else ownership_errors or ()
    )
    for name, module in sorted(declared.items()):
        if module.ownership_problem:
            errors.append(
                f"the ownership sources disagree for :{name} — {module.ownership_problem}"
            )
        if module.conditional:
            # A conditional module is judged by the configuration that has it;
            # `CONDITIONAL_POLICY` says which plan that is.
            continue
        if name not in owed:
            errors.append(
                f"the build declares :{name}, and the graph judges no checks for it — "
                f"a module nobody runs",
            )
    for name in owed.all_modules():
        if name not in declared:
            errors.append(
                f"the graph judges :{name}, and the build does not declare it — "
                f"a module that cannot be built",
            )
    return errors


def base_usable(base: str) -> bool:
    """Whether the change can be measured against the base at all.

    Two ways it cannot: the ref does not resolve, or it resolves and has no
    merge base with `HEAD` — the histories are unrelated. Both are silent
    losses: the three-dot diff fails, the committed part of the change is not
    counted, and the plan looks like a plan for the whole change while
    covering only the working tree.

    A base that cannot be measured against is a failure, not an empty plan.
    """
    resolved = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", f"{base}^{{commit}}"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if resolved.returncode != 0:
        return False
    merge_base = subprocess.run(
        ["git", "merge-base", base, "HEAD"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    return merge_base.returncode == 0


def porcelain_paths(output: str) -> list[str]:
    """The paths of a `git status --porcelain -z` output.

    The `-z` format is the one that does not quote. Git quotes a path that
    holds a space, a quote or a backslash — always, whatever `quotePath` says
    — and a quoted path starts with a quote character, so no module claims it
    and the change is silently unowned. With `-z` the paths are written as they
    are and the records are separated by NUL.

    A rename is two records: the new path, and the original path right after
    it. Both are changes — the module that gained the file and the module that
    lost it.
    """
    records = [record for record in output.split("\0") if record]
    paths: list[str] = []
    index = 0
    while index < len(records):
        record = records[index]
        index += 1
        if len(record) < 4:
            continue
        code, path = record[:2], record[3:]
        if "R" in code or "C" in code:
            # The original path of the move is the next record.
            if index < len(records):
                paths.append(records[index])
                index += 1
        if path:
            paths.append(path)
    return paths


def changed_paths(base: str) -> list[str]:
    """The paths this change touches: committed and uncommitted alike.

    A change that is not committed yet is still a change, and a lane that only
    looked at the commits would run nothing for the work in front of the
    developer.

    Three things about the paths are not obvious and all of them cost a missed
    module:

    * **A rename names two paths.** A file that moved out of a module is a
      change of that module: the module lost a file, and it may no longer
      compile. So the old path counts as well as the new one, and the diff is
      asked for renames as renames turned off (`--no-renames`), which makes git
      report a move as what it is to the module graph — a deletion in one
      place and an addition in another.
    * **Git quotes a path it considers unusual.** A path with a space, a quote
      or a backslash is written in quotes, and the quoted path starts with a
      quote character — so no module claims it, and the change is silently
      unowned. A path with a non-ASCII character is quoted too, unless it is
      asked not to (`core.quotePath=false`). The status and the diff are read
      in the `-z` format, where nothing is quoted at all.
    * **An untracked directory is one path.** Git collapses a directory that is
      untracked as a whole into the directory name, so a new file inside it
      never appears by name. The status is asked for the untracked files one by
      one (`--untracked-files=all`), so each file is a path of its own.
    """
    paths: list[str] = []
    committed = subprocess.run(
        [
            "git",
            "-c",
            "core.quotePath=false",
            "diff",
            "--name-only",
            "-z",
            "--no-renames",
            f"{base}...HEAD",
        ],
        cwd=ROOT,
        capture_output=True,
        check=False,
    )
    if committed.returncode == 0:
        paths.extend(decode_path(part) for part in committed.stdout.split(b"\0") if part)
    working = subprocess.run(
        [
            "git",
            "-c",
            "core.quotePath=false",
            "status",
            "--porcelain",
            "-z",
            "--untracked-files=all",
        ],
        cwd=ROOT,
        capture_output=True,
        check=False,
    )
    if working.returncode == 0:
        paths.extend(porcelain_paths(working.stdout.decode("utf-8", PATH_DECODE)))
    seen: set[str] = set()
    ordered: list[str] = []
    for path in paths:
        if path not in seen:
            seen.add(path)
            ordered.append(path)
    return ordered


def plan(paths: list[str]) -> tuple[list[str], list[str]]:
    """The tasks to run, and the reasons for them."""
    errors = consistency_errors()
    if errors:
        raise ModuleGraphError("; ".join(errors))
    tasks: list[str] = []
    reasons: list[str] = []
    modules: set[str] = set()
    gates = False
    everything = False
    script_tests = False

    # Use the graph loaded once for this module. Re-loading here would make the
    # consistency check and the ownership lookup answer about different graphs
    # whenever a caller supplies or stages an explicit graph.
    known = MODULES

    for path in paths:
        if path.startswith(PLUGIN_AREAS):
            for task in PLUGIN_TASKS:
                if task not in tasks:
                    tasks.append(task)
            reasons.append(f"{path} — the Pkl codegen plugin changed")
        if path.startswith(("proto/backup/", "proto/sync/")):
            owner = "shared" if path.startswith("proto/backup/") else "sync-proto"
            modules.add(owner)
            gates = True
            reasons.append(f"{path} — Protobuf input of :{owner}")
            continue
        if path.startswith(BUILD_AREAS):
            everything = True
            reasons.append(f"{path} — the build itself changed")
            continue
        if path.startswith(PRODUCTION_CONFIG_AREAS):
            # The application configuration is a production input of `:shared`,
            # and the tree checks still run for it: the configuration lives
            # under `config/`, and a change under `config/` is a change to the
            # gates as well.
            modules.add("shared")
            gates = True
            for task in APP_CONFIG_TASKS:
                if task not in tasks:
                    tasks.append(task)
            reasons.append(
                f"{path} — the application configuration is a production input of :shared",
            )
            continue
        if path.startswith(GATE_AREAS):
            gates = True
            reasons.append(f"{path} — the gates changed")
            if path.startswith("scripts/tests/"):
                # The gate scripts' own tests: a change under scripts/tests is a
                # change to the checks that check the checks.
                script_tests = True
            continue
        owner = path_owner(known, path)
        if owner is None:
            gap = ownership_gap_for_path(known, path)
            if gap is not None:
                raise ModuleGraphError(gap)
            reasons.append(f"{path} — no module owns it")
            continue
        if known[owner].conditional:
            # The decision is written down, not implied by a lookup that
            # happens to miss the module.
            if CONDITIONAL_POLICY == "include":
                modules.add(owner)
                reasons.append(
                    f"{path} — {owner} changed, and it is included only in the "
                    f"conditional build; its checks need that configuration",
                )
            else:
                reasons.append(
                    f"{path} — {owner} changed, and it is included only in the "
                    f"conditional build; its checks are not part of this plan",
                )
            continue
        modules.add(owner)
        reasons.append(f"{path} — {owner} changed")

    if everything:
        for module in TASKS.all_modules():
            tasks.extend(TASKS[module])
        reasons.append("the build changed, so every module is checked")
        gates = True
    else:
        affected: set[str] = set()
        for module in modules:
            affected.update(DOWNSTREAM.get(module, [module]))
        for module in sorted(affected):
            tasks.extend(TASKS.get(module, []))
        if "detekt-rules" in modules:
            # The rules changed: what the other modules *report* changes, so their
            # detekt runs are repeated. Their tests do not read the rules.
            for task in DETEKT_CONSUMERS:
                if task not in tasks:
                    tasks.append(task)
            reasons.append("detekt-rules changed — the detekt runs of its consumers repeated")

    if gates:
        tasks.append(GATE_LANE)
    if script_tests:
        tasks.append("scripts/tests")

    ordered: list[str] = []
    for task in tasks:
        if task not in ordered:
            ordered.append(task)
    return ordered, reasons


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument(
        "--base", default="origin/main", help="What the change is measured against."
    )
    parser.add_argument(
        "--explain", action="store_true", help="Print why each task is in the plan."
    )
    parser.add_argument(
        "--detekt-tasks",
        action="store_true",
        help=(
            "Print the detekt tasks of every module the build declares, "
            "one per line, and nothing else. This is the list CI judges "
            "and the list the local verdict judges: it is read from the "
            "build, so it cannot be a list somebody wrote out by hand."
        ),
    )
    parser.add_argument(
        "--compile-tasks",
        action="store_true",
        help=(
            "Print the compile tasks of every module the build declares, "
            "one per line, and nothing else. This is the list the CI lane "
            "that judges a version bump compiles: it is read from the "
            "module graph, so a module that joins the build is compiled "
            "without anybody writing its task down."
        ),
    )
    args = parser.parse_args(argv)

    errors = consistency_errors()
    if errors:
        for error in errors:
            print(f"error: {error}", file=sys.stderr)
        print(
            "the module graph and the build disagree — no plan can be trusted",
            file=sys.stderr,
        )
        return 2

    if args.detekt_tasks:
        # The list of modules with a detekt verdict, and nothing else on stdout:
        # the caller puts it into a Gradle invocation, and a message mixed into
        # that list would be a task the build does not have. It is asked for
        # before the base is checked: the list is a property of the build, not
        # of a diff, and a CI runner with no usable base still has modules.
        for module in TASKS.detekt_modules():
            print(f":{module}:detekt")
        return 0

    if args.compile_tasks:
        # The compile tasks of EVERY module the build declares, and nothing
        # else on stdout: the caller puts them into a Gradle invocation, and a
        # message mixed into that list would be a task the build does not
        # have. It is asked for before the base is checked: the list is a
        # property of the build, not of a diff.
        #
        # A module with an empty entry is a module this build does not
        # compile (`:pro` is behind a flag), and it contributes no task.
        for module in sorted(COMPILE_TASKS):
            for task in COMPILE_TASKS[module]:
                print(task)
        return 0

    if not base_usable(args.base):
        print(
            f"changed-modules: the base {args.base!r} cannot be measured against — it "
            f"does not resolve, or it has no merge base with HEAD. The committed part "
            f"of the change would not be counted.",
            file=sys.stderr,
        )
        return 2

    paths = changed_paths(args.base)
    tasks, reasons = plan(paths)

    if args.explain:
        for reason in reasons:
            print(f"  {reason}", file=sys.stderr)
        print("", file=sys.stderr)

    if not tasks:
        print("nothing to run: no module in this change owns a check.", file=sys.stderr)
        return 0

    for task in tasks:
        print(task)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
