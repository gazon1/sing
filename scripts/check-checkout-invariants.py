#!/usr/bin/env python3
"""check-checkout-invariants.py — the checkout has to be able to work.

What went wrong
---------------
The canonical checkout's `.git/config` was corrupted three times in one
session, and each corruption had a different symptom:

  - `core.bare = true` — every command in the checkout refuses ("this
    operation must be run in a work tree"), so nothing could be committed;
  - `core.sshCommand` replaced by another value — the keepalive was gone, and
    a push died with 141 after the hook had already said the tree was clean;
  - hooks lost — git silently ran NO hooks, so the pre-push verdict never
    happened and nothing said so.

Each time the cause had to be found from scratch, because the symptom names
the failure, never the cause. The cause was found on 2026-10-23: the test
suite, run with the `GIT_DIR` a hook exports, wrote those values into the
shared config (ADR
`2026-10-23-a-test-fixture-must-not-reach-the-developers-repository.md`).

The rule
--------
The checkout this gate runs in must be able to do its job:

  1. it is not a bare repository;
  2. required git hooks are installed in THIS worktree's own `config.worktree`
     as `hook.<name>.command` / `hook.<name>.event` entries, and
     `extensions.worktreeConfig` is enabled so git can see them. Shared
     `core.hooksPath` is obsolete in this model;
  3. `core.sshCommand`, when set, carries the keepalive — the pre-push hook
     takes minutes, and the connection is opened before the hook runs.

The hooks and the remote are checked only outside CI: a CI checkout has no
hooks installed and no local remote, and a gate that failed there would be a
gate everybody learned to ignore.

Usage:
    python3 scripts/check-checkout-invariants.py
    python3 scripts/check-checkout-invariants.py --quiet
"""

from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys

import click

# The sgate package lives in this checkout's own `scripts/src`, and the answer
# this script takes from it — the environment a gate must read the repository
# in — is about this checkout. The bootstrap puts that root on the path before
# the import, the way `scripts/check-hook-gates.py` does: an import that
# happens first is already bound to another tree's package under the same name.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / 'src')
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

from sgate.commands.base import run  # noqa: E402
from sgate.gatekit.gitenv import tree_env  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1

ROOT = pathlib.Path(__file__).resolve().parent.parent

#: What a checkout of this repository must be able to do. The declaration is
#: a file, so the gate compares the live checkout against a written promise
#: instead of against constants buried in the code — and so the doctor and the
#: gate read the same promise.
DECLARATION = ROOT / 'config' / 'checkout-invariants.json'

#: The environment git exports to a hook. A gate that reads the config must
#: not read the one the hook points at — that is the whole failure this gate
#: exists to catch, and reading it would hide the answer. The answer belongs
#: to `sgate.gatekit.gitenv`; this gate takes it from there.


def clean_env() -> dict[str, str]:
    """The environment without the variables git exports to a hook."""
    return tree_env()


def config(key: str) -> str | None:
    """The effective value of a config key, or None when it is not set."""
    proc = subprocess.run(
        ['git', 'config', '--get', key], cwd=ROOT, capture_output=True, text=True, env=clean_env(),
    )
    value = proc.stdout.strip()
    return value or None


def config_bool_state(key: str) -> str:
    """The state of a boolean config key: "true", "false", "unset" or "invalid".

    Git's own conversion is the one that counts: "yes", "on" and "1" are the
    boolean true, and a key written without a value is the boolean true too.
    A gate that reads the raw value instead answers "off" for a repository
    whose switch is on — and reports a repository that works as broken.

    A value Git cannot read is "invalid", not "unset": git refuses to start
    in a repository whose boolean config is broken, and the difference
    between "not switched on" and "not readable" is the difference between a
    repository to install hooks in and a repository to report.

    A failure that is not about the VALUE is not a broken value: git also
    exits with an error when it cannot find a repository at all, and that is
    a broken checkout, not a switch that cannot be read. So the value is
    called invalid only when git says so.
    """
    proc = subprocess.run(
        ['git', 'config', '--type=bool', '--get', key],
        cwd=ROOT, capture_output=True, text=True, env=clean_env(),
    )
    if proc.returncode == 0:
        return proc.stdout.strip() or 'true'
    if proc.returncode == 1:
        return 'unset'
    if 'bad boolean config value' in proc.stderr:
        return 'invalid'
    return 'unreadable'


def is_bare() -> bool:
    """Whether this checkout is a bare repository."""
    proc = subprocess.run(
        ['git', 'rev-parse', '--is-bare-repository'], cwd=ROOT, capture_output=True, text=True, env=clean_env(),
    )
    return proc.stdout.strip() == 'true'


def in_ci() -> bool:
    """Whether this run happens in CI, where the local hooks are not installed."""
    return os.environ.get('CI', '').lower() in {'true', '1'}


def declaration() -> dict:
    """The declared invariants, or an empty mapping when the file is unreadable."""
    try:
        return json.loads(DECLARATION.read_text(encoding='utf-8'))
    except (OSError, ValueError):
        return {}


def worktree_config_path() -> pathlib.Path | None:
    proc = subprocess.run(
        ['git', 'rev-parse', '--git-dir'], cwd=ROOT, capture_output=True, text=True, env=clean_env(),
    )
    if proc.returncode != 0:
        return None
    git_dir = pathlib.Path(proc.stdout.strip())
    if not git_dir.is_absolute():
        git_dir = (ROOT / git_dir).resolve()
    return git_dir / 'config.worktree'


def hook_events(wt_config: pathlib.Path) -> dict[str, str]:
    proc = subprocess.run(
        ['git', 'config', '--file', str(wt_config), '--get-regexp', r'^hook\.hk-.*\.event$'],
        cwd=ROOT, capture_output=True, text=True, env=clean_env(),
    )
    events: dict[str, str] = {}
    if proc.returncode != 0:
        return events
    for line in proc.stdout.splitlines():
        parts = line.split(None, 1)
        if len(parts) != 2:
            continue
        key, event = parts
        name = key.removeprefix('hook.').removesuffix('.event')
        cmd_proc = subprocess.run(
            ['git', 'config', '--file', str(wt_config), '--get', f'hook.{name}.command'],
            cwd=ROOT, capture_output=True, text=True, env=clean_env(),
        )
        events[event] = cmd_proc.stdout.strip() if cmd_proc.returncode == 0 else ''
    return events


def problems() -> list[str]:
    """Every broken invariant, in the order they are decided."""
    found: list[str] = []
    declared = declaration()
    expected_bare = bool(declared.get('bare', False))
    expected_hooks = declared.get('hooks', {})
    keepalive_marker = str(declared.get('ssh_keepalive', 'ServerAliveInterval'))

    if is_bare() != expected_bare:
        found.append(
            f"this checkout is {'bare' if is_bare() else 'not bare'}, and the declaration "
            f'says it must not be — every command in a bare checkout refuses to run. '
            "Repair it with 'scripts/doctor.sh --fix', which writes this worktree's own "
            "config and leaves the shared one alone.",
        )

    worktree_config_state = config_bool_state('extensions.worktreeConfig')
    if worktree_config_state == 'invalid':
        # Reported on its own: a value git cannot read makes git refuse to
        # start in this repository, so the git dir below does not resolve
        # either — and the switch is the reason why.
        found.append(
            'extensions.worktreeConfig holds a value git cannot read — git refuses to '
            'start in this repository; fix the value by hand'
        )

    wt_config = worktree_config_path()
    if wt_config is None:
        found.append('could not resolve this worktree git dir, so hook installation cannot be checked')
    elif not in_ci() and worktree_config_state in ('true', 'false', 'unset'):
        # Only an answer or silence is read here. A state git could not answer
        # at all is neither "on" nor "off", and calling it "off" is the guess
        # this check exists to avoid.
        if worktree_config_state != 'true':
            found.append(
                'extensions.worktreeConfig is not enabled — git cannot see this worktree’s '
                "hook configuration. Install hooks with 'just setup-hooks'."
            )
        if not wt_config.is_file():
            found.append(
                f'worktree config is missing ({wt_config}) — git runs NO hooks for this worktree. '
                "Install them with 'just setup-hooks'."
            )
        else:
            events = hook_events(wt_config)
            for event, expected_cmd in expected_hooks.items():
                cmd = events.get(event)
                if cmd is None:
                    found.append(
                        f'missing worktree hook for {event} — git runs NO hooks for that event. '
                        "Install them with 'just setup-hooks'."
                    )
                elif cmd != expected_cmd:
                    found.append(
                        f'worktree hook for {event} runs {cmd!r}, but the declaration expects '
                        f'{expected_cmd!r}.'
                    )

    shared_hooks_path = config('core.hooksPath')
    if shared_hooks_path and pathlib.PurePath(shared_hooks_path).is_absolute():
        found.append(
            f'shared core.hooksPath is the absolute path {shared_hooks_path!r}; it makes '
            'every worktree run hooks from another checkout. Remove it with `just setup-hooks`.'
        )

    ssh_command = config('core.sshCommand')
    if ssh_command is not None and keepalive_marker not in ssh_command:
        found.append(
            f'core.sshCommand has no keepalive ({ssh_command}) — the pre-push hook takes '
            'minutes, and the connection to the remote is opened before it runs.',
        )

    return found


@click.command()
@click.option('--quiet', is_flag=True, help='Print nothing; the exit code carries the verdict.')
@click.pass_context
def cli(ctx: click.Context, quiet: bool) -> None:
    """Check the invariants the checkout needs to be able to work."""
    found = problems()
    if found:
        if not quiet:
            for problem in found:
                click.echo(f'checkout invariant broken: {problem}', err=True)
        raise ctx.exit(VALIDATION_FAILURE)
    if not quiet:
        click.echo('checkout invariants: OK')
    raise ctx.exit(CLEAN)


if __name__ == '__main__':
    raise SystemExit(run(cli))
