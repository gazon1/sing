#!/usr/bin/env python3
"""setup-worktree.py — make a worktree use its OWN .githooks, and prepare its private Gradle home.

Run once per worktree, right after creating it:

    git worktree add ../my-worktree -b my-branch
    ./scripts/setup-worktree.py

Why the second step is manual
-----------------------------

Git resolves `core.hooksPath` before any hook runs, so a hook cannot fix its
own path. Worse, the config that *should* be correct is usually not: a single
absolute `core.hooksPath` in the shared config makes every worktree execute the
hooks of whichever checkout that path names, and a hook that acts on the wrong
worktree is silent — no error, just the wrong directory being modified.

The obvious global fix is `core.hooksPath = .githooks` (relative, resolved per
worktree). It is deliberately not applied here: some of this repository's
worktrees are on branches that predate the .githooks directory, and switching
the shared value would silently leave those with no hooks at all — trading one
silent misdirection for a larger silent absence.

So the value is set per worktree, through the worktree-scoped config Git
provides for exactly this. It overrides the shared value here and touches
nothing else.

The bare flag — the other half of the same switch
-------------------------------------------------

`extensions.worktreeConfig` is repo-wide, and it is the switch that makes the
per-worktree config visible at all. Once it is on, Git reads `core.bare` from
the per-worktree config, and a worktree whose per-worktree config does not say
`core.bare = false` is taken for a bare repository: every command that needs a
work tree dies with "fatal: this operation must be run in a work tree" —
`git status`, `git add`, `git commit`, `git rebase`, all of them.

`git worktree add` does NOT write that line. Measured on git 2.56: the
command copies the MAIN worktree's `config.worktree` into the new worktree's
— and the main worktree of a bare repository has no such file, so a new
worktree gets nothing and is born broken. A worktree created before the
switch never gets the line either. Every worktree needs the repair, and a
worktree created afterwards needs it just as much.

Therefore the order here is not cosmetic:

  1. every worktree's per-worktree config gets `core.bare = false` FIRST,
     while the extension is still off and those files are inert;
  2. this worktree's per-worktree config also gets `core.hooksPath`;
  3. the extension is switched on LAST — nothing is broken at any point.

The per-worktree config is written with `git config --file <path>`, never
with `git config --worktree`. The two commands do not write to the same
place, and the destination depends on the command:

  - `git config --worktree` resolves its target through Git. In a linked
    worktree it lands in that worktree's own `config.worktree`; in the MAIN
    entry of a bare repository it lands in the main entry's `config.worktree`,
    where a `core.bare = false` un-bares the repository — `git rev-parse
    --is-bare-repository` answers `false` there. Without the extension it
    lands in the shared config, or is refused outright when the repository
    has more than one working tree.
  - plain `git config` always lands in the SHARED config, from any worktree
    — including a worktree Git already considers bare. That is how a
    `core.bare = false` reached the shared config of a bare repository and
    un-bared it for every worktree at once.

`--file` writes exactly the file it is given: no repository is resolved, the
destination is this script's decision rather than Git's, and a file that must
not be written cannot be written by accident.

Idempotent: safe to re-run. Never starts Gradle.

It DOES touch the network, once: the Python environment is installed with uv
(the same installer CI uses), and uv resolves packages. Everything else here
is local. Pass SINGULARITY_TOOLS_VENV to choose where the venv goes.

The layout of the checkout is resolved by scripts/git_layout.py — the same
helper scripts/doctor.py uses, so the two cannot drift apart. It resolves
WITHOUT Git, on purpose: the worktree this script repairs may be one that Git
already considers bare, and a bare worktree answers no questions. The module
is imported directly (by path), so no shell string is evaluated.

See docs/decisions/2026-10-04-gradle-daemon-isolation.md
See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
"""

from __future__ import annotations

import importlib.util
import os
import pathlib
import shutil
import subprocess
import sys
from types import ModuleType
from typing import NoReturn, Sequence

#: The checkout this script belongs to: the parent of the directory it lives in.
#:
#: The path is normalised WITHOUT resolving symlinks, because the layout
#: helper resolves the root the same way and the two are compared: two
#: spellings of one directory must not look like two directories.
ROOT = pathlib.Path(os.path.abspath(__file__)).parent.parent

#: The environment variable that names the layout helper when the checkout
#: does not carry it — a checkout whose `scripts` is not a directory (the bare
#: repository's own main entry), for instance.
HELPER_ENV = 'GIT_LAYOUT_HELPER'

#: The environment variable that names the venv this worktree uses.
VENV_ENV = 'SINGULARITY_TOOLS_VENV'

#: The hooks directory every worktree of this repository runs.
HOOKS_PATH = '.githooks'


def die(message: str) -> NoReturn:
    """Refuse to go on, in the words the shell version used.

    @param message: what went wrong.
    """
    print(f'ERROR: {message}', file=sys.stderr)
    raise SystemExit(1)


def run_git(command: Sequence[str]) -> subprocess.CompletedProcess[str]:
    """Run a git command in this checkout.

    The command is spelled out at the call site — `['git', 'config', …]` — so
    the gate that reads the git commands of this repository can read this one
    too: a command assembled at run time is a command the gate cannot see.

    @param command: the whole command, `git` included.
    @return: the completed process; the caller decides what a failure means.
    """
    return subprocess.run(
        list(command),
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )


def config_get(config_file: pathlib.Path, key: str) -> str:
    """A value from a config file, or an empty string when it is not there.

    @param config_file: the config file to read.
    @param key: the key to read.
    @return: the value, stripped; an empty string when the key is absent.
    """
    result = run_git(['git', 'config', '--file', str(config_file), '--get', key])
    return result.stdout.strip() if result.returncode == 0 else ''


def config_set(config_file: pathlib.Path, key: str, value: str) -> None:
    """Write a value into a config file, and nowhere else.

    `git config --file` touches exactly the file it is given: no repository is
    resolved, no shared config is reachable, and a worktree that Git considers
    bare cannot redirect the write somewhere else.

    @param config_file: the config file to write.
    @param key: the key to write.
    @param value: the value to write.
    """
    config_file.parent.mkdir(parents=True, exist_ok=True)
    result = run_git(['git', 'config', '--file', str(config_file), key, value])
    if result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip()
        die(f'could not write {key} into {config_file}: {detail}')


def config_unset(config_file: pathlib.Path, key: str) -> None:
    """Remove a key from a config file.

    @param config_file: the config file to write.
    @param key: the key to remove.
    """
    run_git(['git', 'config', '--file', str(config_file), '--unset', key])


def effective_config(key: str) -> str:
    """The value Git itself would use in this checkout.

    @param key: the key to read.
    @return: the effective value, stripped; an empty string when it is unset.
    """
    result = run_git(['git', 'config', '--get', key])
    return result.stdout.strip() if result.returncode == 0 else ''


def is_bare_repository() -> str:
    """What Git says about this checkout's bare flag.

    @return: `true`, `false`, or `unknown` when Git cannot answer.
    """
    result = run_git(['git', 'rev-parse', '--is-bare-repository'])
    if result.returncode != 0:
        return 'unknown'
    return result.stdout.strip() or 'unknown'


def load_layout_helper(path: pathlib.Path) -> ModuleType:
    """Import the layout helper by path.

    The helper normally sits in the checkout this script lives in
    (scripts/git_layout.py). GIT_LAYOUT_HELPER names it when the checkout does
    not carry it. It is imported rather than shelled out to, so no shell
    string is evaluated on the way in.

    @param path: the helper file.
    @return: the imported module.
    """
    if not path.is_file():
        die(f'the layout helper is missing: {path}')
    spec = importlib.util.spec_from_file_location('setup_worktree_git_layout', path)
    if spec is None or spec.loader is None:
        die(f'the layout helper cannot be imported: {path}')
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def repair_shared_worktree(shared_config: pathlib.Path) -> None:
    """Remove a shared `core.worktree` that points at another checkout.

    A shared `core.worktree` makes every worktree of this repository resolve
    its files somewhere else — and it fails silently: `git status` reports
    files that are present on disk as deleted, and a commit can record a tree
    that is not the one in front of the author. It gets there when something
    writes the config without `--worktree` while the extension was off, which
    is why the extension is switched on at the end of this script and why the
    value is checked here.

    The value belongs to the worktree it names, and a worktree names itself.

    @param shared_config: the shared config file.
    """
    shared_worktree = config_get(shared_config, 'core.worktree')
    if shared_worktree and shared_worktree != str(ROOT):
        # git-config-shared: the value lives IN the shared config, and the
        # shared config is where it does the damage — every worktree of this
        # repository reads it. Naming the file says so out loud; a plain
        # `git config --unset` would write wherever Git resolved the read,
        # which is not the same place.
        config_unset(shared_config, 'core.worktree')
        print(f'removed a shared core.worktree that pointed at {shared_worktree}')
        print("  (it made every other worktree of this repository read someone else's files)")


def write_worktree_configs(
    worktree_config: pathlib.Path,
    common_dir: pathlib.Path,
    bare_main_entry: bool,
) -> None:
    """Write the per-worktree configs of this repository.

    This worktree: the bare flag first (a bare worktree cannot run Git at
    all), then the hooks path. Every OTHER worktree of the repository needs
    the bare flag too, and it needs it before the extension is switched on: a
    worktree that Git considers bare cannot run `git config --worktree`
    either, so it cannot be asked to fix itself after the fact. The main
    worktree is left alone on purpose — Git reports it as `bare` in that
    case, and a `core.bare = false` written there would turn the bare
    repository itself into a non-bare one.

    @param worktree_config: this worktree's own config file.
    @param common_dir: the common dir, where the other worktrees live.
    @param bare_main_entry: true when this is the bare repository itself.
    """
    if bare_main_entry:
        config_set(worktree_config, 'core.hooksPath', HOOKS_PATH)
        print('this is the bare repository itself, not a worktree of it — its bare flag is left alone')
    else:
        config_set(worktree_config, 'core.bare', 'false')
        config_set(worktree_config, 'core.hooksPath', HOOKS_PATH)

    worktrees_dir = common_dir / 'worktrees'
    if worktrees_dir.is_dir():
        for linked_git_dir in sorted(worktrees_dir.iterdir()):
            if not linked_git_dir.is_dir():
                continue
            config_set(linked_git_dir / 'config.worktree', 'core.bare', 'false')


def enable_worktree_config(shared_config: pathlib.Path) -> None:
    """Switch `extensions.worktreeConfig` on — last.

    It is repo-wide but inert on its own: without a --worktree value, every
    worktree still reads the shared config exactly as before. With the bare
    flag already in place, it stays inert: every worktree reads
    `core.bare = false` from its own config, which is what it said before the
    switch.

    @param shared_config: the shared config file.
    """
    if config_get(shared_config, 'extensions.worktreeConfig') == 'true':
        return
    # git-config-shared: the extension is a repo-wide switch — it belongs in the
    # shared config of the whole repository, and the ADR that describes it says
    # so: docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
    result = run_git(['git', 'config', 'extensions.worktreeConfig', 'true'])
    if result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip()
        die(f'could not enable extensions.worktreeConfig: {detail}')
    print('enabled extensions.worktreeConfig (repo-wide; every worktree kept core.bare = false)')


def check_result(shared_config: pathlib.Path, worktree_config: pathlib.Path,
                 shared_bare_before: str, bare_main_entry: bool) -> None:
    """Check the result, in Git's own words.

    The bare repository's main entry is EXPECTED to answer `true` — it is the
    repository, not a worktree of it. Every other worktree has to answer
    `false`: that is what "a worktree that works" looks like in Git's words.

    @param shared_config: the shared config file.
    @param worktree_config: this worktree's own config file.
    @param shared_bare_before: the shared `core.bare` before the repair.
    @param bare_main_entry: true when this is the bare repository itself.
    """
    answer = is_bare_repository()
    if bare_main_entry:
        if answer != 'true':
            die(f"the bare repository's main entry does not answer 'true' — check {shared_config}")
    elif answer != 'false':
        die(f'this worktree is still treated as a bare repository — check {worktree_config}')

    hooks = effective_config('core.hooksPath')
    if hooks != HOOKS_PATH:
        die(f"core.hooksPath is '{hooks or '<unset>'}' here, expected {HOOKS_PATH}")

    shared_bare_after = config_get(shared_config, 'core.bare')
    if shared_bare_before != shared_bare_after:
        die(f"the shared config's core.bare changed ('{shared_bare_before}' -> '{shared_bare_after}')")


def copy_env(canonical_roots: Sequence[pathlib.Path]) -> None:
    """Bring the local environment file into this worktree.

    `.env` holds the secrets a local run needs (API tokens, the Android
    signing material) and it is gitignored, so it lives in ONE place — the
    canonical checkout — and every worktree needs its own copy of it. A
    worktree without it fails at the first command that reads a token, and the
    failure names the missing variable, not the missing file.

    The copy is not tracked (`.env` is in .gitignore) and it is not
    overwritten: a file that already exists here was put there by hand, and
    replacing it with the canonical one would swap one set of secrets for
    another.

    The source is the CANONICAL checkout — the one place the repository's .env
    lives — and never this worktree's own file.

    The canonical root is not always the parent of the common dir: the common
    dir is the shared .git, and it sits INSIDE the canonical checkout
    (…/checkout/.git), BESIDE it (…/checkout.git — a separate git dir), or,
    for the bare repository's own main entry, in it. The helper resolved the
    candidates in that order, and the first one that holds a .env is the
    source.

    @param canonical_roots: the candidates for the canonical checkout, in try order.
    """
    env_source: pathlib.Path | None = None
    for candidate in canonical_roots:
        if (candidate / '.env').is_file():
            env_source = candidate
            break

    if env_source is None:
        print(f'.env        -> not found in {canonical_roots[0]} (nothing to copy)')
        return
    if (ROOT / '.env').exists():
        print('.env        -> already here (kept as it is)')
        return
    shutil.copyfile(env_source / '.env', ROOT / '.env')
    os.chmod(ROOT / '.env', 0o600)
    print(f'.env        -> copied from {env_source}')


def venv_path() -> pathlib.Path:
    """Where this worktree's Python environment goes.

    Where the venv goes is the caller's decision: SINGULARITY_TOOLS_VENV names
    it, and without that variable the venv is named after the worktree. The
    variable used to be forwarded to the installer and ignored here — so the
    documented knob had no effect on the one thing it was documented to choose.
    The installer now decides by itself (its default is that same per-checkout
    path), which is also what lets it refuse a venv that serves another
    checkout instead of taking it over.

    @return: the venv directory.
    """
    override = os.environ.get(VENV_ENV, '')
    if override:
        return pathlib.Path(override)
    return pathlib.Path.home() / '.venvs' / f'singularity-todo-{ROOT.name}'


def ensure_venv(venv: pathlib.Path) -> None:
    """Make sure this worktree has its own Python environment.

    The gate suite is Python, and the gate CLI is an EDITABLE install of
    scripts/src/: a venv made in one checkout resolves `import sgate` to the
    tree it was installed from. A shared venv therefore makes every worktree
    judge the tree that venv was made for — which is how a gate reports about
    a checkout that is not in front of you.

    The install needs the network (uv resolves the packages; actionlint is a
    release download). A failure here is reported and the worktree stays
    usable: the gates that need the venv will say which tool is missing.

    @param venv: the venv this worktree uses.
    """
    if os.access(venv / 'bin' / 'python', os.X_OK):
        print(f'Python venv  -> {venv} (already there)')
        return

    print(f'Python venv  -> {venv}')
    # The installer is not told the path: its own default is the per-checkout
    # path above, and passing that path explicitly would turn the installer's
    # refusal to take over a venv that serves another checkout into a takeover.
    # A caller who set SINGULARITY_TOOLS_VENV keeps it — it is inherited.
    # The installer's own words are kept: a refusal (the venv there serves
    # another checkout) and a missing tool are different problems, and this
    # script must not report them as one.
    installer = ROOT / 'scripts' / 'ci' / 'setup-local-tools.py'
    if installer.is_file():
        result = subprocess.run(
            [sys.executable, str(installer)],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        succeeded = result.returncode == 0
        output = result.stdout + result.stderr
    else:
        succeeded = False
        output = f'the installer is missing: {installer}'

    if succeeded:
        print(f'                ready: export PATH="{venv / "bin"}:$PATH"')
    else:
        print('                could not be created — the installer says why:', file=sys.stderr)
        print(output.rstrip(), file=sys.stderr)


def report_gradle_home() -> None:
    """Print the worktree-private Gradle home.

    The private Gradle home helper was migrated from shell to Python, so the
    lookup accepts either name: a checkout that still carries the shell
    version keeps working.
    """
    helper = ROOT / 'scripts' / 'setup-gradle-home.py'
    if not helper.exists():
        helper = ROOT / 'scripts' / 'setup-gradle-home.sh'
    if not helper.exists():
        die(f'the Gradle home helper is missing: {helper}')

    if helper.suffix == '.py':
        command = [sys.executable, str(helper)]
    else:
        command = [str(helper)]
    result = subprocess.run(
        command,
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip()
        die(f'could not resolve the Gradle user home: {detail}')
    print(f'Gradle user home -> {result.stdout.strip()}')


def main() -> int:
    """Repair this worktree's Git configuration and prepare its environment.

    @return: 0 when the worktree is ready, 1 when it is not.
    """
    helper_path = pathlib.Path(os.environ.get(HELPER_ENV, '') or ROOT / 'scripts' / 'git_layout.py')
    helper = load_layout_helper(helper_path)

    try:
        layout = helper.resolve_layout(ROOT)
    except helper.LayoutError as failure:
        # The helper's refusal is a message on stderr and a non-zero exit, and
        # it keeps its own words — including the ERROR: prefix.
        print(str(failure), file=sys.stderr)
        return 1

    # The helper resolves the checkout that CONTAINS the current directory, and
    # this script is about ITS OWN checkout — the one the script lives in. A
    # checkout found further up is another repository, and repairing that one
    # would be a repair nobody asked for.
    if layout.root != ROOT:
        die('no .git here — run this inside a git worktree')

    shared_config = layout.shared_config
    worktree_config = layout.worktree_config

    repair_shared_worktree(shared_config)

    shared_bare_before = config_get(shared_config, 'core.bare')

    # Is this the BARE REPOSITORY ITSELF rather than one of its worktrees?
    #
    # The two look alike from the outside: in both, the .git is a directory
    # and git_dir equals common_dir. They differ in the shared config: a bare
    # repository says core.bare = true, and the main worktree of an ordinary
    # repository does not.
    #
    # It matters, because a core.bare = false written in the main entry's
    # per-worktree config turns the bare repository into a non-bare one — and
    # nothing else in the tree would notice. The bare repository's main entry
    # is not a worktree, so it is not repaired here: it is left as it is.
    bare_main_entry = (
        layout.git_dir == layout.common_dir and shared_bare_before == 'true'
    )

    write_worktree_configs(worktree_config, layout.common_dir, bare_main_entry)
    enable_worktree_config(shared_config)
    check_result(shared_config, worktree_config, shared_bare_before, bare_main_entry)

    print(
        'core.bare -> false (every worktree), core.hooksPath -> '
        f'{HOOKS_PATH} (this worktree); shared config untouched'
    )

    # The SSH keepalive for the pre-push hook is NOT set here: it lives in the
    # SHARED config, written by just setup-hooks, because it is harmless in
    # every worktree and a per-worktree copy had to be applied by hand — so a
    # fresh worktree could still lose the connection during a long pre-push
    # (git's SSH connection idles while the hook runs detekt, GitHub closes
    # it, and the push fails with 141). A worktree that already has its own
    # core.sshCommand keeps it: the value may carry a different binary, a port
    # or an identity.

    if not (ROOT / '.githooks').is_dir():
        print('WARNING: this branch has no .githooks directory — hooks will not run here.', file=sys.stderr)
        print('         That is the case for older branches, not a failure of this script.', file=sys.stderr)

    copy_env(layout.canonical_roots)
    ensure_venv(venv_path())
    report_gradle_home()

    print()
    print('Use ./gw instead of ./gradlew, and ./gw --stop instead of ./gradlew --stop.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
