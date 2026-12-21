---
title: The storage directory is an argument, not a global
date: 2026-12-20
status: accepted
tags: [security, testing, platform]
review-by: 2027-06-20
---

# The storage directory is an argument, not a global

## Context

`JvmSecureStorage` resolved the directory it stores in by reading the `user.home`
system property inside its own constructor. Every other JVM binding in the platform
module took the root it was given; the secure store was the one that did not, so a
graph built on a temporary root still kept its encrypted file — and its key — in the
developer's real home.

`user.home` is process-global, and the test suite runs classes concurrently in one
JVM. A test that wanted a store of its own had to change that property, and changed
it for every other test in the JVM at the same time. Two of those tests then derived
two different keys for the same file: the write encrypted under one, the read that
followed tried to decrypt under the other, and the store reported corruption that was
not there. That is the failure the CI run of 2026-12-19 hit —
`JvmSecureStorageKeyringTest.the keyring's write drops only its own key from the
file`, expected `other credential`, got `null`.

The property is a fact about the *process*. The directory a component writes in is a
fact about the *graph that component belongs to*. The two were the same fact only as
long as one process built one graph.

## Idea

Read the property once, at the composition root, and hand the result down as an
argument. Everything below the root is told where it writes.

## Decision

1. `JvmSecureStorage` takes its directory as an argument
   (`JvmSecureStorage(storageDirectory: Path)`). There is no default that reads
   `user.home`, so a store cannot be built without being told where it lives.
2. The fallback key is derived from that directory, not from a global. A store that
   owns its directory owns its key.
3. One function reads the property: `resolveApplicationRoot()` in
   `shared/src/jvmMain/.../core/di/ApplicationRoot.kt`. The platform module, the tool
   server's module list and the desktop application's module list all take the root as
   an argument and default it to that one function's answer.
4. `JvmFileRevealer` and the ACP client take their directory as an argument too. The
   ACP client is the one recorded debt entry: its agent working directory is still the
   user's home, because the launcher that builds it is an object singleton and cannot
   be handed a root yet.
5. A guard (`UserHomeGlobalStateTest` in the architecture tests) reads the syntax tree
   of every Kotlin source in the repository and reports any file that reads the
   property outside the allowlist, and any test that writes it. The allowlist is three
   entries and one of them is debt; the guard also fails on an allowlist entry whose
   file no longer reads the property, so the list cannot rot into a licence.

## Rationale

- The failure was not in the secure store's logic; it was in *where the store was*.
  Only a decision about the directory can fix a decision about the directory.
- The fix belongs at the root, not in the store. A store that resolves the property
  itself can only ever point at one directory per JVM, whatever graph it is in.
- The property is read in one place instead of being banned outright. A composition
  root has to know where the user's files are; the property is the right answer there,
  and the wrong answer everywhere else.
- The guard is an architecture test rather than a new Python gate: the repository
  already has a set of Konsist and source-scan architecture tests with positive
  controls, and a gate that is not in that set is a gate nobody runs.
- The production key material does not change for a keyring-less host in the normal
  case: the root it is derived from is still the user's home, so the PBKDF2 input is
  the same string. A host whose home path is written with a trailing slash would
  derive a different key, and the fallback file would be unreadable once — the file
  is erased and the store starts empty, which is the store's documented recovery.

## Consequences

- The JVM secure store, the file revealer and the ACP client are told where they
  write. Two of them in one JVM never share a directory.
- The MCP server's module list takes a root, so the agent CLI test isolates itself by
  passing a temporary directory instead of redirecting `user.home` for the JVM.
- The keyring fallback's key follows the store's directory. A test no longer has to
  know about the key at all: giving the store a directory is enough.
- The ACP client still reads the user's home. It is recorded in the guard's allowlist
  as debt, and the guard fails if the entry goes stale without the file moving.

## Links

- `docs/decisions/2026-09-05-secret-storage-split.md` — the split between the
  platform keyring and the encrypted-file fallback this store implements.
- `docs/decisions/2026-09-26-security-review.md` — the review that put the fallback
  store on the JVM in the first place.
- `docs/decisions/2026-10-27-jvm-secure-storage-fallback-is-not-a-secret-store.md` —
  what the fallback file is worth; this decision does not change that, only where
  the store keeps it.
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/ApplicationRoot.kt` — the
  one place that reads the property.
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/UserHomeGlobalStateTest.kt` —
  the guard.
