---
title: "The JVM secure store derives its key from a seam, not from the process globals"
date: 2026-12-17
status: accepted
tags: [security, jvm, testing, concurrency]
---

# Context

`JvmSecureStorage` keeps a fallback file under the user's home directory, and
when no keyring is available it encrypts that file with a key derived from
`System.getProperty("user.home")` — a PBKDF2 derivation over the home path,
the label `singularity-v1` and a fixed iteration count.

The derivation was written inline, where the key was built. That made the key
material a property of the whole process: every `JvmSecureStorage` in the JVM
derived the same key, and every `JvmSecureStorage` in the JVM derived it from
the same global.

The JVM test suite runs test classes CONCURRENTLY in one JVM
(`junit.jupiter.execution.parallel.enabled` is on in `shared/build.gradle.kts`),
and one of the tests redirects `user.home` to a temporary directory so that it
can leave the real home directory alone. The consequence was a race that had
nothing to do with the code under test:

- the storage test writes the store under the temporary home,
- another test changes `user.home` in between,
- the read that follows derives a DIFFERENT key, cannot decrypt what the write
  encrypted, and the store reports corruption — where there is none.

The nightly run failed on it, and the failure looked like a broken store
instead of a broken test.

# Idea

The material a key is derived from is a property of the STORE, not of the
process. A store that knows its own material cannot have that material
changed under it, and a test that owns a store can own its material too.

# Decision

**The derivation reads the material through an overridable seam.**
`JvmSecureStorage` declares:

```kotlin
protected open fun keyMaterial(): String = System.getProperty("user.home")!!
```

The production behaviour is unchanged: the key is still derived from the home
directory of the user the process runs as, and a store is still readable by
that same user and by nobody else. What changed is that the material is a
named, overridable property of the store, so a test can pin it.

**The test pins it.** `JvmSecureStorageRecoveryTest` overrides the seam with
a constant of its own, which makes the store the test's own: no other test in
the JVM can change the key under it, and the test does not depend on the order
in which the classes run.

# Rationale

**Why a seam and not a restored global.** The race is between two tests, and
the tempting fix is to make the test that redirects `user.home` restore it. That
fixes the ORDER in which the two tests run and nothing else: the redirecting
test is still a process-global mutation that another class can observe while it
holds. A store that derives its key from a value it owns cannot be observed by
another test at all.

**Why the material stays the home directory in production.** The fallback file
is a file in the user's home directory, and the key has to be reproducible by
that user on the next run. Moving the material to a random per-process value
would make every encrypted store unreadable after a restart — the recovery
path the fallback exists for would be the only path left. The seam changes who
may CHANGE the material, not what it is.

**Why the key is still not a secret.** The derivation is a stretch of the home
path, not a password; it protects the file at rest against a casual reader,
not against the user. That was true before and stays true — the ADR records
the shape of the fix, not a new threat model.

# Consequences

- The nightly suite stops failing on a store that reports corruption where
  there is none, and the failure stops looking like a production bug.
- A subclass of `JvmSecureStorage` can own its key material. Nothing else
  changed: the file location, the format, the label and the iteration count
  are the same, so a store written by an earlier build is still readable.
- The global is still global. A test that redirects `user.home` still changes
  it for the whole JVM — this ADR removes the DEPENDENCY of one store on that
  global, not the mutation.

# Links

- Files: `shared/src/jvmMain/kotlin/com/singularity/todo/core/security/JvmSecureStorage.kt`,
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/security/JvmSecureStorageRecoveryTest.kt`
- Related: `2026-09-05-secret-storage-split.md`
