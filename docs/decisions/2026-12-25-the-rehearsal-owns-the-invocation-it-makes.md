---
title: "The rehearsal owns the invocation it makes"
date: 2026-12-25
status: accepted
supersedes: 2026-12-25-the-validation-holds-a-credential-the-tool-can-verify
tags: ['release', 'tooling', 'security']
---

# The rehearsal owns the invocation it makes

## Context

The rehearsal of the release policy — the manual path that prints the version
and the notes of the next release and publishes nothing — was a caller of the
reusable workflow `semantic-release.yml`, switched by the input `publish`.

That shape had two problems.

The first was measured, and it is the reason the release promotion stalled:
the supply-chain scan raised an alert against the rehearsal. The
token-permissions check of Scorecard reads **every workflow file on its own**.
A file whose job asks for `contents: write` is a finding unless *that file*
runs a release tool — a file that only *calls* a workflow which runs it is not
recognised. The rehearsal called it and did not run it, so the one file of the
repository that asks for a write it never uses was the file the alert named.

The second is structural: a switch between two paths inside one workflow
means the permissions of the two paths have to be reconciled, and GitHub does
not reconcile them. A called workflow may only narrow what its caller granted,
and a called workflow that asks for more does not run degraded — it does not
start at all (`The workflow is requesting 'contents: write', but is only
allowed 'contents: read'`). So the write had to live in a caller, the two
callers had to grant different permissions, and the called workflow had to
declare none of its own.

The rehearsal needs the write for a reason that is not negotiable:
semantic-release runs `verifyAuth` **before** it looks at `--dry-run`, and
`verifyAuth` asks the remote whether the credential may push the tag. A
read-only token fails there with EGITNOPERMISSION and the run computes nothing
— the rehearsal was a rehearsal of a broken path.

## Idea

1. **Add an exception to the Scorecard check.** The alert is a false
   positive of the check, not a defect of the rehearsal: the rehearsal asks
   for a write because the tool it calls verifies a push, and it proves that
   it wrote nothing. An allow-list entry would silence the finding — and the
   finding is the tool that keeps every other workflow honest.
2. **Keep one workflow with a switch, and move the write into the reusable
   workflow.** Then both callers grant `contents: write`, and the publication
   — which pushes the tag with the App token and never needed the token of the
   run — holds a write it does not use.
3. **Split the two paths into two workflows, and let the file that runs the
   tool hold the credential.** The rehearsal runs semantic-release itself; the
   reusable workflow becomes the publication and declares `contents: read`,
   which is exactly what its only caller grants.

## Decision

**The rehearsal is a workflow of its own that runs semantic-release itself;
the reusable workflow is the publication alone.**

- `.github/workflows/semantic-release-dry-run.yml` — `workflow_dispatch`
  only, `contents: read` at the workflow and `contents: write` at the
  `dry-run` job. It runs `npx semantic-release --dry-run --no-ci` with the
  token of the run, and it reads the tags and the releases before and after
  the analysis and fails the step on a difference.
- `.github/workflows/semantic-release.yml` — reusable only, no input, no
  `workflow_dispatch`, `contents: read` at the workflow. The tag is pushed
  with the App token, which is the credential of the checkout.
- `.github/workflows/ci.yml` — the publication calls the reusable workflow
  after `ci-gate` succeeded, and grants `contents: read`.

The `publish` input is gone: there is no switch left to flip, because there
is no longer one workflow with two modes.

The facts are asserted by the wiring tests
(`scripts/tests/test_release_pipeline_wiring.py`,
`scripts/tests/test_workflow_contracts.py`): the reusable workflow declares
`contents: read`, the rehearsal declares the write at the job and runs the
tool itself, the reusable workflow is called exactly once, and the rehearsal
compares the state before and after the analysis.

## Rationale

The alert was right about the file and wrong about the repository: the
rehearsal asked for a write it never used, because the write was declared
where the invocation was not. Idea 3 is the only option that fixes the file
rather than the finding — the file that declares the write now runs the tool
that verifies the write, so the check's rule and the rehearsal's reason
agree.

Idea 1 leaves a false positive in place: the next workflow that asks for a
write it does not use would be found, but so would every future rehearsal of
this shape, and the list grows without a fact behind it.

Idea 2 gives the publication a write it does not use — the exact defect the
check exists to find, moved from one file to another — and it keeps the
switch, so the two paths continue to share one file and one set of steps.

The split also removes the reconciliation problem: the reusable workflow
declares the permission its only caller grants, so it cannot break a caller,
and the rehearsal holds the only write in the repository.

The rehearsal stays a rehearsal of the **real** policy: the same tool, the
same history, the same version, the same notes. It is the read-only promise
that is checked rather than claimed — the tags and the releases are read
before and after, and a difference fails the run.

## Consequences

- `just release-dry-run` works again: the rehearsal computes the version and
  the notes, and the step proves that it wrote nothing.
- The two paths no longer share a file, so the two paths no longer share a
  permission. The publication holds `contents: read` and pushes the tag with
  the App token; the rehearsal holds `contents: write` and the token of the
  run, which expires with the job and reads no secret.
- The rehearsal is a workflow of its own, so it has a name of its own in the
  Actions list and a concurrency group of its own: two rehearsals of the same
  ref at the same time would print the same version twice.
- The supply-chain scan reads the two files and finds in the rehearsal a file
  that asks for a write **and** runs the release tool — which is the shape the
  check accepts — and in the reusable workflow a file with a top-level
  permission, which closes the second finding the old shape raised.
- The documentation of the release says the same thing: the permissions
  matrix names the two paths, and the token section says that the rehearsal
  holds no secret and no production credential.

## Links

- `.github/pkl/workflows/semantic-release-dry-run.pkl` — the rehearsal, the
  file that runs the tool.
- `.github/pkl/workflows/semantic-release.pkl` — the publication.
- `.github/pkl/workflows/ci.pkl` — the caller of the publication.
- `scripts/tests/test_release_pipeline_wiring.py` — the facts about the two
  paths.
- `scripts/tests/test_workflow_contracts.py` — the boundary of the reusable
  workflow and its only caller.
- `docs/how-to/release.md` — the permissions matrix, the threat boundary and
  the token.
- ADR `2026-12-25-the-validation-holds-a-credential-the-tool-can-verify` —
  the decision this one replaces: the credential of the rehearsal is still the
  token of the run, but the rehearsal is no longer a caller.
- ADR `2026-12-16-semantic-release-owns-the-version-tag-and-notes.md` — the
  tool whose check decides this.
