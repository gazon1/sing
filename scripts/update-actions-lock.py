#!/usr/bin/env python3
"""update-actions-lock.py — put a third-party action into the lock file.

The lock file (`.github/pkl/actions.lock.yml`) is the single source of truth
for the commit every third-party action is pinned to, and for the version that
commit belongs to. This script writes one entry into it.

    python3 scripts/update-actions-lock.py actions/checkout@v7

The version is resolved against the upstream repository with
`git ls-remote --tags`, which is the same source GitHub itself reads: no
API token, no rate limit, no second index of releases. An annotated tag is
peeled to the commit it points at, because a workflow that pins a tag object
is a workflow that cannot run.

Renovate owns the same file for the same job (it moves an entry to a new
version and a new commit). This script is the manual path: it is what adds an
action that no release exists for yet, and what moves an entry when the
version is chosen by hand.

Usage:
    python3 scripts/update-actions-lock.py actions/checkout@v7
    python3 scripts/update-actions-lock.py
    python3 scripts/update-actions-lock.py --list
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
LOCK_FILE = REPO_ROOT / ".github" / "pkl" / "actions.lock.yml"

ENTRY_PATTERN = re.compile(
    r"^(?P<indent>\s*)- uses: (?P<base>\S+)@(?P<sha>[0-9a-f]{40}) # (?P<version>\S+)\s*$"
)
SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")


class LockError(RuntimeError):
    """A failure that leaves the lock file untouched."""


_VERIFICATION_TOKEN = object()


class VerifiedCommit(str):
    """A SHA proven to identify a commit object in the upstream repository.

    Only `verify_commit_object()` may construct this value. `write_entry()`
    requires it, so a syntactically-valid but unverified SHA cannot be written
    to the lock file.
    """

    __slots__ = ("base", "version", "tag")

    def __new__(
        cls,
        sha: str,
        *,
        base: str,
        version: str,
        tag: str,
        _token: object = None,
    ) -> "VerifiedCommit":
        if _token is not _VERIFICATION_TOKEN:
            raise TypeError(
                "VerifiedCommit cannot be constructed directly; use verify_commit_object()."
            )
        value = str.__new__(cls, sha)
        value.base = base
        value.version = version
        value.tag = tag
        return value


def validate_sha_format(sha: str, *, base: str, version: str) -> str:
    """Syntactic check: a commit reference is exactly 40 lowercase hex chars."""
    if not SHA_PATTERN.match(sha):
        raise LockError(
            f"The tag '{version}' of {base} points at '{sha}', which is not a valid "
            "commit SHA (expected 40 lowercase hexadecimal characters)."
        )
    return sha


def verify_commit_object(*, base: str, tag: str, sha: str, url: str) -> VerifiedCommit:
    """Verify that `sha` is a commit object in the upstream repository.

    The object is fetched into an isolated temporary Git repository which is
    removed afterwards. The caller's working repository is never modified.
    """
    validate_sha_format(sha, base=base, version=tag)
    with tempfile.TemporaryDirectory(prefix="actions-lock-verify-") as tmp:
        env = {
            k: v
            for k, v in os.environ.items()
            if k not in {"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"}
        }
        env["GIT_TERMINAL_PROMPT"] = "0"
        init = subprocess.run(
            ["git", "init", "-q"],
            cwd=tmp,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )
        if init.returncode != 0:
            raise LockError(
                f"Could not create a temporary Git repository to verify "
                f"'{sha}' for {base}@{tag}: {init.stderr.strip()}"
            )
        # Fetch the real tag ref (not the peeled ^{} pseudo-ref, which is not a
        # fetchable refspec). The target object is available in the temp repo
        # afterwards, so we can inspect its type without touching the caller's
        # working repository.
        fetch = subprocess.run(
            [
                "git",
                "fetch",
                "--depth=1",
                "--no-tags",
                url,
                f"refs/tags/{tag}:refs/actions-lock-verify/tag",
            ],
            cwd=tmp,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )
        if fetch.returncode != 0:
            raise LockError(
                f"Could not fetch '{tag}' of {base} to verify object {sha}: "
                f"{fetch.stderr.strip()}"
            )
        cat = subprocess.run(
            ["git", "cat-file", "-t", sha],
            cwd=tmp,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )
        if cat.returncode != 0:
            raise LockError(
                f"Could not verify the type of '{sha}' for {base}@{tag}: "
                f"{cat.stderr.strip()}"
            )
        object_type = cat.stdout.strip()
    if object_type != "commit":
        raise LockError(
            f"The tag '{tag}' of {base} points at '{sha}', which is a "
            f"{object_type}, not a commit."
        )
    return VerifiedCommit(
        sha,
        base=base,
        version=tag,
        tag=tag,
        _token=_VERIFICATION_TOKEN,
    )


def entries(text: str) -> list[tuple[str, str, str, str]]:
    """Every entry of the lock file, as (indent, base, sha, version)."""
    found = []
    for line in text.splitlines():
        match = ENTRY_PATTERN.match(line)
        if match is not None:
            found.append(
                (
                    match.group("indent"),
                    match.group("base"),
                    match.group("sha"),
                    match.group("version"),
                )
            )
    return found


def resolve(
    base: str,
    version: str,
    *,
    repository_url: str | None = None,
) -> VerifiedCommit:
    """The commit the upstream tag points at.

    The candidates are tried in order, and the first one that exists wins.
    The preference is *not* "any peeled tag over any direct tag": that
    answers with the commit of the fallback when the preferred tag is a
    lightweight one, and the operator asked for the preferred tag.
    """
    parts = base.split("/")
    if len(parts) < 2:
        raise LockError(f"'{base}' is not an owner/repository pair.")
    owner, repository = parts[0], parts[1]
    # An action that lives in a subdirectory of a repository is tagged in one
    # of two ways: `gradle/actions/setup-gradle` is tagged `setup-gradle@v5`,
    # while the two halves of `actions/cache` are tagged `v4` each. The tag
    # that exists wins.
    tags = [version] if len(parts) == 2 else [f"{parts[2]}@{version}", version]
    url = repository_url or f"https://github.com/{owner}/{repository}.git"
    result = subprocess.run(
        ["git", "ls-remote", "--tags", url],
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise LockError(f"Could not read the tags of {base}: {result.stderr.strip()}")

    commits: dict[str, str] = {}
    for line in result.stdout.splitlines():
        sha, _, ref = line.partition("\t")
        if ref:
            commits[ref] = sha

    for candidate in tags:
        # An annotated tag is peeled to the commit it points at, because a
        # workflow that pins a tag object is a workflow that cannot run.
        sha = commits.get(f"refs/tags/{candidate}^{{}}")
        if sha is None:
            sha = commits.get(f"refs/tags/{candidate}")
        if sha is None:
            continue
        # Syntactic check first so obviously broken refs fail fast with a clear
        # message. The real type check below proves the object is a commit.
        validate_sha_format(sha, base=base, version=candidate)
        return verify_commit_object(base=base, tag=candidate, sha=sha, url=url)

    raise LockError(f"'{base}' has no tag '{' or '.join(tags)}'.")


def write_entry(text: str, base: str, sha: str | VerifiedCommit, version: str) -> str:
    """The lock file with the entry for `base` set to `sha` and `version`."""
    if not isinstance(sha, VerifiedCommit):
        raise LockError(
            f"Refusing to write an unverified SHA for {base}@{version}. "
            "Resolve the action through resolve(), which verifies the object is a commit."
        )
    validate_sha_format(sha, base=base, version=version)
    lines = text.splitlines()
    updated = False
    for index, line in enumerate(lines):
        match = ENTRY_PATTERN.match(line)
        if match is None or match.group("base") != base:
            continue
        lines[index] = f"{match.group('indent')}- uses: {base}@{sha} # {version}"
        updated = True
        break
    if not updated:
        indent = "      "
        for existing in entries(text):
            indent = existing[0]
        block = [
            f"{indent}- uses: {base}@{sha} # {version}",
        ]
        insert_at = len(lines)
        for index in range(len(lines) - 1, -1, -1):
            if ENTRY_PATTERN.match(lines[index]) is not None:
                insert_at = index + 1
                break
        lines[insert_at:insert_at] = block
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "action",
        nargs="?",
        help="the action to pin, as owner/repository@version",
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="list the entries of the lock file and exit",
    )
    args = parser.parse_args(argv)

    if not LOCK_FILE.is_file():
        print(f"error: {LOCK_FILE} does not exist.", file=sys.stderr)
        return 1
    text = LOCK_FILE.read_text(encoding="utf-8")

    if args.list:
        for _, base, sha, version in entries(text):
            print(f"{base}@{version} {sha}")
        return 0

    if not args.action:
        for _, base, sha, version in entries(text):
            print(f"{base}@{version} {sha}")
        return 0

    if "@" not in args.action:
        print(
            "error: the action must carry a version, as owner/repository@version.",
            file=sys.stderr,
        )
        return 1
    base, _, version = args.action.partition("@")

    try:
        sha = resolve(base, version)
        updated = write_entry(text, base, sha, version)
    except LockError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1

    LOCK_FILE.write_text(updated, encoding="utf-8")
    print(f"{base}@{version} -> {sha}")
    print("Run 'just workflows' to regenerate the workflows that use it.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
