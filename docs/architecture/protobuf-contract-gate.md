# The Protobuf contract's structural gate

> **Reference, not a procedure.** This describes what the gate checks, against
> what, and with which rules. It goes stale whenever the rules or the pin
> change, so a change to either updates this file in the same commit.
>
> Issue #3754. The decision this document records is in
> `docs/decisions/2026-12-18-the-schema-gate-compares-against-git.md`.

## The command

```bash
python3 scripts/check-buf-breaking.py
```

The same command runs in CI (the `Static gates` job) and in the local loop
(`hk.pkl`, the step `gate: the Protobuf contract breaks no schema`). One
command, one Buf binary, one set of rules — a CI verdict about a tool nobody
ran locally is a verdict about a tool.

The Buf version is pinned in `mise.toml` (`buf = "1.76.0"`). The script finds
Buf on `PATH` and falls back to `mise exec -- buf`, so the pin is the same
either way.

## What it checks

The gate runs these checks in order:

1. **`buf format --diff --exit-code`** — the schema is formatted the way Buf
   formats it. A formatted schema is a schema whose diff is a schema change,
   and not a whitespace change.
2. **`buf lint`** — the schema is well formed under the workspace's lint rules
   (`STANDARD`).
3. **`buf build`** — the schema compiles into an image. A schema that does not
   build is not a contract.
4. **`buf breaking --against <merge-base>`** — the schema is still compatible
   with the one on the base branch.
5. **Supported release window and legacy Backup v1** — compare against every
   distinct schema tree in the window described below and the immutable Backup
   schema from before the workspace move.

And then the fixtures: the rules are exercised against schemas that exist to be
broken, so that the gate is seen to fail before it is trusted to fail. Every
verdict there is Buf's — this script does not compare schemas itself, and it
has no schema-diff implementation of its own.

## The baseline

The comparison is against the **merge-base** of the base branch, not against its
tip and not against a registry.

The merge-base is the contract the branch started from; the tip is the contract
the branch is proposing to replace, and comparing against it would let a branch
rewrite the contract and check the rewrite against itself.

The base ref is `origin/dev`, `dev`, `origin/main` or `main`, in that order, and
`--base` or `SGATE_BASE_REF` override it. A named base that does not exist, or
has no merge-base with HEAD, is a failure: an unmeasurable comparison is not a
pass.

CI names the base explicitly:

- on a **pull request**, the branch the pull request targets (`origin/<base.ref>`) —
  a pull request into `main` is compared with `main`, not with `dev`;
- on a **push**, the revision the branch was at **before** the push
  (`github.event.before`) — the whole range of the push, not its last commit.
  A push of two commits whose first one breaks the schema is compared as one
  range; `HEAD^` would name only the last commit of the push, and the break
  in the commit before it would fall out of the comparison.

The first push of a branch has no previous revision: the push event carries
the all-zero SHA, which names no commit. The gate says so and falls back to
the base branches above — and if none of them exists in the checkout, the
comparison cannot be made and the gate fails. An absent baseline is never a
pass.

The checkout in CI is a full one (`fetch-depth: 0`), because a shallow
checkout has no merge-base to find.

**The source of truth is Git.** Git stores the versioned schemas and the
release baselines. Full commit IDs identify the actual inputs to Buf. No BSR
account or schema registry service is required.

## Supported release window (#3763)

Every client release tag (`v*`, including release candidates) descending from
`SUPPORTED_RELEASE_FLOOR` in `scripts/check-buf-breaking.py` is supported for
Protobuf compatibility. The initial floor is the integrated Sync v1 contract
at `806b2b3ce62283414f378ab8191553001daffe13`. Existing release tags through
`v0.2.3-rc.7` have no production Protobuf schema and remain under the existing
JSON compatibility policy. The floor itself is checked even before the first
Protobuf release. The release workflow creates Git tags at their source commits;
release tags must remain immutable. Local verification uses a full checkout
with release tags fetched (`git fetch origin --tags`). The gate resolves each to its commit, prints
the commit, and compares each distinct `proto` tree exactly once. Historical
tags outside the window are excluded. CI already fetches the full Git history.

When a release is retired, a reviewed support-policy PR must record the excluded
versions, the reason and evidence that they are no longer supported in the
server/client compatibility policy. Only then may the floor advance to the
oldest remaining supported release commit. Backup restore support for existing
archives is independent of this Sync client retirement policy. Release builds
with the workspace include both contracts in their schema tree. The gate also
reads Backup's pre-move schema from `LEGACY_BACKUP_SCHEMA_REVISION`, normalizes
its package/path into a temporary Buf module, and compares that immutable v1
field baseline. This protects archives from the rollout before the workspace
has a release tag containing Backup. Retiring Sync clients never retires this
archive baseline.

The latest-branch check remains the first comparison. The release-window
regression test constructs a historical unreserved deletion and proves an
incompatible reuse is rejected even when the latest comparison succeeds.

## Workspace and generation (#3802)

The root `buf.yaml` owns the `proto/` module; `sync/v1/sync.proto` and
`backup/v1/backup.proto` have independent package and version boundaries.
Both use the pinned Gradle Wire Kotlin generator and commonMain sources for
Android and JVM. `:sync-proto` generates only the Sync subtree, while `:shared`
generates the Backup subtree and maps the generated types to backup DTOs.
Generated sources are build outputs. Sync uses its dynamic document, patch and
event model, and Backup owns typed rows and full/delta payloads. Generated
messages stay at their respective codec boundaries. There is no common package;
share a type only after establishing identical semantics and compatibility.

Field numbers remain immutable, and removed fields and enum values must reserve
both number and name. Backup keeps existing fields readable because the strict
reader refuses fields it cannot decode, including those present in old archives.
New contract versions have versioned packages and paths.
Explicit scalar presence distinguishes an absent field from a default value.
Sync unknown values follow the protocol's own negotiation and mapping rules;
Backup rejects unknown fields to prevent silent restore loss. A compatible addition within `backup.v1` can still require a new Backup wire
schema revision because older readers refuse loss of unknown fields. Backup wire schema
revisions are declared in the manifest and checked against the payload. A Sync
protocol version change and a Backup schema revision are independent.

## The rules

| Rule | Why it is on |
|---|---|
| `WIRE` | the wire format is Protobuf binary, so the wire is what has to stay compatible. It catches a field's type changing in a way the binary format cannot carry |
| `FIELD_NO_DELETE_UNLESS_NAME_RESERVED` | a deleted field's **name** must be reserved: a name that is reused is a client reading a different field under the name it knows |
| `ENUM_VALUE_NO_DELETE_UNLESS_NAME_RESERVED` | the same for an enum value's name |
| `FIELD_NO_DELETE` (Backup) | archived fields must continue to decode through the strict reader, even if a removed field would be reserved |
| `STANDARD` (lint) | the version suffix, the package/directory match, the naming |

`WIRE_JSON` is **not** enabled: Protobuf JSON is not a supported public
representation of this contract, and enabling the category would forbid
wire-compatible changes that are only JSON-incompatible. If Protobuf JSON ever
becomes one, the rule set changes and the gate changes with it.

`WIRE` already carries the *number* variant of the reservation rule — a
deleted field's number must be reserved. The name variants are not in `WIRE`,
so they are named here.

## The fixtures

`tools/buf-fixtures/` holds the schemas the rules are exercised against, and
`scripts/check-buf-breaking.py` runs the matrix on every invocation:

| Fixture | What it is | The gate must |
|---|---|---|
| `baseline` | the schema every variant starts from | — |
| `variants/safe-additive` | a new field with a new number | pass |
| `variants/field-number-reuse` | field 2 with another name and another type | fail |
| `variants/wire-incompatible-type` | field 2 with another type | fail |
| `variants/unreserved-removal` | field 3 deleted, its number and name not reserved | fail |
| `variants/field-number-reserved-removal` | field 3 deleted, only its number reserved | fail |
| `variants/reserved-removal` | field 3 deleted, its number **and** its name reserved | pass |
| `variants/enum-unreserved-removal` | enum value `KIND_BLOB` deleted, neither its number nor its name reserved | fail |
| `variants/enum-number-reserved-removal` | enum value `KIND_BLOB` deleted, only its number reserved | fail |
| `variants/enum-reserved-removal` | enum value `KIND_BLOB` deleted, its number **and** its name reserved | pass |

The enum rows are there because the enum reservation rule has two halves — a
number and a name — and each half has its own way of failing. `WIRE` carries
`ENUM_VALUE_NO_DELETE_UNLESS_NUMBER_RESERVED`, the project adds
`ENUM_VALUE_NO_DELETE_UNLESS_NAME_RESERVED`, and the matrix shows that a value
deleted with only the number reserved still fails, while a value deleted with both
reserved passes.

The field rows say the same thing about a field. `variants/field-number-reserved-removal`
is the row that proves the name half of the FIELD rule is in force: the number
IS reserved and the name is NOT, so the number half of the rule is satisfied
and only the name half can forbid the change — and it does. Without
`FIELD_NO_DELETE_UNLESS_NAME_RESERVED` in `buf.yaml` that fixture would pass,
and the gate would fail on it.

The verdicts are the repository's own rules, not Buf's defaults: the gate
runs Buf in the repository, so Buf reads the repository's `buf.yaml`.

The fixture package is `buf.fixture.v1` and not `sync.v1` on purpose: a
fixture that shared the contract's package would look like part of the
contract, and the next reader would not know which files are the contract.

## While the contract is still empty

The contract itself arrives in #3755. Until then the base branch carries no
schema, and the gate says so out loud:

> the base branch (merge-base(origin/dev, HEAD)) carries no schema yet — nothing
> to compare against

That is a real state, not a pass and not a failure: a contract that is new has
nothing to be incompatible with. The message exists so that a comparison that
ran against nothing cannot look like a comparison that found nothing wrong.

The fixtures are what carries the weight until then: they fail, and they are
seen to fail, on every run.

## What this gate does not check

**It does not check that the contract is semantically compatible.** Buf answers
"can an old client read this"; it cannot answer "does this mean the same
thing". A field that changes its meaning without changing its type is
wire-compatible and semantically broken, and no schema tool can see it. That is
a review question, not a tool's.

**It does not check the JSON transport.** The legacy JSON protocol is a separate
contract with its own rules, and the rollout keeps it working on its own terms.

**It does not retire the existing contract checks.** The Kotlin model's field
allowlist and the server's SQL contract are checked by gates of their own, and
they stay until the migration proves they can go.
