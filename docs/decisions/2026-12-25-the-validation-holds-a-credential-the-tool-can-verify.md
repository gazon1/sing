---
title: "The validation holds a credential the tool can verify a push with"
date: 2026-12-25
status: superseded
superseded-by: 2026-12-25-the-rehearsal-owns-the-invocation-it-makes
tags: ['release', 'tooling', 'security']
---

# The validation holds a credential the tool can verify a push with

> **Superseded (2026-12-25).** The credential of the rehearsal is still the
> token of the run, and the verification before and after the analysis is
> still what makes it a rehearsal. What changed is the shape: the rehearsal
> is no longer a *caller* of the reusable workflow, because the
> supply-chain scan reads each workflow file on its own and flags a file that
> asks for a write it does not use — a caller of a workflow that runs the
> release tool is such a file. The replacement is
> `2026-12-25-the-rehearsal-owns-the-invocation-it-makes`.

## Context

The manual path of the release pipeline is a rehearsal: it computes the version
and the notes of the next release and publishes nothing. It is the thing an
operator runs before a promotion, and it was broken.

The run failed before it computed anything:

```
[semantic-release] › ✘  The command "git push --dry-run --no-verify --
  https://x-access-token:[secure]@github.com/gazon1/sing.git HEAD:main" failed
  with the error message remote: Permission to gazon1/sing.git denied to
  github-actions[bot].
[semantic-release] › ✘  EGITNOPERMISSION Cannot push to the Git repository.
```

The cause is the order of the checks inside semantic-release: `verifyAuth`
runs BEFORE the branch that looks at `--dry-run`, and `verifyAuth` asks the
remote whether the credential may push the tag. A dry run therefore needs a
credential that can push, and the workflow handed it a read-only one:
`contents: read` was the permission of the job.

So the rehearsal was not a rehearsal of a working path — it was a broken path,
and the release policy of this repository had never been exercised by it.

The publication path is a different path: it pushes the tag with the GitHub
App token, and it was green.

The first attempt at the fix declared `contents: write` in the reusable
workflow `semantic-release.yml` and relied on the rule that a called workflow
may only narrow the permissions of its caller. That rule is true, and it does
not help: the caller that grants `contents: read` does not get a degraded
called workflow, it gets a workflow that does not start at all.

```
The workflow is requesting 'contents: write', but is only allowed 'contents: read'.
```

Measured on the pull request that carried the first attempt: the runs failed
with `startup_failure` (runs 51784025043 and 51785166296), while the file
itself dispatched by hand was green (run 51784812822). The workflow file was
valid; the GRAPH of the call was not.

## Idea

1. **Keep the read-only token and accept that the validation cannot run.**
   The least privilege stays exactly as it was, and the rehearsal is gone:
   nobody can see the version and the notes before a promotion.
2. **Mint the App token for the validation as well.**
   The App token may push, so the check passes. The App token is the
   production credential of the pipeline: it creates tags and drafts, and a
   rehearsal that holds it holds the ability to publish.
3. **Give the manual path the token of the run, and prove that the rehearsal
   wrote nothing.**
   The token of the run may write the repository, expires with the job and
   reads no secret. The step reads the tags and the releases before and after
   the analysis and fails the run on a difference, so "the rehearsal writes
   nothing" is a measurement, not a claim.

The difference between the first and the third idea is only in how the write
is granted — and that is exactly what the failed experiment decided.

## Decision

**The rehearsal is a caller of its own, the reusable workflow declares no
permissions, and each caller says what its own path needs.**

- `.github/workflows/semantic-release.yml` is reusable only. It has no
  `workflow_dispatch`, no workflow-level `permissions` and no job-level
  `permissions`: it inherits whatever its caller grants.
- `.github/workflows/semantic-release-dry-run.yml` is the manual path. It
  dispatches the reusable workflow with `publish = false` and grants
  `contents: write` — the token of the run, which is what the tool verifies.
  It passes no secret to the called workflow.
- `.github/workflows/ci.yml` is the publication path. It calls the same
  reusable workflow with `publish = true` and grants `contents: read`: the
  tag is pushed with the App token, and the token of the run only reads.

The validation step compares the state before and after:

```bash
tags_before="$(git ls-remote --tags origin | sort)"
releases_before="$(gh release list --limit 100 --json tagName | sort)"
npx semantic-release --dry-run --no-ci
tags_after="$(git ls-remote --tags origin | sort)"
releases_after="$(gh release list --limit 100 --json tagName | sort)"
[ "$tags_before" = "$tags_after" ] || { …; exit 1; }
[ "$releases_before" = "$releases_after" ] || { …; exit 1; }
```

The facts are stated in the wiring tests
(`scripts/tests/test_release_pipeline_wiring.py`): the reusable workflow
declares no permissions, the rehearsal grants write, the publication grants
read, and the validation compares the state before and after and fails on a
difference.

## Rationale

The credential is chosen by what the tool verifies, not by what the tool
writes. semantic-release asks "may I push?" before it asks "am I a dry run?",
so the rehearsal needs a credential that can push; there is no flag that says
"skip the check", and the check is the reason the rehearsal is safe.

Of the three ideas, the third is the only one that keeps both properties:

- The **rehearsal exists** — idea 1 deletes it.
- The **production credential stays out of the rehearsal** — idea 2 puts the
  App token in the hands of an operator-triggered run.
- The **publication stays read-only** — the token of the run is only reachable
  through the rehearsal, because the publication is called by a caller that
  grants `contents: read`.

The split of the workflows is what makes the third property hold. The rule of
GitHub is not "a called workflow may narrow and then run" — it is "a called
workflow may narrow, and asking for more is a graph error". So the write
cannot live in the called workflow; it has to live in the caller that owns the
path that needs it. The two callers then hold two different credentials, and
the reusable workflow holds none of its own.

The verification is what makes a write-scoped credential acceptable in a path
whose promise is "writes nothing": the promise is checked against the
repository itself, and a difference fails the run.

## Consequences

- `just release-dry-run` works again, and it is the rehearsal of the real
  policy: the same tool, the same history, the same version.
- There is one manual path and it is a dispatch of
  `semantic-release-dry-run.yml`. The reusable workflow has no dispatch
  trigger, so there is no second way in by hand and no path whose
  permissions are guessed by the caller that happens to call it.
- The manual path holds a credential that can write the repository. It is the
  token of the run, it expires with the job, and it reads no secret — but a
  manual run is still untrusted code by another name, and the workflow file of
  the ref it runs is the ref's file. The write is confined to the repository
  and to the job.
- The App key is not required at the call site any more, because the rehearsal
  holds no secret and a workflow that demands the key of a caller that holds
  none cannot be called by that caller. The publication still fails closed
  without the key: the App token step refuses an empty token.
- The documentation of the release says what the manual path holds: the
  permissions matrix names the two callers, and the threat boundary says that
  the dry runs hold no secret and no production credential.

## Links

- `.github/pkl/workflows/semantic-release.pkl` — the reusable workflow and the
  validation step.
- `.github/pkl/workflows/semantic-release-dry-run.pkl` — the rehearsal, the
  caller that owns the write.
- `.github/pkl/lib/Policy.pkl` — `contentsWritePermissions()`.
- `scripts/tests/test_release_pipeline_wiring.py` — the facts about the two
  callers and the verification.
- `docs/how-to/release.md` — the permissions matrix, the threat boundary and
  the token.
- ADR `2026-12-16-the-release-pipeline-is-scoped-by-environments.md` — the
  environments that scope the pipeline; this ADR keeps the publication
  read-only and gives the write to the rehearsal.
- ADR `2026-12-16-semantic-release-owns-the-version-tag-and-notes.md` — the
  tool whose check decided this.
