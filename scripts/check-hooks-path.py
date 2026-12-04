#!/usr/bin/env python3
"""check-hooks-path.py — git hooks must be installed in this worktree's own config.

What went wrong
---------------
`core.hooksPath` was set to an absolute path pointing at the main clone's
`.githooks` while the work was happening in a worktree. Git keeps `config` in
the shared `.git/`, so every worktree inherited it and every worktree ran hooks
out of a checkout it was not working in. A relative `core.hooksPath` avoided
the cross-checkout path but still installed hooks through a single shared
config value, which conflicted with per-worktree isolation.

The rule
--------
Hooks are installed as Git config hooks (`hook.<name>.command` +
`hook.<name>.event`) in THIS worktree's own `config.worktree`. The worktree
config is only visible when `extensions.worktreeConfig=true`. This makes hook
installation worktree-scoped and repo-local: no shared absolute
`core.hooksPath`, no global git config.

Config-based hooks require Git >= 2.54. This gate fails fast on older Git
versions before reporting hook installation status.

The required hooks are `pre-commit`, `post-checkout`, `post-merge`, and
`pre-push`. Each must be configured in the worktree config and point at the
worktree's own `.githooks/` scripts.

Usage:
    python3 scripts/check-hooks-path.py
    python3 scripts/check-hooks-path.py --quiet

The repair this gate names is `scripts/doctor.sh --fix` or `just setup-hooks`.
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys

# `scripts/src` on sys.path before the first sgate import: this gate must
# resolve `sgate` against *this* checkout.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

import click
from sgate.commands.base import run
from sgate.gatekit.gitenv import tree_env

CLEAN = 0
VALIDATION_FAILURE = 1

ROOT = pathlib.Path(__file__).resolve().parent.parent
REQUIRED_HOOK_EVENTS = ("pre-commit", "post-checkout", "post-merge", "pre-push")
REPAIR = "just setup-hooks"
REPAIR_WHY = "hooks must be installed in this worktree's own config.worktree"


def in_ci() -> bool:
    return os.environ.get("CI", "").lower() in {"true", "1"}


def git(*args: str, cwd: pathlib.Path | None = None) -> str | None:
    proc = subprocess.run(
        ["git", *args],
        cwd=cwd or ROOT,
        capture_output=True,
        text=True,
        env=tree_env(),
    )
    if proc.returncode != 0:
        return None
    value = proc.stdout.strip()
    return value or None


def git_config_bool_state(key: str) -> str:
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
        ["git", "config", "--type=bool", "--get", key],
        cwd=ROOT,
        capture_output=True,
        text=True,
        env=tree_env(),
    )
    if proc.returncode == 0:
        return proc.stdout.strip() or "true"
    if proc.returncode == 1:
        return "unset"
    if "bad boolean config value" in proc.stderr:
        return "invalid"
    return "unreadable"


def worktree_config_path() -> pathlib.Path | None:
    git_dir = git("rev-parse", "--git-dir")
    if not git_dir:
        return None
    path = pathlib.Path(git_dir)
    if not path.is_absolute():
        path = (ROOT / path).resolve()
    return path / "config.worktree"


def configured_hook_events(wt_config: pathlib.Path) -> dict[str, str]:
    """Map hook event -> command for hk-* hooks configured in worktree config."""
    proc = subprocess.run(
        ["git", "config", "--file", str(wt_config), "--get-regexp", r"^hook\.hk-.*\.event$"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        env=tree_env(),
    )
    if proc.returncode != 0:
        return {}
    events: dict[str, str] = {}
    for line in proc.stdout.splitlines():
        parts = line.split(None, 1)
        if len(parts) != 2:
            continue
        key, event = parts
        # key is hook.<name>.event; command key is hook.<name>.command
        name = key.removeprefix("hook.").removesuffix(".event")
        cmd = git("config", "--file", str(wt_config), "--get", f"hook.{name}.command") or ""
        events[event] = cmd
    return events


def expected_command(event: str) -> str:
    return f"bash .githooks/{event}"


def git_version_ok() -> bool:
    raw = git("--version") or ""
    match = None
    for part in raw.split():
        bits = part.split(".")
        if len(bits) >= 2 and bits[0].isdigit() and bits[1].isdigit():
            try:
                major, minor = int(bits[0]), int(bits[1])
            except ValueError:
                continue
            match = (major, minor)
            break
    if not match:
        return True
    major, minor = match
    return major > 2 or (major == 2 and minor >= 54)


@click.command()
@click.option("--quiet", is_flag=True)
@click.pass_context
def cli(ctx: click.Context, quiet: bool) -> None:
    errors: list[str] = []

    if not git_version_ok():
        errors.append("git must be >= 2.54 for config-based hooks (hook.<name>.command/event); upgrade git and run `just setup-hooks`")

    # A shared absolute core.hooksPath pointing at another checkout is the
    # original defect. A shared relative .githooks is also obsolete after
    # migration but less dangerous; we warn/fail only for clearly harmful cases.
    #
    # This is checked FIRST and unconditionally. The worktree checks below
    # skip themselves in CI (a CI clone installs no worktree hooks), and a
    # skip that hides an error found before it turns a broken checkout into a
    # green run — which is exactly what the control for this gate does to
    # prove that the gate can fail.
    shared_hooks_path = git("config", "--local", "--get", "core.hooksPath")
    if shared_hooks_path:
        if pathlib.PurePath(shared_hooks_path).is_absolute():
            errors.append(
                f"shared core.hooksPath is the absolute path {shared_hooks_path!r}; "
                "it makes every worktree run hooks from another checkout. "
                f"Remove it with `{REPAIR}`"
            )
        elif shared_hooks_path in {".githooks", str(ROOT / ".githooks")}:
            errors.append(
                f"shared core.hooksPath={shared_hooks_path!r} is obsolete; hooks are "
                f"installed as worktree-scoped config hooks. Run `{REPAIR}`"
            )

    # The worktree-scoped hooks. In CI this checkout has none installed, so
    # the checks below skip themselves there — a skip, not an exit: an error
    # found above is still an error.
    skipped = False
    events: dict[str, str] = {}
    worktree_config_state = git_config_bool_state("extensions.worktreeConfig")
    wt_config = worktree_config_path()
    if worktree_config_state == "invalid":
        # Reported on its own: a value git cannot read makes git refuse to
        # start in this repository, so the git dir below does not resolve
        # either — and the switch is the reason why.
        errors.append(
            "extensions.worktreeConfig holds a value git cannot read — git refuses to "
            "start in this repository; fix the value by hand"
        )
    if not wt_config:
        errors.append("could not resolve this worktree's git dir")
    elif worktree_config_state in ("true", "false", "unset"):
        # Only an answer or silence is read here. A state git could not answer
        # at all is neither "on" nor "off", and calling it "off" is the guess
        # this check exists to avoid.
        if worktree_config_state != "true":
            if in_ci():
                skipped = True
                if not quiet:
                    click.echo(
                        "check-hooks-path: SKIP — worktree config hooks are not installed in CI"
                    )
            else:
                errors.append(
                    "extensions.worktreeConfig is not enabled — the per-worktree config "
                    "is invisible to git, so hooks installed there will not run"
                )

        if not skipped and not wt_config.is_file():
            if in_ci():
                skipped = True
                if not quiet:
                    click.echo(
                        "check-hooks-path: SKIP — worktree config hooks are not installed in CI"
                    )
            else:
                errors.append(
                    f"worktree config is missing ({wt_config}) — no hooks are installed "
                    "for this worktree"
                )

        if not skipped:
            events = configured_hook_events(wt_config)
            missing = [event for event in REQUIRED_HOOK_EVENTS if event not in events]
            if missing and in_ci():
                skipped = True
                if not quiet:
                    click.echo(
                        "check-hooks-path: SKIP — worktree config hooks are not installed in CI"
                    )

        if not skipped:
            for event in REQUIRED_HOOK_EVENTS:
                cmd = events.get(event)
                if cmd is None:
                    errors.append(
                        f"missing worktree hook for {event}; install it with `{REPAIR}`"
                    )
                    continue
                expected = expected_command(event)
                if cmd != expected:
                    errors.append(
                        f"worktree hook for {event} runs {cmd!r}, expected {expected!r}"
                    )

            # core.hooksPath in worktree config is obsolete in this model.
            hooks_path = git("config", "--file", str(wt_config), "--get", "core.hooksPath")
            if hooks_path:
                errors.append(
                    f"worktree config sets core.hooksPath={hooks_path!r}; hooks must be "
                    "installed as worktree-scoped config hooks, not through core.hooksPath"
                )

    for err in errors:
        click.echo(f"ERROR: {err}")
    if errors:
        click.echo("")
        click.echo(f"check-hooks-path: fix with — {REPAIR}  ({REPAIR_WHY})")
        raise ctx.exit(VALIDATION_FAILURE)

    if not quiet:
        click.echo(
            "check-hooks-path: OK — required hooks are installed in this worktree's config.worktree"
        )
    raise ctx.exit(CLEAN)


if __name__ == "__main__":
    raise SystemExit(run(cli))
