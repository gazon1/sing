---
title: 'The release body is cut at the limit GitHub puts on it'
date: 2026-12-25
status: accepted
tags: ['release', 'tooling']
---

# The release body is cut at the limit GitHub puts on it

## Context

The first automatic release of this repository carries the commits of two
months: `v0.2.2` is the highest **stable** tag before it, and semantic-release
counts from there (ADR
`2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`). The
release it computed was `0.3.0`, and the notes it wrote for it are 165487
characters long.

GitHub accepts a release body of at most 125000 characters. The publication of
the release therefore failed with

```
Validation Failed: {"resource":"Release","code":"custom","field":"body","message":"body is too long (maximum is 125000 characters)"}
```

The failure is not a cosmetic one. The draft is created by the publication
step, so a body that GitHub refuses means **no draft at all** — and the
publisher of `release.yml` waits for that draft before it publishes anything
(ADR `2026-12-17-the-ci-gate-is-the-only-verdict.md`). The tag was pushed and
the build ran, and the release that was built had nowhere to land: the run
ended with a draft that does not exist.

The limit is GitHub's, and it is not a limit this repository can raise. The
number of commits between two stable releases is a fact about the work, not a
choice: a release that carries thousands of commits writes notes that are
thousands of lines long.

## Idea

Three ways out, and none of them is "wait for a smaller release":

1. **Write shorter notes.** The notes would have to omit commits, or the
   commit links, to stay under the limit. The size is driven by the *number*
   of commits, not by the length of each line, so this only moves the wall
   further down the road.
2. **Publish the notes somewhere else** — a file in the repository, a second
   release, a wiki page. The GitHub Release is the changelog of this
   repository, and a reader of the release would have to go somewhere else to
   read what changed.
3. **Cut the body.** The body GitHub reads is cut at a line boundary, and the
   body says that it was cut and where the whole list is.

## Decision

**The release body is cut by a local semantic-release plugin, and the cut is
stated in the body.**

`scripts/release/semantic-release-notes-limit.cjs` is a `prepare` step of
semantic-release: it runs after the notes are generated and before the
publication, and it shortens `nextRelease.notes` when they are longer than
120000 characters. The cut is at a line boundary, and the body ends with the
sentence that the whole list of the commits is in the compare link — a link
that is the first line of the notes and that the cut never removes.

The notes themselves are not shortened: every commit is still analysed, still
counted and still listed, and the version the release takes is still decided by
the same rules as before. Only the body that GitHub reads is cut, and the body
says so.

The plugin is a local plugin of the repository, named by a path in
`.releaserc.json`. It is not a dependency: the release toolchain of this
repository stays exactly the one `package-lock.json` names, and the plugin is a
file of the repository that the release reads.

**A step of a plugin is called as `step(pluginConfig, context)`.** The
context — the thing that carries `nextRelease` — is the SECOND argument; the
first one is the configuration of the plugin. A plugin that reads the context
from the first argument reads the configuration instead, finds no release
there, and does nothing at all: silently, without a warning, because a plugin
that does nothing is a plugin that is not there. The body then reaches GitHub
whole, and GitHub refuses it in the very place this plugin was written for.

For the same reason a dry run does not prove that this plugin works:
semantic-release skips the `prepare` step in the dry-run mode, so the only run
that exercises the plugin is a run that publishes.

## Rationale

The failure this fixes is silent in the worst way: the tag is pushed, the
build runs, the artifacts are verified, and then the publication fails — and
the draft the publisher waits for is never created. A release that is built
and never published is the failure the pipeline is most afraid of, and it was
caused by a limit that does not move.

Cutting the body keeps the promise the pipeline makes — the GitHub Release is
the changelog, and it carries the list of the commits — while making the body
something GitHub accepts. The alternative, a shorter format for the notes,
would have replaced a limit that is known and measured with a limit that is
also known but moves with the size of the history: the next release that
carries more commits would fail in the same place, and nobody would know how
much headroom was left.

The cut is stated in the body because a body that ends in the middle of a list
without saying so reads as a complete list. The compare link is at the top of
the notes, so the reader who wants the whole list has it in the same body.

## Consequences

- The release of a history with thousands of commits publishes instead of
  failing at the publication step.
- The body of such a release is cut, and it says so. The list of the commits
  in it is complete up to the cut.
- The cut is a property of the release policy, so it is covered by the tests
  of the policy (`scripts/tests/test_release_policy.py`) and the plugin is part
  of the `release_policy` lane of CI: a change of the plugin runs the tests
  that read it.
- The number 125000 is GitHub's and not this repository's. The plugin keeps
  5000 characters of room for the sentence that says the body was cut.

## Links

- `scripts/release/semantic-release-notes-limit.cjs` — the plugin.
- `.releaserc.json` — the plugin is named there.
- `scripts/tests/test_release_policy.py` — the tests that read the plugin.
- `scripts/tests/test_release_policy.py::ReleaseNotesLimitTest::test_the_plugin_reads_the_context_from_the_second_argument_the_way_semantic_release_calls_it`
  — the test that calls the plugin both ways, so that the shape
  semantic-release uses is the one that cuts the body.
- `docs/how-to/release.md` — the runbook of the release.
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
- `docs/decisions/2026-12-24-the-release-job-survives-the-skipped-lanes.md`
