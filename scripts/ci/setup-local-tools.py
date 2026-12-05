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

An existing venv is taken over only when it is PROVED to be this checkout's
own: the gate CLI inside it must come from this checkout's `scripts/src`. A
venv that holds another checkout's gate CLI is refused — it serves that
checkout. A venv that holds no gate CLI at all is refused too: nothing says
whose it is, so it may be the developer's own environment, and clearing it
would destroy something this script does not own. The way out is a path of
its own, named in `SINGULARITY_TOOLS_VENV`.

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

#: The states an existing venv directory can be in.
#:
#: OWNED — the venv holds this checkout's own gate CLI, so it may be cleared.
#: FOREIGN — the venv holds the gate CLI of ANOTHER checkout: taking it over
#: would leave that checkout measuring itself with the wrong code.
#: UNKNOWN — the venv holds no gate CLI at all, so nothing says whose it is.
VENV_OWNED = 'owned'
VENV_FOREIGN = 'foreign'
VENV_UNKNOWN = 'unknown'

#: What to do when the venv at the path cannot be taken over.
OWN_VENV_HINT = (
    'give this checkout its own venv: SINGULARITY_TOOLS_VENV=/path/to/venv '
    'python3 scripts/ci/setup-local-tools.py'
)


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


def owned_by_this_checkout(origin: str) -> bool:
    """Whether the installed package came from this checkout's own source.

    The paths are compared as PATHS, not as strings: `startswith` says that
    `…/scripts/src-other` lies inside `…/scripts/src`, and a directory whose
    name begins with the source root's name is not this checkout's source.
    Both sides are resolved first, so a symlink into the source root counts
    and a symlink out of it does not.

    @param origin: the directory the installed package lives in.
    @return: True when the directory lies inside this checkout's `scripts/src`.
    """
    try:
        source = (ROOT / 'scripts' / 'src').resolve()
        package = pathlib.Path(origin).resolve()
    except (OSError, RuntimeError):
        return False
    return package.is_relative_to(source)


def venv_owner(venv: pathlib.Path) -> tuple[str, str]:
    """Which checkout the venv at `venv` serves.

    @param venv: the venv to ask about.
    @return: the state (VENV_OWNED, VENV_FOREIGN or VENV_UNKNOWN) and the
        directory the installed package came from — empty when there is none.
    """
    origin = venv_origin(venv)
    if not origin:
        return VENV_UNKNOWN, ''
    if owned_by_this_checkout(origin):
        return VENV_OWNED, origin
    return VENV_FOREIGN, origin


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
        state, origin = venv_owner(venv)
        if state == VENV_FOREIGN:
            print(f'venv at {venv} serves another checkout: {origin}', file=sys.stderr)
            print(OWN_VENV_HINT, file=sys.stderr)
            return 1
        if state == VENV_UNKNOWN:
            # Nothing says whose venv this is, so nothing may destroy it: the
            # environment may well be the developer's own, and clearing it
            # would take it away. A path of its own is the way out.
            print(
                f'venv at {venv} holds no gate CLI of this checkout — refusing to clear '
                f'it, because it may belong to something else entirely',
                file=sys.stderr,
            )
            print(OWN_VENV_HINT, file=sys.stderr)
            print(
                'or remove that directory yourself, if it is yours and you want it gone',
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
