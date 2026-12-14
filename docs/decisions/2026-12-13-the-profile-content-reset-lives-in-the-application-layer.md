---
title: "The profile content reset lives in the application layer"
date: 2026-12-13
status: accepted
tags: [architecture, wipe, di, data]
issue: "#3508"
---

# The profile content reset lives in the application layer

## Context

`core/wipe/ProfileContentResetter.kt` was a core file that named ten features.

It coordinated the repositories and DAOs of Agenda, Notes, Projects, Tags,
Tasks, Proposals, Chat, Calendar Sync, Time Tracking and Attachments, in an
order that only makes sense for this product, and it reported the tables it
reached from a plan that sat beside it. A reusable core primitive does not
know which features exist; a core file that lists ten of them is `core`
claiming the product's inventory.

The reset's *behaviour* was not the problem. It runs in one Room
transaction, the repository bulk deletes keep their sync tombstones, the
attachment bytes are collected while the rows still exist and deleted only
after the commit, and a rollback leaves the files alone. All of that had to
survive the move.

## Idea

Move the orchestration to the layer that owns cross-feature workflows, and
leave `core` the neutral contract. The application layer is where a workflow
that coordinates several features belongs - it is the one layer allowed to
know that the product has ten of them.

## Decision

**A new `application` package owns the reset.**

- `application/profile/ProfileContentResetCoordinator.kt` - the implementation,
  with the participant list and the ordering in it, unchanged in behaviour.
- `application/profile/ProfileWipePlan.kt` - the list of tables, moved with the
  code that uses it.
- `application/di/ApplicationDiModule.kt` - the binding, next to the code it
  binds. The module is *added* to the module list, never `includes()`d: an
  included module creates a child scope, and its bindings are not visible to
  the sibling modules at the parent level.

**`core/wipe` keeps the contract and nothing else.** `ContentResetter` and
`ContentResetResult` stay where they are: a neutral port that names no feature
and no table. The debug entry point and the future callers speak it; the
application layer implements it.

**The transaction, the tombstones and the file order did not move.** One
`UnitOfWork.write` around the whole reset, the repositories' own bulk deletes
where the repository has one, the attachment paths collected inside the
transaction and the files deleted after it commits.

## Rationale

The dependency direction was the point. `core` is imported by everything, and
anything it names becomes a dependency of everything - so a core file that
imports ten features makes every one of them part of core's contract. Moving
the orchestration to `application` reverses the arrow: the application layer
may know the features, and `core` knows none of them.

The split is also honest about what each piece is. The *contract* - reset the
content of the active profile - is a neutral statement that any implementation
could satisfy, and it is what the entry point depends on. The *participant
list* is this product's answer to it, and it is not reusable: a second product
would have a different list and a different order.

The behaviour was deliberately not touched. This is an ownership refactor, and
the reset's guarantees are the ones the E2E suite and the debug link depend
on: one transaction, tombstones retained, files deleted only after the
commit. The tests that pin them - the mid-reset failure that leaves the
profile whole, the attachment files that survive a rollback and disappear
after a commit - moved with the code, and their assertions were widened: the
rollback is now checked against every table the reset reaches, and the other
profile's rows are checked against every one of them too.

## Consequences

- `core/wipe` no longer imports a feature repository or DAO, and no longer
  owns the product's table list.
- The wipe inventory gate keeps working: `scripts/ci/check-profile-reset-inventory.py`
  reads the plan at its new path and still fails when the plan, the Room
  schema and `docs/architecture/wipe-inventory.md` disagree.
- `ProfileWipePlan` and the coordinator are in the same package, so the plan
  and the code that follows it are read together.
- The architecture rule that keeps `core` off the DAOs needed the moved file's
  new path in its allowlist - the coordinator still writes DAOs directly,
  because a cross-repository reset owns nothing and can only delete through
  the DAOs that have no repository bulk delete.
- Nothing about the reset's behaviour changed: same tables, same order, same
  transaction, same files, same scoping. The one reach that did change belongs
  to `#2549`: the draft clear now names the editor's draft keys instead of
  the store's whole namespace, and the keys it reaches today are the same.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileContentResetCoordinator.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileWipePlan.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/wipe/ContentResetter.kt`
  - the neutral contract that stayed
- `shared/src/jvmTest/kotlin/com/singularity/todo/application/profile/ProfileResetReachesTheWholeProfileTest.kt`
- `docs/architecture/wipe-inventory.md`
- `2026-10-28-reset-content-reaches-the-whole-profile.md` - what the reset
  reaches, and why
- `2026-11-24-batch-the-profile-wipes-sync-queue.md` - why the reset is one
  transaction
