---
title: "The schema gate compares against git"
date: 2026-12-18
status: accepted
tags: ["protobuf", "buf", "ci", "gate", "compatibility"]
issue: 3754
---

# The schema gate compares against git

## Context

A Protobuf schema is a promise to the devices in the field. Once a client has
shipped, a field cannot be removed or repurposed without breaking it, and the
moment this stops being checked is the moment it breaks — silently, in the
field, on devices nobody can reach.

The repository had no check for this. The contract does not exist yet: the
schema is a placeholder, and the tools (Buf CLI, Wire) were pinned by #3753
without a gate that says "this schema is compatible with what was there
before". A gate that is added at the same time as the first real schema is a
gate that has never been seen to fail, which is why the gate needs to exist,
and be exercised against known-bad inputs, before it is trusted.

Two other decisions shaped this one. The project does not run a Buf Schema
Registry: the schema is a file in the repository, and the repository IS the
registry. And the project does not publish the schema anywhere, so the
comparison has to be against something the repository already has — the git
history.

## Idea

- The baseline for a comparison is the MERGE BASE with the base branch, not the
  tip of the base branch and not the tip of the current branch. The merge base is
  the point where the two histories diverged, which is the last state both agree
  on.
- The gate compares the working tree against that baseline and fails when the
  schema is not backward compatible.
- The gate must be able to FAIL. A set of known-bad schemas proves it, and the
  proof lives in the repository as fixtures, not as a description.
- The gate belongs in CI and in the local loop, and it must be cheap: it is a
  schema check, not a build.

## Decision

### The gate

`python3 scripts/check-buf-breaking.py` runs four things:

1. `buf format --diff --exit-code` — the schema is formatted the way Buf
   formats it.
2. `buf lint` — the schema satisfies the STANDARD lint ruleset.
3. `buf build` — the schema is a valid Protobuf module.
4. `buf breaking --against '.git#ref=<baseline>'` — the working tree does not
   break the baseline.

### The baseline

| Situation | Baseline |
| --- | --- |
| a pull request | the merge base of `HEAD` and `origin/<base branch>` |
| a push | the revision the branch was at **before** the push (`github.event.before`) — the whole range of the push |

The base branch is resolved in order: `origin/dev`, `dev`, … `origin/main`,
`main`. The order is not arbitrary — `dev` is the default branch, and `main` is
the release branch. The command can be overridden with `--base`, and the CI
step sets `SGATE_BASE_REF` explicitly — from the pull request's base ref, or
from the push event's `before` — so CI never guesses.

The first push of a branch has no previous revision: the push event carries
the all-zero SHA. The gate names that state out loud and falls back to the
base branches; if none of them exists, the comparison cannot be made and the
gate fails. An absent baseline is never a pass.

### The rules

The breaking rules are `WIRE`, plus
`FIELD_NO_DELETE_UNLESS_NAME_RESERVED` and
`ENUM_VALUE_NO_DELETE_UNLESS_NAME_RESERVED`. The last two are the project's
own addition: deleting a field or an enum value is allowed only if the name is
reserved for later use, which is the practice that makes a schema
self-documenting about its own history. `WIRE_JSON` is deliberately off — the
reason is in issue #3753.

### The fixtures

`tools/buf-fixtures/` holds a baseline and nine variants, each with its own
`buf.yaml`: one that breaks the wire, one that reuses a field number, one that
deletes a field without reserving it, one that deletes a field with only its
number reserved, one that deletes a field with both its number and its name
reserved, one that is compatible, and three that delete an enum value — without
any reservation, with only the number reserved, and with both the number and
the name reserved. The gate runs the whole matrix and asserts the verdict of
each variant. This is how the gate proves it can fail.

The half-reserved field is the row that proves the name half of the field rule
is in force: its number is reserved and its name is not, so only
`FIELD_NO_DELETE_UNLESS_NAME_RESERVED` can forbid it. The verdicts are the
repository's own rules, not Buf's defaults — the gate runs Buf in the
repository, so Buf reads the repository's `buf.yaml`.

### Where the gate runs

- `.github/workflows/ci.yml` — a step in the static job, "the Protobuf
  contract breaks no schema". The job is skipped entirely when neither the
  `proto/**` paths, nor `buf.yaml`, nor `tools/buf-fixtures/**` changed — the
  fixtures are the proof that the rules work, so a change to them has to reach
  the gate that runs them.
- `hk.pkl` — a step of the same name, so `./check.sh` and `just gate` run it
  locally with the same command.

### What the gate does not check

- Semantic compatibility: a field whose meaning changed while its number and
  type stayed the same is compatible structurally and wrong in fact.
- Compatibility with older deployed clients, which is a different question
  about versions rather than about a diff. #3763 owns that.
- The Kotlin and SQL contracts that the repository already checks. They stay.

## Rationale

**The merge base is the only baseline that is not a guess.** The tip of the base
branch may already contain changes that are not in the pull request; the tip of
the current branch obviously is not it either. The merge base is the last
commit both sides share, so "compatible with the base" means "compatible with
what we started from".

**Git is the registry this project actually has.** A Buf Schema Registry would
add a service, an availability dependency and a migration story to a project
that has one schema file. The git history already stores every version of the
schema, it is already the review surface, and it is already the backup.

**A gate that has never failed is a hypothesis.** The fixture matrix is the
difference between "the command exits zero" and "the command exits zero when it
should and non-zero when it should". The fixtures cover the failure shapes the
rules exist for — a changed wire type, a reused number, a deleted field, a
deleted enum value, each with and without its reservation — and the shapes that
must NOT fail.

**The rules are narrow on purpose.** `WIRE` is the rule that matters for a
client that must keep reading what it read before. The two reservation rules
encode the project's habit of reserving names that are removed, so that a later
reader can tell "removed" from "never existed". `WIRE_JSON` is off because
nothing in the project speaks Protobuf JSON.

**CI decides the baseline explicitly.** The pull request event carries the base
ref, and the push event carries the revision the branch was at before the
push, so the CI step passes the base in rather than relying on the resolution
order. The order remains as the fallback for local runs — and for the first
push of a branch, which has no previous revision.

**A push is a range, not a commit.** `HEAD^` names the commit before the tip,
so a push of two commits whose first one breaks the schema would be compared
as if only the second one had been pushed, and the break would fall out of
the comparison. The baseline a push names is the revision the branch was at
before the push, and the whole range is inside it.

**The gate is cheap because it is only about the schema.** It runs Buf, not
Gradle, so it adds seconds to the static job, not minutes.

## Consequences

- A schema that breaks its baseline fails CI and the local loop, with the same
  command on both surfaces.
- The gate is proven by fixtures that live in the repository, so the proof is
  reviewed and cannot rot unnoticed.
- The schema is registered in git, and the history is the registry. No new
  service is needed, and no new availability dependency.
- The gate is skipped when the schema did not change — a pull request that
  touches no `.proto` and no `buf.yaml` pays nothing for it.
- A push is compared against the revision the branch was at before it, so the
  whole range of the push is inside the comparison. The first push of a
  branch has no such revision: the gate says so and compares against the base
  branch, or fails when there is none.
- The rule set is a project decision, not a Buf default: the two reservation
  rules are this project's, and `WIRE_JSON` is off by decision.
- The gate says nothing about meaning. A field that keeps its number and its
  type but changes its meaning passes, and a human review is what catches it —
  which is why the schema is a review artifact and not only a generated one.
- The compatibility question with deployed clients is explicitly not answered
  here; #3763 owns it.

## Links

- #3754 (this decision), #3753 (the toolchain), #3763 (compatibility with
  deployed clients)
- `docs/architecture/protobuf-contract-gate.md` — the command, the rules, the
  baseline resolution and the fixtures
- `scripts/check-buf-breaking.py` — the gate
- `scripts/tests/test_check_buf_breaking.py` — the gate's own tests
- `tools/buf-fixtures/` — the baseline and the nine variants
- `buf.yaml`, `proto/sync/v1/sync.proto` — the workspace and the placeholder
  schema
- `.github/workflows/ci.yml`, `hk.pkl` — the two surfaces the gate runs on
