---
title: 'The tag history is a described inventory, not a number in a snapshot'
date: 2026-12-18
status: accepted
tags: ['release', 'ci', 'semver']
issue: '#3640'
---

# The tag history is a described inventory, not a number in a snapshot

## Context

The previous decision measured the bootstrap: the base of the first automatic
release is the highest **stable** tag of the history, and that tag is `v0.2.2`.
The measurement answered one question — *which tag is the base* — and left the
second question open: *what does the rest of the history consist of, and how
does anybody know that the answer has not changed underneath us?*

The history carries twelve `v*` tags. Nine of them belong to GitHub releases:
seven are drafts, two are published, one (`v0.2.3-rc.2`) has no release at
all, and two (`v0.1.0`, `v0.2.0`) have neither a release nor a written reason.
The snapshot `config/docs/releases-snapshot.json` listed the three releases
that carried assets, which is a note about part of the history, not the
history.

A tag that nobody accounts for is the dangerous case. semantic-release reads
the *tags* of the branch to compute the next version: a tag that appears
without an explanation is a version that a commit did not earn, and a tag that
disappears without a decision is a version that was allocated and then lost.
Neither is visible in a list of releases.

## Decision

**Every `v*` tag of the history carries a state, and the state is checked
against the real history by a gate.**

1. **The base does not move.** The base is still `v0.2.2`, the highest stable
   tag. The inventory describes the other tags; it does not re-decide the base.
2. **A tag has a state, not a presence.** `config/docs/releases-snapshot.json`
   carries a `tag_states` entry for every tag of the history: `published`,
   `draft`, or `no-release` — and a tag without a release carries the *reason*
   it has none. A tag that is in git and not in the snapshot is a finding, not
   a silent difference.
3. **The snapshot refuses to lie.** `scripts/check-release-tags.py` no longer
   rewrites the snapshot on its own: a refresh that finds a tag without a
   release and without a reason is refused, and the CLI prints the tags it
   could not account for and exits non-zero. Two rules make that possible:
   - **R3** — every `v*` tag of the history is described by the snapshot;
   - **R4** — the states of the snapshot agree with the rest of the snapshot.
4. **The history is read from git, never from the snapshot.** The gate
   compares the snapshot against `git tag -l "v*"`, so a snapshot that was
   edited by hand to hide a tag fails the gate on the next run.

## Rationale

The alternative was to leave the inventory as prose: a table in a how-to that
lists what the tags were on the day somebody wrote it. That table is a
snapshot of a snapshot — it goes stale exactly like the file it replaced, and
nothing notices, because a stale document does not fail a build. Putting the
states in the file the gate already reads, and making the gate compare them
with git, turns the inventory from a claim into a check.

Refusing to refresh a snapshot that cannot explain a tag is the point of the
exercise. A refresh that quietly drops an unexplained tag is how an
unexplained tag becomes invisible: the next reader sees a complete inventory
and believes it. The refusal is the whole value of the rule — a gate that
cannot fail is not a gate.

The base was left alone deliberately. The inventory says *what the tags are*;
the version calculation says *where the count starts*. Two questions, two
answers, one owner each — the same rule the release pipeline follows for
everything else.

## Consequences

- `scripts/check-release-tags.py` reports a tag of the history that the
  snapshot does not describe, and a refresh refuses to write a snapshot that
  cannot explain a tag.
- `docs/how-to/release.md` carries the inventory of the twelve tags with their
  states, and the procedure for a tag that appears without an explanation: the
  record is corrected in the record, the history is not rewritten.
- Issue #3640 stays open. The tag inventory is done; the frozen list of the
  artifacts and version codes of each published release, and the recovery
  rehearsal of a partially failed release, are not.

## Links

- Issue #3640; #3636, #3648
- `config/docs/releases-snapshot.json` — the described inventory
- `scripts/check-release-tags.py` — the rules R3 and R4
- `scripts/tests/test_check_release_tags.py` — the tests that hold the rules
- `docs/how-to/release.md` — the bootstrap and the inventory
- `docs/decisions/2026-12-17-the-production-release-stays-blocked-until-the-tag-baseline-is-audited.md`
