---
name: speckit-engineering-to-spec
description: 'Synthesize a settled grill.md into plan-artifact.md — the bounded scope for the Engineering SDD pass that follows. Second half of the PLANNING phase; interviews nobody and publishes nothing.'
disable-model-invocation: true
---

# Engineering SDD — To Spec

## User Input

```text
$ARGUMENTS
```

`$ARGUMENTS` carries `slug` and `request`.

## Target

**Read first, every time:** `.specify/templates/engineering/conventions.md`.

- Read: `openspec/changes/<slug>/grill.md`
- Write: `openspec/changes/<slug>/plan-artifact.md`

## Goal

Compress the settled decisions into one **bounded** document that a later step can take as its
whole request. It bounds scope; it does not design the solution.

If `openspec/changes/<slug>/grill.md` is missing or empty, **stop and report it** — an unsettled
request synthesized from the agent's own assumptions is the failure this step exists to prevent.

### 1. Read the record, not the memory

`openspec/changes/<slug>/grill.md` is the authority: it was written by the interview step and
survives the process boundary. `request` is the original ask, kept for the `## Request` section.
Where the two differ, the settled decisions win, and the difference is worth a line under
`## Further notes`.

When `plan-artifact.md` already exists, read it before overwriting — a REPEAT pass rewrites the
scope for the next pass, and the previous scope is context for what changed.

### 2. Write `plan-artifact.md`

Required sections, in order:

```
# <title>

## Request
## Problem statement
## Solution
## Scope
## Out of scope
## Settled decisions
## Testing seams
## Risks and open questions
## Further notes
```

- **Problem statement** / **Solution** — from the user's perspective, in the vocabulary of
  `docs/CONTEXT.md`.
- **Scope** — what this pass covers, in observable terms. **Out of scope** is equally load-bearing:
  the next pass inherits it.
- **Settled decisions** — every decision from `openspec/changes/<slug>/grill.md`, with the reason.
  Carry the rejected alternatives into the same entry so a later step does not re-open them.
- **Testing seams** — where the behaviour will be proven: prefer an existing seam over a new one,
  and the highest seam available. The fewer seams, the better; one is ideal.
- **Risks and open questions** — everything `openspec/changes/<slug>/grill.md` deferred, plus what
  would settle it.

Name modules, responsibilities and seams — not file paths or code snippets, which go stale before
the next pass reads them. The one exception is a snippet from a prototype that encodes a decision
more precisely than prose can (a state machine, a schema, a type shape); inline the decision-rich
part and say it came from a prototype.

Write the document so that `request="$(cat openspec/changes/<slug>/plan-artifact.md)"` is a
complete request for a fresh pass: a reader with no memory of this conversation can act on it.

### 3. Keep the artifact inside its lane

`plan-artifact.md` is the *input* to the DOING phase, not a substitute for it. Invariants,
acceptance criteria, state models, verification matrices, `design.md` and `tasks.md` are owned by
later steps; inventing them here pre-empts a gate that has not run.

## Forbidden

- Interviewing the user. A question means the grill was incomplete: record it under
  `## Risks and open questions` and finish.
- Publishing to an issue tracker or applying triage labels. This pipeline registers changes at the
  end, through `.specify/issues/<slug>.yaml`.
- Inventing a decision `openspec/changes/<slug>/grill.md` does not record.
- Writing any file other than `plan-artifact.md`, or editing `openspec/changes/<slug>/grill.md` to
  match what you wrote.

## Done When

- `openspec/changes/<slug>/plan-artifact.md` exists, is non-empty and has every required section.
- Every decision under `## Settled decisions` appears in `openspec/changes/<slug>/grill.md` with its
  reason.
- `## Out of scope` names something; a blank one bounds nothing.
- The document stands alone as a request for a pass that has no memory of this conversation.
