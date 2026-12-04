#!/usr/bin/env python3
"""pre-push-hook.py — the pre-push hook, in Python.

The hook used to be 1561 lines of Bash. It grew the way shell grows: one block
per gate, one workaround per environment, and a policy that only the shell could
express. Bash is hard to unit-test once it holds branching, parsing and
orchestration, and this hook held all three — the only thing that tested it was
the hook itself, running inside a real `git push`.

This module is the hook. The entry point git runs is `.githooks/pre-push`, a
few lines that load this file and call `main()`.

What the hook does, in one paragraph
-----------------------------------
It judges the tree that is being PUSHED, not the checked-out worktree: every
pushed ref is checked out into a throwaway detached worktree, the structural
gates run there, and the detekt verdict is taken about the same tree. A push of
a tree nobody had in front of them is therefore judged by the tree that goes
out, in both directions — a violation that is only in the worktree is not
reported against a tree nobody pushed, and a violation that IS in the pushed
tree is not missed because the worktree happens to be clean.

What it does NOT do
--------------------
The full Gradle test suite runs in CI, not here. Pre-push must be fast enough
to run on every push without making people reach for `--no-verify`.

The git environment
-------------------
Git hands a hook the environment it runs in, and the part that matters is
GIT_DIR: it points at the worktree the push was made from. Every command that
runs INSIDE the tree being pushed therefore drops those variables first — see
`scripts/src/sgate/gatekit/gitenv.py`, which owns the list of names, and
`scripts/gitenv_loader.py`, which reaches it by path when the package is out
of reach. Without the drop, git reads the original worktree's index there: a
test that shells out to git fails with "git add: exit status 128", and a
`git config` in a test's temporary repository writes into the repository the
hook runs in — a checkout shared by ~20 worktrees.

The gates
---------
The gates this hook runs are declared once, in
`scripts/src/sgate/gatekit/pre_push.py`, and read from there: the hook names
no gate, so a gate added to the declaration is a gate the hook runs and a gate
the fixture that drives this hook stubs. A declaration that cannot be read
fails the push — a hook that ran no gate and said OK would turn "not checked"
into "checked and green".

ADR: `docs/decisions/2026-12-04-the-pre-push-hook-is-python.md`.
"""

from __future__ import annotations

import datetime
import importlib.util
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile

#: The sha git uses for "this ref does not exist" — a deleted remote ref, or a
#: ref that is about to be created.
ZERO_SHA = '0' * 40

#: The exit code that says "no test ran". `unittest` answers with it, and
#: `scripts/run-gate-tests.py` carries the same number as its own
#: `NO_TESTS_RAN`. It is the absence of a measurement, not a failure of the
#: tree: a module that holds no test cases cannot fail, and a push must not be
#: blocked by one.
NO_TESTS_RAN = 5

#: The name of the file the hook's git environment is read from. The module is
#: loaded by path — the tree being pushed may carry the file and not the
#: package around it.
GITENV_LOADER = 'scripts/gitenv_loader.py'

#: The declaration of the gates the hook runs, read by path for the same
#: reason.
PRE_PUSH_DECLARATION = 'scripts/src/sgate/gatekit/pre_push.py'

#: The tool that compares two answers about the same tree. It is not a gate —
#: it judges nothing about the tree — so it is not a step.
RATCHET_TOOL = 'scripts/pre-push-ratchet.py'

#: The tool that says which modules the change reaches, and what detekt says
#: about them. It decides, and the hook prints.
VERDICT_TOOL = 'scripts/pre-push-verdict.py'

#: The tool that asks GitHub what it thinks of the commit being pushed.
CI_VERDICT_TOOL = 'scripts/ci-verdict.py'

#: The runner of the gate suite's own tests.
GATE_TEST_RUNNER = 'scripts/run-gate-tests.py'


class PushRef:
    """One ref in the push, as git described it on stdin."""

    def __init__(self, local_ref: str, local_sha: str, remote_ref: str, remote_sha: str):
        self.local_ref = local_ref
        self.local_sha = local_sha
        self.remote_ref = remote_ref
        self.remote_sha = remote_sha
        #: The throwaway worktree the pushed tree was checked out into, and the
        #: commit the push is measured against. Both are empty until the hook
        #: has resolved them.
        self.tree = ''
        self.base = ''


class Hook:
    """The pre-push hook, as a program."""

    def __init__(self, argv: list[str], stdin: str = ''):
        self.argv = argv
        self.stdin = stdin
        # Git passes the remote it pushes to as the first argument, and that
        # remote's url as the second. The remote is named `origin` by
        # convention and by most clones, but nothing guarantees it: `git push
        # fork main` pushes to `fork`, and a question about `origin` would
        # then be about another repository.
        self.push_remote = argv[0] if argv else 'origin'
        self.repo_root = ''
        self.current_branch = ''
        self.heavy_wrapper: list[str] = []
        self.refs: list[PushRef] = []
        self.tmp_root = ''
        self.temp_worktrees: list[str] = []
        self.promise_out = ''
        self.touched_md_file = ''
        self.temp_files: list[str] = []
        self.gates_failed = False
        self.detekt_failed = False
        self.detekt_judged = 0
        self.detekt_nothing = 0
        self.nothing_reasons: list[str] = []
        self.judged_modules: list[str] = []
        self.judged_shas: set[str] = set()

    # ── plumbing ────────────────────────────────────────────────────────

    def run(self, cmd: list[str], cwd: str | None = None, env: dict[str, str] | None = None,
            check: bool = False) -> subprocess.CompletedProcess:
        """Run a command and return the result — the shell's `set -e` in Python."""
        result = subprocess.run(
            cmd,
            cwd=cwd,
            env=env,
            capture_output=True,
            text=True,
        )
        if check and result.returncode != 0:
            raise CommandFailed(cmd, result)
        return result

    def git(self, args: list[str], cwd: str | None = None, check: bool = False,
            env: dict[str, str] | None = None) -> subprocess.CompletedProcess:
        return self.run(['git', *args], cwd=cwd, env=env, check=check)

    def git_text(self, args: list[str], cwd: str | None = None) -> str:
        return self.git(args, cwd=cwd).stdout.strip()

    def tree_env(self, extra: dict[str, str] | None = None) -> dict[str, str]:
        """An environment in which git means the repository it discovers.

        The names are not written down here — the module that owns them is
        loaded by path, so the hook, the gates and the tests cannot disagree
        about them.
        """
        env = self.gitenv.tree_env()
        if extra:
            env.update(extra)
        return env

    def say(self, text: str = '') -> None:
        print(text)

    # ── the run ─────────────────────────────────────────────────────────

    def execute(self) -> int:
        self.repo_root = self.git_text(['rev-parse', '--show-toplevel'])
        if not self.repo_root:
            self.say('')
            self.say('pre-push FAILED — the repository root could not be resolved.')
            return 1
        os.chdir(self.repo_root)
        self.current_branch = self.git_text(['rev-parse', '--abbrev-ref', 'HEAD'])
        self.heavy_wrapper = self.detect_heavy()
        self.load_gitenv()
        self.read_refs()
        self.reap_stale_temp_worktrees()
        try:
            self.run_gates()
            if self.gates_failed:
                self.say('')
                self.say('=== Pre-push FAILED — structural gates ===')
                return 1
            self.say('')
            self.say('=== Structural gates OK (against the pushed tree; a rule the pushed tree')
            self.say('    does not have is skipped, not checked) ===')
            self.say('')
            self.run_detekt_verdict()
            if self.detekt_failed:
                self.say('')
                self.say('=== Pre-push FAILED — detekt verdict ===')
                return 1
        finally:
            # The worktrees live until the verdict has been taken: the verdict
            # falls back to the pushed tree when the worktree holds something
            # else, and a tree that is gone answers nothing.
            self.cleanup()
        self.say('')
        if self.detekt_judged == 0 and self.detekt_nothing == 0:
            self.say('detekt verdict: not taken — nothing was pushed to judge')
        elif self.detekt_judged == 0:
            self.say('detekt verdict: not taken — '
                     + (('; '.join(self.nothing_reasons))
                        if self.nothing_reasons
                        else 'the verdict script did not say why it took none'))
        else:
            self.say('detekt verdict: the pushed tree carries no finding of its own, '
                     'for the modules the change can affect')
            self.say('detekt coverage: CI judges the modules its own list names (that list is '
                     'hand-written); the hook judges the ones this change reaches')
            self.report_coverage_gap()
        self.say('')
        self.report_ci_verdict()
        self.say('')
        self.report_worktree_shortcut()
        self.say('=== Pre-push OK ===')
        return 0

    def detect_heavy(self) -> list[str]:
        """The wrapper the long commands run through, when it can run.

        `heavy` is installed through mise, and mise resolves a shim from the
        tree's own mise.toml — so a tree that does not declare it has no heavy,
        and the shim fails with "No version is set for shim: heavy". The
        wrapper is then not used at all and the command runs directly, which is
        what a machine without heavy does anyway.
        """
        if shutil.which('heavy') is None:
            return []
        if self.run(['heavy', '--version']).returncode != 0:
            return []
        return ['heavy', '--timeout', '600', '--on-timeout', 'run', '--']

    def load_gitenv(self) -> None:
        """The names git exports to a hook, read from the module that owns them."""
        loader = os.path.join(self.repo_root, GITENV_LOADER)
        if not os.path.isfile(loader):
            self.say('')
            self.say('pre-push FAILED — scripts/gitenv_loader.py is missing, and every step '
                     'below runs in')
            self.say('the tree being pushed with the git environment this hook inherited.')
            raise SystemExit(1)
        spec = importlib.util.spec_from_file_location('sgate_gitenv_loader', loader)
        if spec is None or spec.loader is None:
            raise SystemExit('pre-push FAILED — the git environment could not be loaded')
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.gitenv = module

    def read_refs(self) -> None:
        """The push description on stdin — read ONCE.

        One line per ref:

            local sha all zeros  → the remote ref is being DELETED. No tree is
                                  pushed, so there is nothing to validate.
            remote sha all zeros → the remote ref is new.

        A second read would find an empty stdin and silently validate nothing.
        """
        for line in self.stdin.splitlines():
            fields = line.split()
            if not fields:
                continue
            local_ref = fields[0]
            local_sha = fields[1] if len(fields) > 1 else ''
            remote_ref = fields[2] if len(fields) > 2 else ''
            remote_sha = fields[3] if len(fields) > 3 else ''
            if not local_sha:
                continue
            self.refs.append(PushRef(local_ref, local_sha, remote_ref, remote_sha))

    # ── throwaway worktrees ─────────────────────────────────────────────

    def new_temp_root(self) -> str:
        if not self.tmp_root:
            self.tmp_root = tempfile.mkdtemp(
                prefix='pre-push-gate-',
                dir=os.environ.get('TMPDIR') or '/tmp',
            )
            # An empty hooks dir: `git worktree add` fires the post-checkout
            # hook, which would regenerate DIGEST.md inside the throwaway tree.
            # The tree under validation must be the tree that is being pushed,
            # unchanged.
            os.makedirs(os.path.join(self.tmp_root, 'hooks'), exist_ok=True)
            # The owning pid, so a later run can tell a dead run's leftovers
            # from a live run's worktree.
            (pathlib.Path(self.tmp_root) / 'pid').write_text(str(os.getpid()), encoding='utf-8')
        return self.tmp_root

    def reap_stale_temp_worktrees(self) -> None:
        """The leftovers of DEAD runs.

        A hook that was SIGKILLed cannot run its trap, and a killed hook
        leaves its throwaway worktree registered in this repository's metadata.
        Left alone, those entries accumulate in `git worktree list` and in
        `.git/worktrees/`.

        A temp worktree whose owning pid is still alive belongs to a concurrent
        push — it is left alone: removing it would pull the ground from under
        that push.
        """
        listing = self.git_text(['worktree', 'list', '--porcelain'])
        for line in listing.splitlines():
            if not line.startswith('worktree '):
                continue
            tree_path = line[len('worktree '):]
            if '/pre-push-gate-' not in tree_path:
                continue
            root = os.path.dirname(tree_path)
            pid_text = ''
            try:
                pid_text = (pathlib.Path(root) / 'pid').read_text(encoding='utf-8').strip()
            except OSError:
                pid_text = ''
            if pid_text and self.process_alive(pid_text):
                continue
            self.say(f'pre-push: removing a stale temporary worktree from a killed run ({tree_path})')
            self.git(['worktree', 'remove', '--force', tree_path])
            shutil.rmtree(root, ignore_errors=True)
        self.git(['worktree', 'prune'])

    @staticmethod
    def process_alive(pid: str) -> bool:
        try:
            os.kill(int(pid), 0)
        except (OSError, ValueError):
            return False
        return True

    def checkout_pushed_tree(self, sha: str, slot: str) -> str:
        """A throwaway worktree holding the pushed sha.

        The result is returned rather than printed: a function that mixes a
        value and a message on one stream makes the caller guess which is
        which.

        The slot names the directory: a path that is already a registered
        worktree is refused by `git worktree add`, and a second ref must not
        inherit the first ref's tree.
        """
        resolved = self.git_text(['rev-parse', '--verify', '--quiet', f'{sha}^{{commit}}'])
        if not resolved:
            self.say(f'   !!! {sha} does not resolve to a commit in this repository')
            return ''
        root = self.new_temp_root()
        candidate = os.path.join(root, f'tree-{slot}')
        log = os.path.join(root, 'worktree-add.log')
        result = self.git(
            ['-c', f'core.hooksPath={os.path.join(root, "hooks")}',
             'worktree', 'add', '--detach', '--quiet', candidate, resolved],
        )
        try:
            log_text = result.stdout + result.stderr
        except Exception:  # pragma: no cover - defensive
            log_text = ''
        try:
            with open(log, 'w', encoding='utf-8') as handle:
                handle.write(log_text)
        except OSError:
            pass
        if result.returncode == 0:
            self.temp_worktrees.append(candidate)
            return candidate
        self.say(f'   !!! could not create a temporary worktree for {resolved[:8]}:')
        for line in log_text.splitlines():
            self.say(f'       {line}')
        return ''

    def resolve_base_commit(self, sha: str) -> str:
        """The commit the pushed branch forked from.

        A push is judged against what it CHANGES, not against what the
        repository already carries. The trunk's own findings are the trunk's
        business — CI judges the whole tree — and a hook that blocks on them
        blocks every push, forever, on somebody else's debt. So the base is the
        merge-base of the trunk and the pushed commit.

        `SGATE_BASE_REF` names the base when the caller knows better (a
        release line, a fork); the trunk's remote-tracking ref is the fallback,
        and `main` the last one. A push with no base at all is judged as if
        everything in the tree were new — the safe direction.
        """
        candidates = [
            os.environ.get('SGATE_BASE_REF', ''),
            f'refs/remotes/{self.push_remote}/main',
            'origin/main',
            'main',
        ]
        for candidate in candidates:
            if not candidate:
                continue
            resolved = self.git_text(['rev-parse', '--verify', '--quiet', f'{candidate}^{{commit}}'])
            if not resolved:
                continue
            base = self.git_text(['merge-base', resolved, sha])
            if base:
                return base
        return ''

    def cleanup(self) -> None:
        """Remove every throwaway worktree, on every exit path."""
        for tree in self.temp_worktrees:
            result = self.git(['worktree', 'remove', '--force', tree])
            if result.returncode != 0:
                shutil.rmtree(tree, ignore_errors=True)
        self.git(['worktree', 'prune'])
        if self.tmp_root:
            shutil.rmtree(self.tmp_root, ignore_errors=True)
        for path in [self.promise_out, self.touched_md_file, *self.temp_files]:
            if path:
                try:
                    os.unlink(path)
                except OSError:
                    pass

    # ── the structural gates ────────────────────────────────────────────

    def run_gates(self) -> None:
        self.say('=== Pre-push — structural gates (against the pushed tree) ===')
        if not self.refs:
            self.say('no refs in this push — nothing to validate')
        for index, ref in enumerate(self.refs):
            self.run_gates_for_ref(index, ref)

    def run_gates_for_ref(self, index: int, ref: PushRef) -> None:
        local_ref = ref.local_ref
        local_sha = ref.local_sha
        remote_ref = ref.remote_ref
        remote_sha = ref.remote_sha

        if local_sha == ZERO_SHA:
            self.say('')
            self.say(f'→ {local_ref} → {remote_ref} — deletion: no tree is pushed, skipped')
            return
        if remote_sha and local_sha == remote_sha:
            self.say('')
            self.say(f'→ {local_ref} → {remote_ref} — already up to date, skipped')
            return

        self.say('')
        self.say(f'→ {local_ref} → {remote_ref} @ {local_sha}')

        tree = self.checkout_pushed_tree(local_sha, str(index))
        ref.tree = tree
        if tree:
            self.say(f'   pushed tree checked out in a temporary worktree (detached at {local_sha[:8]})')
        else:
            self.say(f'   !!! FALLBACK — validating the CURRENT WORKTREE ({self.current_branch}) instead.')
            self.say('   !!! That is NOT the tree being pushed: this check does not cover the pushed content.')
            tree = self.repo_root

        base_commit = self.resolve_base_commit(local_sha)
        if base_commit == local_sha:
            base_commit = ''
            if remote_sha and remote_sha != ZERO_SHA:
                base_commit = self.git_text(['rev-parse', '--verify', '--quiet', f'{remote_sha}^{{commit}}'])
        ref.base = base_commit

        base_tree = ''
        if base_commit:
            base_tree = self.checkout_pushed_tree(base_commit, f'base-{index}')
            if base_tree:
                self.say(f'   base tree checked out in a temporary worktree (detached at {base_commit[:8]})')
            else:
                base_commit = ''
                ref.base = ''
        else:
            self.say('   no base could be resolved — every finding counts as this push’s own')

        touched = self.touched_files(ref, base_commit)
        touched_md = [path for path in touched if path.endswith('.md')]
        touched_kt = [path for path in touched if path.endswith(('.kt', '.kts'))]

        self.promise_out = tempfile.mkstemp(
            prefix='pre-push-promise-', dir=os.environ.get('TMPDIR') or '/tmp')[1]
        try:
            self.run_declared_gates(index, ref, tree, base_tree, base_commit,
                                    remote_sha, touched, touched_md, touched_kt)
        finally:
            self.promise_out = ''

        self.run_gate_suite_tests(index, ref, tree, base_tree, touched)
        self.run_easement(tree, local_ref)

    def touched_files(self, ref: PushRef, base_commit: str) -> list[str]:
        """The files this push carries.

        The files whose content on the remote differs from the files this push
        delivers.

        It used to be `git log --name-only` over the pushed commits, and that
        says nothing for a merge: git prints no files for a merge commit, so a
        push that merges the trunk carried NO files as far as the promise
        gates were concerned, and every one of them was skipped. The diff
        between the two trees says what the push delivers, merge or not.

        A branch the remote does not have yet is compared with the trunk it
        forked from: the trunk is already on the remote, so what is left is what
        the branch delivers.

        `core.quotePath=false` keeps a path with non-ASCII letters readable:
        the default escapes it (`"f/Caf\303\251.kt"`), and the escaped form
        matches no pattern the gates use — the file is in the push and no gate
        sees it.
        """
        if ref.remote_sha and ref.remote_sha != ZERO_SHA:
            touched = self.git_text(['-c', 'core.quotePath=false', 'diff', '--name-only',
                                     ref.remote_sha, ref.local_sha])
            if touched:
                return touched.splitlines()
        if base_commit:
            touched = self.git_text(['-c', 'core.quotePath=false', 'diff', '--name-only',
                                     base_commit, ref.local_sha])
            if touched:
                return touched.splitlines()
        # No tree to compare with: the whole history of the pushed commit is
        # what the push can carry. A gate that judges too much only costs
        # time, while a gate that judges too little lets a defect through.
        return self.promise_touched_files(ref.local_sha)

    def promise_touched_files(self, sha: str) -> list[str]:
        """The files the pushed commits carry.

        `git log --name-only` shows what each commit changed, and it says
        nothing about a MERGE commit: the diff of a merge is computed against
        its parents, and the plain log does not show it. A file that a merge
        introduced is therefore invisible to it, and a gate that judges only
        what the plain log names does not judge that file at all.
        `--diff-merges=first-parent` shows every merge against the mainline it
        builds on, which is exactly what such a push carries.

        Git older than 2.31 does not know the option; `--cc` (the combined
        diff) is the old way of seeing what a merge introduced, and it is the
        fallback.
        """
        result = self.git(['-c', 'core.quotePath=false', 'log', '--diff-merges=first-parent',
                           '--name-only', '--pretty=format:', sha])
        if result.returncode == 0:
            return sorted({line for line in result.stdout.splitlines() if line})
        result = self.git(['-c', 'core.quotePath=false', 'log', '--cc', '--name-only',
                           '--pretty=format:', sha])
        return sorted({line for line in result.stdout.splitlines() if line})

    def touched_matches(self, touched: list[str], pattern: str) -> bool:
        r"""Did this push touch a path matching the pattern?

        By default the pattern is a prefix (anchored to start). A pattern
        containing an escaped dot — like `\.md$` — is treated as a full
        regex (suffix/contains), so file-extension checks work.
        """  # noqa: W605
        source = pattern if '\\.' in pattern else '^' + pattern
        try:
            expression = re.compile(source)
        except re.error:
            return False
        return any(expression.search(path) for path in touched)

    def run_declared_gates(self, index: int, ref: PushRef, tree: str, base_tree: str,
                           base_commit: str, remote_sha: str, touched: list[str],
                           touched_md: list[str], touched_kt: list[str]) -> None:
        """The gates, from the declaration in `gatekit/pre_push.py`.

        The table is read once, before the loop, and a table that cannot be
        read fails the push: a hook that ran no gate and said OK turned "not
        checked" into "checked and green".

        The declaration is read by path, not imported: the tree being pushed
        carries the file, and a tree that carries it does not carry the rest of
        the gate package.
        """
        table = self.read_step_table()
        if not table:
            self.say('   gates: FAILED (the registry did not yield the list of gates)')
            self.gates_failed = True
            self.say('')
            self.say('pre-push FAILED — the list of gates the hook runs could not be read from the registry.')
            self.say('Run "python3 scripts/src/sgate/gatekit/pre_push.py --table" to see whether '
                     'the registry is readable, or push with --no-verify.')
            return

        decided: list[str] = []
        for line in table.splitlines():
            fields = line.split('|')
            if len(fields) < 9:
                continue
            label = fields[0]
            if not label:
                continue
            script = fields[1]
            args = fields[2]
            script_from = fields[3]
            pythonpath_from = fields[4]
            when = fields[5]
            show_output = fields[6] == 'yes'
            message = fields[7]
            hint = '|'.join(fields[8:])

            step_path = os.path.join(self.repo_root if script_from == 'repo' else tree, script)
            step_env: dict[str, str] = {}
            if pythonpath_from == 'repo':
                step_env['PYTHONPATH'] = os.path.join(self.repo_root, 'scripts', 'src')
            elif pythonpath_from == 'tree':
                step_env['PYTHONPATH'] = os.path.join(tree, 'scripts', 'src')

            note = ''
            skip = False
            for condition in when.split(';'):
                note, skip = self.condition_holds(condition, tree, step_path, touched)
                if note or skip:
                    break
            if note:
                self.say(f'   {label}: SKIPPED ({note})')
            if note or skip:
                # A gate that was skipped is a gate the hook has an answer for,
                # and the answer is "not here".
                decided.append(label)
                continue

            if '@TOUCHED_MD@' in args and not self.touched_md_file:
                self.touched_md_file = tempfile.mkstemp(
                    prefix='pre-push-touched-md-', dir=os.environ.get('TMPDIR') or '/tmp')[1]
                with open(self.touched_md_file, 'w', encoding='utf-8') as handle:
                    handle.write(''.join(f'{path}\n' for path in touched_md))

            argv = self.expand_args(args, tree, remote_sha, touched_kt, self.touched_md_file)
            message = message.replace('@REF@', ref.local_ref).replace('@TREE@', tree)
            hint = hint.replace('@REF@', ref.local_ref).replace('@TREE@', tree)

            step_failed = False
            step_rc = 0
            if show_output:
                # The output is captured and shown only when the gate fails:
                # the gate CLI writes a DEBUG line per loaded module, and a hook
                # that people read while they are trying to push should not
                # bury the finding in it.
                result = self.run(['python3', step_path, *argv], cwd=tree,
                                   env=self.tree_env(step_env))
                step_rc = result.returncode
                with open(self.promise_out, 'w', encoding='utf-8') as handle:
                    handle.write(result.stdout + result.stderr)
                if step_rc == 0:
                    self.say(f'   {label}: OK')
                else:
                    step_failed = True
            else:
                result = self.run(['python3', step_path, *argv], cwd=tree,
                                   env=self.tree_env(step_env))
                step_rc = result.returncode
                with open(self.promise_out, 'w', encoding='utf-8') as handle:
                    handle.write(result.stdout + result.stderr)
                self.say(result.stdout + result.stderr, )
                if step_rc == 0:
                    self.say(f'   {label}: OK')
                else:
                    step_failed = True

            if step_failed:
                ratchet_rc, ratchet_out = self.ratchet_step(
                    label, script, args, script_from, pythonpath_from, tree, base_tree,
                    base_commit, touched_kt, step_rc, show_output)
                if ratchet_rc == 0:
                    self.say(f'   {label}: PRE-EXISTING (the base tree has the same findings — '
                             'this push adds none)')
                else:
                    self.say(f'   {label}: FAILED')
                    self.gates_failed = True
                    self.say('')
                    self.say(message)
                    if show_output:
                        for line in self.without_debug(self.read_promise_out()).splitlines():
                            self.say(f'   {line}')
                    if ratchet_out:
                        if ratchet_rc == 2:
                            self.say('   the comparison could not be made:')
                        else:
                            self.say('   what this push adds:')
                        for line in ratchet_out.splitlines():
                            self.say(f'     {line}')
                    self.say(hint)
            decided.append(label)

        # And the declaration checks the answer. The gate that reads the
        # registry cannot see whether the loop ran every step — the hook runs
        # the steps by label, and a loop that skips one looks exactly like a
        # loop that does not. The declaration knows how many gates there are,
        # so the hook tells it which ones it answered for, and it says whether
        # that is all of them.
        verify = self.run(
            ['python3', os.path.join(self.repo_root, PRE_PUSH_DECLARATION),
             '--verify-decided', ','.join(decided)],
        )
        if verify.returncode != 0:
            self.say('   gates: FAILED (the hook did not answer for every declared gate)')
            self.say(verify.stdout + verify.stderr)
            self.gates_failed = True
            self.say('')
            self.say('pre-push FAILED — the hook did not answer for every gate the registry declares,')
            self.say('so it checked a tree it never looked at.')
            self.say('Run "python3 scripts/src/sgate/gatekit/pre_push.py --table" to see whether '
                     'the registry is readable, or push with --no-verify.')

    def condition_holds(self, condition: str, tree: str, step_path: str,
                         touched: list[str]) -> tuple[str, bool]:
        """When the step runs at all.

        Several conditions may hold at once, joined with `;`, and every one of
        them has to hold: the tree rules are skipped when the tree does not have
        the rule AND when the gate CLI cannot run, so that a machine without
        click is not stopped by a rule it cannot execute.
        """
        if condition == 'always':
            return '', False
        if condition.startswith('if-dir:'):
            path = condition[len('if-dir:'):]
            if not os.path.isdir(os.path.join(tree, path)):
                return f'this tree has no {path}', False
            return '', False
        if condition.startswith('if-import:'):
            module = condition[len('if-import:'):]
            if self.run(['python3', '-c', f'import {module}']).returncode != 0:
                return f'{module} is not installed', False
            return '', False
        if condition == 'if-script':
            if not os.path.isfile(step_path):
                return 'the pushed tree does not have this rule', False
            return '', False
        if condition.startswith('if-touched:'):
            patterns = [p for p in condition[len('if-touched:'):].split(',') if p]
            for pattern in patterns:
                if self.touched_matches(touched, pattern):
                    return '', False
            # A gate that did not run says so. A step that is skipped without a
            # word is a step the reader cannot tell apart from a step that was
            # never reached — and the difference is the whole answer of a
            # scoped gate.
            return f'the push touches no file matching {", ".join(patterns)}', True
        return '', False

    def expand_args(self, args: str, tree: str, remote_sha: str, touched_kt: list[str],
                    touched_md_file: str) -> list[str]:
        """The arguments of a step, with the placeholders resolved."""
        argv: list[str] = []
        for raw in args.split():
            if raw == '@TOUCHED_KT@':
                # The Kotlin sources the push touches travel as one argument per
                # file: the formatting script takes the files it has to check
                # positionally, and an EMPTY list would mean "every source of
                # the tree" to it — which is why the step only runs when the
                # push touches a Kotlin source.
                argv.extend(touched_kt)
                continue
            arg = raw.replace('@TREE@', tree)
            arg = arg.replace('@BASE@', remote_sha if remote_sha else ZERO_SHA)
            arg = arg.replace('@TOUCHED_MD@', touched_md_file)
            argv.append(arg)
        return argv

    def ratchet_step(self, label: str, script: str, args: str, script_from: str,
                     pythonpath_from: str, tree: str, base_tree: str, base_commit: str,
                     touched_kt: list[str], step_rc: int,
                     show_output: bool) -> tuple[int, str]:
        """Is the finding this push's own, or was it already there?

        The gate is run again in the BASE tree — the commit this branch forked
        from — and the two answers are compared. What the base does not have,
        the push brought; what the base has as well is the trunk's finding, and
        the trunk's CI run is where it is reported. A push must not make a
        gate redder than the base it starts from.

        The base tree is judged by its OWN copy of the gate, the same way the
        pushed tree is judged by its own: each tree is judged by the rules it
        carries, and the two answers are about the two trees.
        """
        if not base_tree:
            return 1, ''
        base_step_path = os.path.join(base_tree if script_from == 'tree' else self.repo_root, script)
        base_env: dict[str, str] = {}
        if pythonpath_from == 'repo':
            base_env['PYTHONPATH'] = os.path.join(self.repo_root, 'scripts', 'src')
        elif pythonpath_from == 'tree':
            base_env['PYTHONPATH'] = os.path.join(base_tree, 'scripts', 'src')
        base_argv: list[str] = []
        for raw in args.split():
            if raw == '@TOUCHED_KT@':
                # The base tree is asked about the same sources the pushed
                # tree was asked about: the comparison is between two answers
                # about the same files, and a placeholder would make the base
                # answer about nothing at all.
                base_argv.extend(touched_kt)
                continue
            arg = raw.replace('@TREE@', base_tree)
            arg = arg.replace('@BASE@', base_commit)
            arg = arg.replace('@TOUCHED_MD@', self.touched_md_file)
            base_argv.append(arg)
        # A base tree without the gate cannot say what was already there:
        # without the comparison the finding is the push's.
        if not os.path.isfile(base_step_path):
            return 1, ''
        base_result = self.run(['python3', base_step_path, *base_argv], cwd=base_tree,
                                env=self.tree_env(base_env))
        base_file = tempfile.mkstemp(prefix='pre-push-base-step-',
                                     dir=os.environ.get('TMPDIR') or '/tmp')[1]
        self.temp_files.append(base_file)
        with open(base_file, 'w', encoding='utf-8') as handle:
            handle.write(base_result.stdout + base_result.stderr)
        ratchet = self.run([
            'python3', os.path.join(self.repo_root, RATCHET_TOOL), 'outputs',
            '--pushed', self.promise_out, '--base', base_file,
            '--pushed-rc', str(step_rc), '--base-rc', str(base_result.returncode),
            '--pushed-tree', tree, '--base-tree', base_tree,
        ])
        return ratchet.returncode, ratchet.stdout + ratchet.stderr

    def read_step_table(self) -> str:
        result = self.run(['python3', os.path.join(self.repo_root, PRE_PUSH_DECLARATION), '--table'])
        if result.returncode != 0:
            return ''
        return result.stdout.strip()

    def read_promise_out(self) -> str:
        try:
            with open(self.promise_out, encoding='utf-8') as handle:
                return handle.read()
        except OSError:
            return ''

    @staticmethod
    def without_debug(text: str) -> str:
        return '\n'.join(line for line in text.splitlines() if 'DEBUG' not in line)

    # ── the gate suite's own tests ──────────────────────────────────────

    def run_gate_suite_tests(self, index: int, ref: PushRef, tree: str, base_tree: str,
                              touched: list[str]) -> None:
        """The tests of the gate suite, in the tree that is being pushed.

        The test that caught a wrong timeout in the CI workflow lived in CI and
        nowhere else. These tests are what says the gates can fail — a gate
        suite nobody has run is a gate suite that is green by accident.

        The scope is the tests the push touches. A push that carries two test
        modules is judged by those two modules, and a failure in a module it
        does not carry is upstream's debt.

        The suite runs without the names git exports for the hook it runs. A
        test that creates a repository of its own inherits those, and `git init`
        then reinitialises THIS repository instead of the test's — that
        happened on 2026-10-23: a fixture committed a 12124-file deletion into
        the working repository, and the same tree reached the remote main.
        """
        suite_log = tempfile.mkstemp(
            prefix='pre-push-gate-suite-', suffix='.log',
            dir=os.environ.get('TMPDIR') or '/tmp')[1]
        kept = os.path.join(
            self.repo_root, 'build', 'diagnostics',
            f'pre-push-gate-suite-{datetime.datetime.now().strftime("%Y%m%d-%H%M%S")}-{index}.log',
        )
        modules = self.suite_modules(tree, touched)
        if not os.path.isdir(os.path.join(tree, 'scripts', 'tests')):
            self.say('   gate suite tests: SKIPPED (the pushed tree does not have them)')
            return
        if not modules:
            # The push reaches no test of the suite: nothing of it can be
            # broken by what this push carries. The suite as a whole is CI's
            # answer.
            self.say('   gate suite tests: SKIPPED (the push touches no test of the gate suite)')
            return

        runner = os.path.join(tree, GATE_TEST_RUNNER)
        env = self.tree_env({
            'GATE_SUITE_INSIDE_HOOK': '1',
            'PYTHONPATH': os.path.join(tree, 'scripts', 'src'),
        })
        module_names = ' '.join(modules)
        if not os.path.isfile(runner):
            # A tree that predates the runner has no runner. The plain
            # `unittest` runs the same modules — and a push of an old branch
            # is not blocked by a file that branch does not have.
            result = self.run(
                ['python3', '-m', 'unittest', *[f'scripts.tests.{m}' for m in modules]],
                cwd=tree, env=env,
            )
            self.write_log(suite_log, result)
            self.report_suite_result(result, suite_log, kept, module_names,
                                     note='the tree has no runner, plain unittest')
            return

        argv = ['python3', runner]
        for module in modules:
            argv.extend(['--module', module])
        xml_path = tempfile.mkstemp(
            prefix='pre-push-gate-suite-', suffix='.xml',
            dir=os.environ.get('TMPDIR') or '/tmp')[1]
        try:
            if '--junit-xml' in open(runner, encoding='utf-8', errors='replace').read():
                argv.extend(['--junit-xml', xml_path])
            result = self.run(argv, cwd=tree, env=env)
            self.write_log(suite_log, result)
            if result.returncode == 0:
                self.say(f'   gate suite tests: OK ({module_names})')
                self.remove(suite_log)
                return
            if result.returncode == NO_TESTS_RAN:
                # No test ran: the modules the push touches hold no test cases.
                # That is the absence of a measurement, not a failure of the
                # tree — a module without tests cannot fail.
                self.say('   gate suite tests: SKIPPED (the modules the push touches hold no test cases)')
                self.remove(suite_log)
                return
            # The failing tests, and the question the ratchet answers: are they
            # this push's own, or did the base tree fail them as well?
            ratchet_rc, ratchet_out = 1, ''
            if base_tree and os.path.getsize(xml_path) > 0:
                ratchet = self.run([
                    'python3', os.path.join(self.repo_root, RATCHET_TOOL), 'tests',
                    '--report', xml_path, '--base-tree', base_tree,
                ])
                ratchet_rc = ratchet.returncode
                ratchet_out = ratchet.stdout + ratchet.stderr
            if ratchet_rc == 0:
                self.say('   gate suite tests: PRE-EXISTING (the same tests fail on the base tree — '
                         'this push adds none)')
                return
            self.say(f'   gate suite tests: FAILED ({module_names})')
            self.gates_failed = True
            self.report_failed_tests(result.stdout + result.stderr)
            if ratchet_out:
                if ratchet_rc == 2:
                    self.say('   the comparison could not be made:')
                else:
                    self.say('   the failing tests this push adds:')
                for line in ratchet_out.splitlines():
                    self.say(f'     {line}')
            self.say('')
            self.say(f'pre-push FAILED — the gate suite’s own tests do not pass in the tree of '
                     f'{ref.local_ref}.')
            self.keep_suite_log(suite_log, kept)
        finally:
            self.remove(xml_path)

    def suite_modules(self, tree: str, touched: list[str]) -> list[str]:
        """The modules of the gate suite this push touches.

        The modules of the suite this push touches: the test files the push
        carries, named the way the suite names its modules.

        Two things decide the scope besides the file names.

        The TREE decides what exists. A module this push deletes, or renames
        away, is not in the tree any more — and a name the tree does not hold
        is a name the runner turns into a failed test.

        The IMPORTERS decide the scope of a helper. A file under scripts/tests/
        that is not a test module is a helper of the suite, and the modules
        that import it are reached by a change to it: the helper is not a test,
        but the tests it carries are. The importers of an importer are reached
        too.
        """
        candidates: list[str] = []
        helpers: list[str] = []
        for path in touched:
            if not re.fullmatch(r'scripts/tests/[^/]+\.py', path):
                continue
            name = os.path.basename(path)[:-3]
            if name.startswith('test_'):
                if os.path.isfile(os.path.join(tree, 'scripts', 'tests', f'{name}.py')):
                    candidates.append(name)
            else:
                helpers.append(name)
        seen: set[str] = set()
        while helpers:
            next_helpers: list[str] = []
            for helper in helpers:
                if helper in seen:
                    continue
                seen.add(helper)
                for importer in self.importers_of(tree, helper):
                    if importer.startswith('test_'):
                        candidates.append(importer)
                    else:
                        next_helpers.append(importer)
            helpers = next_helpers
        return sorted(set(candidates))

    def importers_of(self, tree: str, helper: str) -> list[str]:
        """The modules under scripts/tests that import the helper."""
        tests_dir = os.path.join(tree, 'scripts', 'tests')
        if not os.path.isdir(tests_dir):
            return []
        expression = re.compile(rf'(from|import)\s+{re.escape(helper)}([\s.]|$)')
        found: list[str] = []
        for root, _dirs, files in os.walk(tests_dir):
            for entry in sorted(files):
                if not entry.endswith('.py'):
                    continue
                path = os.path.join(root, entry)
                try:
                    with open(path, encoding='utf-8', errors='replace') as handle:
                        text = handle.read()
                except OSError:
                    continue
                if expression.search(text):
                    found.append(entry[:-3])
        return found

    def report_suite_result(self, result: subprocess.CompletedProcess, suite_log: str,
                            kept: str, module_names: str, note: str) -> None:
        if result.returncode == 0:
            self.say(f'   gate suite tests: OK ({module_names}) — {note}')
            self.remove(suite_log)
        elif result.returncode == NO_TESTS_RAN:
            self.say('   gate suite tests: SKIPPED (the modules the push touches hold no test cases)')
            self.remove(suite_log)
        else:
            self.say(f'   gate suite tests: FAILED ({module_names})')
            self.gates_failed = True
            self.report_failed_tests(result.stdout + result.stderr)
            self.keep_suite_log(suite_log, kept)
            self.say('')
            self.say('pre-push FAILED — the gate suite’s own tests do not pass in the tree.')

    @staticmethod
    def write_log(path: str, result: subprocess.CompletedProcess) -> None:
        """The suite's own output, in the file the failure message names."""
        try:
            with open(path, 'w', encoding='utf-8') as handle:
                handle.write(result.stdout + result.stderr)
        except OSError:
            pass

    def report_failed_tests(self, text: str) -> None:
        """The names of the tests that failed, from the suite's own output.

        `unittest` prints one line per failure — "FAIL: test_x" — and this hook
        used to throw the whole output away, so a red push said only that the
        suite did not pass. The names are the beginning of the answer.
        """
        names = [line for line in text.splitlines()
                 if line.startswith('FAIL: ') or line.startswith('ERROR: ')][:20]
        if names:
            self.say('   the failing tests:')
            for name in names:
                self.say(f'     {name}')

    def keep_suite_log(self, source: str, kept: str) -> None:
        """The suite's log, kept past the push.

        The temp root is removed when the hook exits, so a path printed inside
        it is a path that is gone by the time the reader reads the line. The
        log is copied into the checkout's `build/diagnostics/` — where this
        repository keeps what a run leaves behind.
        """
        try:
            os.makedirs(os.path.dirname(kept), exist_ok=True)
        except OSError:
            return
        try:
            shutil.copyfile(source, kept)
        except OSError:
            return
        self.remove(source)
        self.say(f'   the whole log is at {kept}')

    @staticmethod
    def remove(path: str) -> None:
        try:
            os.unlink(path)
        except OSError:
            pass

    # ── easement ────────────────────────────────────────────────────────

    def run_easement(self, tree: str, local_ref: str) -> None:
        """The architecture boundary check, against the pushed tree.

        The tree's own declaration decides whether it has this gate: a tree that
        does not name easement in its mise.toml does not use it, and a push of
        such a tree is not blocked by a tool it does not have.
        """
        if not tree:
            return
        mise = os.path.join(tree, 'mise.toml')
        if not os.path.isfile(mise):
            self.say('   easement: SKIPPED (the pushed tree does not declare easement)')
            return
        with open(mise, encoding='utf-8', errors='replace') as handle:
            if 'easement' not in handle.read():
                self.say('   easement: SKIPPED (the pushed tree does not declare easement)')
                return
        easement_bin = shutil.which('easement')
        if easement_bin:
            command = [easement_bin, 'check']
        elif shutil.which('mise'):
            command = ['mise', 'exec', '--', 'easement', 'check']
        else:
            self.say('   easement: FAILED (easement is not installed)')
            self.gates_failed = True
            return
        result = self.run(command, cwd=tree, env=self.tree_env())
        if result.returncode == 0:
            self.say('   easement: OK')
            return
        self.say('   easement: FAILED')
        self.gates_failed = True
        self.say('')
        self.say(f'pre-push FAILED — easement check failed in the tree of {local_ref}.')
        for line in (result.stdout + result.stderr).splitlines():
            if 'DEBUG' in line:
                continue
            self.say(f'   {line}')
        self.say('Run easement check to see violations, or push with --no-verify.')

    # ── the detekt verdict ──────────────────────────────────────────────

    def run_detekt_verdict(self) -> None:
        """The detekt verdict, about the tree that is being pushed.

        The decision — which tree to judge, and whether the tree changed under
        detekt's feet — lives in `scripts/pre-push-verdict.py`, where it is
        unit-tested.

        All the judged modules cost ONE Gradle invocation: the configuration
        phase is paid once, not once per module.
        """
        self.say(f'=== Pre-push [{self.current_branch}] — detekt verdict '
                 '(about the pushed tree) ===')
        for ref in self.refs:
            if ref.local_sha == ZERO_SHA:
                continue                          # a deletion pushes no tree
            if ref.remote_sha and ref.local_sha == ref.remote_sha:
                continue                          # already up to date: nothing is pushed
            if ref.local_sha in self.judged_shas:
                continue                          # the same tree, judged once
            self.judged_shas.add(ref.local_sha)

            self.say('')
            self.say(f'→ {ref.local_ref} → {ref.remote_ref} @ {ref.local_sha}')

            fallback = ref.tree
            base = ref.base
            self.new_temp_root()
            argv = [
                'python3', os.path.join(self.repo_root, VERDICT_TOOL),
                '--sha', ref.local_sha,
                '--repo', self.repo_root,
                '--fallback-tree', fallback,
            ]
            if base:
                argv.extend(['--base', base])
            else:
                # No base could be resolved. The verdict is told so explicitly,
                # rather than being left to find a base of its own: the
                # branch's upstream is not the trunk, and measuring against it
                # calls the branch's own earlier work "the repository's" — a
                # finding the branch brought would be cleared.
                argv.append('--no-base')
            argv.extend(['--log-dir', os.path.join(self.tmp_root, 'verdict')])
            result = self.run([*self.heavy_wrapper, *argv])
            verdict_out = result.stdout
            self.say(verdict_out.rstrip('\n'))

            if 'nothing to judge' in verdict_out:
                self.detekt_nothing += 1
                for line in verdict_out.splitlines():
                    if 'nothing to judge' in line:
                        reason = line.split('nothing to judge', 1)[1]
                        reason = reason.lstrip(' -–—:')
                        if reason:
                            self.nothing_reasons.append(reason)
                        break
            else:
                self.detekt_judged += 1
                self.collect_judged_modules(verdict_out)

            if result.returncode == 0:
                continue
            self.detekt_failed = True
            if result.returncode == 2:
                self.say('')
                self.say(f'pre-push FAILED — the detekt verdict could not be taken for {ref.local_ref}.')
                self.say('The tree that is being pushed was not judged, so this push is not certified.')
                continue
            self.say('')
            self.say('pre-push FAILED — detekt reported findings in the tree that is being pushed '
                     f'({ref.local_ref}).')
            self.say("Fix them and push again: 'just detekt-fix' applies the corrections, then "
                     'amend and push')
            self.say('(or push with --no-verify).')

        if self.detekt_failed:
            return

    def collect_judged_modules(self, verdict_out: str) -> None:
        """The modules the verdict judged, in the module graph's names.

        The verdict prints the Gradle tasks it ran; the module of a task is the
        task without its leading colon and without its detekt suffix.
        """
        for line in verdict_out.splitlines():
            match = re.match(r'^\s*modules judged:\s*(.*)$', line)
            if not match:
                continue
            for task in match.group(1).split(','):
                task = task.strip()
                if not task:
                    continue
                module = task.lstrip(':')
                if module.endswith(':detekt'):
                    module = module[:-len(':detekt')]
                if module and module not in self.judged_modules:
                    self.judged_modules.append(module)
            break

    def report_coverage_gap(self) -> None:
        """The asymmetry between this hook and CI, made visible.

        CI judges a HAND-WRITTEN list of modules — the detekt tasks named in
        the CI workflow — and this hook judges the modules the change reaches,
        computed from the module graph. A module the graph knows and CI's list
        does not name is judged here and by nobody else, so it is named out
        loud instead of being left silent.
        """
        ci_file = os.path.join(self.repo_root, '.github', 'workflows', 'ci.yml')
        try:
            with open(ci_file, encoding='utf-8', errors='replace') as handle:
                ci_text = handle.read()
        except OSError:
            return
        ci_modules = {m for m in re.findall(r':([A-Za-z0-9_-]+):detekt', ci_text)}
        if not ci_modules:
            return
        gap = [module for module in self.judged_modules if module not in ci_modules]
        if gap:
            self.say(f'detekt coverage: judged here but not named by CI: {", ".join(gap)}')
            self.say("               CI's detekt list is hand-written — a module the graph knows "
                     'can be missing from it')

    # ── the CI verdict ──────────────────────────────────────────────────

    def report_ci_verdict(self) -> None:
        """One line: the workflow, the run, the conclusion.

        It never fails the push, for two reasons that are both true most of the
        time: CI has not seen this commit yet — that is the usual answer for a
        first push — and a push may not depend on the network.
        """
        self.say('')
        self.say('=== CI verdict (about the pushed ref tips) ===')
        if shutil.which('gh') is None:
            self.say('   ci verdict: SKIPPED (gh is not installed)')
            self.say('')
            return
        if self.run(['python3', '-c', 'import click']).returncode != 0:
            self.say('   ci verdict: SKIPPED (click is not installed)')
            self.say('')
            return
        repo, remote = self.ci_verdict_repo()
        if not repo:
            self.say(f'   ci verdict: SKIPPED ({remote} is not a GitHub repository)')
            self.say('')
            return
        seen: set[str] = set()
        for ref in self.refs:
            if ref.local_sha == ZERO_SHA:
                continue
            if ref.local_sha in seen:
                continue
            seen.add(ref.local_sha)
            result = self.run([
                'python3', os.path.join(self.repo_root, CI_VERDICT_TOOL),
                ref.local_sha, '--repo', repo,
            ])
            line = (result.stdout + result.stderr).strip()
            self.say(f'   [{remote}] {line}')
        self.say('')

    def ci_verdict_repo(self) -> tuple[str, str]:
        """The repository the verdict is about: the one that receives the push.

        The remote is the one git named in the first argument, not always
        `origin`: a push to a fork asks about the fork.

        The urls are read from the configuration and not from `git remote
        get-url`: that one expands the `insteadOf` rules, and the expanded
        url of a developer who pushes to a mirror is not a GitHub url at all.
        """
        remote = self.push_remote
        push_url = self.first_line(self.git(['config', '--get-all', f'remote.{remote}.pushurl']))
        fetch_url = self.first_line(self.git(['config', '--get-all', f'remote.{remote}.url']))
        if not push_url and not fetch_url:
            if '://' in remote or ('@' in remote and ':' in remote):
                # A push to a url rather than to a named remote: git hands the
                # url over as the remote name too, and the configuration has
                # no entry for a url.
                fetch_url = remote
            else:
                remote = 'origin'
                push_url = self.first_line(self.git(['config', '--get-all', 'remote.origin.pushurl']))
                fetch_url = self.first_line(self.git(['config', '--get-all', 'remote.origin.url']))
        for candidate in (push_url, fetch_url):
            if 'github.com' in candidate and ('/' in candidate.split('github.com', 1)[1]):
                repo = candidate.split('github.com', 1)[1]
                repo = re.sub(r'^[:/]+', '', repo)
                repo = re.sub(r'\.git$', '', repo)
                if repo:
                    return repo, remote
        return '', remote

    @staticmethod
    def first_line(result: subprocess.CompletedProcess) -> str:
        """The first url of the several git may have: it is the one
        `git remote get-url` named before."""
        for line in result.stdout.splitlines():
            if line.strip():
                return line.strip()
        return ''

    # ── the closing line ────────────────────────────────────────────────

    def report_worktree_shortcut(self) -> None:
        """In a worktree --git-dir differs from --git-common-dir.

        Worktrees run their own cheap pre-push already; the full Gradle suite
        belongs only in CI.
        """
        git_dir = self.git_text(['rev-parse', '--git-dir'])
        common_dir = self.git_text(['rev-parse', '--git-common-dir'])
        if git_dir != common_dir:
            self.say(f'=== Pre-push [{self.current_branch}] — worktree detected ===')
            self.say('Structural gates OK (against the pushed tree). Detekt OK (about the pushed tree). '
                     'Full suite runs in CI.')
        else:
            self.say(f'=== Pre-push [{self.current_branch}] — full suite delegated to CI ===')
            self.say('Structural gates OK (against the pushed tree). Detekt OK (about the pushed tree). '
                     'Full suite (jvmTest, desktopApp:test,')
            self.say('kover, the static checks) runs in CI — no need to duplicate it here.')


class CommandFailed(RuntimeError):
    """A command the hook ran failed, and the shell's `set -e` would have ended the hook."""

    def __init__(self, cmd: list[str], result: subprocess.CompletedProcess):
        super().__init__(f'{" ".join(cmd)} exited with {result.returncode}')
        self.cmd = cmd
        self.result = result


def main(argv: list[str] | None = None, stdin: str | None = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    text = sys.stdin.read() if stdin is None else stdin
    hook = Hook(argv, text)
    try:
        return hook.execute()
    except CommandFailed as failure:
        print(f'pre-push FAILED — {failure}', file=sys.stderr)
        return failure.result.returncode or 1


if __name__ == '__main__':
    raise SystemExit(main())
