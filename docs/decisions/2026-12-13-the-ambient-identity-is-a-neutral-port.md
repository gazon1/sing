---
title: "The ambient identity is a neutral port, and the tree keeps only the algorithm"
date: 2026-12-13
status: accepted
tags: [architecture, repository, tree, isolation]
issue: "#3509"
---

# The ambient identity is a neutral port, and the tree keeps only the algorithm

## Context

Two core files knew about features they should not have known about.

`core/repository/GenericUserScopedRepository.kt` documented the ambient
identity as `ProfileAwareCurrentUser` - a class of the Profile feature - so
the generic CRUD contract of every repository in the app was written in the
profile feature's terms, and `core` imported `feature.profile` to say so.
Its KDoc also described a *caller-trust* mutation model, while the canonical
write pipeline in the same file spoke of `assertCanWrite`; the two claims
contradicted each other, and the implementations did not match either one.

`core/tree/Cascade.kt` held two things: a generic ancestor walk with cycle
detection, and `Task.cascadeProjectColor`, an extension that imported the
Task and the Project models. The feature logic stood beside the algorithm, so
the algorithm could not be read without the feature.

## Idea

Say what a repository actually needs - an identity to read by and an identity
to check a write against - in a neutral shape, and let the Profile feature
implement it. And let the tree package hold the algorithm, with the feature's
own rule in the feature's own domain logic.

## Decision

**`core/repository/CurrentUserContext` is the neutral port.** Three reads, and
the distinction between them is deliberate:

- `scopedUserId` - seeded eagerly, for a one-shot write that must pick exactly
  one identity at the moment it runs. It lags a switch by up to one dispatch.
- `liveScopedUserId` - derived from the session and the active profile, so it
  is true *at collection time*. Every reactive read uses this one.
- `current` - the imperative read of `scopedUserId`.

`observeForCurrentUser` and `assertCanWrite` are extensions on the port, so
`core/repository` names no feature. `ProfileAwareCurrentUser` implements the
port, and `profileModule` binds it explicitly:

```kotlin
single<CurrentUserContext> { get<ProfileAwareCurrentUser>() }
```

The binding is explicit rather than "the only implementation in the graph",
so the resolution is a decision and not a coincidence of the module list.
`UserScopedDraftStore` now takes the port too, so `core/draft` does not
import `feature/profile` either.

**The contract's KDoc now says what is enforced.** Observations are scoped and
re-subscribe on a switch. `get` is scoped in the query, so a foreign row is
not found. `create` and `update` are guarded inside the repository: a foreign
stamp is refused, an anonymous stamp is accepted. `delete` and `restore` are
scoped in the DAO query, so a foreign row is not deleted. The remote `upsert`
writes the entity it is given, because that is the server's copy arriving.

And it says it per repository, because it is not one rule. Seven repositories
extend the contract, and they differ in three places: who refuses a foreign
write and with what (Tasks, Notes, Projects, Tags and the saved agenda views
use `assertCanWrite` and `CrossUserWriteException`; the saved searches have
their own check and throw `IllegalStateException`; the profiles are not scoped
at all, because a profile is the scope itself), who re-stamps an anonymous
entity (Tasks on create and on update, Notes and Projects on update, the saved
agenda views on both, the tags and the saved searches on their own terms), and
whether deleting a row that is not there is an error (the content
repositories count the rows and fail loudly; the saved views and the saved
searches are idempotent). A contract that describes a stronger guarantee than
the code enforces is worse than no contract.

**`core/tree` keeps the algorithm; the feature keeps its rule.**
`Task.cascadeProjectColor` moves to
`feature/tasks/domain/logic/ProjectColorCascade.kt`, where the Task and
Project models live. The algorithm keeps its three properties - the nearest
ancestor wins, a missing parent stops the walk, a cycle is detected instead of
looping - and its public contract is unchanged: the default of `stopOn` is the
predicate it always had.

**The rule keeps the walk's answer.** `stopOn` defaults to a predicate that
rejects every value, so a walk without a predicate reaches the root and
answers `null`. That default is a public contract of the function, and
changing it would change the answer every caller that relies on it gets - a
decision of its own, not a package move. So the default stays, and the rule
that moved here keeps calling the walk the way it called it before: without a
predicate. The rule therefore answers `null` - the answer it gave before the
move as well. It had no production caller, so nothing in the app depends on
the answer either way.

That the answer is `null` is a defect of the rule - the rule is about the
nearest ancestor's colour and says so in its own documentation. The defect is
recorded rather than repaired here: repairing it means changing what the rule
answers, which is a change of the rule's behaviour and belongs in a change of
its own, with its own tests. `ProjectColorCascadeTest` says the answer out
loud, so the repair shows up there first.

The repair is tracked as #3521, where the expected behaviour and the
tests it needs are written down.

## Who needs the port, and who needs the profile

The port is not a replacement for `ProfileAwareCurrentUser`; it is the smaller
thing that two packages need.

**The port (`core/repository/CurrentUserContext`)** — the packages that must
not know what a profile is:

- `core/repository` — the generic CRUD contract of every repository in the
  app. It needs an identity to read by and an identity to check a write
  against; that is all it needs, and saying so in the profile feature's terms
  is what made `core` import `feature.profile`.
- `core/draft` — `UserScopedDraftStore` scopes a draft key by the current
  identity. The key shape is the store's business; what a profile *is* is not.

**The profile class (`feature/profile/ProfileAwareCurrentUser`)** — everything
that genuinely wants the profile semantics: the profile switch itself, the
backup and restore chain, the seed, the sync engine, the work scheduler, the
settings, the attachments, the AI tools, and the feature repositories that
need to know which profile's rows they are writing. About a hundred of the
production files use it, and every one of them wants the profile's meaning,
not just an identity: switching profile re-scopes their rows, re-seeds their
reads, and re-points their writes. Replacing that with the port would say
"an identity" where the code means "the profile the user is in".

The inventory is not a list kept by hand — it is a list that can be read off
the tree at any time:

```bash
grep -rl 'ProfileAwareCurrentUser' shared/src/commonMain shared/src/androidMain \
  shared/src/jvmMain desktopApp/src | sort
```

What each group needs of the identity, and why it needs the profile class
rather than the port:

| Group | What it needs | Why the profile class |
|---|---|---|
| The profile feature itself (the switch, the active profile, the row) | the profile's identity and what switching it means | it *is* the profile |
| Backup and restore | which profile's rows a payload carries, and the profile's own settings | the payload is scoped by profile, not by a bare user id |
| The seed | the profile to seed, and the identity to seed it under | the seed writes a profile's first rows |
| The sync engine, the work scheduler | the owner *and* the profile of a row, and a switch that re-points them | the engine's bookkeeping is keyed by (owner, profile) |
| Settings and preferences | the profile the setting belongs to | settings are per profile, and the profile switch must re-read them |
| Attachments and the AI tools | the profile that owns the file, the tool's write target | the attachment's path and the tool's rows are profile rows |
| The feature repositories (tasks, notes, projects, tags, agenda, search, proposals, chat, time tracking, statistics) | the identity that scopes a read and guards a write | their rows are the profile's content, and a switch re-scopes them |

The two port consumers are the ones with no profile semantics at all: a read
has to be scoped by *an* identity, and a write has to be checked against *an*
identity. The port says exactly that much, so `core` no longer says it in the
profile feature's terms.

So the profile class implements the port, and the port is bound to it. A
second implementation of the port - a device that has no profiles, say - is a
binding away, and the packages that only need an identity do not care which
one they got.

## Rationale

`core` is imported by everything, so a name in `core` is a name in every
feature. `ProfileAwareCurrentUser` in the generic repository contract said:
the identity of a user's rows is the profile feature's business, and every
repository inherits that reading. A port says the smaller, more useful thing:
a repository needs *an* ambient identity, and the profile semantics are the
Profile feature's to decide. The three-read split is carried over rather than
invented, because the distinction between a lagging imperative read and a
live collection-time read is a real property of the identity (ADR
`2026-10-04-derived-identity-flows`), not an artefact of the port.

The KDoc had to be reconciled before the contract could be trusted, because a
contract that describes a weaker guarantee than the code enforces is worse
than no contract: it tells a caller that the repository will refuse a foreign
write when it will not. The reconciled text names, per operation, who guards
it - and the guard is inside the repository, not in the caller's discipline.

The tree split is smaller but the same. The ancestor walk is an algorithm over
a parent chain, and it is a good one - it stops at a missing parent, returns
the *nearest* qualifying ancestor, and detects a cycle instead of looping.
Keeping it in `core/tree` makes it available to any tree, which is what a
generic algorithm is for. `cascadeProjectColor` is the Tasks feature's rule
about what an inherited project colour means, and it belongs with the Task
and Project models.

The default predicate was left alone rather than fixed here, because it is a
public contract of the function and this issue is a package move: a caller
that relies on the old default would get a different answer, and that change
belongs to a change that says so. What the move does is take the rule out of
the package that had no business knowing it - the walk stays neutral, and the
rule about tasks and projects sits with the models it talks about.

## Consequences

- `core/repository` and `core/draft` no longer import `feature.profile`.
- The Profile feature implements a neutral port and binds it explicitly; a
  second implementation would not need a second binding site.
- The generic repository contract describes the enforcement that actually
  happens, per operation.
- `core/tree` holds no Task or Project extension. The ancestor walk keeps its
  cycle detection, its nearest-ancestor behaviour and its stop at a missing
  parent, and the tree tests say so.
- The project-colour inheritance rule answers what it answered before the
  move: `null`, because it calls the walk without a predicate and the walk's
  default rejects every value. That the rule is *about* the nearest ancestor's
  colour is a defect of the rule, recorded here and in the rule's own
  documentation; the repair is a change of its own.
- The walk's public default is unchanged: a call without a predicate still
  answers `null`, and a call with one still answers the nearest value that
  satisfies it. The tree tests say so.
- No schema, sync format or public behaviour changed.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/repository/CurrentUserContext.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileAwareCurrentUser.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileDiModule.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/tree/Cascade.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/ProjectColorCascade.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/core/tree/CascadeTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/domain/logic/ProjectColorCascadeTest.kt`
- `2026-09-22-repository-user-stamping-and-usercase-currentuser-removal.md`
- `2026-10-04-derived-identity-flows.md`
