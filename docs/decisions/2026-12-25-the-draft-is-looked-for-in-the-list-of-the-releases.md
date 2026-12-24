---
title: 'The draft is looked for in the list of the releases'
date: 2026-12-25
status: accepted
tags: ['release', 'ci']
supersedes: 2026-12-18-the-draft-is-waited-for-where-it-is-visible
---

# The draft is looked for in the list of the releases

## Context

The publisher of `release.yml` waits for the draft that semantic-release
created before it attaches the artifacts to it (ADR
`2026-12-18-the-draft-is-waited-for-where-it-is-visible`). The wait is asked
through `scripts/release/wait-for-release-draft.sh`, and the script asked the
GitHub API for **the release of one tag**:

```
gh api "repos/$repo/releases/tags/$tag"
```

That endpoint answers for the **published** releases. A draft is not there —
not for a reader, and not for a credential with push access either. The claim
of the ADR of 2026-12-18 — that push access is enough to see the draft — was
wrong, and it was wrong in the only way that matters: the wait never saw the
draft it was waiting for.

The first release of this repository paid for it. The tag `v0.3.0` was pushed,
the build ran, the artifacts were verified, and then the step that attaches
them failed — after the full deadline of the wait had passed, because the
answer never changed:

```
gh api repos/gazon1/sing/releases/tags/v0.3.0   # 404, the draft exists
gh api 'repos/gazon1/sing/releases?per_page=100' --jq '.[] | select(.tag_name == "v0.3.0")'
# → the draft, with its assets: []
```

The first answer is the endpoint of a tag, the second is the list of the
releases, and they disagree about the same object. The wait was correct and
the question was asked in the wrong place.

## Idea

1. **Keep the endpoint of the tag and add a fallback.** The list is asked when
   the tag answers 404. Two places to look, and the second one decides.
2. **Ask `gh release view` instead.** It answers for a draft — because `gh`
   falls back to the list itself — but it is a CLI answer, not an API one, and
   its exit code does not separate "there is no such release" from "the API
   could not answer".
3. **Ask the list of the releases and pick the entry of this tag.** One place,
   one answer, and the difference between "no release" and "no answer" is
   still the difference between an empty answer and a failed call.

## Decision

**The draft is looked for in the list of the releases.** The script asks

```
gh api --paginate "repos/$repo/releases?per_page=100" --jq '.[] | [.draft, .tag_name] | join(" ")'
```

and picks the entry that carries **this** tag. The list is asked with
`--paginate`, because a repository can hold more releases than one page
carries. The tag is not put into the query: it is a value and not a part of a
path, and the entry is chosen by the script, where a tag of any shape can be
compared exactly.

The answers of the script do not change:

| answer | meaning |
|---|---|
| 0 | the release of this tag exists and is a draft |
| 3 | the list holds no release of this tag |
| 1 | the release of this tag is published, or the API could not answer |

One case changed its meaning: a release of **another** tag is no longer a
refusal of its own, it is an absence — there is no release of *this* tag. The
publisher keeps waiting for its own draft, and the deadline remains the
refusal that ends the wait. The property the refusal used to protect is now
structural: the script acts only on the entry that carries the tag it was
asked about.

## Rationale

The wait is the last gate of the publication, and it failed for a reason that
no amount of CI could have caught: the question was asked in a way that cannot
have the answer. A wait that cannot have the answer is not a wait — it is a
timeout with a good reason printed above it, and it cost a release that was
built, verified and thrown away.

The list is the one place where the draft is visible to a credential with push
access, and it is the same answer for the read-only job: a reader sees the
list without the draft, so the draft is not there for it either. That is why
the read-only job asks once (`--check`) and leaves the decision to the
publisher — the rule of the ADR of 2026-12-18 stands, and only the place of
the question changes.

The fallback was not chosen: two places to look means two places to be wrong,
and the wrong one would have to be the one that decides. The CLI was not
chosen: an answer that cannot say "there is nothing" apart from "I could not
look" is not an answer this pipeline can build a refusal on.

## Consequences

- The publisher finds the draft that semantic-release wrote, and the release
  of `v0.3.0` is published with its artifacts.
- The read-only job still cannot see a draft, and still says so instead of
  pretending otherwise.
- A release of another tag is an absence, not a refusal: the publisher waits
  for its own draft and gives up at the deadline.
- The script asks one place, and the test proves it: the module that runs the
  script against a fake GitHub client checks that the list is asked and that
  the endpoint of a single tag is not.

## Links

- `scripts/release/wait-for-release-draft.sh` — the one implementation.
- `scripts/tests/test_release_draft_wait.py` — the test that proves the place
  the question is asked in.
- `docs/how-to/release.md` — the runbook of the release.
- `docs/decisions/2026-12-18-the-draft-is-waited-for-where-it-is-visible` —
  the ADR this one supersedes.
- `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`
