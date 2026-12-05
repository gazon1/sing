#!/usr/bin/env python3
"""doctor.py — one call that says whether this checkout is sound.

Why this exists
---------------

The checkout is shared: one canonical clone, ~20 worktrees, all of them
writing into the SAME common .git/config. Any `git config` run from any of
them lands there — including a `git config` that a TEST runs inside a
throwaway repository, because a test that inherits GIT_DIR writes to
whatever GIT_DIR points at.

The damage is invisible until it is expensive:

  - `core.bare = true` makes every worktree of the clone a bare repository:
    `git status` refuses, `git diff` refuses, and the tree cannot be judged;
  - a lost `core.hooksPath` means git silently runs NO hooks — the pre-push
    verdict does not happen, and nothing says so;
  - a lost or replaced `core.sshCommand` takes the keepalive with it, and
    the push dies with 141 after the hook already said the tree was clean.

Each of these was diagnosed from scratch, three times, because the symptom
(a push that sends nothing, a commit that refuses) does not name the cause.
This script answers "is this checkout sound?" in one call.

The invariants are deliberately few, and each one is a value whose absence
or wrongness has already cost a session:

  1. the checkout is not bare;
  2. core.hooksPath, when set, is the relative path the repository declares
     (config/checkout-invariants.json) and points at a directory that HOLDS
     the hooks (git runs no hooks at all when the path does not exist);
  3. core.sshCommand, when set, carries the keepalive;
  4. the remote is configured;
  5. the Gradle wrapper is private per worktree (./gw), so one worktree's
     `./gradlew --stop` cannot kill another's daemons;
  6. the gate tooling serves this checkout — the gate CLI is an editable
     install of scripts/src/, so an install that serves another checkout
     measures that tree and reports the verdict as this one's.

Exit code: 0 when every invariant holds, 1 when at least one does not.
`--fix` repairs the two that are safe to repair (bare, hooksPath) and only
when the target is known to exist. It never touches core.sshCommand when a
value is already there: a configured value may carry a different binary, a
port or an identity, and overwriting it would break the push in a way
nobody would read as this.

WHERE THE REPAIRS ARE WRITTEN — per worktree, never the shared config

Every repair lands in THIS worktree's own `config.worktree`, written with
`git config --file <that file>`. The shared config (the common dir's
`config`) is never written: it belongs to every worktree of the clone at
once, so a repair written there is a repair applied to twenty checkouts,
none of which asked for it.

That is not a style preference; it is the difference between a repair and
the damage the doctor exists to prevent:

  - a `core.hooksPath` written into the shared config makes every worktree
    run ONE checkout's hooks — the very thing scripts/setup-worktree.py
    exists to prevent (ADR: the hooks of a checkout you are not working in);
  - a `core.bare = false` written into the shared config un-bares the
    repository for every worktree at once (ADR
    `docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md`);
  - and an ABSOLUTE `core.hooksPath` is wrong by construction: it is right in
    exactly one checkout. The repository declares the RELATIVE `.githooks`,
    and the doctor reads that declaration instead of inventing a value — one
    declaration, two readers (a gate and a doctor that disagree are two
    policies).

`--file` writes exactly the file it is given: no repository is resolved, the
destination is this script's decision rather than Git's, and the shared
config cannot be written by accident. `scripts/setup-worktree.py` uses the
same mechanism for the same reason, and both scripts resolve the git dir,
the common dir and the per-worktree config file the same way — through
scripts/git_layout.py, WITHOUT Git: a bare worktree answers no questions.

The bare repository ITSELF is never un-bared: a `core.bare = false` in the
main entry of a bare repository turns that repository into a non-bare one,
and nothing else in the tree would notice. The doctor says so instead.

See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
"""

from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import subprocess
import sys
from collections.abc import Callable, Mapping, Sequence
from datetime import datetime
from functools import partial

#: The variables git exports to a hook it runs.
#:
#: A doctor started inside a hook would then judge the repository the hook is
#: about instead of the checkout it stands in — the gates scrub the same names
#: (sgate.gatekit.gitenv.tree_env).
HOOK_ENV_NAMES = ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_COMMON_DIR', 'GIT_INDEX_FILE')

#: The hooks path the repository declares when the declaration is unreadable.
DEFAULT_HOOKS_PATH = '.githooks'

#: The marker that says the SSH command carries its keepalive.
KEEPALIVE_MARKER = 'ServerAliveInterval'

#: The name of the file the declaration lives in, under `config/`.
DECLARATION_NAME = 'checkout-invariants.json'

#: How a command is run: the command and its arguments in, the finished
#: process out. The doctor takes the runner as an argument, so a test can
#: answer for git instead of running it.
Runner = Callable[[Sequence[str], pathlib.Path | None], 'subprocess.CompletedProcess[str]']

#: How a line of the report is written.
Writer = Callable[[str], None]

#: What `--help` prints.
USAGE = """usage: scripts/doctor.py [--fix]

    scripts/doctor.py          diagnose: print every invariant and its verdict
    scripts/doctor.py --fix    diagnose, then repair what can be repaired safely
"""


def run_command(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
    env: Mapping[str, str] | None = None,
) -> 'subprocess.CompletedProcess[str]':
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @param env the environment to run it with; the process environment by default.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=str(cwd) if cwd else None,
        env=dict(env) if env is not None else None,
        capture_output=True,
        text=True,
        check=False,
    )


def clean_env(env: Mapping[str, str] | None = None) -> dict[str, str]:
    """The environment without the variables git exports to a hook.

    @param env the environment to scrub; the process environment by default.
    @return the scrubbed environment.
    """
    source = os.environ if env is None else env
    return {name: value for name, value in source.items() if name not in HOOK_ENV_NAMES}


def current_dir() -> str:
    """The directory the doctor was started in, as the shell spelled it.

    @return: the logical working directory.
    """
    return os.environ.get('PWD') or str(pathlib.Path.cwd())


def resolved_path(path: pathlib.Path | str) -> str:
    """The physical path of a path: symlinks resolved.

    Two answers to "where is this checkout?" that differ by a symlink are the
    same checkout, and a comparison that says otherwise reports a difference
    that is not there.

    @param path the path to resolve.
    @return the physical path, as a string.
    """
    return os.path.realpath(str(path))


def read_json_string(path: pathlib.Path, key: str) -> str:
    """A string value out of a JSON file.

    @param path the JSON file.
    @param key the key to read.
    @return the value, or an empty string when the file is unreadable or the
        value is not a string.
    """
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
    except (OSError, ValueError):
        return ''
    value = data.get(key) if isinstance(data, dict) else None
    return value if isinstance(value, str) else ''


def load_layout_helper(helper: pathlib.Path):
    """Load the layout helper as a module.

    The helper is a file of this checkout, and the checkout may be a bare
    repository whose `scripts/` is not a directory — GIT_LAYOUT_HELPER
    names the helper in that case. It is imported by path rather than by
    name, because the doctor may run from a checkout that is not this one.

    @param helper the helper file.
    @return the loaded module.
    @raises ImportError when the helper cannot be loaded at all.
    """
    spec = importlib.util.spec_from_file_location('doctor_git_layout', helper)
    if spec is None or spec.loader is None:
        raise ImportError(f'the layout helper cannot be loaded: {helper}')
    module = importlib.util.module_from_spec(spec)
    # The module is registered before it runs: the helper declares a frozen
    # dataclass, and a dataclass asks `sys.modules` for its own module while
    # it is being built.
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


class Doctor:
    """The diagnosis of one checkout.

    The layout is the checkout's own; the runner is how git is asked, so a
    test can answer for it. Everything else — the invariants, the repairs and
    the wording — is the same in both.

    @param layout the resolved layout of the checkout to judge.
    @param runner how a command is run.
    @param env the environment the commands run in.
    @param out how a line of the report is written.
    @param fix whether the safe repairs are made.
    @param script_root the checkout this script belongs to; it carries the
        fallback copy of the declaration.
    """

    def __init__(
        self,
        layout,
        runner: Runner,
        env: Mapping[str, str] | None = None,
        out: Writer | None = None,
        fix: bool = False,
        script_root: pathlib.Path | None = None,
    ) -> None:
        """Remember how this run is made.

        @param layout the resolved layout of the checkout to judge.
        @param runner how a command is run.
        @param env the environment the commands run in.
        @param out how a line of the report is written.
        @param fix whether the safe repairs are made.
        @param script_root the checkout this script belongs to.
        """
        self.layout = layout
        self.runner = runner
        self.env = dict(env) if env is not None else clean_env()
        self.out: Writer = out if out is not None else (lambda line: print(line))
        self.fix = fix
        self.script_root = script_root if script_root is not None else layout.root
        self.problems = 0

    # ── the report ───────────────────────────────────────────────────────────

    def ok(self, what: str, detail: str = '') -> None:
        """Report an invariant that holds.

        @param what the invariant.
        @param detail what the verdict says about it.
        """
        self.out(f'  OK    {what:<28} {detail}')

    def bad(self, what: str, detail: str = '') -> None:
        """Report an invariant that does not hold.

        @param what the invariant.
        @param detail what the verdict says about it.
        """
        self.out(f'  BROKEN {what:<27} {detail}')
        self.problems += 1

    def info(self, what: str, detail: str = '') -> None:
        """Report a remark, not an invariant.

        @param what the remark.
        @param detail what the remark says.
        """
        self.out(f'  INFO   {what:<28} {detail}')

    # ── the configuration ────────────────────────────────────────────────────

    def config_get(self, key: str) -> str:
        """The effective value of a config key, as git reads it.

        @param key the config key.
        @return the value, or an empty string when it is not set.
        """
        result = self.runner(['git', 'config', '--get', key], self.layout.root)
        return result.stdout.strip()

    def file_config_get(self, config_file: pathlib.Path, key: str) -> str:
        """The value of a config key in one config file.

        @param config_file the config file.
        @param key the config key.
        @return the value, or an empty string when it is not set.
        """
        result = self.runner(
            ['git', 'config', '--file', str(config_file), '--get', key], self.layout.root
        )
        return result.stdout.strip()

    def read_config(self, key: str, worktree_config_on: str) -> str:
        """The effective value, in the order Git reads them.

        @param key the config key.
        @param worktree_config_on whether `extensions.worktreeConfig` is on.
        @return the value, or an empty string when it is not set anywhere.
        """
        value = self.config_get(key)
        if not value:
            worktree_config = pathlib.Path(self.layout.worktree_config)
            if worktree_config_on == 'true' and worktree_config.is_file():
                value = self.file_config_get(worktree_config, key)
            if not value:
                value = self.file_config_get(pathlib.Path(self.layout.shared_config), key)
        return value

    def write_worktree_config(self, key: str, value: str) -> bool:
        """Write a value into THIS worktree's own config.

        `--file` writes exactly the file it is given: no repository is
        resolved, no shared config is reachable, and a worktree that Git
        considers bare cannot redirect the write somewhere else.

        @param key the config key.
        @param value the value to write.
        @return True when git accepted the write.
        """
        worktree_config = pathlib.Path(self.layout.worktree_config)
        try:
            worktree_config.parent.mkdir(parents=True, exist_ok=True)
        except OSError:
            pass
        result = self.runner(
            ['git', 'config', '--file', str(worktree_config), key, value], self.layout.root
        )
        return result.returncode == 0

    def note_inert_worktree_config(self) -> None:
        """Say that a per-worktree config is inert until the switch is on.

        `extensions.worktreeConfig` is repo-wide: it is the switch that
        makes the per-worktree config visible to Git at all. Until it is on,
        a `config.worktree` is inert — and a repair written into an inert
        file is not a repair.
        """
        self.out(
            '        NOTE: extensions.worktreeConfig is off — a per-worktree config is '
            'inert until it is on;'
        )
        self.out(
            '              scripts/setup-worktree.py enables it, in the order that keeps '
            'every worktree working.'
        )

    # ── the invariants ───────────────────────────────────────────────────────

    def declared_hooks_path(self) -> str:
        """The hooks path this repository declares.

        The declaration belongs to the repository, so the checkout's own copy
        comes first; the copy that ships with this script is the fallback for
        a checkout that does not have one.

        @return the declared hooks path, relative to the repository root.
        """
        for candidate in (
            pathlib.Path(self.layout.root) / 'config' / DECLARATION_NAME,
            self.script_root / 'config' / DECLARATION_NAME,
        ):
            if not candidate.is_file():
                continue
            value = read_json_string(candidate, 'hooks_path')
            if value:
                return value
        return DEFAULT_HOOKS_PATH

    def resolve_against_root(self, path: str) -> str:
        """A relative hooks path as git resolves it.

        A relative hooks path is resolved by Git against the top level of the
        work tree — never against the directory the doctor happens to run in.

        @param path the configured path.
        @return the absolute path.
        """
        if path.startswith('/'):
            return path
        return f'{self.layout.root}/{path}'

    def check_bare(self, worktree_config_on: str) -> None:
        """Report whether the checkout is bare, and repair it when it is safe.

        @param worktree_config_on whether `extensions.worktreeConfig` is on.
        """
        result = self.runner(['git', 'rev-parse', '--is-bare-repository'], self.layout.root)
        # `unknown` when git refused to answer — the checkout is then judged
        # by the configuration, which is the only thing that can answer.
        bare = result.stdout.strip() or 'unknown'
        if bare not in ('true', 'false'):
            bare_value = self.read_config('core.bare', worktree_config_on)
            if bare_value in ('true', 'false'):
                bare = bare_value

        # Is this the BARE REPOSITORY ITSELF rather than one of its worktrees?
        #
        # The two look alike from the outside: in both, the shared config says
        # `core.bare = true` and the git dir equals the common dir. They differ in one
        # thing — a bare repository IS its git dir (it holds HEAD, objects and refs,
        # and no `.git` inside it), while an ordinary checkout that somebody broke has
        # a `.git` directory inside it. That is the difference between "this is a bare
        # repository, leave its flag alone" and "this is a checkout whose core.bare
        # was corrupted, and it is repairable". The helper resolved which of the two
        # this is: GIT_LAYOUT_ROOT_IS_GIT_DIR is true for the bare repository itself.
        shared_bare = self.file_config_get(pathlib.Path(self.layout.shared_config), 'core.bare')
        is_bare_main_entry = (
            str(self.layout.git_dir) == str(self.layout.common_dir)
            and shared_bare == 'true'
            and bool(self.layout.root_is_git_dir)
        )

        if bare == 'false':
            self.ok('not bare')
        elif is_bare_main_entry:
            self.bad(
                'not bare',
                'core.bare=true — this is the bare repository ITSELF, not a worktree of '
                'it; the bare flag is left alone (a core.bare=false here would turn the '
                'bare repository into a non-bare one, and nothing else would notice)',
            )
        else:
            self.bad('not bare', f'core.bare={bare} — every command in this checkout will refuse')
            if self.fix:
                if self.write_worktree_config('core.bare', 'false'):
                    self.out(
                        '        written: core.bare=false (in '
                        f'{self.layout.worktree_config} — the shared config is untouched)'
                    )
                    if worktree_config_on != 'true':
                        self.note_inert_worktree_config()
                else:
                    self.out(
                        '        NOT fixed: git refused the write to '
                        f'{self.layout.worktree_config}'
                    )

    def check_hooks(self, worktree_config_on: str) -> None:
        """Report where the hooks are, and repair the path when it is safe.

        @param worktree_config_on whether `extensions.worktreeConfig` is on.
        """
        expected_hooks = self.declared_hooks_path()
        hooks_path = self.read_config('core.hooksPath', worktree_config_on)
        broken = False
        if not hooks_path:
            self.bad(
                'core.hooksPath',
                'not set — git runs NO hooks (the pre-push verdict never happens)',
            )
            broken = True
        elif not self._is_executable(f'{self.resolve_against_root(hooks_path)}/pre-push'):
            self.bad(
                'core.hooksPath',
                f'{hooks_path} — no executable pre-push there (resolved against the '
                'repository root), so git runs no hooks',
            )
            broken = True
        elif hooks_path != expected_hooks:
            self.bad(
                'core.hooksPath',
                f'{hooks_path} — the declaration says {expected_hooks}, and only a '
                'relative value is right in every worktree',
            )
            broken = True
        else:
            self.ok('core.hooksPath', hooks_path)

        if broken and self.fix:
            expected_dir = self.resolve_against_root(expected_hooks)
            if self._is_executable(f'{expected_dir}/pre-push'):
                if self.write_worktree_config('core.hooksPath', expected_hooks):
                    self.out(
                        f'        written: core.hooksPath={expected_hooks} (in '
                        f'{self.layout.worktree_config} — the shared config is untouched)'
                    )
                    if worktree_config_on != 'true':
                        self.note_inert_worktree_config()
                else:
                    self.out(
                        '        NOT fixed: git refused the write to '
                        f'{self.layout.worktree_config}'
                    )
            else:
                self.out(
                    f'        NOT fixed: {expected_dir} holds no executable pre-push — '
                    'there is nothing safe to point at'
                )

    def check_ssh_command(self, worktree_config_on: str) -> None:
        """Report whether the SSH command carries the keepalive.

        @param worktree_config_on whether `extensions.worktreeConfig` is on.
        """
        ssh_command = self.read_config('core.sshCommand', worktree_config_on)
        if not ssh_command:
            self.bad(
                'core.sshCommand',
                'not set — a long pre-push can lose the connection (141)',
            )
        elif KEEPALIVE_MARKER in ssh_command:
            self.ok('core.sshCommand', ssh_command)
        else:
            self.bad(
                'core.sshCommand',
                f'{ssh_command} — no {KEEPALIVE_MARKER}, so the keepalive is gone',
            )

    def check_remote(self) -> None:
        """Report whether the remote is there."""
        result = self.runner(['git', 'remote', 'get-url', 'origin'], self.layout.root)
        remote_url = result.stdout.strip()
        if not remote_url:
            self.bad('remote origin', 'not configured — pushes have nowhere to go')
        else:
            self.ok('remote origin', remote_url)

    def check_gradle_home(self) -> None:
        """Report whether the Gradle wrapper is private to this worktree."""
        wrapper = pathlib.Path(self.layout.root) / 'gw'
        if self._is_executable(wrapper):
            self.ok('private Gradle home', str(wrapper))
        else:
            self.bad('private Gradle home', f'{wrapper} is missing or not executable')

    def check_gate_tooling(self) -> None:
        """Report whether the gate tooling serves this checkout.

        The gate suite is an editable install of this repository's
        `scripts/src`, so the install belongs to whichever checkout ran the
        installer LAST. A gate run through a foreign install measures THAT
        tree: every finding it produces is about a repository nobody is
        working on, and the verdict is reported as this checkout's. The
        symptom names neither the cause nor the checkout — that is why the
        question needs an instrument.

        The answer is asked of the tooling, not guessed from the PATH: `sgate
        whereami` prints the checkout the running package belongs to, and the
        package knows where its own files are and nothing else.

        The tooling asked is the one NAMED AFTER this checkout — the installer
        names the venv after the checkout for exactly this reason, and refuses
        to take over a venv that serves another one. The name is not the
        checkout, though: two checkouts of the same repository can share a
        directory name (this machine has two "jellyfish"), and then the venv
        named after one of them serves the other. That is the case this
        invariant exists to catch, and it is invisible until the tooling is
        asked.

        Nothing here is repaired by `--fix`. Taking the tooling over from
        another checkout is a decision about somebody else's environment — the
        installer refuses it for the same reason — and a doctor that took it
        over would change what another checkout's gates measure.

        The `sgate` on PATH is reported, but not judged: it is the shell's
        business, and a checkout is not broken because a different shell points
        elsewhere. The preflight (`scripts/ci/preflight-gate-tools.py`) is what
        fails on a foreign install; the doctor says whose tooling this
        checkout has.
        """
        root = pathlib.Path(self.layout.root)
        home = self.env.get('HOME') or str(pathlib.Path.home())
        venv = pathlib.Path(
            self.env.get('SINGULARITY_TOOLS_VENV')
            or f'{home}/.venvs/singularity-todo-{root.name}'
        )
        gate_sgate = venv / 'bin' / 'sgate'
        if not self._is_executable(gate_sgate):
            self.bad(
                'gate tooling',
                f'this checkout has no gate tooling of its own ({venv}) — install it '
                f"with 'bash scripts/ci/setup-local-tools.py' and put {venv}/bin on PATH",
            )
        else:
            result = self.runner([str(gate_sgate), 'whereami'], root)
            gate_root = result.stdout.strip()
            if not gate_root:
                self.bad(
                    'gate tooling',
                    f'{gate_sgate} cannot say which checkout it serves — the answer is '
                    'not guessable from the outside',
                )
            elif resolved_path(gate_root) != resolved_path(root):
                self.bad(
                    'gate tooling',
                    f'{gate_sgate} serves {gate_root}, not this checkout — a gate run '
                    'through it measures that tree',
                )
            else:
                self.ok('gate tooling', f'{gate_sgate} — serves this checkout')

        sgate_on_path = shutil.which('sgate', path=self.env.get('PATH'))
        if not sgate_on_path:
            self.info(
                'sgate on PATH',
                "not on PATH — the gates run through ./sg, which binds this checkout's "
                'own package',
            )
        else:
            self.info('sgate on PATH', sgate_on_path)

    def check_rtk(self) -> None:
        """Report whether the agent's Bash goes through rtk.

        Not an invariant of the repository but of the machine: the runtime
        rewrites an agent's Bash call into its rtk equivalent before it runs,
        so the compact output is what reaches the context. The hook lives in
        the runtime's plugin directory, not here, so a machine without it is a
        machine whose agents pay full price for every command — worth saying,
        not worth failing over.
        """
        home = self.env.get('HOME') or str(pathlib.Path.home())
        hooks = pathlib.Path(
            self.env.get('RTK_HOOKS') or f'{home}/.minimax/plugins/rtk/hooks/hooks.json'
        )
        if hooks.is_file() and '"PreToolUse"' in hooks.read_text(
            encoding='utf-8', errors='replace'
        ):
            self.ok('rtk for Bash', str(hooks))
        else:
            self.info('rtk for Bash', f'not installed ({hooks}) — Bash output is not compressed')

    # ── the run ──────────────────────────────────────────────────────────────

    def run(self) -> int:
        """Judge the checkout and report the verdict.

        @return: 0 when every invariant holds, 1 when at least one does not.
        """
        root = pathlib.Path(self.layout.root)
        self.out(f'=== checkout doctor: {root} ===')
        self.out(f'  git dir:     {self.layout.git_dir}')
        self.out(f'  common dir:  {self.layout.common_dir}')
        self.out(f'  main root:   {self.layout.main_root}')
        self.out(
            f'  config:      {self.layout.shared_config} (last written '
            f'{self._mtime(pathlib.Path(self.layout.shared_config))})'
        )
        self.out(f'  worktree:    {self.layout.worktree_config}')
        self.out('')

        worktree_config_on = self.file_config_get(
            pathlib.Path(self.layout.shared_config), 'extensions.worktreeConfig'
        )

        self.check_bare(worktree_config_on)
        self.check_hooks(worktree_config_on)
        self.check_ssh_command(worktree_config_on)
        self.check_remote()
        self.check_gradle_home()
        self.check_gate_tooling()
        self.check_rtk()

        if worktree_config_on != 'true':
            self.info(
                'worktree config',
                'extensions.worktreeConfig is off — the repairs above land in a file Git '
                'does not read yet',
            )

        self.out('')
        self.out(f'  worktrees: {self._worktree_count()}')
        self.out(f'  branch:    {self._branch()}')
        self.out(f'  upstream:  {self._upstream()}')

        self.out('')
        if self.problems == 0:
            self.out('checkout doctor: every invariant holds')
            return 0

        self.out(
            f'checkout doctor: {self.problems} broken invariant(s) — the lines above '
            'say which'
        )
        if not self.fix:
            self.out(
                "  (run 'scripts/doctor.py --fix' to repair the ones that are safe to "
                'repair)'
            )
        return 1

    # ── small helpers ────────────────────────────────────────────────────────

    @staticmethod
    def _is_executable(path: pathlib.Path | str) -> bool:
        """Whether a path is an executable file.

        @param path the path to look at.
        @return True when the path is an executable file.
        """
        candidate = pathlib.Path(path)
        return candidate.is_file() and os.access(candidate, os.X_OK)

    @staticmethod
    def _mtime(path: pathlib.Path) -> str:
        """The moment a file was last written, to the second.

        @param path the file.
        @return the timestamp, or an empty string when it cannot be read.
        """
        try:
            stamp = pathlib.Path(path).stat().st_mtime
        except OSError:
            return ''
        return datetime.fromtimestamp(stamp).strftime('%Y-%m-%d %H:%M:%S')

    def _worktree_count(self) -> int:
        """How many worktrees the repository has."""
        result = self.runner(['git', 'worktree', 'list'], self.layout.root)
        return len([line for line in result.stdout.splitlines() if line.strip()])

    def _branch(self) -> str:
        """The branch the checkout stands on."""
        result = self.runner(['git', 'rev-parse', '--abbrev-ref', 'HEAD'], self.layout.root)
        return result.stdout.strip() or 'unknown'

    def _upstream(self) -> str:
        """The upstream of the current branch."""
        result = self.runner(
            ['git', 'rev-parse', '--abbrev-ref', '--symbolic-full-name', '@{upstream}'],
            self.layout.root,
        )
        return result.stdout.strip() or 'none'


def report_no_repository(out: Writer | None = None) -> int:
    """Report the refusal of the layout helper as the broken invariant it is.

    @param out how a line of the report is written.
    @return: 1 — a checkout that cannot be resolved is not sound.
    """
    write: Writer = out if out is not None else (lambda line: print(line))
    write(f'=== checkout doctor: {current_dir()} ===')
    write('')
    write(f'  BROKEN {"repository":<27} no git repository here — the doctor judges a checkout')
    write('')
    write('checkout doctor: 1 broken invariant(s) — the lines above say which')
    return 1


def main(argv: Sequence[str] | None = None) -> int:
    """Judge the checkout the doctor stands in.

    @param argv the command-line arguments; `sys.argv[1:]` by default.
    @return: 0 when every invariant holds, 1 when at least one does not, 2 when
        the arguments are not understood.
    """
    arguments = list(sys.argv[1:] if argv is None else argv)
    fix = False
    for argument in arguments:
        if argument == '--fix':
            fix = True
        elif argument in ('-h', '--help'):
            # The shell version printed its own header comment; the rationale
            # lives in the module docstring now, so that is what is printed.
            print(USAGE, end='')
            print(__doc__ or '', end='')
            return 0
        else:
            print(f'unknown argument: {argument}', file=sys.stderr)
            return 2

    # Git exports these to a hook it runs. A doctor started inside a hook
    # would then judge the repository the hook is about instead of the checkout
    # it stands in — the gates scrub the same names.
    for name in HOOK_ENV_NAMES:
        os.environ.pop(name, None)

    script_root = pathlib.Path(__file__).resolve().parent.parent
    helper = pathlib.Path(
        os.environ.get('GIT_LAYOUT_HELPER')
        or pathlib.Path(__file__).resolve().parent / 'git_layout.py'
    )
    if not helper.is_file():
        print(f'checkout doctor: the layout helper is missing: {helper}', file=sys.stderr)
        return 1

    env = clean_env()
    runner: Runner = partial(run_command, env=env)

    try:
        module = load_layout_helper(helper)
        layout = module.resolve_layout(None)
    except Exception as failure:  # noqa: BLE001 — a refusal is any failure here
        print(str(failure), file=sys.stderr)
        return report_no_repository()

    doctor = Doctor(
        layout=layout,
        runner=runner,
        env=env,
        fix=fix,
        script_root=script_root,
    )
    return doctor.run()


if __name__ == '__main__':
    raise SystemExit(main())
