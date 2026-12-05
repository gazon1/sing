#!/usr/bin/env python3
"""Install the gate suite's Python package and link the external tools.

Why this exists
---------------
The gate suite needs two things on PATH: the gate CLI itself (the editable
install of scripts/src) and the binaries the gates shell out to
(actionlint, shellcheck, yamllint, lychee, ktlint, rumdl).

The binaries come from mise -- the pins live in mise.toml and nowhere
else -- so this script does not install them. It makes them *reachable* from
the checkout's own venv: one PATH that serves both the gate suite and the
tools.

The venv belongs to the checkout it was installed from. The gate CLI is an
editable install, so a venv made in another worktree measures that other
checkout: a different set of gates, reported green. The venv is therefore
named after the checkout, and taking over a venv that serves another one is
refused rather than silently done.

The venv's copies of the binaries are *links*, not copies: the binaries are
large (lychee alone is 303 MB) and identical in every checkout.

Usage
-----
    mise install
    python3 scripts/ci/setup-local-tools.py
    export PATH="$HOME/.venvs/singularity-todo-$(basename "$PWD")/bin:$PATH"

Exit codes
----------
    0  -- the venv is ready.
    1  -- a tool is missing, uv is missing, or the venv serves another
         checkout.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys

#: The checkout this script belongs to.
ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The binaries the script expects on PATH. mise installs them; the script
#: only checks that they are there and links them into the venv.
TOOLS = ('actionlint', 'shellcheck', 'yamllint', 'lychee', 'ktlint', 'rumdl')


def venv_path() -> pathlib.Path:
    """The venv this checkout uses.

    @return the venv directory, honouring SINGULARITY_TOOLS_VENV.
    """
    override = os.environ.get('SINGULARITY_TOOLS_VENV', '')
    if override:
        return pathlib.Path(override)
    return pathlib.Path.home() / '.venvs' / f'singularity-todo-{ROOT.name}'


def venv_origin(venv: pathlib.Path) -> str:
    """Where the gate CLI in the venv was installed from.

    @param venv the venv to ask.
    @return the directory of the installed package, or an empty string when
        the venv holds no gate CLI (or cannot answer).
    """
    python = venv / 'bin' / 'python'
    if not python.exists():
        return ''
    probe = (
        'import importlib.util, pathlib; '
        'spec = importlib.util.find_spec("sgate"); '
        'print(pathlib.Path(spec.origin).resolve().parent '
        'if spec and spec.origin else "")'
    )
    try:
        result = subprocess.run(
            [str(python), '-c', probe],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        return ''
    if result.returncode != 0:
        return ''
    return result.stdout.strip()


def run(command: list[str], env: dict[str, str] | None = None) -> int:
    """Run a command and report whether it worked.

    @param command the command and its arguments.
    @param env the environment to run it with.
    @return the exit code of the command.
    """
    return subprocess.run(command, env=env, check=False).returncode


def main() -> int:
    """Create the venv, install the gate suite and link the tools.

    @return the exit code: 0 when the venv is ready, 1 otherwise.
    """
    venv = venv_path()

    if shutil.which('uv') is None:
        print('uv is required and is not on PATH.', file=sys.stderr)
        return 1

    for tool in TOOLS:
        if shutil.which(tool) is None:
            print(
                f"missing tool on PATH: {tool} — run 'mise install' first.",
                file=sys.stderr,
            )
            return 1

    print(f'==> creating the venv at {venv}')
    if venv.is_dir():
        origin = venv_origin(venv)
        if origin and not origin.startswith(str(ROOT / 'scripts' / 'src')):
            print(f'venv at {venv} serves another checkout: {origin}', file=sys.stderr)
            print(
                'give this checkout its own venv: SINGULARITY_TOOLS_VENV=... '
                'python3 scripts/ci/setup-local-tools.py',
                file=sys.stderr,
            )
            return 1
        if run(['uv', 'venv', '--clear', str(venv)]) != 0:
            print(f'could not create the venv at {venv}', file=sys.stderr)
            return 1
    else:
        if run(['uv', 'venv', str(venv)]) != 0:
            print(f'could not create the venv at {venv}', file=sys.stderr)
            return 1

    print('==> installing the gate suite (editable)')
    env = dict(os.environ)
    env['VIRTUAL_ENV'] = str(venv)
    install = [
        'uv',
        'pip',
        'install',
        '--editable',
        str(ROOT / 'scripts' / 'src'),
        '-r',
        str(ROOT / 'scripts' / 'documentation' / 'requirements.txt'),
    ]
    if run(install, env=env) != 0:
        print('could not install the gate suite', file=sys.stderr)
        return 1

    bin_dir = venv / 'bin'
    bin_dir.mkdir(parents=True, exist_ok=True)
    for tool in TOOLS:
        target = shutil.which(tool)
        if target is None:
            continue
        link = bin_dir / tool
        if link.is_symlink() or link.exists():
            link.unlink()
        link.symlink_to(target)

    print()
    print('The gate suite is ready. Put the venv on PATH for this shell:')
    print()
    print(f'    export PATH="{venv / "bin"}:$PATH"')
    print()
    print('Then run the checks:')
    print()
    print('    ./check.sh')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
