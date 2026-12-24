---
title: 'The draft is waited for where it is visible — the publisher holds the credential'
date: 2026-12-18
status: superseded
superseded-by: 2026-12-25-the-draft-is-looked-for-in-the-list-of-the-releases
tags: ['release', 'ci']
issue: '#3674'
---

# The draft is waited for where it is visible — the publisher holds the credential

> **Superseded** by
> `2026-12-25-the-draft-is-looked-for-in-the-list-of-the-releases`: the fact
> underneath this decision was read wrong. Push access does make a draft
> visible — but not through the endpoint of a tag, which answers for the
> published releases only. The wait looked in the wrong place, and it never
> saw the draft it was waiting for.

## Context

semantic-release creates the **tag first** and the **draft release second**: the
tag push is what starts `release.yml`, so the publisher can arrive before the
draft exists. The publisher therefore has to wait for the draft — and a wait
that is not bounded is a job that hangs, and a wait that is not exact is a
publication of somebody else's release.

The check for the draft was wrong in three ways at once. The `meta` job asked
`gh release view "$GITHUB_REF_NAME" --json isDraft` and hid every error behind
`|| true`, so a draft that was not there and an API that could not answer
looked the same: nothing. The `publish` job had its own loop, which checked
`isDraft` and the tag name but neither the commit of the tag nor the deadline
against the same rule, and the two answers could disagree.

There is a fact underneath all of it that decides where the wait may live:
**GitHub shows a draft release only to a credential with push access.** The
`meta` job holds `contents: read` — it cannot see a draft at all. For that job
a draft that exists and a draft that does not exist yet are the same 404, so a
wait there could not tell "not yet" from "invisible", and a bounded wait that
failed closed would fail every release of this repository.

## Decision

The question — *what is the release of this tag?* — has **one implementation**:
`scripts/release/wait-for-release-draft.sh`. It answers with the GitHub API and
it never creates, deletes or edits a release: the draft belongs to
semantic-release, and the publisher only attaches assets to it and publishes it
at the end.

Two callers, two ways of asking, one rule:

- `--check` asks **once** and is used by the read-only `meta` job. It exits 0
  when the release is a draft of this tag, 3 when there is no such release, and
  1 for everything else — an API that could not answer, a release that is
  already published, a release of another tag. The read-only job treats 3 as
  "not visible from here" and lets the publisher decide; every other answer is
  a refusal.
- The **wait** is used by the `publish` job, which holds `contents: write` and
  can therefore see the draft. It waits with a bounded deadline (600 s) and a
  bounded interval, and it proves four things before it lets the publication
  continue: the release exists, it is a draft, it is the release of **this**
  tag, and the tag of the checkout still points at the SHA that CI verified. A
  deadline that passes is a failure, not a reason to create a second release.

Every API error that is not a 404 is a refusal: an API that could not answer is
not an API that said "there is no draft".

## Rationale

The wait could have been put in `meta`, as the pipeline originally intended. It
cannot be, for the reason above: the credential of that job cannot see a draft.
The alternatives were all worse:

- giving `meta` `contents: write` would hand a write credential to a job that
  the **dry run** also reaches — the dry run publishes nothing, and it must not
  hold a write credential to say so;
- a separate job with `contents: write` would be a new write-scoped job for a
  question the publisher already asks, and it would put the wait before the
  builds instead of next to the publication;
- waiting without a deadline, or creating the draft when it is missing, would
  publish a release that semantic-release did not write — the notes would be
  the publisher's instead of the version authority's.

## Consequences

- The publisher never continues without the draft that semantic-release wrote,
  and never publishes a draft of another tag or of another commit.
- A rerun of the publisher for a tag whose release is already published is
  refused — by the read-only job, which sees the published release, and by the
  publisher, which sees that it is not a draft.
- The draft is never deleted and never recreated: a failure before the
  publication leaves the draft a draft, and the publisher can be re-run for the
  same tag.
- The read-only `meta` job still refuses a published release and still refuses
  an API that cannot answer — it just cannot see a draft, and it says so
  instead of pretending otherwise.

## Links

- `docs/how-to/release.md` — the pipeline and the permissions matrix.
- `.github/workflows/release.yml` — the two callers.
- `scripts/release/wait-for-release-draft.sh` — the one implementation.
- The test module that ran the script against a real repository was removed in
  PR #3674 — the waiting behaviour is no longer checked automatically.
- `docs/decisions/2026-12-18-the-app-token-is-the-credential-of-the-checkout.md` —
  the credential that pushes the tag this publication is about.
