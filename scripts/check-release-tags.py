#!/usr/bin/env python3
"""check-release-tags.py — every release must be able to describe itself.

`meta` proves a tag is on `main` with a green CI run. It says nothing about whether a
release came out of it, and nothing about whether the release that exists is
internally consistent. Those are two gaps this gate closes:

**R1 — every tag in the snapshot has a release, unless it is recorded as a known
failure.** Two tags predate any working release (`v0.1.0`, `v0.2.0`), and their runs
died for reasons that cannot be undone retroactively — one was rejected by `meta`,
the other by a version check that could not pass. A gate that demands a release for
them can never go green, which is the same "red by construction" advisory debt this
repository is trying to retire (#667). So the snapshot carries
`tags_without_release: {tag: reason}`, and R1 fires only for a tag that is neither
released nor explained. The point is to catch the *next* tag that produces nothing,
not to relitigate 2026-10-09.

**R2 — a release's own bookkeeping matches its own assets.** `publish` writes
`MANIFEST.txt` and `SHA256SUMS.txt`, then uploads whatever is in `dist/`. Nothing
checked that the manifest names the files that were actually attached, or that the
checksums cover them. The manifest step once wrote shell source into the file and left
`files=` empty (it had never run); nothing would have said so.

**R3 — the snapshot describes EVERY tag of the history.** The snapshot is the
inventory of the releases this repository has produced, and a tag that is not in it
is a version nobody has looked at. The gate compares the snapshot with the `v*` tags
of the checkout it runs in: a tag the history has and the snapshot does not is a
finding. Without this rule a new tag could appear, nobody would notice, and the
history would grow a version that no inventory accounts for — which is exactly how
an unconfirmed tag becomes the base of the next version without anybody deciding
that it should.

**R4 — every tag has a state.** The snapshot records, per tag, whether the release
is published, still a draft, or does not exist at all (`tag_states`). The state is
checked against what the snapshot says about the release itself, so the inventory
cannot claim a state the rest of the file contradicts.

Why a snapshot rather than live GitHub queries: the gate has to run locally, on
a developer machine with no token, and in CI. Same arrangement as
`check-backlog-issue-refs.py`, for the same reason.

What this gate deliberately does NOT do: download and hash the binaries. That is
380 MB per release and the hashes were computed at build time from the same files;
verifying them again proves the upload, not the release. What it verifies is the
claim each release makes about itself, which is the part that is written by hand.

Where it runs: the snapshot mode is release bookkeeping, so it does not belong
in every pull request -- an application change has no release to describe. It runs in
the local lane (cheap: one committed JSON file) and in CI exactly when the snapshot
itself changes. The mode that validates a release being published belongs to the
release workflow, and runs there against the files the release is made of.

Usage:
    python3 scripts/check-release-tags.py --snapshot config/docs/releases-snapshot.json
    python3 scripts/check-release-tags.py --snapshot ... --refresh   # via gh, needs auth
    python3 scripts/check-release-tags.py --dist dist --tag v1.2.3    # the release being published
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
from pathlib import Path

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

#: Files the release process writes itself; they are described by the release rather
#: than being artifacts, and `SHA256SUMS.txt` cannot hash itself.
BOOKKEEPING = {"SHA256SUMS.txt", "MANIFEST.txt"}

_CHECKSUM_LINE = re.compile(r"^([0-9a-f]{64})\s+\*?\./?(.+)$")

#: The shape of a tag this pipeline builds: `v1.2.3` or `v1.2.3-rc.1`.
#:
#: This is a SHAPE check, not a version parser: nothing here calculates a
#: version. The version of a release is its tag, decided by semantic-release,
#: and this gate only asks whether the tag looks like one this pipeline could
#: have built — a release named `nightly` or `latest` was not built by it, and
#: every comparison below would fail for the wrong reason.
_RELEASE_TAG = re.compile(r"^v?\d+\.\d+\.\d+(-[0-9A-Za-z][0-9A-Za-z.]*)?$")

#: The state a tag can be in, as the snapshot records it in `tag_states`.
STATE_PUBLISHED = "published"
STATE_DRAFT = "draft"
STATE_NO_RELEASE = "no-release"


def _version_of(tag: str) -> str:
    """The version a tag names: the tag without its leading `v`."""
    return tag[1:] if tag.startswith("v") else tag


def _is_prerelease(version: str) -> bool:
    """Whether a version carries a prerelease suffix."""
    return "-" in version


def _findings_for_release(release: dict) -> list[str]:
    """Return the findings for one release; empty means it is self-consistent."""
    findings: list[str] = []
    tag = release.get("tag", "<no tag>")

    assets = [a["name"] for a in release.get("assets", []) if "name" in a]
    if not assets:
        findings.append(f"{tag}: no assets attached")
        return findings

    # The tag must be a version the pipeline could have produced at all. A release for
    # `nightly` or `latest` was not built by this pipeline, and would fail every
    # version comparison below for the wrong reason.
    if not _RELEASE_TAG.match(tag):
        findings.append(f"{tag}: not a release version this pipeline builds")
        return findings
    version = _version_of(tag)

    # A prerelease tag must be marked prerelease, and a plain one must not be. The flag
    # is what makes `gh upgrade` and the releases page behave, and it is set from a
    # different line of the same workflow than the version.
    if bool(release.get("prerelease")) != _is_prerelease(version):
        findings.append(
            f"{tag}: prerelease flag is {release.get('prerelease')!r} but the tag says "
            f"prerelease={_is_prerelease(version)}"
        )

    artifacts = [a for a in assets if a not in BOOKKEEPING]
    if not artifacts:
        findings.append(f"{tag}: has bookkeeping files but no artifacts")

    checksums = release.get("sha256sums")
    if not checksums:
        findings.append(f"{tag}: no SHA256SUMS.txt — the release cannot be verified by a reader")
    else:
        listed = {}
        for line in checksums.splitlines():
            match = _CHECKSUM_LINE.match(line.strip())
            if match:
                listed[match.group(2).strip()] = match.group(1)
            elif line.strip():
                findings.append(f"{tag}: unparseable SHA256SUMS line: {line.strip()!r}")
        missing = sorted(a for a in artifacts if a not in listed)
        if missing:
            findings.append(f"{tag}: not covered by SHA256SUMS.txt: {', '.join(missing)}")
        # A checksum file that names a file nobody attached is worse than a short one:
        # it asserts a verification that cannot be performed.
        ghost = sorted(name for name in listed if name not in assets)
        if ghost:
            findings.append(
                f"{tag}: SHA256SUMS.txt names files that are not attached: {', '.join(ghost)}"
            )
        if "SHA256SUMS.txt" in listed:
            findings.append(f"{tag}: SHA256SUMS.txt hashes itself")

    manifest = release.get("manifest")
    if not manifest:
        findings.append(f"{tag}: no MANIFEST.txt")
    else:
        fields = dict(
            line.split("=", 1)
            for line in manifest.splitlines()
            if "=" in line and not line.startswith("#")
        )
        if fields.get("version") != version:
            findings.append(
                f"{tag}: MANIFEST.txt says version={fields.get('version')!r}, tag says {version!r}"
            )
        named = fields.get("files", "").split()
        if sorted(named) != sorted(artifacts):
            findings.append(
                f"{tag}: MANIFEST.txt names {len(named)} file(s), {len(artifacts)} artifact(s) are attached"
            )
    return findings


def describe_dist(dist: Path, tag: str, prerelease: bool | None) -> dict:
    """Describe the release staged in `dist/`, in the snapshot's own shape.

    The release workflow stages in `dist/` exactly the files it is about to attach,
    writes `MANIFEST.txt` and `SHA256SUMS.txt` beside them, and uploads the lot. That
    directory IS the release, described by the release's own files -- so it can be put
    through the same rules the snapshot's releases are put through.
    """

    def read(name: str) -> str:
        path = dist / name
        return path.read_text(encoding="utf-8") if path.is_file() else ""

    if prerelease is None:
        # A tag this pipeline could not build is reported by the rules
        # themselves; the flag is only needed to reach them.
        prerelease = _is_prerelease(_version_of(tag)) if _RELEASE_TAG.match(tag) else False

    return {
        "tag": tag,
        "prerelease": prerelease,
        "assets": [{"name": f.name} for f in sorted(dist.iterdir()) if f.is_file()],
        "sha256sums": read("SHA256SUMS.txt"),
        "manifest": read("MANIFEST.txt"),
    }


def _history_tags() -> set[str] | None:
    """The `v*` tags of this checkout; `None` when the history cannot be read.

    A checkout without the tags (a shallow clone, a tarball) cannot answer the
    question, and a question nobody can answer is not a failure: the comparison
    is simply not made. A checkout that HAS the tags is compared, and a tag the
    snapshot does not describe is a finding.
    """
    try:
        result = subprocess.run(
            ["git", "tag", "-l", "v*"],
            capture_output=True,
            text=True,
            cwd=Path.cwd(),
            check=True,
        )
    except (subprocess.CalledProcessError, OSError):
        return None
    return {line.strip() for line in result.stdout.splitlines() if line.strip()}


def _state_of(tag: str, by_tag: dict, exceptions: dict) -> str:
    """The state a tag is in, according to the rest of the snapshot."""
    release = by_tag.get(tag)
    if release is not None:
        return STATE_DRAFT if release.get("draft") else STATE_PUBLISHED
    return STATE_NO_RELEASE


def check(snapshot: dict, history_tags: set[str] | None = None) -> list[str]:
    """Every finding in the snapshot; empty means the releases are consistent.

    `history_tags` are the `v*` tags of the checkout the gate runs in. When they
    are given, the snapshot has to account for every one of them (R3); when they
    are not — a checkout without the tags — that comparison is simply not made.
    """
    findings: list[str] = []

    releases = snapshot.get("releases", [])
    by_tag = {}
    for release in releases:
        tag = release.get("tag")
        if tag in by_tag:
            findings.append(f"{tag}: appears twice in the snapshot")
        by_tag[tag] = release

    for tag in snapshot.get("tags", []):
        if tag not in by_tag and tag not in snapshot.get("tags_without_release", {}):
            findings.append(
                f"{tag}: tag has no release, and is not recorded in tags_without_release"
            )

    # An exception that names a release contradicts the snapshot.
    for tag in snapshot.get("tags_without_release", {}):
        if tag in by_tag:
            findings.append(f"{tag}: listed in tags_without_release but a release exists for it")

    # R3 — the inventory covers the history. A tag the history has and the
    # snapshot does not describe is a version nobody has looked at.
    if history_tags is not None:
        described = set(snapshot.get("tags", []))
        for tag in sorted(history_tags - described):
            findings.append(
                f"{tag}: the tag is in the history, but the snapshot does not describe it"
            )

    # R4 — every tag has a state, and the state agrees with the rest of the file.
    states = snapshot.get("tag_states")
    if states is not None:
        exceptions = snapshot.get("tags_without_release", {})
        for tag in sorted(set(states) - set(snapshot.get("tags", []))):
            findings.append(f"{tag}: tag_states describes a tag that is not in tags")
        for tag in snapshot.get("tags", []):
            state = states.get(tag)
            if state is None:
                findings.append(f"{tag}: no state in tag_states")
                continue
            expected = _state_of(tag, by_tag, exceptions)
            if state != expected:
                findings.append(f"{tag}: tag_states says {state!r}, the snapshot says {expected!r}")

    for release in releases:
        findings.extend(_findings_for_release(release))

    return findings


def refresh(path: Path, tags: list[str] | None = None) -> list[str]:
    """Refetch the snapshot from GitHub. Needs `gh` and a token.

    Assets are read one release at a time: `gh release list --json` does not accept
    `assets` at all (it offers createdAt / isDraft / isPrerelease / tagName / …), so
    the only route is `gh release view <tag> --json assets`. Drafts are included —
    they are releases, and a draft that has been sitting for a week is exactly what
    this gate should be able to see.

    The state of every tag is recorded, not only the tags that have a release: a
    tag whose release does not exist is part of the inventory too, and the reason
    for that is hand-written history.

    Returns the tags that have neither a release nor a recorded reason. The
    snapshot is NOT written when that list is not empty: a refresh must not excuse
    a tag nobody can explain.
    """
    listed = json.loads(
        subprocess.run(
            ["gh", "release", "list", "--limit", "100", "--json", "tagName,isDraft,isPrerelease"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
    )

    releases = []
    skipped = []
    for entry in listed:
        tag = entry["tagName"]
        if not _RELEASE_TAG.match(tag):
            # A release that is not a version release of this pipeline — the RPM
            # payload channel, for one — is not part of the inventory of the
            # versions, and it would fail every version comparison below for the
            # wrong reason.
            skipped.append(tag)
            continue
        view = json.loads(
            subprocess.run(
                ["gh", "release", "view", tag, "--json", "assets,isDraft,isPrerelease"],
                capture_output=True,
                text=True,
                check=True,
            ).stdout
        )
        release = {
            "tag": tag,
            "draft": view.get("isDraft", entry.get("isDraft")),
            "prerelease": view.get("isPrerelease", entry.get("isPrerelease")),
            "assets": [{"name": a["name"]} for a in view.get("assets", [])],
        }
        for field, asset in (("sha256sums", "SHA256SUMS.txt"), ("manifest", "MANIFEST.txt")):
            result = subprocess.run(
                ["gh", "release", "download", tag, "-p", asset, "-O", "-"],
                capture_output=True,
                text=True,
            )
            release[field] = result.stdout if result.returncode == 0 else ""
        releases.append(release)

    if tags is None:
        tags = subprocess.run(
            ["git", "tag", "-l", "v*"], capture_output=True, text=True, cwd=ROOT, check=True
        ).stdout.split()

    # The reasons in `tags_without_release` are hand-written history: GitHub has no
    # record of why v0.1.0 never produced a release, only that it did not. Dropping
    # them on refresh would turn every documented exception into a red finding and
    # send the next person looking for a reason that cannot be found. Entries for tags
    # that DO now have a release are dropped, because R1 checks that contradiction.
    existing = json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}
    released = {r["tag"] for r in releases}
    exceptions = {
        tag: reason
        for tag, reason in existing.get("tags_without_release", {}).items()
        if tag not in released
    }

    # A tag with neither a release nor a reason is a version nobody can explain.
    # The refresh refuses rather than excuse it.
    unaccounted = sorted(tag for tag in tags if tag not in released and tag not in exceptions)
    if unaccounted:
        return unaccounted

    states = {}
    by_tag = {r["tag"]: r for r in releases}
    for tag in tags:
        states[tag] = _state_of(tag, by_tag, exceptions)

    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(
            {
                "tag_states": states,
                "tags": sorted(tags),
                "releases": releases,
                "tags_without_release": exceptions,
            },
            indent=2,
            sort_keys=True,
        )
        + "\n",
        encoding="utf-8",
    )
    print(f"refreshed {path}: {len(releases)} release(s), {len(tags)} tag(s)")
    if skipped:
        print(f"not a version release, not in the inventory: {', '.join(skipped)}")
    return []


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------


@click.command()
@click.option(
    "--snapshot",
    type=click.Path(exists=True, path_type=Path),
    default=ROOT / "config/docs/releases-snapshot.json",
    help="path to the releases snapshot (default: config/docs/releases-snapshot.json)",
)
@click.option(
    "--refresh", "do_refresh", is_flag=True, help="refetch snapshot from GitHub (needs auth)"
)
@click.option(
    "--dist",
    "dist",
    type=click.Path(exists=True, file_okay=False, path_type=Path),
    help="validate the release staged in this directory, instead of the snapshot",
)
@click.option("--tag", help="the tag being published (required with --dist)")
@click.option(
    "--prerelease/--no-prerelease",
    "prerelease",
    default=None,
    help="the prerelease flag of the release (default: derived from the tag)",
)
@click.pass_context
def cli(
    ctx: click.Context,
    snapshot: Path,
    do_refresh: bool,
    dist: Path | None,
    tag: str | None,
    prerelease: bool | None,
) -> None:
    if do_refresh:
        unaccounted = refresh(snapshot)
        if unaccounted:
            click.echo(
                "::error::these tags have neither a release nor a recorded reason:",
                err=True,
            )
            for entry in unaccounted:
                click.echo(f"  {entry}", err=True)
            click.echo(
                "Record why each of them has no release in `tags_without_release`, "
                "then refresh again. The snapshot was not written.",
                err=True,
            )
            raise ctx.exit(VALIDATION_FAILURE)
        raise ctx.exit(CLEAN)

    if dist is not None:
        # The release being published, described by the files it is made of. The
        # release workflow owns this: the release exists there, and nowhere else.
        if not tag:
            click.echo("ERROR: --dist needs --tag: a release is described by its tag.", err=True)
            raise ctx.exit(IO_ERROR)
        release = describe_dist(dist, tag, prerelease)
        findings = _findings_for_release(release)
        if not findings:
            click.echo(
                f"check-release-tags.py: OK — {tag} describes itself "
                f"({len(release['assets'])} file(s) in {dist})"
            )
            raise ctx.exit(CLEAN)
        for finding in findings:
            click.echo(f"::error::{finding}")
        click.echo(f"{len(findings)} release problem(s)", err=True)
        raise ctx.exit(VALIDATION_FAILURE)

    if not snapshot.is_file():
        click.echo(f"ERROR: snapshot not found: {snapshot}", err=True)
        click.echo(
            "Run `python3 scripts/check-release-tags.py --refresh` to fetch the current release state.",
            err=True,
        )
        raise ctx.exit(IO_ERROR)

    snapshot_data = json.loads(snapshot.read_text(encoding="utf-8"))
    findings = check(snapshot_data, history_tags=_history_tags())
    if not findings:
        count = len(snapshot_data.get("releases", []))
        described = len(snapshot_data.get("tags", []))
        click.echo(
            f"check-release-tags.py: OK — {count} release(s), {described} tag(s) described, "
            "tags and assets consistent"
        )
        raise ctx.exit(CLEAN)

    for finding in findings:
        click.echo(f"::error::{finding}")
    click.echo(f"{len(findings)} release problem(s)", err=True)
    raise ctx.exit(VALIDATION_FAILURE)


if __name__ == "__main__":
    raise SystemExit(run(cli))
