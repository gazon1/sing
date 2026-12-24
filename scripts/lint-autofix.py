#!/usr/bin/env python3
"""lint-autofix.py — apply detekt's own corrections to the working tree.

Why this exists
---------------
detekt rewrites the rules it knows how to fix (unused imports, redundant
code, and the semantic rules detekt owns). The corrections are worth more
than the report: a finding the tool can correct should not reach a reviewer
as a finding.

This script does NOT decide whether the tree is acceptable. `detekt` remains
the gate; this only rewrites what can be rewritten. A violation that no rule
can correct stays in the tree, and the lint gate still fails on it. The
detekt baseline is not touched either: the baseline is debt, not formatting.

The LAYOUT is not detekt's any more: ktlint is a separate CLI, and the
formatting is corrected by `scripts/ktlint-lint.py --format` — the same
script the gate and the commit hook run. Two commands, two tools, and
neither one is a Gradle plugin of the other.

The module list is READ from the build (`changed-modules.py --detekt-tasks`),
never written here: a module added to `settings.gradle.kts` must not need a
second place to be remembered.

Speed: on a pull request only the modules whose files changed are corrected
(plus all modules when build/config files changed). On a manual run with no
base to diff against, every module is corrected.

Exit codes
----------
0  — the linters ran (or there was nothing to correct). Findings that no
    rule can correct are reported, not raised.
1  — a linter could not run at all.
"""

from __future__ import annotations

import fnmatch
import importlib.util
import os
import pathlib
import re
import subprocess
import sys
import zlib
from collections.abc import Callable, Mapping, Sequence

#: The checkout this script belongs to.
ROOT = pathlib.Path(__file__).resolve().parent.parent

#: How a command is run: the command and its arguments in, the finished
#: process out.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: The Gradle flags every invocation carries.
GRADLE_ARGS = ('--no-daemon', '--console=plain')

#: A finding detekt reported, in the shape its console output has.
FINDING = re.compile(r'^\s+[A-Za-z][A-Za-z0-9]* - ')

#: The paths whose change reaches every module: the build itself changed.
#:
#: The list is about DETEKT: the tool this script corrects with. A change of
#: the ROOT build file, of the settings, of the version catalog or of the
#: detekt configuration reaches the findings of every module. A change of
#: anything else does NOT: the build file of a MODULE is an input of that
#: module, the application configuration is an input of the one module that
#: consumes it, the compose contract is an input of the compose gate, and the
#: test populations are an input of the test tasks. Treating every `config/`
#: path and every module build file as a change of the build made the auto-fix
#: run over EVERY module, one no-daemon Gradle invocation each — and the job
#: that runs it timed out on a pull request that changed one module and one
#: configuration file.
BUILD_CONFIG_PATTERNS = (
    'settings.gradle.kts',
    'build.gradle.kts',
    'config/detekt/*',
    'gradle/*',
)

#: The message an empty module list produces.
NO_TASKS = 'no detekt tasks found — nothing to correct'


def run(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
    env: Mapping[str, str] | None = None,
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
        env=dict(env) if env else None,
        capture_output=True,
        text=True,
        check=False,
    )


def detekt_modules(root: pathlib.Path, runner: Runner = run) -> list[str]:
    """The modules the build declares a detekt task for.

    @param root the checkout to ask.
    @param runner the command runner.
    @return the module names, e.g. `shared`, `tools:unwritten-properties`.
    """
    result = runner(
        ['python3', str(root / 'scripts' / 'changed-modules.py'), '--detekt-tasks'],
        cwd=root,
    )
    modules: list[str] = []
    for line in (result.stdout or '').splitlines():
        task = line.strip()
        if not task:
            continue
        if task.endswith(':detekt'):
            task = task[: -len(':detekt')]
        modules.append(task.lstrip(':'))
    return modules


def resolve_base(
    root: pathlib.Path,
    runner: Runner,
    base_ref: str,
) -> str | None:
    """The ref the change is measured against.

    `BASE_REF` is set by CI (github.base_ref); `origin/main` is the
    fallback when the CI ref is not there.

    @param root the checkout to ask.
    @param runner the command runner.
    @param base_ref the branch CI compares against, empty when there is none.
    @return the ref to diff against, or None when there is none to use.
    """
    if base_ref:
        runner(
            ['git', 'fetch', '--no-tags', '--depth=1', 'origin', base_ref],
            cwd=root,
        )
        candidate = f'origin/{base_ref}'
        resolved = runner(
            ['git', 'rev-parse', '--verify', '--quiet', candidate],
            cwd=root,
        )
        return candidate if resolved.returncode == 0 else None
    resolved = runner(
        ['git', 'rev-parse', '--verify', '--quiet', 'origin/main'],
        cwd=root,
    )
    return 'origin/main' if resolved.returncode == 0 else None


def changed_files(root: pathlib.Path, runner: Runner, base: str) -> list[str]:
    """The files that changed between the base and HEAD.

    @param root the checkout to ask.
    @param runner the command runner.
    @param base the ref to diff against.
    @return the changed paths.
    """
    merge_base = runner(['git', 'merge-base', base, 'HEAD'], cwd=root)
    point = (merge_base.stdout or '').strip()
    if not point:
        return []
    result = runner(['git', 'diff', '--name-only', point, 'HEAD'], cwd=root)
    return [line.strip() for line in (result.stdout or '').splitlines() if line.strip()]


def build_config_changed(paths: Sequence[str]) -> bool:
    """Whether the build itself changed.

    A change to the build reaches every module, so every module is corrected.

    @param paths the changed paths.
    @return True when a build or config file changed.
    """
    return any(
        fnmatch.fnmatchcase(path, pattern)
        for path in paths
        for pattern in BUILD_CONFIG_PATTERNS
    )


def load_module_graph(root: pathlib.Path):
    """The module graph, loaded from `scripts/changed-modules.py`.

    The graph is a script in the checkout, not an installed package, and its
    name carries a hyphen: `import changed_modules` binds to whichever tree
    the interpreter happens to see first, or to nothing at all. It is loaded
    by path here, the way every other gate loads it.

    @param root the checkout to load it from.
    @return the loaded module, or None when it cannot be loaded.
    """
    path = root / 'scripts' / 'changed-modules.py'
    if not path.is_file():
        return None
    spec = importlib.util.spec_from_file_location('changed_modules', path)
    if spec is None or spec.loader is None:
        return None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def modules_for_paths(root: pathlib.Path, paths: Sequence[str]) -> list[str]:
    """The modules the changed files belong to.

    The ownership is read from the module graph, and the graph knows the
    EXTERNAL inputs too: the application configuration lives outside every
    module directory and is an input of `:shared`, so a change of it belongs
    to that module — and not to no module at all, which would make the run
    correct nothing and read as a tree nobody touched.

    @param root the checkout the paths belong to.
    @param paths the changed paths.
    @return the module names, in name order.
    """
    graph = load_module_graph(root)
    if graph is None:
        return []
    prefixes = graph.path_modules(graph.load_modules())
    found: set[str] = set()
    for path in paths:
        for prefix, module in prefixes.items():
            if path.startswith(prefix):
                found.add(module)
                break
    return sorted(found)


def task_ran(log: str, task: str) -> bool:
    """Whether the Gradle task really ran.

    The task line is the proof: `--auto-correct` reaching no task at all and
    a task that ran and found nothing look the same in the exit code.

    @param log what Gradle said.
    @param task the Gradle task name, e.g. `:shared:detekt`.
    @return True when the task ran.
    """
    pattern = re.compile(r'^> Task ' + re.escape(task) + r'( |$)', re.MULTILINE)
    return pattern.search(log) is not None


def correct_module(module: str, root: pathlib.Path, runner: Runner) -> bool:
    """Correct one module.

    One Gradle invocation per module. This is not tidiness: `--auto-correct`
    is an option of the `detekt` *task*, and a task option given on the
    command line reaches only the last matching task of the invocation.
    `./gradlew detekt --auto-correct` therefore corrects one module and
    silently skips the rest — which is indistinguishable from "the flag does
    nothing" unless the files are read afterwards. See
    docs/decisions/2026-10-17-detekt-auto-correct-works-use-it.md.

    `--continue` is there for the same reason the invocation is per module:
    the module's `detekt` task now runs the per-compilation tasks that
    analyse with a classpath (ADR
    docs/decisions/2026-12-12-detekt-runs-with-type-resolution.md), and a
    task that reports a finding would otherwise abort the invocation BEFORE
    the correcting task ran. The correction is what this step is for; a
    finding nobody could correct anyway must not cost the correction of the
    finding that could be corrected.

    `-Pdetekt.autoCorrect=true`, not `--auto-correct`: the command-line
    option is a TASK option, so it reaches the task it is written next to and
    no other task — the typed tasks are other tasks. The property reaches
    EVERY detekt task of the module, the aggregate and the typed ones alike.

    @param module the module to correct.
    @param root the checkout to correct it in.
    @param runner the command runner.
    @return True when the task ran.
    """
    task = f':{module}:detekt'
    result = runner(
        ['./gw', *GRADLE_ARGS, task, '-Pdetekt.autoCorrect=true', '--continue'],
        cwd=root,
    )
    log = (result.stdout or '') + (result.stderr or '')
    code = result.returncode

    if not task_ran(log, task):
        print(f'  ✗ {task} did not run (exit {code})', file=sys.stderr)
        for line in log.splitlines()[:40]:
            print(line, file=sys.stderr)
        return False

    if code != 0:
        print(
            f'  · {task} reported findings (exit {code}) — '
            'what it could correct is in the tree'
        )
        findings = [line for line in log.splitlines() if FINDING.match(line)]
        for line in findings[:20]:
            print(f'      {line}')
    else:
        print(f'  · {task} — nothing to correct')
    return True


def file_checksum(path: pathlib.Path) -> str:
    """The content of a file, as a short digest.

    @param path the file to read.
    @return the digest, or a marker when the file cannot be read.
    """
    try:
        data = path.read_bytes()
    except OSError:
        return 'unreadable'
    return f'{zlib.crc32(data):08x}:{len(data)}'


def snapshot(root: pathlib.Path, runner: Runner) -> dict[str, str]:
    """The working tree as it is now.

    Only the files that are modified or untracked are read: those are the
    ones a linter can change.

    @param root the checkout to look at.
    @param runner the command runner.
    @return the digest of every file that is modified or untracked.
    """
    result = runner(
        ['git', 'ls-files', '-m', '-o', '--exclude-standard', '-z'],
        cwd=root,
    )
    paths = [path for path in (result.stdout or '').split('\0') if path]
    return {path: file_checksum(root / path) for path in paths}


def corrected_files(
    before: Mapping[str, str],
    after: Mapping[str, str],
) -> list[str]:
    """The files the linters changed.

    @param before the tree before the linters ran.
    @param after the tree after they ran.
    @return the paths whose content differs, in name order.
    """
    seen = {f'{path} {digest}' for path, digest in before.items()}
    return sorted(
        path
        for path, digest in after.items()
        if f'{path} {digest}' not in seen
    )


def main(
    argv: Sequence[str],
    runner: Runner = run,
    root: pathlib.Path = ROOT,
    env: Mapping[str, str] | None = None,
) -> int:
    """Correct the tree and report what changed.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @param root the checkout to correct.
    @param env the environment; `BASE_REF` names the branch CI compares to.
    @return the exit code: 0 when the linters ran, 1 when one could not.
    """
    environment = os.environ if env is None else env
    modules = detekt_modules(root, runner)
    if not modules:
        print(NO_TASKS, file=sys.stderr)
        return 1

    base = resolve_base(root, runner, (environment.get('BASE_REF') or '').strip())
    selected = list(modules)

    if base:
        ancestor = runner(
            ['git', 'merge-base', '--is-ancestor', base, 'HEAD'],
            cwd=root,
        )
        if ancestor.returncode == 0:
            files = changed_files(root, runner, base)
            if not build_config_changed(files):
                touched = [
                    module
                    for module in modules_for_paths(root, files)
                    if module in modules
                ]
                if not touched:
                    print('lint auto-fix: no module files changed — nothing to correct')
                    return 0
                selected = touched

    print(f'lint auto-fix: {len(selected)} module(s) — {" ".join(selected)}')

    before = snapshot(root, runner)
    for module in selected:
        if not correct_module(module, root, runner):
            return 1
    after = snapshot(root, runner)

    corrected = corrected_files(before, after)
    if not corrected:
        print('lint auto-fix: the linters changed nothing — the tree is as it was')
        return 0

    print()
    print(f'lint auto-fix: the linters corrected {len(corrected)} file(s):')
    for path in corrected:
        print(f'  · {path}')
    print()
    stat = runner(
        ['git', '--no-pager', 'diff', '--stat', '--', *corrected],
        cwd=root,
    )
    if stat.stdout:
        print(stat.stdout, end='' if stat.stdout.endswith('\n') else '\n')
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
