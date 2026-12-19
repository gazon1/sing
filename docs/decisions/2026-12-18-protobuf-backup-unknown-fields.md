---
title: "Protobuf backup: unknown fields are refused by version, not carried"
date: 2026-12-18
status: accepted
tags: [backup, protobuf, format, versioning]
supersedes: 2026-12-18-protobuf-backup-payload
---

# Context

The decision this one refines (`2026-12-18-protobuf-backup-payload`) says, in one
paragraph: "Unknown fields are kept, and unknown rows are refused". It then
explains why that is safe: a field this build does not know belongs to a newer
payload, and a payload of a version this build does not read is refused **on its
version**, not on its content.

The first half of that sentence was a statement about the wire format in
general. Before it was implemented, it was checked against the library that has
to do it — Wire 7.2.2, the version in `gradle/libs.versions.toml`:

- **Wire 7.2.2 has no API for unknown fields at all.** The runtime jar
  (`com.squareup.wire:wire-runtime-jvm:7.2.2`) contains no `UnknownField*`
  type, and `ProtoAdapter` exposes no member for them. There is nothing to
  build a "keep the unknown" path on.
- **Decoding drops an unknown field silently.** A payload carrying a field
  number the schema does not know is read without an error, and the field is
  gone. Nothing is refused and nothing is reported — `BackupPayloadProtobufTest`
  says so in code.

So "kept" was not true of the library in use. The second half of the sentence
was the part that carried the weight, and it holds: the version check happens
before the bytes are read, so an archive from the future never reaches the
decoder that would drop its fields.

There is a second thing the decision assumed. The rows are converted to DTOs
and built back into a new message on the way out. A DTO that also carried the
unknown wire data would not be "the row of the account" any more — it would be
a row plus an opaque blob — and the storage layer would have to know that the
blob exists.

# Decision

**Unknown fields are not carried. An archive that holds fields this build does
not know is refused by the payload's own schema version, before its bytes are
read.**

1. **One path, and it is the version.** `BackupPayloadReader.decodeProtobufPayload`
   refuses a payload whose `payloadSchemaVersion` is not
   `BackupFormat.protobuf_schema_version`. An unknown field can only exist in a
   payload of another version, and that payload is refused whole. Nothing is
   written "just in case" for a field that might show up.
2. **The schema and the DTOs are kept in parity by a test, not by discipline.**
   `BackupProtoDtoParityTest` compares the fields of every DTO with the fields
   of `backup.proto` in both directions: a field on one side and not on the
   other fails the build. This is what makes the refusal safe — inside one
   version there is nothing unknown to lose.
3. **Any change to the schema file raises the version.** The rule is written in
   `shared/src/commonMain/proto/backup.proto` itself, next to the fields it
   governs: a field added, removed or retyped is a change of the wire format,
   and the version moves with it.
4. **An unknown row is still refused.** A removal of a kind nobody knows and a
   row without its identity are refused as before — half a row is not a row.

# Rationale

- **Fail closed.** The alternative — reading a newer archive and dropping what
  it says — is silent loss: the restore succeeds, and the person finds out
  later that a field of their account never came back.
- **The cost of the refusal is honest.** An archive from the future is refused
  with a sentence that says which version was found and which one this build
  reads. The person upgrades; nobody loses data to a guess.
- **The library does not offer the other way.** There is no cheap access to
  unknown fields in Wire 7.2.2, so a "keep them" path would mean writing one
  — a payload-specific container inside the DTO, against the model, for a case
  that the version check already refuses.
- **The alternative would have to be revisited anyway.** If Wire gains a
  reliable way to carry unknown fields **and** importing a newer archive into
  an older build becomes a real requirement (devices that cannot update), the
  strategy is worth revisiting. That is a separate decision with its own ADR,
  not a quiet extension of the DTOs.

# Consequences

- The paragraph "Unknown fields are kept" is no longer true, and the archive
  that carried it (`2026-12-18-protobuf-backup-payload`) is superseded by this
  record. The rest of that decision — the version numbers, the manifest naming
  the encoding, the file being the schema, the JSON writer being gone and the
  JSON reader staying — is unchanged and still in force.
- A field added to a row type must be added to `backup.proto` in the same
  change, and `BackupFormat.protobuf_schema_version` must be raised with it. The
  parity test catches the first mistake; the version rule catches the second.
- An archive written by a newer build is refused by an older build, with a
  named reason. This is the price of the strategy, and it is the price the
  previous decision already named for the rollout as a whole.
- The rule about the schema file lives in the schema file: a reader of
  `backup.proto` sees what a change to it costs without having to find this
  record.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the decision this
  one refines.
- `shared/src/commonMain/proto/backup.proto` — the schema, and the rule about
  its version at the top.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt` —
  the refusal by version.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtoDtoParityTest.kt` —
  the parity between the DTOs and the schema.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobufTest.kt` —
  the unknown field being dropped, and the presence of a value against the
  value of the default.
- `docs/architecture/backup-protobuf-audit.md` — the audit the strategies came
  out of.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
