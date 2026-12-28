"""The environment inputs of the AppConfig generation, as the build declares them.

The build script declares the environment variables the configuration may read
as a literal map — `appConfigEnvironmentInputs` — and the external Pkl plugin
reads the declared names and nothing else. The map is the ONE declaration:
the checks that need to know the names read them from there, so a check and the
build cannot drift apart.

The reader is deliberately narrow: it reads the ONE declaration and it fails
loudly when the declaration is not there. It is not a parser of a policy file
— there is no policy file any more.
"""

from __future__ import annotations

import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The build script that declares the inputs.
BUILD_SCRIPT = ROOT / "shared" / "build.gradle.kts"

#: The declaration itself.
DECLARATION = "val appConfigEnvironmentInputs"

#: One entry of the declaration: the name of the variable and the key of the
#: checkout's own file the variable falls back to.
ENTRY = re.compile(r'"([A-Za-z_][A-Za-z0-9_]*)"\s+to\s+"([^"]*)"')


def _declaration_block(text: str) -> str:
    """The body of the declared map.

    The block is read by counting the parentheses of the `mapOf` call and not
    by a pattern: the declaration is a literal, and the literal is what a
    reader of the build script sees.
    """

    start = text.find(DECLARATION)
    if start < 0:
        raise RuntimeError(f"{BUILD_SCRIPT} declares no AppConfig environment inputs")
    opening = text.find("mapOf(", start)
    if opening < 0:
        raise RuntimeError(f"{BUILD_SCRIPT} declares no map of AppConfig environment inputs")
    depth = 0
    for index in range(opening + len("mapOf(") - 1, len(text)):
        if text[index] == "(":
            depth += 1
        elif text[index] == ")":
            depth -= 1
            if depth == 0:
                return text[opening:index]
    raise RuntimeError(f"{BUILD_SCRIPT} declares an unterminated map of environment inputs")


def declared_inputs(build_script: pathlib.Path | None = None) -> dict[str, str]:
    """The environment inputs the build declares, and the local key of each."""

    text = (build_script or BUILD_SCRIPT).read_text(encoding="utf-8")
    return dict(ENTRY.findall(_declaration_block(text)))


def gate_variables(build_script: pathlib.Path | None = None) -> dict[str, list[str]]:
    """The variable names the release gate names.

    The gate is the second reader of the names of the configuration — it
    tells the release which values to supply — and it is ordinary build logic
    in the same file. The check reads it here, so the gate and the declaration
    are compared instead of being compared by eye.
    """

    text = (build_script or BUILD_SCRIPT).read_text(encoding="utf-8")
    lists: dict[str, list[str]] = {}
    for name in (
        "productionVariables",
        "productionLocalKeys",
        "googleProductionVariables",
        "googleProductionLocalKeys",
        "developmentVariables",
        "developmentLocalKeys",
    ):
        match = re.search(rf"{name}\.set\(listOf\(([^)]*)\)\)", text)
        if match is None:
            raise RuntimeError(f"{BUILD_SCRIPT} declares no list of {name}")
        lists[name] = re.findall(r'"([^"]*)"', match.group(1))
    return lists
