---
title: "A migration file is repaired where it lies, and the check is a real database"
date: 2026-12-16
status: accepted
tags: [sync, database, migrations, gates]
issue: "#3623"
---

# A migration file is repaired where it lies, and the check is a real database

## Context

`infra/supabase/migrations/2026-10-07-sync_schema.sql` grants EXECUTE on
`sync_events_since(bigint, integer)`, while the file creates the function with a third,
defaulted argument — `p_profile text default ''`, the profile filter the feed grew when
it became profile-scoped. The grant names a signature that does not exist.

A grant is resolved by signature, so the statement fails: *function
public.sync_events_since(bigint, integer) does not exist*. Applied in a loop that ignores
errors, the file carries on and the failure is one line in a log nobody reads. Applied
with `ON_ERROR_STOP`, it aborts the file — and with it the statements that follow, among
them the `sync_field_allowlist` seed. Without that seed every client write is refused
with `field_not_writable`, so the failure of one grant is the failure of the whole sync
server on a project that has just been created.

The check that read the migrations checked the fingerprints, the policies and the
declarations, and said nothing about the grants.

The repair carried an assumption that had to be measured rather than believed: *the
statement never applied in any database, so there is no live state to reconcile*. The
grant indeed never applied — a grant on a signature that does not exist cannot. But "the
grant did not apply" is not "no database is in a different state", and the two are not
the same statement.

Measured on a real Postgres (`supabase/postgres:15.8.1`), in three states:

- **A fresh database, the whole chain under `ON_ERROR_STOP`.** The file applies, the
  seed lands (86 rows from this file, 91 after the later migrations), and the effective
  EXECUTE on the feed the file creates is true for `authenticated` and for
  `service_role`.
- **A database that applied the file as it was.** The file aborts at the grant, and the
  seed never lands: 0 rows. The effective EXECUTE is nevertheless true for both roles —
  Postgres grants EXECUTE on a new function to `PUBLIC` by default, so the statement that
  failed was trying to write an explicit ACL over a privilege that was already there.
  Replaying the repaired file on top of that database applies cleanly and lands the
  seed.
- **A database that applied the file before the third argument existed.** It holds the
  two-argument overload and 86 seed rows. Replaying the repaired file adds the
  three-argument overload beside it; both roles hold EXECUTE on both.

So the failure cost the seed and not the privilege. No database needs a forward
migration for the grant, and the seed is repaired by applying the repaired file — which
is what the local-stack recipe does, because it applies every migration in a loop.

The first version of the check got the reading itself wrong as well. It matched SQL with
regular expressions and a hand-rolled scanner that toggled a flag on every quote: a
function body that quotes a declaration, a string that contains a grant and a nested
comment all produced a finding about a file that is fine, and a grant was resolved
against the current file's own functions before the rest of the corpus, so a function of
the same name with a different signature hid a grant that resolved. A second version
replaced the scanner with the PostgreSQL grammar (`pglast`) and modelled the set of
functions the migrations create, statement by statement — a better model of PostgreSQL,
but still a model. It was replaced by a real PostgreSQL: ADR
`2026-12-17-the-migrations-are-checked-by-postgresql.md`.

## Idea

Repair the statement in the file that carries it, and let a real PostgreSQL check the
migrations: the repository's own files, applied by the Supabase CLI, to the Supabase
image the project deploys to.

## Decision

**The migration file is repaired in place.** The two grants name the signature the file
creates. No superseding migration is added: the statement never took effect in any
database, so there is no live state to reconcile — and a superseding file would leave the
broken statement in the file that a from-scratch deploy replays.

**The check is a real database, not a model of one.** The migrations are applied by the
Supabase CLI to the `supabase/postgres:15.8.1.085` image, and the questions are asked of
the catalog that results: does the whole chain apply, does the feed exist — with the
signature the chain ends up with — do `authenticated` and
`service_role` hold EXECUTE on it, is `sync_field_allowlist` seeded, is the `backups`
bucket private and are its four policies attached to the roles and the commands the app
needs. The script that modelled PostgreSQL in Python is gone, and with it the CI step
that ran it; the suite that replaced it is `:integration-tests`, it runs in CI, and its
architecture is ADR `2026-12-17-the-migrations-are-checked-by-postgresql.md`.

**A grant is checked where it is resolved: by the server.** A grant that names a
signature nobody creates is a statement that fails at replay — and now the replay IS the
check: the chain is applied to an empty database under the CLI, and a grant that does not
resolve stops the file it is in. The pre-fix file is kept as a fixture of its former
content, so the defect is proved by the defect and not only by a passing corpus. That
content comes out of the repository's own history — the two statements the repair changed
are the ones the repository had — so the file that fails is a file the repository HAD and
not a file somebody wrote for a test. Only those two statements are taken: the revoke of
the feed is not part of the repair, and a replacement of the signature would break it too,
so the file that failed would be a file nobody ever had.

**The order is the order of the replay.** A database is not the union of every migration:
it is the result of running them, one after another. The suite therefore applies the
files in order, and the upgrade test applies the repaired files to a database that
already holds the previous state — the state before the repair — rather than to an empty
one.

**The fingerprint header is a claim about the database, and the database checks it.** Every
migration carries a header with the md5 of each function body it installs and the
identity arguments of each function. The suite reads every header of every file and
compares them with the live catalog: `md5(prosrc)` and
`pg_get_function_identity_arguments` against what the files actually created. A body that
changes without the header changing fails the suite — and where a later file replaces a
body, the LAST header that claims the function is the one the catalog is compared with,
because the body in the catalog is the body the later file installed.

**An `OUT` argument is not part of a function's identity.** Postgres identifies a function
by its input arguments; a default value, a parameter's name, a type modifier and an
output parameter are not part of it. The suite asks the server —
`pg_get_function_identity_arguments` — instead of deciding it again.

## Rationale

**Repairing in place is honest; superseding would be theatre.** The file is the only
reviewable description of the server's sync schema — that is why a check reads it at all.
A statement in it that cannot execute is a false sentence in that description, and a
second file does not remove it: the from-scratch path replays every file in order, so the
broken statement is still reached. Fixing the sentence fixes the description.

The usual answer for a change to a live database is a new migration, and it would be the
right answer if the broken grant had ever applied. It had not: it fails wherever it is
replayed. So no database's state changes because of the repair — the repair changes the
file everything else is read against. The measurement above is what turns that argument
into evidence: the privileges are the same in all three states, so there is nothing for a
forward migration to reconcile. What the broken file did cost was the seed, and the seed
is in the file that the repair makes executable.

**The check belongs where the database is.** The signature a grant names is a property of
the file, but the failure is a property of the REPLAY: the statement is not wrong, it is
unexecutable, and only the server can say that. A checker that models the server has to
re-decide everything the server decides — which parameters are inputs, that `int8` and
`bigint` are one type, that a dollar-quoted body is a string — and every place it guesses
differently is a place it reports a file that is fine or passes a file that is not. The
first version of the check got the reading wrong for exactly that reason, and the second
version, with the grammar, was still a model of the parts of PostgreSQL nobody had thought
to implement.

**A repair that is never replayed is a repair nobody has tested.** The suite applies the
chain twice in two different ways — clean, and on top of the previous state — and the
pre-fix file is applied once to show that it fails. The three claims of this ADR — the
grant resolves, the seed lands, the privileges are right — are claims about a database,
and they are checked against one.

## Consequences

- A from-scratch deploy applies the sync schema under `ON_ERROR_STOP`, and the
  `sync_field_allowlist` seed lands — 91 rows, checked against a live Postgres by the
  integration suite.
- The suite fails on a grant that names a signature nobody creates, and it fails on the
  pre-fix file: the rule is proved by the defect, not only by a passing corpus.
- The grant was redundant in a Supabase project — the image's default privileges grant
  EXECUTE on new functions to `anon` and `authenticated` — so the failing statement
  never stood between the client and the feed. The repair is about the file, not about a
  live outage.
- A database that applied the file *with* `ON_ERROR_STOP` holds no seed rows. Applying
  the repaired file lands them; a project whose migrations are applied once has to apply
  them again. That is the state the repair leaves behind, and it is stated here rather
  than assumed away.
- `2026-10-24-backup_storage_bucket.sql` named a `storage.buckets.public` column the
  `supabase/postgres:15.8.1` image does not have, so the file failed on the image this
  repository runs against and the policies below the insert never landed. The file is
  repaired where it lies: the bucket row is created through a block that names the
  column only where the column exists, so the same file works on an image with the
  column and on one without it. The bucket stays private either way. Measured on the
  same image: the whole chain applies under `ON_ERROR_STOP`, the bucket row and the
  four policies land, a second application changes nothing, and an image that does have
  the column gets the bucket with `public = false`.
- The check needs Docker. In CI the pinned image is pulled and the pinned Supabase CLI
  is downloaded; locally the same happens. A machine without Docker cannot run the
  migration checks, and that is a requirement, not a silent skip.
- The suite proves what the MIGRATIONS do to a database. It does not run the Supabase
  platform around that database: no Storage API, no Auth server, no edge functions. The
  bucket's policies are checked in the catalog, and the API that serves them belongs to
  the platform.
- The `public` column of the newer Storage schema is simulated on the pinned image,
  because the pinned image predates it. A project on a newer image runs the same file,
  and the branch that runs there is the branch the suite executes.
- The fingerprint header is checked against the live catalog, which is stronger than the
  text comparison it replaces: it catches a body that changed without the header
  changing, and it cannot be satisfied by a header that was edited to match the file
  alone.

## Links

- `infra/supabase/migrations/2026-10-07-sync_schema.sql`
- `infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql`
- `integration-tests/`
- `docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`
- `docs/architecture/local-stack.md`
