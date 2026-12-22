---
title: "The secure store's file says how it was written"
date: 2026-12-22
status: accepted
tags: [security, core, storage]
---

# The secure store's file says how it was written

## Context

`JvmSecureStorage` keeps the settings secrets the app cannot keep in a plain
preference file. On a host with a keyring the keyring holds the key; on a host
without one the store derives a key from the material it was given and writes
an encrypted file under `~/.singularity/secure.bin`.

That fallback file had three properties that a key derivation file must not
have, and all three were in the code rather than in the file:

1. **A fixed salt.** The derivation used the bytes `"singularity-v1"`, the
   same for every install on every machine. One table of derived keys then
   answers for every store in the world, so the cost of guessing the material
   is paid once for the world instead of once per install — and two copies of
   the same directory derive the same key.
2. **A round count that lived in the code.** The file could not say which round
   count it was written with, so the count could only ever go up, and the files
   written with the old count were the ones nobody could read: raising it
   would have orphaned every store on disk.
3. **One key for every entry.** Every secret in the file was encrypted under
   the same key, so a nonce that was ever repeated under one entry was a
   failure of the whole file, and a reader who was handed the key of one entry
   could read every other one.

The file also had no version of its own worth the name: the first int was the
magic, the second the version, and the version was checked for equality — so a
file written by a newer build was a hard error rather than a file that could be
read the way it was written.

## Idea

- The file carries a header that says how it was written: the version, the
  derivation, the round count and the salt.
- The salt is random per file, so two stores do not derive the same key.
- Each entry is encrypted under a key that belongs to that entry alone.
- A file written before the version is read the way it was written, and is
  migrated when it is written again.
- The version tag is the place to put a stronger derivation later: a third
  derivation is one more case in the header.

## Decision

- **The header names the derivation.** A file written now says whether its key
  came from the keyring or was derived with PBKDF2-HMAC-SHA256, and with which
  salt and how many rounds. A file written before the version does not say, so
  both candidate keys are tried and the one that fits is the one that was used.
- **The salt is per file and random.** The old fixed salt is kept only for
  reading the files that were written with it.
- **Every entry has its own key.** The entry's key is an HMAC-SHA256 of the
  master key under a label that names the entry, so two entries never share a
  key and the key of one entry cannot open another.
- **Old files are read and migrated, not rejected.** A file written by the
  previous version is read with the key it was written with and written again
  in the current version, so a store that has been in use keeps its secrets.
- **The version is a ceiling, not an equality.** The version the file was
  written with is read and used; a version this build does not know is an
  error, as it always was.
- **Argon2id is not here yet.** It is the derivation this store would rather
  have — it is memory-hard, and it is what a password KDF buys against a
  machine that guesses in parallel — but it needs a dependency the project does
  not have, and a dependency added for one store is a decision of its own. The
  version tag is what makes that decision cheap later: a third derivation is
  one more case in the header, and the files written with the two older ones
  keep being readable.

## Rationale

**A file that cannot say how it was written cannot be upgraded.** The round
count is the clearest case: while it lived in the code, every future build
that raised it would have made every file on disk unreadable, so the count
was frozen by accident rather than by decision. Putting the derivation's
parameters in the header turns the upgrade from a promise into a migration,
and the migration is the same code path that reads the old file: read it the
way it was written, write it the way files are written now.

**Key separation is cheap and the failure it removes is catastrophic.** Every
entry under one key means one repeated nonce — a random 96-bit nonce, so
unlikely, but the consequence is total: the whole file is decryptable. With a
key per entry, a repeated nonce is a failure of that entry alone. The cost is
one HMAC per entry read or written, which is nothing next to the derivation
that precedes it.

**Per-file salt is what makes the derivation per-store.** With a fixed salt,
the derivation is a function of the material alone, so every store on every
machine derives the same key from the same directory path, and one table of
derived keys covers the world. A random salt per file costs 16 bytes and
makes the file say something true about itself: this file, this salt.

**The old format stays readable, because losing a secret is worse than
carrying an old file.** The migration is deliberately conservative: a file
that cannot be parsed is left exactly as it is, rather than rewritten from a
partial parse — rewriting a truncated file from a partial parse would launder
it into a valid shorter one and silently drop every entry after the break.

## Consequences

- The fallback file has a version that means something: 2. Files written by
  the previous build are read and rewritten on the next write.
- The derivation's parameters live in the file, so a future round count can
  go up without orphaning anybody's secrets.
- Two stores, even two copies of the same directory, do not derive the same
  key.
- One entry's key cannot open another entry, and a repeated nonce under one
  entry is a failure of that entry alone.
- Argon2id is still not used. When it is, it is a third value of the header's
  derivation field and a third case in the reading code; the files written
  with the two older derivations keep being readable.
- The store's cryptography now lives in its own object, `SecureStoreCrypto`,
  so the file format and the primitives are read separately.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/security/SecureStoreCrypto.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/security/JvmSecureStorage.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/security/JvmSecureStorageFormatTest.kt`
