---
title: "The JSON reader goes when the floor goes, not when the code is untidy"
date: 2026-12-18
status: accepted
tags: [backup, protobuf, format, versioning, legacy]
---

# Context

The backup payload was JSON until this change; a new archive is Protobuf. The
JSON **writer** is gone with the change — nothing writes JSON any more, and
there is no switch to ask for it. The JSON **reader** is still here, and it
reads every archive a person made before the change.

That reader is the only thing that stands between the archive format and a
short, uniform codebase. It is legacy code by every measure: it writes
nothing, it is exercised only by the legacy fixtures, and deleting it is a
change a person can make in an afternoon.

What holds it in place is `BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION` (1) —
the oldest row shape this build restores. The reader serves the shapes from
that floor up to the current one, so the reader's lifetime and the floor's
value are one lifetime: the reader becomes dead code the moment the floor
rises past the oldest archive anybody still holds.

That is also the danger. The floor is a number in a file, and a number in a
file is easy to move for a reason that has nothing to do with the archives:
the code that reads the old ones is in the way, the file is long, the test
fixture is old. Nothing in the repository knows how many archives in the
wild sit below a given number — the archives are on people's devices, not in
the tree — and the cost of getting it wrong is measured in the backups of
the people who get it wrong.

# Decision

**The JSON reader is removed by a decision about the archives, not by a
cleanup.**

1. **The reader stays.** Deleting the JSON reader is a separate architectural
   decision, with its own reasons and its own record. It is not a side effect
   of anything else, and it is not done because the code is legacy.
2. **The floor is not raised to make the reader dead code.** A floor raised
   for the sake of tidy code takes the backup of every person whose archive
   falls under it away from them, and the reason given is one the person
   cannot see and cannot undo.
3. **The floor moves only on the real archives.** The question "may we stop
   restoring the archives below this number" is answered by the archives that
   exist — how old they are, how many there are, whether they can still be
   restored — and not by the length of a file. The decision that moves it
   names the archives it abandons.
4. **Writing JSON and reading JSON are separate things.** The JSON writer is
   gone and stays gone: no build writes a JSON archive any more, and nobody
   asks for one. The reader is what old archives need, and it is decided on
   its own.

# Rationale

- **A backup the person cannot restore is worse than a reader nobody reads.**
  The cost of keeping the reader is one file, a few legacy fixtures and a
  branch in the reader. The cost of raising the floor wrongly is the archive
  of every person whose backup was written before the floor.
- **The repository cannot see the archives.** The floor is a promise about
  what is out there, and the tree holds no evidence about it. A decision that
  depends on evidence the decision-maker does not have is a guess.
- **The reader is already paid for.** It is written, it is tested, and it is
  the reason an old archive restores at all. Keeping it costs nothing that is
  not already paid; removing it buys the cleanliness of a smaller tree.
- **The two directions are not symmetric.** There is no archive that only a
  future build can write — a JSON archive written today is readable today —
  but there are archives that only a build with the reader can read. The
  asymmetry is the whole reason the reader is a decision and not a leftover.

# Consequences

- `MIN_SUPPORTED_SCHEMA_VERSION` stays at 1, and the JSON reader stays with
  it. The comment in `BackupFormat.kt` says so next to the number.
- The import path keeps both encodings: an archive whose manifest says
  `json` is read as JSON, and an archive that says `protobuf` is read as
  Protobuf. The reader is chosen by the manifest and by nothing else.
- Raising the floor is a change with its own record: it names the oldest
  archive it stops restoring, and it is made when the archives say so.
- The JSON **writer** stays gone, and no part of this decision brings it
  back.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the rollout: the
  JSON writer is gone, the JSON reader stays, and the reader's lifetime is
  the floor's lifetime.
- `docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md` — the other
  half of the strategy: the refusal by version.
- `docs/decisions/2026-12-18-the-backup-versions-are-named-for-their-format.md` —
  the names of the versions this decision talks about.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupFormat.kt` —
  the floor and what it means.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt` —
  the reader that routes by the manifest.
- `docs/architecture/backup.md` — the versions of the backup format and the
  legacy reader.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
