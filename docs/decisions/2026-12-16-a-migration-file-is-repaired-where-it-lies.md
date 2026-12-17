---
title: "A migration file is repaired where it lies, and the gate reads the grants"
date: 2026-12-16
status: accepted
tags: [sync, database, migrations, gates]
issue: "#3623"
---

# A migration file is repaired where it lies, and the gate reads the grants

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

The gate that reads the migrations checked the fingerprints, the policies and the
declarations, and said nothing about the grants.

The repair carried an assumption that had to be measured rather than believed: *the
statement never applied in any database, so there is no live state to reconcile*. The
grant indeed never applied — a grant on a signature that does not exist cannot. But "the
grant did not apply" is not "no database is in a different state", and the two are not
the same statement.

Measured on a real Postgres (`supabase/postgres:15.8.1`), in three states:

- **A fresh database, the whole chain under `ON_ERROR_STOP`.** The file applies, the
  seed lands (86 rows from this file, 90 after the later migrations), and the effective
  EXECUTE on `public.sync_events_since(bigint, integer, text)` is true for
  `authenticated` and for `service_role`.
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

The second thing the first version of the gate got wrong was the reading itself. It
matched SQL with regular expressions and a hand-rolled scanner that toggled a flag on
every quote: a function body that quotes a declaration, a string that contains a grant
and a nested comment all produced a finding about a file that is fine, and a grant was
resolved against the current file's own functions before the rest of the corpus, so a
function of the same name with a different signature hid a grant that resolved.

## Idea

Repair the statement in the file that carries it, and make the gate that reads the
migrations read the grants as well — with the PostgreSQL grammar, and in the order the
migrations are applied.

## Decision

**The migration file is repaired in place.** The two grants name the signature the file
creates. No superseding migration is added: the statement never took effect in any
database, so there is no live state to reconcile — and a superseding file would leave the
broken statement in the file that a from-scratch deploy replays.

**The schema gate reads the grants.** Every `grant` or `revoke` on a function must name
a signature the migrations create. A signature nobody creates is a statement that fails
at replay, and the gate now says so before a deploy does.

**The gate reads PostgreSQL with the PostgreSQL parser.** The function rules read parsed
statements (`pglast`), not a hand-written lexer: a function's identity is its schema,
its name and its *input* argument types, and the grammar is what knows which parameters
are inputs, which type names are aliases, where a string ends and where a dollar-quoted
body begins. This is the substrate ADR `2026-12-12-python-infra-uses-standard-parsers-and-uv.md`
chose for this repository: PostgreSQL syntax belongs to a PostgreSQL parser. A gate that
cannot read a construct says so and fails — it never reports success where it has no
evidence.

**A grant is resolved against the state the database is in when the statement runs.**
The migrations are applied one after another, and a statement sees only what the
statements before it created. So the gate reads the files in order, and inside a file it
reads the statements in the order they are written: a creation adds a signature, a
`drop function` removes one, an `alter function ... set schema` carries one to its new
schema, and a grant is resolved against the state as it stands.

A grant may name a function an earlier migration created — that is the normal case — and
it may not name a function a later migration creates: that statement fails on a fresh
deploy, and under `ON_ERROR_STOP` it takes the rest of the file with it. A reader that
resolves grants against the whole history calls such a file fine, which is the defect
this rule exists to catch.

**The gate models the statements that change the set of functions, and says so when it
cannot.** A creation, a drop, a move to another schema, a grant and a revoke are
modelled. A function created or dropped inside a PL/pgSQL block, and a renamed function,
are not: the block is a string to the grammar, and a rename moves a function out of the
set the gate follows. Both are reported as findings rather than resolved against a state
the gate does not have — a gate that skips what it cannot read is a gate that reports
success where it has no evidence.

**A drop is a statement too.** `drop function` removes the signature it names, and a
grant after the drop no longer resolves. A drop of a function that does not exist fails
at replay, unless it says `if exists`.

**A move is not a rename.** `alter function public.f(text) set schema other` moves the
function: it keeps its name and its arguments and changes the schema it lives in — and
the schema is part of the identity Postgres resolves a grant by. The move takes the
signature out of the old schema and puts it in the new one, so a grant that names the old
schema after the move no longer resolves, and a grant that names the new schema does.
The statement without a signature moves the function only when the name is not
overloaded: Postgres refuses to move an overloaded name without one (`function name
"public.f" is not unique`). A move that names a function or a signature that does not
exist fails at replay, and the gate reports it.

**An `OUT` argument is not part of a function's identity.** Postgres identifies a function
by its input arguments; a default value, a parameter's name, a type modifier and an
output parameter are not part of it. Two definitions of one *name* with different
signatures are overloads, and Postgres keeps them apart; two definitions of one
*signature* are the duplicate the capture forbids.

## Rationale

**Repairing in place is honest; superseding would be theatre.** The file is the only
reviewable description of the server's sync schema — that is why a gate reads it at all.
A statement in it that cannot execute is a false sentence in that description, and a
second file does not remove it: the from-scratch path replays every file in order, so
the broken statement is still reached. Fixing the sentence fixes the description.

The usual answer for a change to a live database is a new migration, and it would be the
right answer if the broken grant had ever applied. It had not: it fails wherever it is
replayed. So no database's state changes because of the repair — the repair changes the
file everything else is read against. The measurement above is what turns that argument
into evidence: the privileges are the same in all three states, so there is nothing for a
forward migration to reconcile. What the broken file did cost was the seed, and the seed
is in the file that the repair makes executable.

**The gate is where the class of defect belongs.** The signature a grant names is a
property of the file, readable without a database, and the failure is silent in exactly
the way that makes a gate worth having: it is one line in a log, and it takes the rest of
the file with it only when the deploy happens to stop on the first error.

**The grammar, not a lexer.** The rules that decide whether a grant resolves are rules
about PostgreSQL: which parameters are inputs, that `int8` and `bigint` are one type,
that `numeric(10,2)` and `numeric` name one function, that a dollar-quoted body is a string. A hand-written reader has to re-decide all of that, and every place it guesses differently from the server is a place the gate reports a file that is fine or passes a file that is not. The parser is already a dependency of the scripts project, so this costs no new dependency and no second grammar.

**The order, not the corpus.** The statement that fails at replay is the one whose
subject does not exist in the database *at that point*. A database is not the union of
every migration — it is the result of running them, one after another. So the gate runs
them the same way: a grant in the first migration cannot see a function the second one
creates, and a grant in the second one can.

The first version of the rule resolved grants against the union of every migration the
directory held, which is the one model that cannot be true of any database: it passes a
file that fails on a fresh deploy, and it would have hidden the very defect this ADR is
about — the repair is in the first migration, and the function it grants on is created in
the same file, so the order inside the file has to be part of the model too.

## Consequences

- A from-scratch deploy applies the sync schema under `ON_ERROR_STOP`, and the
  `sync_field_allowlist` seed lands — 90 rows, checked against a live Postgres.
- The gate fails on a grant that names a signature nobody creates, and it fails on the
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
- The table, policy and index rules still read the text. A migration may create a table
  inside a PL/pgSQL block — `2026-12-14-profile_lifecycle_sync.sql` does — and the
  grammar does not expose what such a block creates at run time.
- The function rules model the statements that change the set of functions: a creation, a
  drop, a move to another schema, a grant, a revoke. A function created inside a PL/pgSQL
  block, or renamed, is reported as a finding rather than resolved against a state the
  gate cannot know. The gate is not a catalog emulator and does not try to be one: it
  follows the functions the migrations create, in the order they create them.
- The state the gate keeps is the set of function identities the migrations create. It
  does not model a function that a migration creates and a later one drops and a third
  one creates again — it does: the drop removes the identity and the creation puts it
  back — but it does not model anything about a function's body, its owner or its
  privileges beyond whether the statement that names it resolves.
- The gate sees the functions the migrations create and nothing else. Postgres resolves
  `alter function public.f set schema other` against the catalog, so a name that is
  overloaded by a function the migrations do not create is refused by the server while
  the gate sees one function and accepts the move. The same bound applies to every
  other statement the gate resolves: it answers for the corpus it read.

## Links

- `infra/supabase/migrations/2026-10-07-sync_schema.sql`
- `scripts/check-supabase-schema-integrity.py`
- `docs/decisions/2026-12-12-python-infra-uses-standard-parsers-and-uv.md`
- `docs/architecture/local-stack.md`
