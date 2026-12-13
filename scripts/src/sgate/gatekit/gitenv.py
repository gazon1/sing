"""The environment a git command runs in when its caller is a hook.

Git exports the repository it is about to the hooks it runs — `GIT_DIR`,
`GIT_WORK_TREE`, `GIT_INDEX_FILE`, `GIT_COMMON_DIR` — and a command that
means *the repository in this directory* must not inherit them:

  - `git config` answers about somebody else's repository;
  - `git init` reinitialises that repository instead of creating a new one;
  - `git add -A` stages this directory against that repository's index, so
    every tracked file of the developer's project looks deleted;
  - `git commit` writes this directory's tree onto the developer's branch.

That last chain is not a theory: on 2026-10-23 a test fixture ran inside the
pre-push hook, inherited the names, and committed a 12124-file deletion into
the working repository — the same tree reached the remote `main`. See
`docs/decisions/2026-10-23-a-test-fixture-must-not-reach-the-developers-repository.md`.

The scrubbing is what `scripts/pre-push-verdict.py` already did for the tree it
judges; it lives here so that the gates and the tests have one answer.

## Which variables are the repository's, and which are the person's

There are two groups, and the difference is the difference between *which
repository* and *where its objects are*.

`INHERITED_FROM_HOOK` names the repository and the state of it a git command
reads: the git directory, the work tree, the common directory a linked
worktree shares with its main checkout, and the index. A command that
inherits any of them reads somebody else's repository, and the four the
incident of 2026-10-23 named are only the ones that incident happened to
need.

`INHERITED_OBJECT_STORE` names a store of objects, not a repository: the
object directory and its alternates, and the quarantine a server-side hook
writes into. The caller that set them meant it — a push that keeps its
objects in a scratch store, a server that keeps them in a quarantine — and a
hook that judges the tree being pushed has to see them. A fixture that builds
a repository of its own must not: its objects belong to its own store.

The variables that are in neither group are the person's, not the
repository's: the identity (`GIT_AUTHOR_*`, `GIT_COMMITTER_*`), the editor
(`GIT_EDITOR`), the pager (`GIT_PAGER`) and the exec path (`GIT_EXEC_PATH`).
Removing them changes how ordinary git behaves outside a hook, and nothing in
this repository's incident had anything to do with them. `GIT_PREFIX` is left
alone for the same reason and for one more: it names a location *inside* the
repository, and `git diff --relative` reads it.
"""

from __future__ import annotations

import contextlib
import os
import pathlib
import sys
from collections.abc import Iterator

#: The variables git exports for a hook that name the repository, or the state
#: of it, a command would read. A command that means "this repository" must
#: not inherit them.
#:
#: The order is the order of the sentence above, and it is the order the ADR
#: of 2026-10-23 names: the four that reach the developer's repository.
INHERITED_FROM_HOOK = (
    'GIT_DIR',
    'GIT_WORK_TREE',
    'GIT_INDEX_FILE',
    'GIT_COMMON_DIR',
)

#: The variables that say where the objects of a repository live. They name a
#: store, not a repository, and the caller that set them meant it — a push
#: that keeps its objects in a scratch store, a server that keeps them in a
#: quarantine. The pre-push hook judges the tree that is being pushed and has
#: to see them; a fixture that builds a repository of its own must not.
INHERITED_OBJECT_STORE = (
    'GIT_OBJECT_DIRECTORY',
    'GIT_ALTERNATE_OBJECT_DIRECTORIES',
    'GIT_QUARANTINE_PATH',
)

#: The identity a commit made inside the sandbox carries. Git reads these
#: before any configuration file, so a commit in the sandbox is attributed to
#: the fixture and to nobody else.
SANDBOX_IDENTITY = {
    'GIT_AUTHOR_NAME': 'Sandbox Fixture',
    'GIT_AUTHOR_EMAIL': 'sandbox@example.com',
    'GIT_COMMITTER_NAME': 'Sandbox Fixture',
    'GIT_COMMITTER_EMAIL': 'sandbox@example.com',
}


def tree_env(keep: tuple[str, ...] = INHERITED_OBJECT_STORE) -> dict[str, str]:
    """An environment in which git means the repository it discovers.

    `keep` names the variables that survive. The object store survives by
    default: it is the caller's store, and the caller set it on purpose. A
    caller that means its own objects — a fixture that builds a repository of
    its own — asks for them to go (`keep=()`).
    """
    env = dict(os.environ)
    for name in INHERITED_FROM_HOOK:
        env.pop(name, None)
    for name in INHERITED_OBJECT_STORE:
        if name not in keep:
            env.pop(name, None)
    return env


def scrub_environment(keep: tuple[str, ...] = ()) -> None:
    """Remove the hook's repository variables from this process.

    `keep` names the variables that survive, and nothing survives by default:
    a hook that judges the repository it was started in must not hand a child
    git command somebody else's objects. The pre-push hook is the exception —
    it judges the tree being pushed, and the objects of the commits being
    pushed live in the store the caller named.
    """
    for name in INHERITED_FROM_HOOK:
        os.environ.pop(name, None)
    for name in INHERITED_OBJECT_STORE:
        if name not in keep:
            os.environ.pop(name, None)


@contextlib.contextmanager
def own_tree_env(keep: tuple[str, ...] = INHERITED_OBJECT_STORE) -> Iterator[None]:
    """`os.environ` without the variables git exports for a hook.

    `tree_env()` is the answer for a command this repository starts by hand:
    it hands the command an environment. GitPython cannot be handed one — it
    reads `os.environ` itself, both when it opens the repository and when it
    runs a command — so a caller that means *the repository in this directory*
    takes the names out of `os.environ` for the duration of the call and puts
    them back afterwards.

    The same names, the same answer, one place: a second spelling of "which
    tree does this git command read" is a spelling that can drift. The object
    store survives, for the reason `tree_env()` gives.
    """
    names = INHERITED_FROM_HOOK + tuple(n for n in INHERITED_OBJECT_STORE if n not in keep)
    saved = {name: os.environ.pop(name) for name in names if name in os.environ}
    try:
        yield
    finally:
        os.environ.update(saved)


def sandbox_env(root: pathlib.Path) -> dict[str, str]:
    """`tree_env`, the upward walk stops at `root`, and commits can be made.

    The ceiling is the second half of the contract: a command that does not
    find a repository of its own fails instead of finding one further up.

    The identity is the third. Git refuses a commit it cannot attribute
    ("Author identity unknown", exit 128), and where that identity comes from
    is the environment: the developer's global `~/.gitconfig` on a workstation,
    and nothing at all on a CI runner. A fixture that commits under the sandbox
    therefore worked on the machine that wrote it and failed in CI — a test
    that only passes where the developer has a global configuration. The
    sandbox carries the identity itself, and because git reads these names
    before any configuration file, the commit is attributed to the fixture
    rather than to the developer, and no configuration file is read or written.
    """
    # A fixture's repository has its own objects: the store of the tree the
    # fixture was started in is not the fixture's.
    env = tree_env(keep=())
    env['GIT_CEILING_DIRECTORIES'] = str(root)
    env.update(SANDBOX_IDENTITY)
    return env


def main(argv: list[str]) -> int:
    """Print the shell statement that removes the inherited Git variables."""
    if argv != ['--shell']:
        print('usage: gitenv.py --shell', file=sys.stderr)
        return 2
    print('unset ' + ' '.join(INHERITED_FROM_HOOK + INHERITED_OBJECT_STORE))
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
