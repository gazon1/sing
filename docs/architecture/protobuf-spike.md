# The Protobuf toolchain spike

> **Reference, not a procedure.** This is what was measured, on which toolchain,
> and what the measurement did and did not show. It goes stale whenever the
> versions move, so a version bump updates this file in the same commit.
>
> Issue #3753. The decision this document records is in
> `docs/decisions/2026-12-18-the-protobuf-contract-is-buf-and-wire.md`;
> the gate the decision enables is in
> `docs/architecture/protobuf-contract-gate.md`.

## The decision

**Go.** The Protobuf contract is authored as a schema, checked with **Buf CLI
1.76.0**, and compiled to Kotlin with **Square Wire 7.2.2** — on this
repository's own toolchain, for the two targets the product ships.

| Piece | Version | Pinned in |
|---|---|---|
| Buf CLI | 1.76.0 | `mise.toml` — one number for the local run and the CI run |
| Square Wire (Gradle plugin) | 7.2.2 | `gradle.properties` (`wireVersion`) — a build plugin, so it lives with the plugin versions |
| Square Wire (runtime) | 7.2.2 | `gradle/libs.versions.toml` (`wire-runtime`) |
| Kotlin | 2.5.0 | the version catalogue |
| AGP (KMP library plugin) | 9.4.1 | `gradle.properties` |
| Gradle | 9.9.4 | the wrapper |
| JDK | 21 (the toolchain the build asks for) | `gradle.properties` / the module's `jvmToolchain` |

The issue's audited baseline named Kotlin 2.4.10 and AGP 9.5.3. The tree has
moved on since — the measurement ran on what is there now, and the numbers above
are the ones the measurement was taken on.

## What was measured

A module, not a script: `spike/protobuf`. It takes a tiny schema, generates
Kotlin from it with Wire, and compiles the result for the two targets the
product ships — inside the repository's own build, with the repository's own
Kotlin, AGP and Gradle. A measurement that cannot be repeated is an anecdote;
this one can be repeated by running two tasks.

The schema (`spike/protobuf/src/commonMain/proto/spike/v1/spike.proto`) is
**not** the sync contract — the contract is #3755's work. It carries only the
four properties the transport needs, so that the generator's behaviour on them
can be demonstrated rather than assumed:

- a **64-bit LSN** — the server's `lsn` is a PostgreSQL `bigint` filled by a
  sequence, and a JSON number cannot carry it exactly past 2^53;
- **field presence** — proto3's `optional`, against the current protocol's
  explicit null;
- a **oneof** — against the current protocol's `field/op` pair;
- an **unknown field** on the wire — which an old client must be able to carry
  without dropping the event, and without changing a byte of it.

The suite is `spike/protobuf/src/commonTest/kotlin/com/singularity/todo/spike/protobuf/SpikeProtobufTest.kt`,
in `commonTest`, so it runs on **both** targets: `:spike:protobuf:jvmTest` and
:spike:protobuf:testAndroidHostTest`. Seven tests, seven green on each.

## The evidence

| Claim | How it was shown |
|---|---|
| a clean checkout can generate and compile for Android and JVM Desktop | the module is in `settings.gradle.kts` and both targets compile and run their suite from a clean tree — `:spike:protobuf:jvmTest` and `:spike:protobuf:testAndroidHostTest`, 7/7 each |
| the generated code is deterministic and never hand-edited | a forced regeneration from a clean module produces byte-identical output: `sha256 66ce0437651d6a16aa49cdec2140d0c02b63cdeb4a7ba4930e88ce377e8aa6a7` for `build/generated/source/wire/spike/v1/SpikeEvent.kt` (see "The build's own behaviour" below). The file lives under `build/`, so it is never committed and never edited |
| the generated code lives in `commonMain`, with no JVM-only dependency leaking into Android | the generator writes into the module's `commonMain` source set, and the Android target compiles the same file. The runtime it needs (`okio`) is a multiplatform library, and the Android host test passes — which is the stronger claim: the code does not merely compile there, it behaves the same there |
| unknown fields are kept byte for byte, not dropped | the `an unknown field is kept byte for byte` test decodes an event with an unknown field 99 attached and compares the CONTENT of `unknownFields` with the bytes that were on the wire (`assertContentEquals`), reads the field number and wire type out of those bytes, writes the event out again and finds the same bytes again. A size or a non-null check would not tell a preserved field from a mangled one, so the test also shows the comparison is not vacuous: a message without the field has no unknown fields, and one changed byte is a different answer |
| field presence is distinct from an empty value | the `an absent field is not an empty one` test: a `null` summary decodes as null, an empty-string summary decodes as an empty string |
| the LSN round-trips over the whole range of the type it comes from | the `an LSN round-trips over the whole range of the type it comes from` test carries `0`, `1`, `2^53 + 1` (the first integer a JSON number cannot carry exactly), `Long.MAX_VALUE` and `Long.MIN_VALUE` through the round trip, and reads the varint of field 1 back out of the encoded bytes and compares it with the value — a 53-bit truncation would decode to a different number |
| the cursor before the first event survives too | the `a zero LSN is absent on the wire and comes back as zero` test: proto3 leaves a field at its default value off the wire, so a zero cursor is absent on the wire and reads back as the same zero — the sequence starts at one, so zero is the only zero that travels |
| the LSN field is signed, and so is the source | the `the LSN field is a signed 64-bit number, and the source is signed too` test: the generated type is a Kotlin `Long`, the source column is `bigint`, so the correspondence is exact — see the table below |
| a oneof carries exactly one member | the `a oneof carries exactly one member` test: the text alternative and the blob alternative each survive the round trip alone, an event with neither comes back with both members absent, and an event with both cannot be built — the generated type refuses to be constructed with two members of the oneof |
| the round trip itself is lossless | the `an event survives the round trip` test compares the decoded event with the original one |
| no experimental kotlinx-serialization Protobuf was substituted | the schema is the source of truth and the generator is Wire's. The wire format is not derived from the Kotlin models, and the models are not derived from the wire format |
| no production transport or persisted data changed | the module is a leaf: no production module depends on it, the sync transport still speaks the JSON protocol, and nothing in the application's storage moved. The only dependency the measurement added is the Wire runtime inside the spike module itself |

## The build's own behaviour: the configuration cache and the incremental generation

The issue asks three things of the build, and each of them was measured on
this module, with this Gradle, in this tree.

### The commands

```
./gw :spike:protobuf:jvmTest --configuration-cache            # twice
./gw :spike:protobuf:testAndroidHostTest --configuration-cache  # twice
./gw :spike:protobuf:clean
./gw :spike:protobuf:generateCommonMainProtos --configuration-cache --no-build-cache --rerun-tasks
./gw :spike:protobuf:generateCommonMainProtos --configuration-cache
```

### What was seen

| Question | What the build did |
|---|---|
| does the first run configure, generate and test? | yes — both tasks configure the project, generate the Kotlin and run the suite (7/7 on the JVM and 7/7 on the Android host), and finish with `BUILD SUCCESSFUL` |
| does the second run reuse the configuration cache? | yes — `Reusing configuration cache.` and `Configuration cache entry reused.`, with the whole build finishing in about a second |
| is the generation deterministic? | yes — after `:spike:protobuf:clean`, a forced regeneration (`--no-build-cache --rerun-tasks`, so the task really runs and is not restored from the build cache) produced the same bytes as before: `sha256 66ce0437651d6a16aa49cdec2140d0c02b63cdeb4a7ba4930e88ce377e8aa6a7` |
| is the generation incremental? | yes — the run right after a regeneration reports `generateCommonMainProtos UP-TO-DATE`, and the generated file does not change: no substantive change in the generated output |
| are there configuration or incremental-build errors? | none — no configuration-time problem, no stale-output warning and no failed task in any of the runs |

### The limitations, as they were found

1. **The configuration cache entry is invalidated by the build's own git
   input.** The first run of a task reports `Calculating task graph as
   configuration cache cannot be reused because output of the external process
   'git' has changed`: the build reads the git state during configuration, so
   the entry survives only while the tree and its git state stay the same. On
   CI, where every run is a fresh checkout of a new commit, the entry is stored
   afresh every time — the configuration cache shortens the SECOND local run of
   the same tree, and not a CI build. This is Gradle's behaviour and not a
   property of Wire, and it does not weaken the decision: Wire's generation is
   an ordinary cacheable Gradle task, it is up-to-date checked, and it produced
   no configuration-time problem.
2. **`--rerun` asks for a task graph that no cached configuration serves**
   (`no cached configuration is available for tasks: :spike:protobuf:jvmTest
   --rerun`). That is why the reuse evidence above comes from two plain runs,
   and the test evidence from runs with `--rerun`.

## The LSN, from the database to the client

The cursor is the one number the contract has to carry exactly, so the
correspondence is written out rather than assumed.

| Step | Type | Where |
|---|---|---|
| the database | `bigint` — **signed** 64-bit, filled by the sequence `sync_events_lsn_seq` | `infra/supabase/migrations/2026-10-07-sync_schema.sql`, `sync_events.lsn` |
| the server's answer | a JSON number, read as text | `sync_events_since` returns `serverLsn` / `nextLsn` |
| the client today | `Long` | `SyncEvent.serverLsn`, `SyncStateEntity.lastLsn`, `SyncWire.requiredLong` |
| the contract | `int64` | this spike's `spike.proto`, and the contract in #3755 |
| the generated Kotlin | `Long` | Wire's `ProtoAdapter.INT64` |

`int64` is not a narrowing of the source: `bigint` is
`-2^63 .. 2^63-1`, `int64` is `-2^63 .. 2^63-1`, and Kotlin's `Long` is the
same range. A value above `Long.MAX_VALUE` is not a value the server can
issue — the column cannot hold it — so the experiment does not need to carry
one.

**`uint64` would not widen it.** Wire 7.2.2 maps a `uint64` field to a Kotlin
`Long` as well: `ProtoAdapter.UINT64` is a `ProtoAdapter<Long>`, and the
Kotlin generator emits no `ULong`. An unsigned field would therefore claim a
wider type than the client can hold and than the database has, and the values
above `Long.MAX_VALUE` would have no Kotlin representation to land in. The
field stays `int64`.

The JSON transport is where the width bites: a JSON number cannot carry an
integer past 2^53 exactly, which is why `SyncWire.requiredLong` reads the
literal as text instead of going through a `Double`.

## What the generator produces

The shape a reader of the generated code needs to know:

- a **data class** with a companion `ADAPTER` — the generated types are ordinary
  Kotlin, with named fields, `@JvmInline` value classes for the 64-bit ones and
  a `null` for an absent `optional`;
- `ADAPTER.encode(event): ByteArray` and `ADAPTER.decode(bytes)` (and the
  `ByteString` overloads), the same API on every target;
- `unknownFields: okio.ByteString` — the unknown fields are a value the caller
  can read and write back, not a silent drop;
- the oneof is enforced in the constructor (`require(countNonNull(text, blob) <= 1)`),
  so an invalid state cannot be built — and the test says so through the
  public API: constructing an event with both members fails.

## The limitations

1. **The Wire runtime pulls Okio.** Any module that uses the generated code
   depends on `com.squareup.okio`. Okio is multiplatform and maintained, but it
   is a real dependency of the application if the transport ever uses the
   generated types — and the transport's own HTTP client already has an
   Okio-shaped cousin, so the duplication is worth a look before the contract
   lands, not after.
2. **Protobuf JSON is not a supported representation yet, so `WIRE_JSON` is not
   enabled.** The gate compares schemas for the binary wire format only. If
   Protobuf JSON ever becomes a public representation, the rule set changes and
   the gate changes with it — in the same commit, and with the fixtures extended
   to prove the new rule bites.
3. **The generated code is not reviewable.** A diff of generated Kotlin is noise;
   the reviewable artefact is the `.proto` file and Buf's verdict about it. That
   is a change in what a reviewer reads, and it is the price of schema-first.
4. **A Wire major version is a breaking change.** 7.2.2 is the newest stable;
   8.x exists only as an alpha whose API differs. A major bump needs its own
   spike, because the generated code changes shape.
5. **The generated output changes with the generator version.** The version is
   pinned in one place (`gradle.properties`) for exactly that reason: a bump is
   a diff in the generated file, and a diff nobody reads is a diff nobody
   reviews.
6. **`protobuf-kotlin-lite` was not needed and not taken.** The runtime the
   schema needs is the Wire runtime; the lite runtime would have been a second
   answer to a question this measurement did not have to ask.

## The alternatives

| Alternative | Why not |
|---|---|
| `protoc-gen-kotlin` (the Kotlin Protobuf compiler) | Wire satisfied every required target, and the issue asks for one maintained generator, not a bake-off. A second generator is a second answer to the same question, and the second one is the one nobody maintains |
| `kotlinx-serialization`'s experimental Protobuf support | rejected: it is not schema-first, and the issue forbids substituting it for a schema-first generator |
| a hand-written codec | rejected: the properties this spike measured — presence, unknown fields, the oneof, the 64-bit cursor — are exactly the ones a hand-written codec gets wrong quietly |

## The maintenance risk

- **Buf** (Square, MIT): the CLI is a single binary with a fast release
  cadence. The version is pinned in `mise.toml`, and the local run and the CI
  run use the same pin — a Buf that changed its rules between the two would make
  the CI verdict a verdict about a tool nobody ran locally.
- **Wire** (Square, Apache 2.0): the plugin and the runtime are released
  together, and the plugin version is a build-plugin version, so it lives in
  `gradle.properties` with the other plugin versions.

Neither library is a runtime dependency of the product today, and this decision
does not make one: the spike module is a leaf, and the contract's runtime
arrives with #3755, in its own change, with its own review.

## What this decision does not enable by itself

- It does not change the sync transport. The transport speaks the JSON protocol
  until the contract lands and the migration is done as its own change.
- It does not move a byte of persisted data.
- It does not decide the schema itself — only the toolchain that will hold it.
