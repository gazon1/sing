#!/usr/bin/env python3
"""check-buf-breaking.py — the Protobuf contract's structural gate (#3754).

## What this checks

Five things, in this order:

1. "buf format --diff --exit-code" — the schema is formatted the way Buf
   formats it. A formatted schema is a schema whose diff is a schema change,
   and not a whitespace change.
2. "buf lint" — the schema is well formed under the workspace's lint rules
   (STANDARD).
3. "buf build" — the schema compiles into an image. A schema that does not
   build is not a contract.
4. "buf breaking --against <merge-base>" — the schema is still compatible
   with the one on the default branch.
5. Compare the workspace with every distinct supported release schema (#3763)
   and the Backup v1 schema from before the workspace move (#3802).

And then the fixtures: the rules are exercised against schemas that exist to
be broken, so that the gate is seen to fail before it is trusted to fail.
Every verdict there is Buf's — this script does not compare schemas itself,
and it has no schema-diff implementation of its own.

## The baseline

The comparison is against the **merge-base** of the default branch, not
against its tip and not against a registry. The merge-base is the contract
the branch started from; the tip is the contract the branch is proposing to
replace, and comparing against it would let a branch rewrite the contract
and check the rewrite against itself.

The base ref is origin/dev, dev, origin/main or main, in that order, and
--base or SGATE_BASE_REF override it. A named base that does not exist, or
has no merge-base with HEAD, is a failure: an unmeasurable comparison is not
a pass.

CI names the base explicitly, and the base it names is the WHOLE range of the
event, not its last commit. A pull request names the branch it targets. A
push names the revision the branch was at BEFORE the push — `github.event.before`
— so a push of two commits is compared as one range, and a change that broke
the schema in the first of them is inside the comparison. `HEAD^` would name
only the last commit of the push, and a break in the commit before it would
fall out of the comparison.

The first push of a branch has no previous revision: the event carries the
all-zero SHA, which names no commit. That is the absence of a baseline, not a
pass — the gate says so and falls back to the base branches above, and if none
of them exists in the checkout the comparison cannot be made and the gate
fails.

The comparison is against Git, not against the Buf Schema Registry: the
contract's source of truth is the repository, and a registry would be a
second copy of it that ordinary pull-request validation would need an
account to read.

## What this does NOT check

**It does not check that the contract is semantically compatible.** Buf
answers "can an old client read this"; it cannot answer "does this mean the
same thing". A field that changes its meaning without changing its type is
wire-compatible and semantically broken, and no schema tool can see it.

**It does not check the JSON transport.** The legacy JSON protocol is a
separate contract with its own rules, and the rollout keeps it working on its
own terms.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

# First integrated Sync Protobuf contract. Earlier release tags contain no
# production Protobuf contract. Moving this floor retires releases and needs
# an explicit support-policy review; see protobuf-contract-gate.md.
SUPPORTED_RELEASE_FLOOR = "806b2b3ce62283414f378ab8191553001daffe13"

# Backup archive lifetime is independent of the client release window. This
# is the old typed schema before it moved into the Buf workspace.
LEGACY_BACKUP_SCHEMA_REVISION = "806b2b3ce62283414f378ab8191553001daffe13"

CLEAN = 0
VALIDATION_FAILURE = 1

#: The refs the base branch is looked for under, in the order they are tried.
#:
#: origin/dev first: dev is this repository's default branch, and a pull
#: request targets it. The main candidates follow for the checkout whose
#: remote has no dev — a fork, or a branch cut from main.
_BASE_CANDIDATES = (
    "origin/dev",
    "dev",
    "refs/remotes/origin/dev",
    "refs/heads/dev",
    "origin/main",
    "main",
    "refs/remotes/origin/main",
    "refs/heads/main",
)

#: The revision a push event carries when the branch did not exist before the
#: push: the all-zero SHA. It names no commit, so it is neither a baseline
#: nor a merge-base - it is the absence of one, and it must not be mistaken
#: for a comparison that found nothing wrong.
_ZERO_REVISION = "0" * 40

#: The fixture variants, and the verdict each one must get.
#:
#: The table is the claim the gate makes about itself. tools/buf-fixtures/
#: holds the schemas; this is the list of what must happen to them.
_FIXTURE_EXPECTATIONS = (
    # The message fields: a field that is added, a number that is reused, a
    # type that changes, and a field that is deleted with and without its
    # reservation.
    ("safe-additive", True),
    ("field-number-reuse", False),
    ("wire-incompatible-type", False),
    ("unreserved-removal", False),
    # The field deleted with HALF of its reservation: the number is reserved,
    # the name is not. The number half of the rule is satisfied and the name
    # half is not, so only the name rule can forbid this — which is what
    # makes the row a proof that the name rule is in force.
    ("field-number-reserved-removal", False),
    ("reserved-removal", True),
    # The enum values: the same three shapes, on an enum value instead of a
    # field. An enum value is a number on the wire and a name in the code, so
    # deleting one takes both, and the reservation rules say which of the two
    # has to be reserved.
    ("enum-unreserved-removal", False),
    ("enum-number-reserved-removal", False),
    ("enum-reserved-removal", True),
)


class GateFailure(Exception):
    """A check that could not be made, or that failed."""


def find_buf() -> list[str]:
    """The command that runs Buf.

    Buf is pinned in mise.toml, so a developer who has run "mise install"
    has it on PATH and CI has it on PATH after the mise action. When it is
    not on PATH, "mise exec" is asked for it — the pin is the same either way,
    so the fallback cannot quietly run a different Buf.
    """
    found = shutil.which("buf")
    if found:
        return [found]
    mise = shutil.which("mise")
    if mise:
        return [mise, "exec", "--", "buf"]
    raise GateFailure(
        "Buf is not installed. It is pinned in mise.toml — run 'mise install' "
        "(or 'just setup') and try again."
    )


def run(
    command: list[str],
    cwd: Path,
    *,
    check: bool = False,
) -> subprocess.CompletedProcess[str]:
    """Runs a command and returns its result."""
    return subprocess.run(
        command,
        cwd=cwd,
        capture_output=True,
        text=True,
        check=check,
    )


def git(root: Path, *args: str) -> str:
    """Runs a git command in the checkout and returns its stdout."""
    try:
        result = run(["git", *args], root)
    except OSError as exc:  # pragma: no cover - git is absent from the machine
        raise GateFailure(f"git cannot be run: {exc}") from exc
    if result.returncode != 0:
        raise GateFailure(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout.strip()


def ref_exists(root: Path, ref: str) -> bool:
    """Whether the checkout knows the ref."""
    try:
        result = run(["git", "rev-parse", "--verify", "--quiet", ref + "^{commit}"], root)
    except OSError:  # pragma: no cover - git is absent from the machine
        return False
    return result.returncode == 0


def merge_base(root: Path, ref: str) -> str | None:
    """The merge-base of the ref and HEAD, or None when there is none."""
    try:
        result = run(["git", "merge-base", ref, "HEAD"], root)
    except OSError:  # pragma: no cover - git is absent from the machine
        return None
    if result.returncode != 0:
        return None
    return result.stdout.strip() or None


def resolve_base(root: Path, explicit: str | None) -> tuple[str, str]:
    """The revision the contract is compared against, and a label for it."""
    if explicit:
        if _is_zero_revision(explicit):
            raise GateFailure(
                "the requested base is the zero revision — it names no commit, "
                "so there is nothing to compare against"
            )
        if not ref_exists(root, explicit):
            raise GateFailure(f"the requested base '{explicit}' does not exist in this checkout")
        found = merge_base(root, explicit)
        if not found:
            raise GateFailure(f"the requested base '{explicit}' has no merge-base with HEAD")
        return found, f"merge-base({explicit}, HEAD) = {found[:12]}"

    from_env = os.environ.get("SGATE_BASE_REF", "").strip()
    if _is_zero_revision(from_env):
        # The first push of a branch has no previous revision: the push event
        # carries the zero SHA. That is not a baseline - it names no commit -
        # so the comparison falls back to the base branches below and says so
        # out loud. The fallback is not a silent pass: it either finds a base
        # to compare against or the gate fails.
        print(
            "SGATE_BASE_REF is the zero revision — this push has no previous "
            "revision, so the contract is compared against the default base "
            "branch instead",
            file=sys.stderr,
        )
        from_env = ""
    if from_env:
        if not ref_exists(root, from_env):
            raise GateFailure(f"SGATE_BASE_REF='{from_env}' does not exist in this checkout")
        found = merge_base(root, from_env)
        if not found:
            raise GateFailure(f"SGATE_BASE_REF='{from_env}' has no merge-base with HEAD")
        return found, f"merge-base({from_env}, HEAD) = {found[:12]}"

    for candidate in _BASE_CANDIDATES:
        if not ref_exists(root, candidate):
            continue
        found = merge_base(root, candidate)
        if not found:
            continue
        return found, f"merge-base({candidate}, HEAD) = {found[:12]}"

    raise GateFailure(
        "no base branch was found in this checkout (looked for "
        + ", ".join(_BASE_CANDIDATES)
        + "). The comparison has no base, and a comparison without a base is "
        "not a pass."
    )


def _is_zero_revision(ref: str) -> bool:
    """Whether the ref is the all-zero revision — the absence of a commit."""
    return ref == _ZERO_REVISION


def check_workspace(root: Path, buf: list[str]) -> None:
    """Format, lint and build the contract's workspace."""
    steps = (
        (["format", "--diff", "--exit-code"], "the schema is formatted the way Buf formats it"),
        (["lint"], "the schema passes the workspace's lint rules"),
        (["build"], "the schema builds into an image"),
    )
    for arguments, description in steps:
        result = run([*buf, *arguments], root)
        if result.returncode != 0:
            raise GateFailure(
                f"{description} — 'buf {' '.join(arguments)}' failed:\n"
                + (result.stdout or result.stderr).strip()
            )


def check_breaking(
    root: Path, buf: list[str], base: str, label: str, *, allow_empty: bool = True
) -> None:
    """The contract against the contract on the base branch."""
    result = run([*buf, "breaking", "--against", f".git#ref={base}", "."], root)
    output = (result.stdout + result.stderr).strip()
    if result.returncode == 0:
        return
    # A base branch that has no schema yet is a real state, not a failure:
    # the contract is new, and there is nothing to be incompatible with. It is
    # announced, because a comparison that ran against nothing must not look
    # like a comparison that found nothing wrong.
    if allow_empty and "had no .proto files" in output:
        print(f"the base branch ({label}) carries no schema yet — nothing to compare against")
        return
    raise GateFailure(f"the contract is not compatible with the base branch ({label}):\n{output}")


def check_supported_releases(root: Path, buf: list[str], floor: str) -> list[str]:
    """Check every release tag in the reviewed support window, once per schema tree."""
    if not ref_exists(root, floor):
        raise GateFailure(f"the supported release floor {floor} is missing")
    tags = git(root, "tag", "--list", "v*", "--contains", floor).splitlines()
    seen: set[str] = set()
    report: list[str] = []
    # The floor itself protects the initial contract even before its first release.
    for ref in [floor, *tags]:
        revision = git(root, "rev-parse", f"{ref}^{{commit}}")
        tree = git(root, "rev-parse", f"{revision}:proto")
        if tree not in seen:
            check_breaking(root, buf, revision, f"supported release {ref}", allow_empty=False)
            seen.add(tree)
        report.append(f"  supported release {ref} ({revision[:12]})")
    return report


def check_legacy_backup(root: Path, buf: list[str], revision: str) -> None:
    """Protect the Backup v1 wire fields against the pre-workspace Git schema."""
    source = git(root, "show", f"{revision}:shared/src/commonMain/proto/backup.proto")
    original_package = "package com.singularity.todo.core.backup;"
    if source.count(original_package) != 1:
        raise GateFailure("the legacy Backup schema does not have its original package")
    # The package/path relocation was deliberate. Normalize only that header so
    # Buf compares the existing message identities and field numbers directly.
    normalized = source.replace(
        original_package,
        'package backup.v1;\noption java_package = "com.singularity.todo.core.backup";',
    )
    with tempfile.TemporaryDirectory() as work:
        baseline = Path(work)
        schema = baseline / "backup/v1/backup.proto"
        schema.parent.mkdir(parents=True)
        schema.write_text(normalized, encoding="utf-8")
        result = run([*buf, "breaking", "--against", str(baseline), "."], root)
        if result.returncode != 0:
            raise GateFailure(
                "the contract is not compatible with legacy Backup v1:\n"
                + (result.stdout + result.stderr).strip()
            )


def build_image(root: Path, buf: list[str], directory: Path, destination: Path) -> None:
    """Builds an image out of a fixture directory."""
    result = run([*buf, "build", str(directory), "-o", str(destination)], root)
    if result.returncode != 0:
        raise GateFailure(
            f"the fixture {directory.name} does not build: "
            + (result.stdout + result.stderr).strip()
        )


def check_fixtures(root: Path, buf: list[str]) -> list[str]:
    """The rules against schemas that exist to be broken.

    Returns the lines of the report, so the caller can print them.
    """
    fixtures = root / "tools" / "buf-fixtures"
    baseline = fixtures / "baseline"
    variants = fixtures / "variants"
    if not baseline.is_dir():
        raise GateFailure(f"the fixtures are gone: {baseline} does not exist")

    report: list[str] = []
    with tempfile.TemporaryDirectory() as work:
        images = Path(work)
        baseline_image = images / "baseline.binpb"
        build_image(root, buf, baseline, baseline_image)

        for name, must_pass in _FIXTURE_EXPECTATIONS:
            variant = variants / name
            if not variant.is_dir():
                raise GateFailure(f"the fixture variant {name} is gone: {variant} does not exist")
            variant_image = images / f"{name}.binpb"
            build_image(root, buf, variant, variant_image)

            result = run(
                [*buf, "breaking", "--against", str(baseline_image), str(variant_image)],
                root,
            )
            passed = result.returncode == 0
            if passed != must_pass:
                raise GateFailure(
                    f"the fixture '{name}' {'passed' if passed else 'failed'} the gate, and it "
                    f"must {'pass' if must_pass else 'fail'}:\n"
                    + (result.stdout + result.stderr).strip()
                )
            report.append(f"  {name}: {'passes' if must_pass else 'fails'} — as it must")
    return report


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="the Protobuf contract's structural gate")
    parser.add_argument(
        "--root", default=None, help="the checkout to check (default: the current one)"
    )
    parser.add_argument("--base", default=None, help="the base ref to compare against")
    args = parser.parse_args(argv)

    root = Path(args.root).resolve() if args.root else Path.cwd().resolve()
    try:
        buf = find_buf()
        check_workspace(root, buf)
        base, label = resolve_base(root, args.base)
        check_breaking(root, buf, base, label)
        releases = check_supported_releases(root, buf, SUPPORTED_RELEASE_FLOOR)
        check_legacy_backup(root, buf, LEGACY_BACKUP_SCHEMA_REVISION)
        report = check_fixtures(root, buf)
    except GateFailure as failure:
        print(f"Buf gate failed: {failure}", file=sys.stderr)
        return VALIDATION_FAILURE

    print(f"Buf gate passed ({label}):")
    print("  the workspace is formatted, linted and built")
    print("  the contract is compatible with the base branch and legacy Backup v1")
    for line in [*releases, *report]:
        print(line)
    return CLEAN


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
