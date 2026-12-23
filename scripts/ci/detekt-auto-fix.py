#!/usr/bin/env python3
"""detekt-auto-fix.py — run detekt --auto-correct, commit the result, push it.

Why this exists
---------------
detekt can rewrite the rules it knows how to fix. The corrections are worth
more than the report: a finding that the tool can correct should not reach a
reviewer as a finding.

This runs the correction over every module, ONE Gradle invocation per
module (a task option given on the command line reaches only the LAST
matching task, so one invocation over many modules silently skips every
module but the last — ADR
docs/decisions/2026-10-17-detekt-auto-correct-works-use-it.md), commits what
changed onto a branch dedicated to this run, and pushes it. The CI verdict is
produced by the separate "git diff" step: this script's job is to materialise
the fix and make it visible.

The LIST of modules is read from the build, not written here. It used to be
written here, and in the CI workflow, and in the hook's record: three copies
of one fact, and a module added to settings.gradle.kts had to be remembered
in three places.

Usage: python3 scripts/ci/detekt-auto-fix.py <job-name> <run-id>

Exit codes
  0  — always. The verdict comes from the "git diff" step.
  1  — the push failed (the commit still exists locally).
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import time
from collections.abc import Callable, Sequence

#: The checkout this script belongs to.
ROOT = pathlib.Path(__file__).resolve().parent.parent.parent

#: The identity the commit needs. The CI clone has one checkout and no
#: worktree to damage, so the shared config of a throwaway runner clone is
#: where this belongs.
COMMIT_IDENTITY = {
    'user.email': 'github-actions[bot]@users.noreply.github.com',
    'user.name': 'github-actions[bot]',
}

#: How a command is run: the command and its arguments in, the finished process out.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: The subject of the commit the corrections go into.
COMMIT_SUBJECT = 'style: apply detekt auto-correct'


def branch_name(job_name: str, run_id: str) -> str:
    """The branch the corrections are pushed to.

    The branch is unique to the run: a re-run of the same job is a fresh
    run-id, so the branch is never updated by anything else — which is why
    the push below does not use --force-with-lease.

    @param job_name the name of the job that runs this.
    @param run_id the identifier of the run.
    @return the branch name.
    """
    stamp = run_id or str(int(time.time()))
    return f'detekt-auto-fix/{job_name or "unknown"}/{stamp}'


def run(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @param env the environment to run it with.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=str(cwd) if cwd else None,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


def detekt_tasks(root: pathlib.Path, runner: Runner = run) -> list[str]:
    """The detekt tasks the build declares.

    @param root the checkout to ask.
    @return the tasks, e.g. ":shared:detekt".
    @raise RuntimeError when the module graph names no detekt task.
    """
    result = runner(
        ['python3', str(root / 'scripts' / 'changed-modules.py'), '--detekt-tasks'],
        cwd=root,
    )
    tasks = [line.strip() for line in result.stdout.splitlines() if line.strip()]
    if not tasks:
        raise RuntimeError(
            'detekt-auto-fix: the module graph names no detekt task — nothing to judge'
        )
    return tasks


def auto_correct(
    tasks: Sequence[str],
    root: pathlib.Path,
    runner: Runner = run,
) -> None:
    """Correct every module, one Gradle invocation per module.

    A clean tree is a normal outcome, so a non-zero exit is not fatal here:
    the verdict comes from the "git diff" step, and the corrections that were
    possible are in the tree either way.

    `--continue` because the module `detekt` tasks now run the
    per-compilation tasks that analyse with a classpath (ADR
    docs/decisions/2026-12-12-detekt-runs-with-type-resolution.md). Without
    it, a finding in one of those tasks aborts the invocation before the
    correcting task runs, and the corrections that were possible are lost.

    `-Pdetekt.autoCorrect=true`, not `--auto-correct`: the command-line
    option is a TASK option, so it reaches the task it is written next to and
    no other task. The property reaches every detekt task of the module — the
    aggregate and the per-compilation ones alike.

    @param tasks the detekt tasks to run.
    @param root the checkout to run them in.
    @param runner the command runner.
    """
    for task in tasks:
        result = runner(
            [
                './gradlew',
                task,
                '-Pdetekt.autoCorrect=true',
                '--continue',
                '--no-build-cache',
                '--console=plain',
            ],
            cwd=root,
        )
        # The runner captures the output; the CI log should still show what the
        # correction did, so it is replayed here.
        for stream in (result.stdout, result.stderr):
            if stream:
                print(stream, end='' if stream.endswith('\n') else '\n')


def has_changes(root: pathlib.Path, runner: Runner = run) -> bool:
    """Whether the working tree differs from HEAD.

    @param root the checkout to ask.
    @return True when something changed.
    """
    return runner(['git', 'diff', '--quiet'], cwd=root).returncode != 0


def commit(message: str, root: pathlib.Path, runner: Runner = run) -> None:
    """Commit the corrections.

    @param message the commit message.
    @param root the checkout to commit in.
    @param runner the command runner.
    """
    # git-config-shared: the CI clone has one checkout and no worktree to damage;
    # the identity is the bot identity the commit needs, and the shared config of
    # a throwaway runner clone is where it belongs.
    runner(['git', 'config', 'user.email', COMMIT_IDENTITY['user.email']], cwd=root)
    # git-config-shared: same clone, same reason — one marker per write, because a
    # marker is only read where it sits.
    runner(['git', 'config', 'user.name', COMMIT_IDENTITY['user.name']], cwd=root)
    runner(['git', 'add', '-A'], cwd=root)
    runner(['git', 'commit', '-m', message, '--allow-empty'], cwd=root)


def push(
    branch: str,
    root: pathlib.Path,
    token: str,
    repository: str,
    runner: Runner = run,
) -> bool:
    """Push the commit to the branch of this run.

    @param branch the branch to push to.
    @param root the checkout to push from.
    @param token the token that authorizes the push.
    @param repository the repository to push to, as owner/name.
    @return True when the push succeeded.
    """
    result = runner(
        [
            'git',
            'push',
            f'https://x-access-token:{token}@github.com/{repository}.git',
            f'HEAD:refs/heads/{branch}',
        ],
        cwd=root,
    )
    return result.returncode == 0


def main(argv: Sequence[str], runner: Runner = run) -> int:
    """Correct, commit and push.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @return the exit code: 0 in every case but a failed push.
    """
    job_name = argv[0] if argv else ''
    run_id = argv[1] if len(argv) > 1 else ''
    branch = branch_name(job_name, run_id)

    print(f'detekt-auto-fix: branch = {branch}')

    print('::group::Running detekt --auto-correct')
    try:
        tasks = detekt_tasks(ROOT, runner)
    except RuntimeError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    auto_correct(tasks, ROOT, runner)
    print('::endgroup::')

    if not has_changes(ROOT, runner):
        print('detekt-auto-fix: no files changed — nothing to commit.')
        return 0

    print('detekt-auto-fix: changes detected — committing and pushing.')

    footer = f'[detekt-auto-fix: job={job_name} run={run_id}]'
    commit(f'{COMMIT_SUBJECT}\n\n{footer}', ROOT, runner)

    token = os.environ.get('GITHUB_TOKEN', '')
    repository = os.environ.get('GITHUB_REPOSITORY', '')
    if not push(branch, ROOT, token, repository, runner):
        print(f'::error::Failed to push auto-fix branch {branch}')
        print('The commit exists locally; the push can be retried or done manually.')
        return 1

    print(f'detekt-auto-fix: pushed to {branch}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
