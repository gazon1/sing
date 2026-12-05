#!/usr/bin/env python3
"""Check that the tools the gate suite shells out to are present, and say how to get them.

Why this exists: a gate that cannot run looks exactly like a gate that has
nothing to report. A missing `lychee` used to fail the "documentation links
resolve" gate with a traceback; a missing `sgate` install made the gate
scripts' own unit tests fail with ModuleNotFoundError — a failure that reads
like a broken test rather than a missing install. Both cost a debugging
session each.

The check is cheap and it names the fix. It runs before the gate suite, in
check.sh, and on demand.

The script used to be Bash. It is policy — six tools, a foreign-install
detector, a version lockstep check — and policy in a shell cannot be
unit-tested. The tests now drive the Python file.

Usage:  python3 scripts/ci/preflight-gate-tools.py

Exit code: 0 when every tool is present, 1 otherwise.
"""

from __future__ import annotations

import pathlib
import re
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
# The installer names the venv after the checkout. The name is printed literally
# below: the reader pastes those commands into their own shell, where neither
# ROOT nor the checkout's path is defined.
VENV_NAME = f'singularity-todo-{ROOT.name}'

#: A version: digits and dots, with an optional leading "v".
VERSION = re.compile(r"^v?\d+(?:\.\d+)*$")

#: The tools the gate suite shells out to, and what each one is for.
BINARY_TOOLS = (
    ('lychee', "the 'documentation links resolve' gate"),
    ('yamllint', "the 'YAML is structurally valid' gate"),
    ('actionlint', "the 'GitHub workflows are valid' gate"),
    ('shellcheck', "actionlint's shellcheck integration (it is disabled without it)"),
    ('ktlint', "the 'Kotlin is formatted' check"),
    ('rumdl', 'Markdown formatting (rumdl check/fmt)'),
)


def have_python_module(name: str) -> bool:
    return subprocess.run(
        [sys.executable, '-c', f'import {name}'],
        capture_output=True, text=True, check=False,
    ).returncode == 0


def sgate_origin() -> str:
    """Where the importable sgate lives, or '' when it cannot say."""
    result = subprocess.run(
        [sys.executable, '-c',
         'import pathlib, sgate; print(pathlib.Path(sgate.__file__).resolve().parent)'],
        capture_output=True, text=True, check=False,
    )
    return result.stdout.strip() if result.returncode == 0 else ''


def sgate_root() -> str:
    """The checkout the sgate on PATH belongs to, or '' when it cannot say."""
    binary = shutil.which('sgate')
    if binary is None:
        return ''
    result = subprocess.run(
        [binary, 'whereami'], capture_output=True, text=True, check=False,
    )
    return result.stdout.strip() if result.returncode == 0 else ''


class Report:
    """The per-tool verdicts, and the count of tools that are not usable."""

    def __init__(self) -> None:
        self.missing = 0

    def report(self, status: str, tool: str, needs: str) -> None:
        label = {'ok': 'ok', 'foreign': 'FOREIGN'}.get(status, 'MISSING')
        if status != 'ok':
            self.missing += 1
        print(f'  {tool:<14} {label:<7} {needs}')


def check_sgate(report: Report) -> None:
    """The gate CLI: importable, and serving this checkout.

    An editable install resolves to the source tree it was installed from, so
    this names the *checkout* the gate CLI belongs to. A presence check cannot
    see the difference: a venv installed from another worktree answers "sgate
    is there", and every gate then measures that other checkout — the gate
    reports green about a tree that is not the one in front of you.
    """
    if not have_python_module('sgate'):
        report.report('missing', 'sgate', 'the gate CLI (the local package in scripts/src/)')
    else:
        origin = sgate_origin()
        if origin.startswith(str(ROOT / 'scripts' / 'src' / 'sgate')):
            report.report('ok', 'sgate', "the gate CLI (this checkout's scripts/src/)")
        elif not origin:
            report.report('ok', 'sgate', 'the gate CLI (the local package in scripts/src/)')
        else:
            report.report('foreign', 'sgate',
                          f'the gate CLI — it serves {origin}, not this checkout')

    # Whose sgate is it? On a machine with several checkouts of this
    # repository, `sgate` on PATH is an editable install pointing at one of
    # them — not necessarily this one. The gate suite would then certify
    # another checkout's code and report the verdict as this checkout's
    # (ADR docs/decisions/2026-10-21-one-owner-of-stdout.md).
    root = sgate_root()
    if not root:
        report.report('missing', 'sgate',
                      'resolves to this checkout (the installed sgate cannot say where it lives)')
    elif root == str(ROOT):
        report.report('ok', 'sgate', 'resolves to this checkout')
    else:
        report.report('missing', 'sgate',
                      f'resolves to another checkout ({root}) — this checkout is {ROOT}')


def check_binaries(report: Report) -> None:
    for tool, needs in BINARY_TOOLS:
        if shutil.which(tool):
            report.report('ok', tool, needs)
        else:
            report.report('missing', tool, needs)


def missing_tools_message(count: int) -> str:
    return f"""
{count} tool(s) the gate suite needs are missing. Install them with:

    python3 scripts/ci/setup-local-tools.py
    export PATH="$HOME/.venvs/{VENV_NAME}/bin:$PATH"

A venv belongs to the checkout it was installed from: the gate CLI is an
editable install of scripts/src/, so a venv made in another worktree measures
that other checkout. The installer therefore names the venv after the checkout
and refuses to take over a venv that serves another one.

(uv is the installer; see https://docs.astral.sh/uv/getting-started/installation/ if
uv itself is not on PATH. The venv location can be overridden with
SINGULARITY_TOOLS_VENV.)

If the gate CLI is the one that was reported missing, run the installer *in this
checkout*: the package is installed editable, so the venv points at whichever
checkout installed it last, and the gate suite then runs that checkout's
registry instead of this one's — a different set of gates, reported green.

The same tools are installed in CI by .github/actions/setup-python-tools, so a run
that passes here and fails there is a version difference, not a missing install.

If the sgate on PATH belongs to another checkout of this repository, install this
one over it — the venv holds an editable install, so it points at the checkout it
was installed from:

    python3 scripts/ci/setup-local-tools.py
    export PATH="$HOME/.venvs/{VENV_NAME}/bin:$PATH"

The sgate command "whereami" prints the checkout the running sgate belongs to.
"""


def hk_versions() -> tuple[str, str]:
    """The hk version mise.toml pins and the one hk.pkl amends."""
    mise = ''
    pkl = ''
    mise_file = ROOT / 'mise.toml'
    if mise_file.is_file():
        match = re.search(r'^\s*hk\s*=\s*"([^"]+)"', mise_file.read_text(encoding='utf-8'),
                          re.MULTILINE)
        mise = match.group(1) if match else ''
    pkl_file = ROOT / 'hk.pkl'
    if pkl_file.is_file():
        match = re.search(r'amends .*hk@([^#]+)#', pkl_file.read_text(encoding='utf-8'))
        pkl = match.group(1) if match else ''
    return mise, pkl


def hk_lockstep(mise: str, pkl: str) -> tuple[bool, str]:
    """Whether the hk versions can be in lockstep, and what to say about it.

    The preflight has to be able to answer one thing: is the hk that mise
    installs the hk that hk.pkl amends? Three things can be wrong, and each
    of them says something different:

    * the two versions differ — the tool and the configuration are two
      different hk versions;
    * one of the files states no version at all — a lockstep that cannot be
      checked is not a lockstep that holds;
    * a version is not a version — a pin that cannot be installed, or a
      configuration that cannot be read.
    """
    if not mise and not pkl:
        return False, 'hk version lockstep: neither mise.toml nor hk.pkl states a version'
    if not mise:
        return False, f'hk version lockstep: mise.toml states no hk version, hk.pkl states {pkl}'
    if not pkl:
        return False, f'hk version lockstep: hk.pkl states no hk version, mise.toml states {mise}'
    if mise != pkl:
        return False, f'hk version mismatch: mise.toml={mise} hk.pkl={pkl}'
    for value, source in ((mise, 'mise.toml'), (pkl, 'hk.pkl')):
        if not VERSION.match(value):
            return False, f'hk version in {source} is not a version: {value!r}'
    return True, f'hk version lockstep: mise.toml={mise} hk.pkl={pkl}'


def main() -> int:
    report = Report()
    print('Gate tooling:')
    check_sgate(report)
    check_binaries(report)
    if report.missing:
        print(missing_tools_message(report.missing), file=sys.stderr)
        return 1

    # hk version lockstep: mise.toml and hk.pkl must agree.
    mise, pkl = hk_versions()
    ok, message = hk_lockstep(mise, pkl)
    if not ok:
        print(f'  {message}', file=sys.stderr)
        return 1

    print(f'  {message}')
    print('  all present.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
