---
title: "The gate fails on an entity nobody maps"
date: 2026-12-08
status: accepted
tags: [testing, database, write-path]
---

## Context

The entity-mapper completeness gate (ADR `2026-10-03-entity-mapper-completeness`) walks
`ENTITY_PARAMS` and asks each entity's mapper whether it touches every column. Two things
let a column through it:

- An entity in `ENTITY_PARAMS` with no registered mapper was skipped silently — the rule
  looked the mapper up with `?: continue`. `AttachmentAnnotationEntity` sat there: listed
  with all thirteen of its columns, checked by nothing, and a column added to it would
  have failed nothing.
- An entity could be parked in `SKIP_ENTITIES` with a comment. The chat's two tables were
  parked there in December 2026 — both are real, profile-scoped rows with real mappers in
  `ChatConversationRepositoryImpl.kt`, and the exemption was the shape the gate exists to
  reject.

## Decision

- An entity in `ENTITY_PARAMS` with no registered mapper **fails** the gate: it is named as
  the offender, not passed over.
- Every mapper registered for an entity is checked against **all** of that entity's
  columns — one mapper of an entity no longer shields the others from the check.
- The chat's two entities are registered with the mappers that actually write and read
  their rows (`ChatConversation.toEntity()` / `ChatConversationEntity.toDomain()` and the
  message pair), and `AttachmentAnnotationEntity` with `AttachmentAnnotation.toEntity()`.

## Rationale

The gate exists because Room `@Upsert` is a full-row REPLACE: a column a mapper leaves out
is reset on every write. A hole in the gate is the same defect one level up — the column
that nobody checks is the column that gets destroyed. An exemption with a comment is not a
different kind of hole, it is a hole with paperwork; a mapper that reads and writes the row
is checked like every other mapper.

## Consequences

- Positive controls: a new chat column that no mapper reads, and an entity registered
  without a mapper, both have to fail the rule — the rule is exercised on the case it
  exists for, not only on the real one.
- Registering an entity is no longer a one-line change: the mapper comes with it.
- The read mapper of an entity whose domain model has no field for three sync columns
  (`AttachmentAnnotationEntity.toAnnotation()`) is not registered — the write mapper is
  the one whose omission destroys a column.

## Links

- ADR `2026-10-03-entity-mapper-completeness` — the gate this sharpens
- Issue #3396 — the nightly failure that named the two chat entities
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/EntityMapperCompletenessTest.kt`
