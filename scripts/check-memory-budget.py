#!/usr/bin/env python3
"""Check the recorded daemon heap, module budget keys and Kover floor bindings.

Gradle's verifyTestMemoryBudget verifies the effective heap and fork ceiling
of the live Test tasks. The daemon heap is configured before project evaluation
and is checked here against config/docs/gradle-memory-budget.properties.
"""

from __future__ import annotations

import json
import pathlib
import re
import sys

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import (  # noqa: PLC0415 — scripts are not a package
    CLEAN,
    CONFIG_ERROR,
    INTERNAL_ERROR,
    VALIDATION_FAILURE,
    run,
)
from sgate.gatekit.gradle import modules

ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The one file the budget is recorded in.
RECORD = "config/docs/gradle-memory-budget.properties"

#: The record's key for the heap a test task runs with when a module names no
#: budget of its own.
DEFAULT_KEY = "test.heap.default"

#: The record's key for the heap of the Gradle daemon.
DAEMON_KEY = "gradle.daemon.heap"

#: The prefix of the record's per-module key.
MODULE_KEY_PREFIX = "test.heap.module."

#: The Gradle properties file the daemon heap is declared in.
GRADLE_PROPERTIES = "gradle.properties"

#: The build script of the root project — the one place no Kover reads.
ROOT_BUILD_SCRIPT = "build.gradle.kts"

#: The settings script — the one place the aggregation plugin reads.
SETTINGS_SCRIPT = "settings.gradle.kts"

#: `org.gradle.jvmargs=-Xmx6144M …` — the daemon's heap.
_JVM_ARGS = re.compile(r"^org\.gradle\.jvmargs\s*=\s*(.*)$", re.MULTILINE)

#: `-Xmx6144M` inside the daemon's arguments.
_XMX = re.compile(r"-Xmx(\S+)")

#: `kover { … }` — the block a Kover extension is configured in.
_KOVER_BLOCK = re.compile(r"\bkover\s*\{")

#: `verify { … }` — the block a coverage rule is declared in.
_VERIFY = re.compile(r"\bverify\s*\{")

#: `rule("app instruction coverage") { … }` — the rule's name.
_RULE = re.compile(r'\brule\(\s*"(?P<name>[^"]+)"\s*\)')

#: `minValue.set(NAME)` / `minValue = NAME` — the floor a rule binds.
_MIN_VALUE_NAME = re.compile(
    r"minValue\s*(?:\.\s*set\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)"
    r"|=\s*([A-Za-z_][A-Za-z0-9_]*))"
)

#: `val NAME = …` — a declaration at the top level of a Kotlin script.
_VAL_DECLARATION = re.compile(
    r"^val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=]*)?=\s*(.*)$", re.MULTILINE
)


def _strip_comments(text: str) -> str:
    """The text with its comments blanked out.

    A comment character becomes a space, so every offset and every line number
    in the result is the one it has in the file — a finding can name the line
    it was found on. A string literal is left alone: a URL in a build script
    contains `//`, and reading that as a comment would eat the rest of the
    line, closing braces included.
    """
    out: list[str] = []
    index = 0
    length = len(text)
    in_string = False
    while index < length:
        char = text[index]
        if in_string:
            out.append(char)
            if char == "\\" and index + 1 < length:
                out.append(text[index + 1])
                index += 2
                continue
            if char == '"':
                in_string = False
            index += 1
            continue
        if char == '"':
            in_string = True
            out.append(char)
            index += 1
            continue
        if text.startswith("//", index):
            end = text.find("\n", index)
            end = length if end < 0 else end
            out.append(" " * (end - index))
            index = end
            continue
        if text.startswith("/*", index):
            end = text.find("*/", index + 2)
            end = length if end < 0 else end + 2
            out.append("".join("\n" if c == "\n" else " " for c in text[index:end]))
            index = end
            continue
        out.append(char)
        index += 1
    return "".join(out)


def _properties(text: str) -> dict[str, tuple[str, int]]:
    """The properties of a `.properties` file, with the line each came from.

    A `#` starts a comment anywhere on the line — the same rule
    `java.util.Properties` applies, and the same rule the build reads the file
    with, so the gate and the build see one file.
    """
    found: dict[str, tuple[str, int]] = {}
    for number, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        marker = line.find("#")
        if marker >= 0:
            line = line[:marker]
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        found[key.strip()] = (value.strip(), number)
    return found


def _module_key(project: str) -> str:
    """The record's key for a project path: `:tools:a` → `test.heap.module.tools.a`."""
    return MODULE_KEY_PREFIX + project.lstrip(":").replace(":", ".")


def _modules(tree: pathlib.Path) -> list[tuple[str, pathlib.Path]]:
    """The project declarations, including optional modules such as Pro."""
    return [(f":{name}", tree.joinpath(*name.split(":"), ROOT_BUILD_SCRIPT)) for name in modules(tree)]


def _budget_findings(
    tree: pathlib.Path, record: dict[str, tuple[str, int]]
) -> list[str]:
    """Compare the recorded daemon heap with gradle.properties."""
    findings: list[str] = []
    daemon = record.get(DAEMON_KEY)

    # ── The daemon's heap ────────────────────────────────────────────────────
    properties_path = tree / GRADLE_PROPERTIES
    if not properties_path.is_file():
        findings.append(
            f"{GRADLE_PROPERTIES}:1: the Gradle properties file is missing, so the daemon's "
            f"heap cannot be checked against the recorded one ({DAEMON_KEY}="
            f"{daemon[0] if daemon else 'unknown'})."
        )
    else:
        text = properties_path.read_text(encoding="utf-8")
        match = _JVM_ARGS.search(text)
        if match is None:
            findings.append(
                f"{GRADLE_PROPERTIES}:1: no `org.gradle.jvmargs` is declared, so the Gradle "
                f"daemon runs with Gradle's own default heap instead of the recorded "
                f"{daemon[0] if daemon else 'one'}."
            )
        elif daemon is not None:
            line = text.count("\n", 0, match.start()) + 1
            xmx = _XMX.search(match.group(1))
            if xmx is None:
                findings.append(
                    f"{GRADLE_PROPERTIES}:{line}: `org.gradle.jvmargs` declares no `-Xmx`, so "
                    f"the daemon runs with Gradle's own default heap instead of the recorded "
                    f"{daemon[0]}."
                )
            elif xmx.group(1) != daemon[0]:
                findings.append(
                    f"{GRADLE_PROPERTIES}:{line}: the Gradle daemon's heap is {xmx.group(1)}, "
                    f"and the record declares {daemon[0]} "
                    f"({RECORD}, {DAEMON_KEY}, measured {record.get('measuredAt', ('an unrecorded date', 1))[0]}). "
                    f"One of the two is wrong, and the build does not say which: the daemon's "
                    f"heap is what the whole worktree's ceiling is made of."
                )

    return findings


def _blocks(text: str, opener: re.Pattern[str]) -> list[tuple[str, int, int]]:
    """The body of every block *opener* opens, with its offsets.

    Brace matching, so the body of a `verify { … }` inside a `kover { … }` is
    the block's own body and not the rest of the file. The offsets are the
    body's own — the one after the opener's brace — so that a line number can
    be computed against the text the block came from.
    """
    bodies: list[tuple[str, int, int]] = []
    for match in opener.finditer(text):
        depth = 0
        index = match.end() - 1
        while index < len(text):
            char = text[index]
            if char == "{":
                depth += 1
            elif char == "}":
                depth -= 1
                if depth == 0:
                    bodies.append((text[match.end():index], match.end(), index))
                    break
            index += 1
    return bodies


def _verify_rules(text: str) -> dict[str, tuple[str, int]]:
    """The Kover verify rules of a script: the rule's name → (body, line).

    Only the rules inside a `kover { … verify { … } }` block count: a `rule(…)`
    in prose or in another plugin's DSL is not a coverage floor.
    """
    stripped = _strip_comments(text)
    rules: dict[str, tuple[str, int]] = {}
    for kover_body, kover_start, _ in _blocks(stripped, _KOVER_BLOCK):
        for verify_body, verify_start, _ in _blocks(kover_body, _VERIFY):
            absolute = kover_start + verify_start
            for match in _RULE.finditer(verify_body):
                opening = verify_body.find("{", match.end())
                if opening < 0:
                    continue
                depth = 0
                index = opening
                while index < len(verify_body):
                    char = verify_body[index]
                    if char == "{":
                        depth += 1
                    elif char == "}":
                        depth -= 1
                        if depth == 0:
                            break
                    index += 1
                line = stripped.count("\n", 0, absolute + match.start()) + 1
                rules[match.group("name")] = (verify_body[opening + 1:index], line)
    return rules


def _declared_constants(text: str) -> set[str]:
    """The names a Kotlin script declares with `val`."""
    return {match.group(1) for match in _VAL_DECLARATION.finditer(text)}


def _module_segments(project: str) -> list[str]:
    """The name segments of a project path: `:tools:a` → `["tools", "a"]`."""
    return [part for part in project.lstrip(":").split(":") if part]


def _floor_findings(tree: pathlib.Path) -> list[str]:
    """The findings about where the coverage floors are declared.

    The app floor's location is `scripts/check-coverage-floor-declaration.py`'s
    job — the aggregation plugin reads its rules from `settings.gradle.kts`, and
    that gate checks it. What is checked here is the MODULE floors: a floor
    that measures one module is read by that module's own Kover extension, so
    the rule that binds it lives in that module's build script, and the
    constant it binds has to be declared there — either as the module's own
    declaration or as the binding of the constant declared in
    `settings.gradle.kts`.
    """
    findings: list[str] = []
    modules = _modules(tree)
    scripts: list[tuple[str | None, pathlib.Path]] = []
    root_script = tree / ROOT_BUILD_SCRIPT
    if root_script.is_file():
        scripts.append((None, root_script))
    for project, script in modules:
        if script.is_file():
            scripts.append((project, script))

    for project, script in scripts:
        relative = script.relative_to(tree).as_posix()
        text = script.read_text(encoding="utf-8")
        constants = _declared_constants(text)
        for name, (body, line) in _verify_rules(text).items():
            binding = _MIN_VALUE_NAME.search(body)
            if binding is None:
                continue
            bound = binding.group(1) or binding.group(2)
            if bound not in constants:
                findings.append(
                    f"{relative}:{line}: the coverage rule {name!r} binds {bound!r}, and "
                    f"nothing declares that name in this file. A floor bound to a constant "
                    f"nobody declares is a floor read from a place its Kover does not "
                    f"read — the module has to declare the constant it binds: a module "
                    f"binds the floor declared in {SETTINGS_SCRIPT} by reading it from "
                    f"`gradle.extra`, and the binding is declared here."
                )
            if project is None:
                continue
            # The rule's NAME is the claim the reader takes away. A rule that
            # names another module measures THIS one, and answers a different
            # question under a name the reader will believe.
            for other, _other_script in modules:
                if other == project:
                    continue
                for segment in _module_segments(other):
                    if name.lower().startswith(segment.lower() + " "):
                        findings.append(
                            f"{relative}:{line}: the coverage rule {name!r} names the module "
                            f"{other}, and it is declared in {project}'s build script — where "
                            f"it measures {project}. A floor named after another module is a "
                            f"claim the reader will believe and the build will not keep: "
                            f"{other}'s floor belongs in {other}'s own build script."
                        )
        if relative == ROOT_BUILD_SCRIPT:
            for match in _VAL_DECLARATION.finditer(_strip_comments(text)):
                name = match.group(1)
                if "floor" not in name.lower():
                    continue
                line = text.count("\n", 0, match.start()) + 1
                findings.append(
                    f"{relative}:{line}: {name} is a coverage floor, and it is declared in the "
                    f"ROOT build script — where no Kover reads it. The root project has no "
                    f"Kover extension of its own to configure: the aggregation plugin owns "
                    f"the aggregate and reads the app floor from {SETTINGS_SCRIPT}, and a "
                    f"module floor is read by that module's own Kover extension, whose rule "
                    f"lives in that module's build script. A floor declared here is "
                    f"evaluated by no task."
                )
    return findings


def _dead_record_findings(
    tree: pathlib.Path, record: dict[str, tuple[str, int]]
) -> list[str]:
    """The findings about record lines that name a module the build does not have.

    The record is checked against the build in both directions. A module that
    was removed from the build leaves its line behind, and a line that names
    nothing is a budget nobody reads and nobody checks — the same kind of
    leftover the coverage floor was, one level down. A line added for a module
    that was never in the build is the same defect from the other side: a
    budget for a module that does not exist.
    """
    findings: list[str] = []
    known = {_module_key(project) for project, _ in _modules(tree)}
    for key, (value, line) in record.items():
        if not key.startswith(MODULE_KEY_PREFIX):
            continue
        if key in known:
            continue
        findings.append(
            f"{RECORD}:{line}: the record declares a budget for {key} ({value}), and the "
            f"build has no such module — {SETTINGS_SCRIPT} includes no project for it. A "
            f"budget for a module that does not exist is a number nobody runs and nobody "
            f"checks; remove the line, or add the module to the build."
        )
    return findings


def check(tree: pathlib.Path) -> list[str]:
    """The findings; empty when the tree is correct."""
    record_path = tree / RECORD
    if not record_path.is_file():
        raise FileNotFoundError(
            f"{RECORD} is missing — the memory budget has nowhere to live. The heap of a "
            f"test task and the heap of the Gradle daemon are measurements, and a "
            f"measurement nobody can read is a measurement nobody can check."
        )

    record = _properties(record_path.read_text(encoding="utf-8"))
    findings: list[str] = []
    for key in (DEFAULT_KEY, DAEMON_KEY):
        if key not in record:
            raise FileNotFoundError(
                f"{RECORD} declares no {key} — the budget is incomplete, and an incomplete "
                f"budget cannot be checked."
            )

    findings.extend(_budget_findings(tree, record))
    findings.extend(_dead_record_findings(tree, record))
    findings.extend(_floor_findings(tree))
    return findings


@click.command()
@click.option("--quiet", is_flag=True, help="Print nothing when the gate is clean.")
@click.option(
    "--root",
    default=None,
    help="The tree to check (default: the repository this script lives in).",
)
@click.option("--json", "emit_json", is_flag=True, help="Emit the verdict as JSON.")
@click.pass_context
def cli(ctx: click.Context, quiet: bool, root: str | None, emit_json: bool) -> None:
    """Check that every test task runs with the heap the record declares."""
    tree = pathlib.Path(root).resolve() if root else ROOT
    if not tree.is_dir():
        message = f"--root {root} is not a directory."
        if emit_json:
            click.echo(
                json.dumps(
                    {"passed": False, "blocking_errors": [message], "warnings": []},
                    ensure_ascii=False,
                )
            )
        else:
            click.echo(f"ERROR: {message}")
        raise ctx.exit(CONFIG_ERROR)

    try:
        findings = check(tree)
    except FileNotFoundError as error:
        message = str(error)
        if emit_json:
            click.echo(
                json.dumps(
                    {"passed": False, "blocking_errors": [message], "warnings": []},
                    ensure_ascii=False,
                )
            )
        else:
            click.echo(f"ERROR: {message}")
        raise ctx.exit(CONFIG_ERROR)

    if emit_json:
        click.echo(
            json.dumps(
                {
                    "passed": not findings,
                    "blocking_errors": findings,
                    "warnings": [],
                },
                ensure_ascii=False,
            )
        )
        raise ctx.exit(CLEAN if not findings else VALIDATION_FAILURE)

    for finding in findings:
        click.echo(f"ERROR: {finding}")
    if findings:
        click.echo("")
        click.echo(
            "check-memory-budget: the daemon heap has "
            f"to be the one {RECORD} declares — and every coverage floor has to be "
            "declared where its Kover reads it."
        )
        raise ctx.exit(VALIDATION_FAILURE)

    if not quiet:
        click.echo(
            "check-memory-budget: OK — the daemon heap and module keys agree with "
            f"{RECORD}, and every coverage "
            "floor is declared where its Kover reads it."
        )
    raise ctx.exit(CLEAN)


def main(argv: list[str] | None = None) -> int:
    """The gate's entry point; the exit code the registry reads."""
    try:
        return run(cli.main, argv)
    except SystemExit:
        raise
    except Exception as exc:  # noqa: BLE001 — an internal error is an exit code, not a traceback
        click.echo(f"check-memory-budget: internal error: {exc}", err=True)
        return INTERNAL_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
