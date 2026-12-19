---
title: "The sync Protobuf contract speaks documents as values"
date: 2026-12-18
status: accepted
tags: ["sync", "protobuf", "contract", "architecture"]
issue: 3755
---

# The sync Protobuf contract speaks documents as values

## Context

The sync protocol now has a second wire. The JSON one has been in production
since October and the server reads it with PostgREST; the binary one is
introduced alongside it, and the contract for it has to be written down before
anything is sent over it.

A Protobuf schema is not a self-describing format: every field number is a
promise, every default is a value the reader will believe, and every
`optional` that is missing is an absence the reader has to be told how to
read. So the schema is where the protocol's ambiguities are either settled or
made permanent.

Five questions have to be answered before the first message is sent, and each
of them has a wrong answer that is invisible until it is too late:

1. **How is a document type named?** A typed enum, or a stable string key.
2. **How is a document's body carried?** As typed per-document messages, or as
   a dynamic value.
3. **What does an absent field mean?** The same as a default? The same as a
   null?
4. **How are the 64-bit numbers carried?** The server's log positions and
   version counters are PostgreSQL `bigint`s.
5. **How many versions are there?** The contract has a version, and the
   protocol has a version, and they are not the same thing.

The failure mode to avoid is a schema that is convenient to write and quietly
changes what a user's data says. A Protobuf default is not neutral: `false`
is not "unknown", `0` is not "no version", and an absent field is not an
empty string. A contract that lets those collapse is a contract that can
change a document's meaning without anybody changing a line of application
code.

## Idea

- The schema is a CONTRACT, not a model of the application. It carries
  documents as values and names document types as strings. Nothing in it knows
  what a Task is.
- Presence is explicit wherever absence means something. Protobuf 3's
  `optional` is used for exactly those fields, and the mapping keeps
  "absent", "null" and "a value" apart.
- There is ONE version. The contract's version is `sync.v1` - the package and
  the path. The protocol version a batch carries is the one version the server
  accepts, and the server checks it before it applies anything.
- The generated types live in their own module, `:sync-proto`, and the
  application reaches them only through the mapping in
  `core.sync.binary`.

## Decision

### Document types are stable string keys

`entity_type` is a `string`, and `capabilities` is a repeated string of
the same keys. The keys are the ones the server's `sync_table_for()` and the
application's `DocType.key` already use: `task`, `note`, `project`,
`tag`, `tag_group`, `time_entry`, `profile`.

A typed enum was considered and rejected. An enum buys compile-time safety
inside one language and costs cross-version safety: a server that learns a new
document type cannot name it in a schema whose enum does not have it, so
every new type is a schema version bump and a coordinated deployment of every
peer. A string key costs a spelling mistake - which the server already
tolerates, because an unknown type is a *violation the feed reports* rather
than a batch that cannot be parsed.

### Documents are values

A document's body is a `Value` - a `oneof` over null, bool, int64, the
decimal text of a number, string, a list and an object - and a document is a
`ValueObject`, which is a map of string to value. The mapping to and from
JSON is in the contract module (`ValueJson.kt`), because JSON is what
PostgreSQL stores the documents in and the contract is the thing that must
not know what a Task is.

Typed per-document messages were considered and rejected. A `TaskMessage` in
the schema is a copy of the application's model in a place that cannot see
the application's model, and the copy is wrong the moment the model changes.
The issue's own constraint says it: do not duplicate every feature DTO into
the schema unless the public contract truly requires typed per-document
messages. It does not - the server merges documents by FIELD, and a field
merge needs the fields, not the type.

### Presence is explicit

Every field whose absence means something is `optional` in the protobuf sense:
the patch's scope, the patch's clock, the field operation's value, the
result's version and state, the event's document, the batch's refusal. Fields
whose absence means the same as their default are not: `ok`, `cached`,
`conflict` and `lost` are plain booleans, because "the server did not
report this" and "the server reported false" are the same fact about a
result.

The mapping keeps three states apart, because the protocol has three:
ABSENT (no oneof case set), NULL (the `null_value` case), and A VALUE. JSON
has two - a value and the absence of one - and a mapping that collapsed the
first two would let a transport change what a document says. `UNSET` and
`REMOVE` are the operations that carry no value, and they carry none in the
schema either: an `unset` names a field and says the field goes away, which
is not the same claim as "the field's value is null".

### The 64-bit numbers are int64

Log positions, version counters and the server's timestamp are `int64`. A
`double` would lose the low bits of a position past 2^53 and would turn a
version counter into a fraction; a `string` would make every reader parse
it. The schema's `int64` maps to Kotlin's `Long` and to PostgreSQL's
`bigint` with no conversion at all.

### A document's number is carried as its own text

The `int64` above is for the protocol's OWN numbers: log positions, version
counters, timestamps. A document's number is a different thing - it is
whatever the user put in their task, and JSON says nothing about its range.

So a document's number travels in one of two ways: `int_value`, when the
number IS a whole number that fits a signed 64-bit integer, and
`decimal_value`, which is the number's own decimal text for everything else.
There is no `double` in the contract: a `double` carries about sixteen decimal
digits, so `9007199254740993` would come back as `9007199254740992` and a
whole number past 2^63 would come back as a fraction. A document whose number
changed on the way to the server is a document that changed, and a transport
is not allowed to change a document.

The text is checked against the JSON number grammar before it is used, and the
check is what keeps the field a number: a peer cannot put anything else in
it. The text is kept as it was written - `1e2` stays `1e2`, `-0` stays `-0` -
because a different spelling of the same number is still the same number, and
re-spelling it would be a change nobody asked for.

The first version of this contract carried a fraction as `double` and said so
in a comment. The comment described the defect instead of removing it, and the
number `4` is now reserved so that no peer reads a different meaning under the
number it knows.

### An absent value is not a null

The mapping keeps three states apart, and the third one is new: an absent
FIELD of an object stays absent, and an absent ELEMENT of an array is refused
outright. JSON cannot say "this element is not there", and writing a `null`
there would say something the document did not say - so the request is
refused, before the database is asked anything about it.

### There is ONE version

The contract's version is `sync.v1`: the package, the schema directory and
the URL path. The protocol version a batch carries is a different thing - it
is the version the SERVER accepts, and the server checks it before it applies
anything.

There is no second "event schema version" constant next to it. Two constants
for one number is a second answer to a question that has one, and the one that
was not used was the one a reader checked. The events' `protocol_version`
field carries the same number the batch's carries.

### The generated types stay in their own module

`:sync-proto` holds the generated Kotlin and the value/JSON mapping. It is a
leaf of the build graph: the Wire runtime, JSON, nothing of the application.
The mapping between the protocol's model and the contract lives in
`:shared` under `core.sync.binary`, and an architecture test
(`SyncProtobufTypesStayOutOfFeaturesTest`) holds the line that no file under
`feature/` may name a generated type.

### What is NOT in the contract

**Device registration.** It is a registry API rather than part of the document
contract, it keeps its own JSON RPC, and the binary ingress proxies the
document contract only. The decision is written down in the ingress ADR.

## Rationale

**String keys, because a document type is a routing decision, not a type.**
The server decides which table a document belongs to by its key, and a client
that does not understand a key must be able to say so and step over the row.
An enum cannot say "I do not understand this" - it can only be a value of the
wrong enum, which the reader then has to recognise as an error.

**Values, because the merge is per field.** The server's merge reads a patch's
field operations and writes the fields it accepts. A typed message would put
the model's shape into the contract, and the model's shape is the
application's business - the contract's job is to carry the fields.

**Explicit presence, because a default is a value the reader believes.** The
three states the protocol distinguishes - absent, null, and a value - are three
states in the schema too. The rule for which fields carry presence is "the
field's absence changes what the message means"; everything else uses the
default, because a default there says nothing the peer would have to guess.

**int64, because the numbers are already 64-bit.** A conversion in the middle
of the wire is a conversion that can be wrong, and the numbers that would be
wrong are the ones a cursor depends on.

**A document's number as text, because a document's number has no range.**
The protocol's numbers are 64-bit by construction; a user's number is not.
Carrying it as a `double` would round it without anybody asking, and carrying
it as text that is checked against the JSON grammar keeps it a number while
keeping every digit it had.

**An absent element refused, because JSON has no word for it.** A `null` in an
array is a statement about the document, and the document did not make it.

**One version, because a version nobody enforces is a comment.** The server
already refuses a batch whose protocol version it does not accept, and the
contract carries that version so that the check can happen before anything is
applied.

**A module of its own, because a contract that imports the application cannot
be read by the application.** The dependency runs one way: the contract knows
about JSON, and the application knows about the contract.

## Consequences

- The schema is stable in the sense Buf's `WIRE` category means: field
  numbers and names are never reused, and a deletion needs a reservation.
- The generated code is versioned by the schema directory, so `sync/v2` is a
  directory and not an edit to `sync/v1`.
- A new document type is a new string key and a capability, not a schema
  change and not a protocol version bump.
- A change to the shape of a document - a new field, a changed meaning - is a
  change to what the merge accepts, and it is made where the merge lives: in
  the server's allowlist and the application's contract. The Protobuf schema
  carries documents as values and is not what changes.
- Nothing in the application may name a generated type. The architecture test
  says so, and the mapping is the only way across.
- The JSON transport is unchanged and remains the one in production. #3764
  owns the switch and the retirement.

## Links

- #3755 (this decision)
- #3756 — the ingress that speaks this contract
- #3757 — the transport that carries it
- #3759 — the server's enforcement of the protocol version
- `proto/sync/v1/sync.proto` — the contract itself
- `sync-proto/src/commonMain/kotlin/com/singularity/todo/sync/proto/v1/ValueJson.kt`
  — the value/JSON mapping, and the three states it keeps apart
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncProtoMapper.kt`
  — the mapping between the protocol's model and the contract
- `docs/architecture/protobuf-spike.md` — the toolchain this contract is
  written against
- `docs/architecture/sync.md` — how sync works
