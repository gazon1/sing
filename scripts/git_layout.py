#!/usr/bin/env python3
"""git_layout.py — the layout of the checkout the caller stands in.

Why this exists

Two scripts need the same facts about a checkout: scripts/doctor.py, which
judges it, and scripts/setup-worktree.py, which prepares it. Both used to
resolve those facts on their own, and the two copies did not agree in every
layout. Knowledge that lives in two places rots silently: one script learns a
new layout and the other does not, and nothing says which one is right.

So the knowledge lives here, once, and both scripts read it.

WHY WITHOUT GIT

A checkout that Git already considers bare answers no questions:
`git rev-parse --show-toplevel` refuses in it, and the worktree that
scripts/setup-worktree.py repairs may be exactly such a checkout. So this
resolution reads the FILES, not Git:

  - a linked worktree's `.git` is a FILE that names its git dir;
  - the main worktree's `.git` IS that git dir (a directory);
  - the bare repository's own main entry has no `.git` at all — the
    directory IS the git dir, and it is recognised by what a git dir holds:
    HEAD, objects/ and refs/;
  - the common dir — where the shared config and every linked worktree's own
    directory live — is named by the `commondir` file inside a linked
    worktree's git dir.

The resolution is CWD-independent: the same checkout resolves the same way
from its root and from any subdirectory, because the walk upwards stops at
the first directory that has a `.git` — or that is a git dir.

It fails LOUDLY. A layout this module does not understand is a refusal with a
message on stderr, not a guess: a silent wrong answer is worse than no
answer, because the wrong answer gets acted upon.

THE FACTS IT RESOLVES (absolute paths)

  root              the checkout root — the work tree root
  git_dir           the git dir: HEAD, objects, refs
  common_dir        the common dir: shared by every worktree
  shared_config     <common dir>/config
  worktree_config   <git dir>/config.worktree
  main_root         the directory that holds the common dir
  canonical_roots   the candidates for the canonical checkout, in try order
  root_is_git_dir   true when the root IS the git dir itself

Two of them are the ones a reader is most likely to get wrong:

  - `root_is_git_dir` is true for the bare repository's own main entry (the
    directory IS the repository) and false for an ordinary checkout, whose
    `.git` is a directory that belongs to a repository which HAS a work tree.
    The two look alike from the outside — in both, the git dir is the common
    dir — and the difference decides whether the repository's bare flag may
    be touched.

  - `main_root` is the PARENT of the common dir. For the ordinary layout
    (common dir = <checkout>/.git) it is the checkout itself; for a separate
    git dir it is the directory that holds both. The canonical checkout — the
    one place the repository's `.env` lives — is one of `canonical_roots`:
    the candidates, in the order they are tried, because the common dir sits
    inside the canonical checkout (…/checkout/.git), beside it (…/checkout.git)
    or, for the bare repository's own main entry, in it.

HOW IT IS CALLED

The shell callers are still shell for now, so this module is also a one-shot
CLI:

    python3 scripts/git_layout.py --exports

prints shell-assignable lines (`GIT_LAYOUT_ROOT='...'` and friends) on stdout
and exits 0. A layout this module does not understand ends the run with a
message on stderr and a non-zero exit — a refusal, never a guess.

A caller that wants to REPORT the refusal itself (scripts/doctor.py prints it
as a broken invariant) runs the same command and decides what to do with the
failure: a non-zero exit with the refusal text on stderr is enough.

The callers find this module next to themselves, in the checkout they live in
(scripts/git_layout.py). GIT_LAYOUT_HELPER names it when the checkout does not
carry it — a checkout whose `scripts` is not a directory (the bare
repository's own main entry) has no place to put it in.

See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
See docs/decisions/2026-10-23-the-checkout-has-a-doctor-and-a-gate.md
"""

from __future__ import annotations

import argparse
import os
import pathlib
import shlex
import sys
from dataclasses import dataclass
from typing import Mapping, Sequence

#: The environment variable Git uses to stop the upward walk.
CEILING_ENV = 'GIT_CEILING_DIRECTORIES'

#: The name of the per-worktree configuration file inside a git dir.
WORKTREE_CONFIG_NAME = 'config.worktree'


class LayoutError(Exception):
    """A layout the resolver does not understand — a refusal, never a guess.

    The message is the whole contract with the shell: it is printed on stderr
    as-is, so it keeps the `ERROR: ` prefix the shell version used.
    """


@dataclass(frozen=True)
class GitLayout:
    """The resolved layout of one checkout.

    @param root: the checkout root — the work tree root.
    @param git_dir: the git dir: HEAD, objects, refs.
    @param common_dir: the common dir: shared by every worktree.
    @param shared_config: the shared config file, <common dir>/config.
    @param worktree_config: the per-worktree config file, <git dir>/config.worktree.
    @param main_root: the directory that holds the common dir.
    @param canonical_roots: the candidates for the canonical checkout, in try order.
    @param root_is_git_dir: true when the root IS the git dir itself.
    """

    root: pathlib.Path
    git_dir: pathlib.Path
    common_dir: pathlib.Path
    shared_config: pathlib.Path
    worktree_config: pathlib.Path
    main_root: pathlib.Path
    canonical_roots: tuple[pathlib.Path, ...]
    root_is_git_dir: bool

    def exports(self) -> list[str]:
        """The facts as shell assignments, one per line.

        The canonical roots are an array assignment, because the shell callers
        walk them in order. Every value is quoted, so the line survives `eval`
        whatever the path contains.

        @return: the assignment lines, without a trailing newline.
        """
        lines = [
            f'GIT_LAYOUT_ROOT={shlex.quote(str(self.root))}',
            f'GIT_LAYOUT_GIT_DIR={shlex.quote(str(self.git_dir))}',
            f'GIT_LAYOUT_COMMON_DIR={shlex.quote(str(self.common_dir))}',
            f'GIT_LAYOUT_SHARED_CONFIG={shlex.quote(str(self.shared_config))}',
            f'GIT_LAYOUT_WORKTREE_CONFIG={shlex.quote(str(self.worktree_config))}',
            f'GIT_LAYOUT_MAIN_ROOT={shlex.quote(str(self.main_root))}',
            'GIT_LAYOUT_CANONICAL_ROOTS=('
            + ' '.join(shlex.quote(str(path)) for path in self.canonical_roots)
            + ')',
            f'GIT_LAYOUT_ROOT_IS_GIT_DIR={shlex.quote("true" if self.root_is_git_dir else "false")}',
        ]
        return lines


def looks_like_git_dir(path: pathlib.Path) -> bool:
    """Whether the directory IS a git dir.

    A git dir holds HEAD, objects/ and refs/. A linked worktree's own git dir
    does not (its objects live in the common dir), so this tells the two apart:
    the first is the repository, the second is one worktree's share of it.

    @param path: the directory to look at.
    @return: true when the directory holds what a git dir holds.
    """
    return (
        (path / 'HEAD').is_file()
        and (path / 'objects').is_dir()
        and (path / 'refs').is_dir()
    )


def ceilings_from_env(env: Mapping[str, str] | None = None) -> tuple[str, ...]:
    """The ceiling directories Git's own upward walk would stop at.

    Git's ceiling (GIT_CEILING_DIRECTORIES, a colon-separated list) is honoured,
    so that this resolution stops where Git's would: the repository found above
    the ceiling is another one, and resolving it would be an answer to a
    question nobody asked.

    @param env: the environment to read; the process environment by default.
    @return: the ceiling directories, in the order they were named.
    """
    source = os.environ if env is None else env
    raw = source.get(CEILING_ENV, '')
    return tuple(entry for entry in raw.split(':') if entry)


def resolve_layout(
    start: pathlib.Path | None = None,
    ceilings: Sequence[str] | None = None,
) -> GitLayout:
    """Resolve the layout of the checkout that CONTAINS `start`.

    The upward walk stops at the first directory that has a `.git` entry, or
    that is a git dir. So the same checkout resolves the same way from its
    root and from any subdirectory.

    @param start: the directory to resolve from; the current directory by default.
    @param ceilings: the ceiling directories; Git's own ceiling by default.
    @return: the resolved layout.
    @raises LayoutError: when the layout is one this module does not understand.
    """
    origin = _default_start() if start is None else pathlib.Path(start)
    ceiling_list = ceilings_from_env() if ceilings is None else tuple(ceilings)

    if not origin.is_dir():
        raise LayoutError(f'ERROR: {origin} is not a directory')

    root: pathlib.Path | None = None
    root_is_git_dir = False
    directory = _absolute(origin)
    while True:
        if str(directory) in ceiling_list:
            break
        entry = directory / '.git'
        if entry.is_symlink() and not entry.exists():
            # A `.git` that points nowhere is not "no .git here": it is a
            # damaged checkout. Walking past it would resolve the checkout
            # ABOVE — a repository the caller never asked about, and every
            # command that follows would run against it.
            raise LayoutError(
                f'ERROR: {entry} is a broken symlink — it names a git dir that does '
                f'not exist; fix the link (or remove it) so this checkout is not '
                f'mistaken for a directory inside the checkout above it'
            )
        if entry.exists():
            root = directory
            break
        if looks_like_git_dir(directory):
            root = directory
            root_is_git_dir = True
            break
        if directory == directory.parent:
            break
        directory = directory.parent

    if root is None:
        raise LayoutError(
            f'ERROR: no .git here, and no checkout above {origin} — this is not a git checkout'
        )

    git_dir = _resolve_git_dir(root, root_is_git_dir)
    common_dir = _resolve_common_dir(git_dir)
    shared_config = common_dir / 'config'
    worktree_config = git_dir / WORKTREE_CONFIG_NAME

    main_root = common_dir.parent
    canonical_roots = [main_root]
    common_base = common_dir.name
    if common_base.endswith('.git') and common_base != '.git':
        canonical_roots.append(main_root / common_base[: -len('.git')])
    if git_dir == common_dir:
        # This is the repository's own main entry, so this checkout IS the
        # canonical checkout.
        canonical_roots.append(root)

    return GitLayout(
        root=root,
        git_dir=git_dir,
        common_dir=common_dir,
        shared_config=shared_config,
        worktree_config=worktree_config,
        main_root=main_root,
        canonical_roots=tuple(canonical_roots),
        root_is_git_dir=root_is_git_dir,
    )


def _default_start() -> pathlib.Path:
    """The directory to resolve from when the caller names none.

    The shell version used `$PWD`, which keeps a symlink in the path; the
    process's own current directory is the physical one. So `$PWD` is
    preferred when it names this very directory, and the current directory
    is the fallback.

    @return: the directory the resolution starts from.
    """
    logical = os.environ.get('PWD')
    if logical:
        candidate = pathlib.Path(logical)
        try:
            if candidate.is_dir() and os.path.samefile(candidate, pathlib.Path.cwd()):
                return candidate
        except OSError:
            pass
    return pathlib.Path.cwd()


def _absolute(path: pathlib.Path) -> pathlib.Path:
    """The absolute path of `path`, the way the shell version computed it.

    The shell resolved a path with `cd ... && pwd`, which keeps a symlink in
    the path instead of following it. `Path.resolve()` would follow it, and
    the two answers differ: a caller that compares the resolved root with its
    own root (scripts/setup-worktree.py) would compare two spellings of the
    same directory and call them different.

    @param path: the path to make absolute.
    @return: the absolute, lexically normalised path.
    """
    return pathlib.Path(os.path.abspath(str(path)))


def _resolve_git_dir(root: pathlib.Path, root_is_git_dir: bool) -> pathlib.Path:
    """The git dir of the checkout whose root is `root`.

    @param root: the checkout root.
    @param root_is_git_dir: true when the root itself IS the git dir.
    @return: the absolute path of the git dir.
    @raises LayoutError: when the `.git` entry says something unusable.
    """
    if root_is_git_dir:
        # The bare repository's own main entry: the directory IS the git dir.
        return root

    entry = root / '.git'
    # The readability of `.git` is checked here, because the tools that read
    # it report the permission failure in their own words — `sed: can't read
    # ...: Permission denied` — and the operator is left guessing which of the
    # many permissions in a repository is the wrong one.
    if not os.access(entry, os.R_OK):
        raise LayoutError(
            f'ERROR: {entry} is not readable — check its permissions and run this again'
        )
    if entry.is_file():
        relative = _read_gitdir_line(entry)
        if not relative:
            raise LayoutError(f'ERROR: {entry} does not name a git directory')
        candidate = pathlib.Path(relative)
        if not candidate.is_absolute():
            candidate = root / candidate
        if not candidate.is_dir():
            raise LayoutError(
                f'ERROR: {entry} names a git dir that does not exist: {candidate}'
            )
        return _absolute(candidate)
    if entry.is_dir():
        return _absolute(entry)
    raise LayoutError('ERROR: no .git here — run this inside a git worktree')


def _read_gitdir_line(entry: pathlib.Path) -> str:
    """The git dir a `.git` FILE names.

    @param entry: the `.git` file.
    @return: the named path, as written in the file.
    """
    try:
        content = entry.read_text(encoding='utf-8', errors='replace')
    except OSError:
        return ''
    for line in content.splitlines():
        if line.startswith('gitdir: '):
            return line[len('gitdir: '):].strip()
    return ''


def _resolve_common_dir(git_dir: pathlib.Path) -> pathlib.Path:
    """The common dir of the repository the git dir belongs to.

    The common dir is where the shared config and every linked worktree's own
    directory live; a linked worktree's git dir names it in `commondir`.

    @param git_dir: the git dir.
    @return: the absolute path of the common dir.
    @raises LayoutError: when the common dir is named but does not exist.
    """
    common_dir = git_dir
    marker = git_dir / 'commondir'
    if marker.is_file():
        try:
            content = marker.read_text(encoding='utf-8', errors='replace')
        except OSError as failure:
            raise LayoutError(
                f'ERROR: the common dir named by {marker} cannot be read: {failure}'
            ) from failure
        relative = ''.join(content.split())
        candidate = pathlib.Path(relative)
        if not candidate.is_absolute():
            candidate = git_dir / candidate
        if not candidate.is_dir():
            raise LayoutError(
                f'ERROR: the common dir named by {marker} does not exist'
            )
        common_dir = _absolute(candidate)
    return common_dir


def main(argv: Sequence[str] | None = None) -> int:
    """Print the resolved layout, or refuse.

    @param argv: the command-line arguments; `sys.argv[1:]` by default.
    @return: 0 when the layout resolved, 1 when it was refused.
    """
    parser = argparse.ArgumentParser(
        description='Resolve the layout of the checkout the caller stands in.',
    )
    parser.add_argument(
        '--exports',
        action='store_true',
        help='print the facts as shell assignments, for a shell caller to eval',
    )
    parser.add_argument(
        '--start',
        default=None,
        help='the directory to resolve from (the current directory by default)',
    )
    args = parser.parse_args(argv)

    start = pathlib.Path(args.start) if args.start else _default_start()
    try:
        layout = resolve_layout(start)
    except LayoutError as failure:
        print(str(failure), file=sys.stderr)
        return 1

    if args.exports:
        print('\n'.join(layout.exports()))
    else:
        print(f'root:             {layout.root}')
        print(f'git dir:          {layout.git_dir}')
        print(f'common dir:       {layout.common_dir}')
        print(f'shared config:    {layout.shared_config}')
        print(f'worktree config:  {layout.worktree_config}')
        print(f'main root:        {layout.main_root}')
        print(f'canonical roots:  {" ".join(str(path) for path in layout.canonical_roots)}')
        print(f'root is git dir:  {"true" if layout.root_is_git_dir else "false"}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
