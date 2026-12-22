#!/usr/bin/env python3
"""Build this worktree's private Gradle user home, and link back to the real one.

Why this exists: parallel git worktrees share ~/.gradle by default, and that
costs two things that are easy to mistake for something else:

  1. `./gradlew --stop` in one worktree kills the daemons of every other
     worktree, because the daemon registry lives in the shared user home;
  2. concurrent builds share the module cache lock and thrash each other.

GRADLE_USER_HOME is the correct boundary. Pointing it at a directory inside
the worktree makes the daemon registry private, and that is the point of the
whole exercise. But GRADLE_USER_HOME also owns the Gradle distribution, the
module cache and the toolchain JDKs, and duplicating those per worktree costs
gigabytes and minutes while isolating nothing: they are not written
concurrently in a way that corrupts them.

So the private home shares the heavy parts with the real ~/.gradle and keeps
only the daemon state private. THE ONE EXCEPTION is the configuration cache's
keystore.

Gradle 9 keeps it in `caches/<version>/cc-keystore/` and opens it under a
lock. The caches are shared on purpose, so two worktrees that share one
`caches/` share one keystore -- and the second build cannot open it:

    Could not open Gradle Configuration Cache keystore.

The keystore is per-Gradle-version state that two worktrees must not share,
so it is the one thing inside `caches/` that stays private. Everything else
in `caches/` stays a link into the shared home, so a second Gradle version's
cache is shared the same way.

The shared home owns the cache content and the local directory is a view of
it: what a build wrote locally before the shared home had that Gradle version
is moved into the shared home and linked back, so the next worktree finds it
there.

The script is idempotent, invokes no Gradle and touches no network, so it is
safe to call from a git hook. It prints the absolute path of the private home
on stdout and puts its diagnostics on stderr, so
`GRADLE_USER_HOME="$(scripts/setup-gradle-home.py)"` is a valid one-liner.

The script used to be Bash. The layout it builds is a nested tree of links,
and the rules for it (what stays private, what moves, what is never replaced)
are policy: policy in a shell cannot be unit-tested. The tests now drive the
Python file.

See docs/decisions/2026-10-04-gradle-daemon-isolation.md
"""

from __future__ import annotations

import os
import pathlib
import re
import shutil
import sys
from typing import TextIO

#: The name of the private home, relative to the checkout root.
PRIVATE_HOME_NAME = '.gradle-user-home'

#: The name of the shared home, relative to the user's home directory.
SHARED_HOME_NAME = '.gradle'

#: The entries of the shared home that are linked, not copied: read-mostly and
#: expensive to rebuild.
SHARED_ENTRIES = ('wrapper', 'jdks')

#: The one entry inside a Gradle version directory that stays private.
PRIVATE_ENTRY = 'cc-keystore'

#: A Gradle version directory is recognised by its NAME. It cannot be
#: recognised by the keystore inside it: a version whose configuration cache has
#: not run yet has no `cc-keystore/`, and linking such a directory whole would
#: let the keystore land in the shared home -- the failure this script exists
#: to prevent.
VERSION_DIR_RE = re.compile(r'^[0-9]+(\.[0-9]+)*')

#: The prefix every diagnostic carries, so a caller can tell them apart from
#: the output of the tool it wraps.
MESSAGE_PREFIX = 'setup-gradle-home: '


def is_version_dir(name: str) -> bool:
    """Whether a directory name is a Gradle version directory.

    @param name: the entry name inside a caches directory.
    @return: True when the name is a Gradle version directory.
    """
    return VERSION_DIR_RE.match(name) is not None


def visible_entries(directory: pathlib.Path) -> list[pathlib.Path]:
    """The entries of a directory the way a shell glob would yield them.

    A glob does not match dotfiles, and it yields nothing for a directory that
    does not exist. Both matter: a dotfile in the shared caches is not an entry
    to share.

    @param directory: the directory to list.
    @return: the non-hidden entries, sorted by name.
    """
    if not directory.is_dir():
        return []
    return sorted(
        child for child in directory.iterdir() if not child.name.startswith('.')
    )


def unlink_link(link: pathlib.Path) -> None:
    """Remove a link, tolerating the process that removed it first.

    Two worktrees may start at the same moment, and then both processes reach
    for the same link. The one that is slower finds it gone: the link it was
    going to remove is not there, which is the state it wanted anyway.

    A real directory in the place of the link is the other half of that race:
    one process unlinked the link and made a directory of its own there, and
    the second process -- which saw the link a moment ago -- tries to unlink a
    directory now. That directory holds state this worktree owns, so it stays,
    and the call that found it is not an error either: the caller wanted the
    link gone, and the link is gone.

    @param link: the path of the link to remove.
    """
    try:
        link.unlink()
    except FileNotFoundError:
        pass
    except IsADirectoryError:
        if link.is_symlink() or not link.is_dir():
            raise


def link_entry(target: pathlib.Path, link: pathlib.Path, kept: list[pathlib.Path]) -> None:
    """Link `target` at `link`, unless something that is not a link is there.

    A real directory at `link` is left alone: it holds state this worktree
    owns, and replacing it would throw that state away. A link at `link` is
    replaced -- a link is a link, wherever it points.

    Two worktrees may start at the same moment, and then both processes reach
    for the same link. Neither of them may remove the other's link to make
    room for its own: the second one would find the link gone, and the first
    one would find something that is not a link where its link was. So the
    link is made under a name of its own and moved into place with a rename,
    which replaces what is there in one step: whoever moves last wins, both
    point at the same target, and no one of them sees a half-made link.

    @param target: the directory the link points at.
    @param link: the path the link is created at.
    @param kept: collects the links that were left alone, for the report.
    """
    if not link.is_symlink() and link.exists():
        kept.append(link)
        return

    temporary = link.with_name(f'.{link.name}.{os.getpid()}.tmp')
    unlink_link(temporary)
    try:
        temporary.symlink_to(target)
    except FileExistsError:
        # The name is this process's own, so only a leftover of an earlier run
        # of it can be in the way.
        unlink_link(temporary)
        temporary.symlink_to(target)
    try:
        os.replace(temporary, link)
    except IsADirectoryError:
        # A real directory appeared at `link` while the link was being made:
        # it holds state this worktree owns, and it is left alone.
        unlink_link(temporary)
        kept.append(link)
    finally:
        unlink_link(temporary)


def share_version_directory(local_caches: pathlib.Path, shared_caches: pathlib.Path,
                            name: str, kept: list[pathlib.Path], err: TextIO) -> None:
    """Make one Gradle version directory a view of the shared one.

    The version directory is real here, its own entries are links, and its
    `cc-keystore/` is a private directory of its own.

    @param local_caches: the private home's caches directory.
    @param shared_caches: the shared home's caches directory.
    @param name: the name of the Gradle version directory.
    @param kept: collects the links that were left alone, for the report.
    @param err: where the diagnostics go.
    """
    shared_version = shared_caches / name
    local_version = local_caches / name

    # The old layout: the whole version directory was a link to the shared
    # one, and the keystore came with it. The link goes; the shared directory
    # it pointed at is untouched.
    if local_version.is_symlink():
        unlink_link(local_version)
    local_version.mkdir(parents=True, exist_ok=True)

    # The shared home owns the cache content, and the local directory is a
    # view of it. What the local directory holds as a real directory -- a
    # build wrote it there before the shared home had this version -- is moved
    # into the shared home and linked back, so the next worktree finds it there.
    if not shared_version.is_dir():
        try:
            # Another process may be giving the shared home the same version
            # at the same moment; the directory it created is the directory
            # this call wanted, and the rest of the version is still set up
            # here.
            shared_version.mkdir(parents=True, exist_ok=True)
        except OSError:
            err.write(f'{MESSAGE_PREFIX}the shared home has no {name} and cannot be given '
                      'one - it stays local\n')
            return

    for child in visible_entries(local_version):
        if child.name == PRIVATE_ENTRY:
            continue
        if child.is_symlink():
            continue
        if (shared_version / child.name).exists():
            continue
        # Moving a gigabyte across a filesystem boundary is a copy, and a
        # copy in a git hook is a hook that hangs. The content stays local in
        # that case: sharing is worth it, waiting is not.
        if os.stat(local_version).st_dev != os.stat(shared_version).st_dev:
            err.write(f'{MESSAGE_PREFIX}{name}/{child.name} stays local - the shared home '
                      'is on another filesystem\n')
            continue
        try:
            shutil.move(str(child), str(shared_version / child.name))
        except OSError:
            err.write(f'{MESSAGE_PREFIX}{name}/{child.name} could not be shared - it stays '
                      'local\n')

    # Every entry of the shared version directory is a link here, and the
    # keystore is the one thing that is not: it is private, and it is private
    # even when the shared home carries a stale one.
    for child in visible_entries(shared_version):
        if child.name == PRIVATE_ENTRY:
            continue
        link_entry(child, local_version / child.name, kept)

    keystore = local_version / PRIVATE_ENTRY
    if keystore.is_symlink():
        unlink_link(keystore)
    keystore.mkdir(parents=True, exist_ok=True)


def share_caches(private_home: pathlib.Path, shared_home: pathlib.Path,
                 kept: list[pathlib.Path], err: TextIO) -> None:
    """Make the private caches a view of the shared ones, keystore excluded.

    @param private_home: the private Gradle user home.
    @param shared_home: the real ~/.gradle of the user.
    @param kept: collects the links that were left alone, for the report.
    @param err: where the diagnostics go.
    """
    shared_caches = shared_home / 'caches'
    local_caches = private_home / 'caches'

    # The old layout linked `caches/` itself into the shared home. The link
    # goes -- whether or not the shared directory it pointed at still exists: a
    # dangling link is still a link into the shared home, and the day that
    # directory is back, the keystore lands in it again.
    if local_caches.is_symlink():
        unlink_link(local_caches)
        local_caches.mkdir(parents=True, exist_ok=True)

    if not shared_caches.is_dir():
        # The shared home has no caches at all. A version directory that is
        # still a link into it points at a directory that is gone: the link
        # goes, so the keystore cannot land in the shared home the day that
        # directory is back.
        for entry in visible_entries(local_caches):
            if entry.is_symlink():
                unlink_link(entry)
        return

    local_caches.mkdir(parents=True, exist_ok=True)

    # The Gradle versions: the shared home's and the local one's. A version
    # that only exists locally is a version the shared home does not have yet.
    names = {
        entry.name
        for entry in visible_entries(shared_caches) + visible_entries(local_caches)
        if is_version_dir(entry.name)
    }
    for name in sorted(names):
        share_version_directory(local_caches, shared_caches, name, kept, err)

    # Everything else in `caches/` is shared whole: the module cache, the
    # jar cache, and any default build-cache directory. The project's settings
    # explicitly select its own rootDir/build-cache for task output restoration.
    for entry in visible_entries(shared_caches):
        if is_version_dir(entry.name):
            continue
        link_entry(entry, local_caches / entry.name, kept)


def build_private_home(private_home: pathlib.Path, shared_home: pathlib.Path,
                       out: TextIO, err: TextIO) -> int:
    """Build the private Gradle home and report what was left alone.

    @param private_home: the private Gradle user home to build.
    @param shared_home: the real ~/.gradle of the user.
    @param out: where the path of the private home goes.
    @param err: where the diagnostics go.
    @return: the exit code: 0 when the layout was built.
    """
    private_home.mkdir(parents=True, exist_ok=True)
    kept: list[pathlib.Path] = []

    for name in SHARED_ENTRIES:
        target = shared_home / name
        if target.is_dir():
            link_entry(target, private_home / name, kept)

    share_caches(private_home, shared_home, kept, err)

    # daemon/ native/ notifications/ kotlin-profile/ .tmp/ are created by
    # Gradle on first use and are deliberately not linked -- daemon/ holds
    # registry.bin, which is the entire reason this script exists.
    if kept:
        err.write(f'{MESSAGE_PREFIX}left {len(kept)} existing entries alone '
                  '(this worktree owns them)\n')

    out.write(f'{private_home}\n')
    return 0


def main() -> int:
    """Build the private Gradle home of this checkout.

    @return: the exit code: 0 on success, 1 when the layout could not be built.
    """
    # The tree is derived from the script's own location, so a checkout that
    # carries the script builds its own private home -- the same rule the
    # Bash version followed.
    root = pathlib.Path(__file__).resolve().parent.parent
    private_home = root / PRIVATE_HOME_NAME
    home = pathlib.Path(os.environ.get('HOME') or str(pathlib.Path.home()))
    shared_home = home / SHARED_HOME_NAME

    try:
        return build_private_home(private_home, shared_home, sys.stdout, sys.stderr)
    except OSError as error:
        sys.stderr.write(f'{MESSAGE_PREFIX}{error}\n')
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
