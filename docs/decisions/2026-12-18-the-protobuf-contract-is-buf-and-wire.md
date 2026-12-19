---
title: "The Protobuf contract is Buf and Wire"
date: 2026-12-18
status: accepted
tags: ["protobuf", "buf", "wire", "toolchain", "spike"]
issue: 3753
---

# The Protobuf contract is Buf and Wire

## Context

The sync contract is going to be Protobuf. Before that can happen, the repository
has to know whether a Protobuf toolchain can be added to it at all: the build is
Kotlin Multiplatform with Android and JVM targets, the code generator has to run
on the Gradle daemon of that build, and the generated code has to compile in
`commonMain` and behave identically on both targets.

There was no evidence. The repository had no Protobuf, no `.proto` file and no
generator. Three questions were open: can a KMP module generate Kotlin from a
`.proto` file with the toolchain this repository actually has; what does the
generated code cost at runtime; and which of the plausible toolsets fits the
project's rules — schema-first, pinned versions, no generated code in review
diffs.

A spike is a measurement, not a commitment. The measurement is recorded here so
that the next person does not repeat it, and so that the toolset that was
measured is the one that is used.

## Idea

- Measure the toolchain on THIS build, with THIS Gradle, with THIS Kotlin
  version, and with a schema that exercises the shapes the sync contract will
  actually use: int64 identifiers larger than a double can hold, optional
  fields, oneofs, and unknown fields from a newer peer.
- Prefer the toolset with the smallest surface: one schema-first CLI that owns
  linting and compatibility, one Kotlin generator, no second runtime of its own.
- Pin both tools the way this repository pins everything: a machine-wide version
  in `mise.toml`, a plugin version in `gradle.properties`, a library version in
  `gradle/libs.versions.toml`.
- Reject a generator whose output is not reviewable, and reject a wire format
  whose JSON representation is a promise the project cannot keep.

## Decision

### Go: Buf CLI 1.76.0 + Square Wire 7.2.2

| Tool | Version | Pin |
| --- | --- | --- |
| Buf CLI | 1.76.0 | `mise.toml` (`[tools] buf`) |
| Square Wire Gradle plugin | 7.2.2 | `gradle.properties` (`wireVersion`) |
| Wire runtime | 7.2.2 | `gradle/libs.versions.toml` (`wire`, `wire-runtime`) |

The spike lives in `spike/protobuf/` — a KMP module with the
`com.android.kotlin.multiplatform.library` plugin and the Wire plugin, one
`.proto` file, and seven tests in `commonTest` that run on the JVM and on the
Android host. The tests are the evidence: a round trip, an int64 over the whole
range of the type it comes from, presence semantics, a oneof, and an unknown
field from a newer peer whose bytes are preserved across a round trip.

The module is a measurement, not application code. It is excluded from the
source-roots model, from coverage, and from the production dependency graph.

### What was measured

- Generation runs on the Gradle daemon of this build, in both the JVM and the
  Android variants, with no extra process and no protoc binary in the tree.
- The generated file is byte-identical across clean regenerations
  (sha256 `66ce0437651d6a16aa49cdec2140d0c02b63cdeb4a7ba4930e88ce377e8aa6a7`),
  so a regenerated file produces no diff noise. The regeneration was forced
  after `:spike:protobuf:clean` with `--no-build-cache --rerun-tasks`, so the
  generator really ran and the bytes were not restored from a cache.
- The generation is incremental: the run right after a regeneration reports
  `generateCommonMainProtos UP-TO-DATE` and the generated file does not change.
- The build's configuration cache works with the generator. The first run of a
  task stores the entry, the second run of the same tree reports `Reusing
  configuration cache.` and `Configuration cache entry reused.`, and no run
  produced a configuration-time problem or an incremental-build error.
- The generated code compiles in `commonMain` and the same tests pass on the JVM
  (`:spike:protobuf:jvmTest`) and on the Android host
  (`:spike:protobuf:testAndroidHostTest`).
- int64 survives a round trip over the whole range of the type it comes from:
  `0`, `1`, `2^53 + 1` (the value that a JSON number would round),
  `Long.MAX_VALUE` and `Long.MIN_VALUE`. The varint of the field is read back
  out of the encoded bytes and compared with the value, so the claim is about
  the bits on the wire and not about the adapter that put them there.
- The LSN is signed on both sides. The source is PostgreSQL's `bigint` —
  `sync_events.lsn`, filled by the sequence `sync_events_lsn_seq` — and the
  client reads it as a Kotlin `Long`. `int64` is that range exactly, so the
  contract does not narrow what the server can issue.
- Presence, oneof and unknown fields behave as the Protobuf spec requires. Each
  alternative of the oneof survives the round trip on its own, an event with
  neither comes back with both members absent, and an event with both cannot
  be constructed at all. The unknown field's bytes are compared with the bytes
  that were on the wire, because a size or a non-null check cannot tell a
  preserved field from a mangled one.

### The limitations that were accepted

- The Wire runtime pulls Okio. The generated code depends on it; the runtime
  footprint is not zero.
- `WIRE_JSON` is deliberately OFF. Protobuf JSON is not a public representation
  of this contract; a second representation is a second thing to keep in sync and
  a promise nobody asked for.
- The generated code is not human-reviewable. It is excluded from review diffs
  by convention, and the schema is reviewed instead — which is the point of
  schema-first, but it is a cost to accept.
- Wire 8 is in alpha and is breaking; the pin is 7.2.2 and moving to 8 is its
  own change.
- There is no protobuf-kotlin-lite in this toolchain.
- The configuration cache entry is invalidated by the build's own git input:
  the build reads the git state during configuration, so the entry survives
  only while the tree and its git state stay the same, and a CI run — a fresh
  checkout of a new commit — stores the entry afresh every time. The
  configuration cache therefore shortens the second local run of the same
  tree, and not a CI build. This is Gradle's behaviour, not a property of
  Wire: the generation itself is an ordinary cacheable task that is
  up-to-date checked.
- `protoc-gen-kotlin` was not compared; it is out of scope for this decision.
- `kotlinx.serialization` with a Protobuf format was rejected outright: it is
  not schema-first, and the schema is the contract.

## Rationale

**Buf is the schema authority, Wire is the Kotlin generator.** Buf owns linting,
building and the compatibility check; Wire owns Kotlin generation and the
runtime. Neither has to do the other's job, and both are pinned independently,
so a bump of one is a visible, separate change.

**Schema-first is not negotiable.** The contract is a promise to devices in the
field. It has to exist as a schema that is reviewed, linted and diffed, not as
Kotlin data classes that somebody hand-wrote. A generator that starts from Kotlin
data classes would put the contract in the wrong place.

**The int64 result is the load-bearing measurement.** The sync contract carries
identifiers and log positions. A JSON-based wire format would round them. The
binary encoding does not, and that was the single most important property to
establish before committing to the toolchain.

**The width is the source's width.** The cursor comes from a PostgreSQL
`bigint` — a signed 64-bit column filled by a sequence — and the client reads
it as a Kotlin `Long`. `int64` carries exactly that range, so nothing the
server can issue is outside it. `uint64` was considered and rejected on the
facts, not on taste: Wire 7.2.2 maps a `uint64` field to a Kotlin `Long` as
well (`ProtoAdapter.UINT64` is a `ProtoAdapter<Long>`, and the generator emits
no `ULong`), so an unsigned field would claim a range the client cannot hold
and the database does not have.

**The JSON representation is refused on purpose.** Protobuf JSON exists for
bridges to systems that speak JSON. This project has one client family and one
server; adding a second representation would add a surface that nothing uses
and that a compatibility promise would then have to cover.

**The spike stays a spike.** It is excluded from coverage, from the source-roots
model and from the production graph, so it cannot become the place where the
contract lives by accident. The production module, when there is one, is a
separate decision.

## Consequences

- The repository has a measured answer to "can we generate Protobuf here", and
  the measurement is reproducible: `:spike:protobuf:jvmTest` and
  `:spike:protobuf:testAndroidHostTest` are in the local and CI test steps.
- The toolset is pinned in the three places the repository already pins
  toolchains, so a version is visible in a diff and in a review.
- The generated code's diff noise is accepted, with the schema as the reviewed
  artifact. A change to a `.proto` file is a reviewable change; the regenerated
  Kotlin is not.
- The Wire runtime's Okio dependency is accepted for the contract module.
- No Protobuf JSON support exists, and the absence is a decision rather than an
  oversight.
- The spike module is not production code and is not on the path to a shipped
  artifact.
- The production contract module is NOT enabled by this decision. It needs its
  own change, and the compatibility gate (#3754) is a precondition for it.

## Links

- #3753 (this decision), #3754 (the structural gate), #3747 (the sync module
  boundary)
- `docs/architecture/protobuf-spike.md` — the measurement, the evidence and the
  alternatives that were compared
- `spike/protobuf/` — the spike module
- `spike/protobuf/src/commonMain/proto/spike/v1/spike.proto` — the schema that
  was measured
- `gradle.properties` — `wireVersion`
- `gradle/libs.versions.toml` — `wire`, `wire-runtime`
- `mise.toml` — the pinned Buf CLI
