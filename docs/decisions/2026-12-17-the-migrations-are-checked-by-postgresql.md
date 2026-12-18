---
title: "The migrations are checked by PostgreSQL, not by a model of PostgreSQL"
date: 2026-12-17
status: accepted
tags: [sync, database, migrations, gates, ci]
issue: "#3623"
---

> **Superseded in part (2026-12-18):** the two gates this record named as readers
> of the corpus are gone. `scripts/check-supabase-migration-conflicts.py` — the
> reader of the two declarations PostgreSQL accepts twice — was removed, and so
> was `scripts/check-migration-suite-wiring.py`, the holder of the CI lane's
> inputs. The corpus is read by the server and by nothing else: see
> [2026-12-18-the-migration-suite-guards-the-merge.md](2026-12-18-the-migration-suite-guards-the-merge.md).
>
> The consequence is named here, because the paragraphs below do not name it: the
> two declarations PostgreSQL applies silently — an index name declared again with
> `if not exists`, and a function signature declared twice inside one file — are no
> longer reported by any gate. The server applies such a chain without a word, and
> the reader that used to say so is gone. Everything else in this record still
> holds.

# The migrations are checked by PostgreSQL, not by a model of PostgreSQL

## Context

The repository's migrations are PostgreSQL programs, and the questions about them
are PostgreSQL's questions:

- does the whole chain apply, in order, to a database that holds nothing;
- does `public.sync_events_since(...)` EXIST after the file that
  creates it has been applied — with the signature the chain ends up with;
- do `authenticated` and `service_role` hold EXECUTE on it;
- is `sync_field_allowlist` seeded;
- is the `backups` bucket private, and are its four policies attached to the roles
  and the commands the app needs.

Until 2026-12-17 those questions were answered by a script of this repository's own:
`scripts/check-supabase-schema-integrity.py` parsed the migrations with `pglast`,
modelled which functions existed at which point of the replay, resolved every grant
against that model, and reported a grant that named no signature.

The model was good, and it was still a model. Every answer it gave was an answer the
script had derived, and the places where its derivation differed from the server's
were the places where it was wrong:

- it resolved a grant against the functions the migrations create, and a function the
  server would refuse to create — a body that fails at run time, a `create table`
  inside a PL/pgSQL block — was invisible to it;
- it knew nothing about the privileges the server grants by default, nothing about
  the policies a bucket needs, nothing about a bucket that was public before the
  migration ran;
- every rule it added was a rule somebody had to think of, and the defect it was
  written for was found by a rule somebody had to think of.

The failure it was written for is real: `2026-10-07-sync_schema.sql` granted EXECUTE
on `sync_events_since(bigint, integer)` — a signature the file does not create — and
the statement failed on every database it was replayed on, taking the allowlist seed
with it under `ON_ERROR_STOP` (ADR
`2026-12-16-a-migration-file-is-repaired-where-it-lies.md`).

## Idea

PostgreSQL should check PostgreSQL. The tool that applies the migrations is the
Supabase CLI, and the database it applies them to is the Supabase PostgreSQL image
this repository already runs against. So the check is an integration test: the real
files, applied by the real tool, to the real image, and the catalog read afterwards.

## Decision

**The gate is an integration suite, and the model is deleted.**
`scripts/check-supabase-schema-integrity.py` and its tests are gone, and so is the CI
step and the `hk` step that ran them. There is no SQL parser for the migrations, no
model of function signatures, and no second migration runner: the questions are
asked of the database that resulted from applying the files.

**The suite is a module of its own: `:integration-tests`.** It is a Kotlin/JVM module
with one source set (`src/test/kotlin`), it needs Docker and the Supabase CLI, and it
holds no application code — so it is neither in the application's coverage nor in its
lint population. It runs in EVERY population, and it applies no tag filter: a
migration check that the pull-request lane skips is a check that does not run. The
classes carry the `slow` tag, which is what they cost.

**It runs in two lanes, because one lane does not see it.** The `JVM tests` job
runs the suite together with the other JVM suites, and it runs it in every
population. But a pull request into `dev` does not run that job at all: the fast
lane (`Affected tests`) runs only the test classes the impact map names, and the
map selects by Kotlin source — a suite that applies SQL files names none. So the
fast lane runs the suite itself, in a step of its own, when the migrations or the
suite changed (a path filter on `infra/supabase/migrations/**` and
`integration-tests/**`). A change to a migration reaches CI and is applied to a
server. The step prints the number of tests it ran and the number that failed,
so the log says what was applied and not only that the step was green.

The filter names the inputs the lane reads and not only the migrations: the suite
is a Gradle module, so the version catalog, the wrapper and the settings decide
which JVM it runs on and which dependencies it has, and the step itself lives in
the workflow. A filter that lost one of them would run the lane on the wrong trees,
and a workflow that stopped running it would report a green lane that checked
nothing — so `scripts/check-migration-suite-wiring.py` holds the filter to that list
of inputs, holds the step to the guard that selects it, and holds the workflow to
running the suite at all.

**The environment is the image the project pins.** `supabase/postgres:15.8.1.085` —
the database of the local stack (`infra/supabase/local-stack`) — started by
Testcontainers. A plain `postgres:` image has no `auth` schema, no `storage` schema
and no `auth.uid()`, and the migrations would fail on the first foreign key: the
check would be about a database nobody deploys to. The tag is the whole pin; there
is no `latest` here or in the infrastructure.

The container is started the way the image starts itself: the image initialises
itself as `supabase_admin` and refuses to boot otherwise, so that is the role the
container is started with. The suite waits for the image's own initialisation to
finish before it applies anything — the image creates its roles, its schemas and
its extensions in a temporary database and only then starts for real, and a suite
that asks a half-built image for a table reads the failure as a broken migration.

**The migrations are applied by the Supabase CLI, at a pinned version.** The CLI is
the tool that applies them everywhere else, so the suite uses it rather than writing
its own applier: `supabase db reset` for the clean install, `supabase migration up`
for the upgrade, `supabase migration repair --status reverted` to make a repaired
file pending again. The CLI is downloaded by a Gradle task at a pinned version
(`2.122.1`, the last 2.x release — `supabase db reset --db-url`, the flag that points
the CLI at a database that is not the local stack, was REMOVED in v3) and its archive
is checked against a pinned SHA-256. A tool that applies a migration file to a
database is not a tool to take from a moving tag.

The download declares what it downloads: the version, the address and the checksum
are inputs of the Gradle task, and the artifact carries a stamp of the three. The
task's own "already downloaded" check accepted a binary left on the disk by another
version — it looks exactly like the one the build asks for — and a raised checksum
changed nothing for the task, so the build kept running a tool nobody pinned.

**The files are presented to the CLI under the names the CLI accepts.** The CLI
applies the files of `<workdir>/supabase/migrations` whose names are
`<timestamp>_<name>.sql` with a fourteen-digit timestamp, and it SKIPS the others.
This repository names its migrations `<date>-<name>.sql`, because the date is what
a reader, an ADR and a deployment log use, and because renaming them would rewrite
the history those documents quote. So the suite builds a work directory holding one
SYMLINK per migration file, named the way the CLI names migrations, pointing at the
repository's own file. The bytes the CLI applies are the bytes in the repository;
the link is the only thing the suite adds, and it adds no SQL of its own. The version
the CLI records is derived from the date and the order of the files, so it is stable
across runs.

**Every SQL file of the migrations directory is a migration.** The suite lists
the SQL files of the directory and REFUSES a file whose name is not
`<date>-<name>.sql` — the refusal names the file. The name has to fit the
pattern AND the date has to be a date, so `2026-13-07-thing.sql` is refused
too.

The filter this replaced dropped such a file silently, and the suite compared
the history table with the files it had kept: a comparison that agrees with
itself and says nothing about the file it dropped. A migration that is not
applied is a migration nobody checked, and the clean install would have said
that the chain applied while the chain was short one file. The version the
CLI records is the date and the place of the file in the order of its day, and
the suite checks that no two migrations are recorded under one version.

**Both Storage configurations are exercised.** The pinned image has no
`storage.buckets.public` column, and the bucket migration has a branch for an image
that has one. The suite runs the chain on the image as it is, and runs it again on
the same image with the column added — as the image's superuser, because the role
that owns `storage.buckets` (`supabase_storage_admin`) is created without a password
and nobody can connect as it, while a superuser may change a table it does not own.
The column is a simulation of the newer schema and not the newer schema: it adds the
column and nothing else, and the migration's branch reads its existence and writes
it, so both are exercised against a real column of the real type.

**The suite asks the catalog, not the text.** Every assertion reads the database:
the identity arguments of the function, `has_function_privilege` for the roles, the
row count of the allowlist, `pg_policies` for the policies and their commands and
roles, `storage.buckets` for the bucket. No assertion reads the SQL of a migration
and hopes it says what the server did.

**The fingerprint headers are read, and the LAST file that installs a body owns
the fingerprint.** Every migration carries a header with the md5 of each body it
installs, and the suite reads every header of every file and compares it with the
catalog the chain produced. A later file may replace a body — and then the body in
the catalog is the body the later file installs, so the catalog is compared with the
LAST header that claims the function. The rule is about the chain, not about one
file: a header that has quietly gone false is worse than no header, because the
header is the part a reader trusts, and nothing had noticed.

**The signature of the feed is not frozen in the suite.** A later migration may
replace an entry point with another signature, and the question that matters
survives the replacement — the privilege names the function that EXISTS. The suite
asks the catalog which signature the feed has and checks the privileges of THAT
signature, so the check cannot go false on a day when nothing is broken, and cannot
stay quiet on a day when the privilege was granted on a signature that does not
exist.

**Two declarations are still read from the files, because a server says nothing
about them.** `create index if not exists` on a name that exists is a silent no-op,
and `create or replace function` replaces a definition without an error. Neither
is an application failure, so neither is anything the integration suite can see.
`scripts/check-supabase-migration-conflicts.py` reads the corpus for exactly these
two invariants — an index name declared twice in the corpus, a function signature
declared twice inside one file — with `pglast`, the PostgreSQL parser this tooling
already uses. It is not a second model of PostgreSQL: it models nothing, it reads
the declarations PostgreSQL's own grammar resolved.

**The CLI is supervised, and it is given a deadline.** The CLI is a program that
runs outside the test JVM, and a program that runs outside the test JVM hangs in
ways a test cannot see. So the output is read on a thread of its own, the wait for
the process does not depend on that thread, and the process is given ten minutes:
when the deadline passes, the CLI and everything it started are killed, the wait for
the death is bounded too, and the failure says what the CLI had printed until then.
The output is kept up to a ceiling, and the fact that it was cut is part of the
report — a silent truncation reads as a CLI that printed less than it did.

The deadline is a kill, not a change of mind. When it passes, the CLI is destroyed
forcibly together with everything the session it owns contains, the wait for
their death is bounded, and the failure names the deadline that actually fired and
prints what the CLI had printed until then. A timeout that only stopped the waiting
would leave the CLI running on the machine for the rest of the run — and the test
would report a failure about a process it never stopped.

The ceiling on the output is two megabytes, and it is the same on the path that
reports a failure: a failure is not a reason to keep more, because a failing run
is exactly the run that must not exhaust the heap of the test JVM. The cut is
marked — the text says that it was cut, how much was cut and what the ceiling
was — so that a truncated output is never read as the whole output.

The reader is not closed from another thread. A `BufferedReader` synchronises its
read and its close on one lock, so closing it while a read is blocked on an open
pipe waits on that lock — and the wait is not bounded by anything. The reader is
closed by the thread that reads it, the wait for that thread is bounded, and what
it had collected is kept for the report.

That bounded wait does not swallow an interruption. The wait for the reader is
the last thing the call does, and a cancellation that arrives there is a
cancellation of the whole call: the interruption travels on as it was received,
the processes the call owns are cleaned up on the way out, and the caller learns
that it was interrupted. A wait that swallowed the interruption would come back as
a SUCCESSFUL call — a cancelled operation that reports that the CLI finished.

**The CLI owns a session, and the session owns the children.** A child of the CLI
that inherits its stdout keeps the pipe open after the CLI itself is gone, so the
read does not end and the deadline alone would not end the wait for the reader.
Those children have to be found — and FINDING them by asking is not enough. The
JVM can enumerate the descendants of a process only while that process is alive,
only by asking, and a child that is born between two questions is a child nobody
asked about. Once its parent is reaped the list of the descendants is empty, and
the child is an orphan the JVM cannot name.

So the CLI is started as the leader of a session of its own (Linux: `setsid`), and
every process it starts carries that session. A session is not a list that has to
be collected — it is a property every process carries — so the kill of the session
reaches the children that were never seen: the kill enumerates the processes that
carry the session and ends them, and a child that was born between two questions
is one of them. The children that LEFT the session — a helper that detached itself
into a session of its own — cannot be reached that way, and they are named while
the CLI is alive, because a process that is gone has no children left to ask
about.

The number of the session is learned from the CLI itself: the launcher writes the
number of the session leader and then BECOMES the CLI, so the number is known even
when the CLI exits at once. It cannot be read from the outside — at the moment the
JVM can look at the process of the CLI, the child has not called `setsid` yet, and
the answer would be the session of the test JVM rather than a session of its own.
The launcher is also checked once, by watching it EXECUTE what it is given: a
`setsid` that forks would leave the JVM holding the handle of a program that is
already gone while the CLI runs on as somebody else's child.

The regression test runs a fake CLI that leaves a child behind and asserts that
the call ends and that the child is gone — and it leaves the CLI NO window in
which the child could be seen: the helper is born and the CLI is gone before
anything could ask about it. A supervision that collects the children by asking
loses that child; only the ownership of a session keeps it.

**The limits of the contract are stated.** The kill of the session reaches
everything the CLI started inside that session, and it does so in bounded time —
thirty seconds for the death of what it killed. It does not reach everything: a
process that left the session AND the tree of the CLI — a helper that detached
itself twice over — is not a member of the session and is not a descendant of the
CLI, and the JVM cannot name it. Such a process is NOT guaranteed to be killed.
And where the platform cannot give the CLI a session of its own — no `setsid`, no
`/proc` — the supervision is the older one: the descendants the JVM can be asked
about, while the CLI is alive, with the race that the asking carries. The
contract is the weaker one there, and it says so rather than pretending
otherwise.

**The call owns the processes it starts, on every way out.** The deadline is
one way out of the call; an interruption is another — the Gradle worker is
cancelled, the CI job is cancelled, the thread that ran the test is asked to
stop — and a call that answered an interruption by giving up left the CLI
applying migrations to a database nobody was waiting for any more, with its
children still running.

So every exit from the call ends the tree: the timeout, the interruption, and
any other failure. The cleanup is not the deadline's business alone. It is
bounded, it survives the interruption that caused it — the interrupt status is
cleared for the duration of the cleanup and restored afterwards — and a failure
of the cleanup is attached to the failure that caused it rather than replacing
it. The interruption itself is handed on as it was received: the
`InterruptedException` is rethrown, not wrapped and not swallowed, and the
interrupt status of the thread is left as the platform left it — cleared,
because the exception says what happened.

The regression test runs a fake CLI that starts a child of its own, interrupts
the thread that called it, and asserts that the call returns, that the CLI is
gone, that the child is gone, and that the interruption was not lost. A second
regression test interrupts the caller in the LAST moment — while the reader is
still waiting for a pipe that a helper of the CLI holds open — and asserts that
the call ends in the interruption and not in a result: a call that swallowed the
cancellation would report that the CLI finished.

**The temporary directories belong to the environment.** The work directory of a
run is made by the environment, held by it, and removed by it when the work is
done — including when the work FAILED, which is the case that leaves the most
behind. The removal walks the directory without following symbolic links, so the
link the CLI reads a migration through is removed as a link and the repository's own
file is not touched. JUnit's `@TempDir` does not fit the work directories: the chain
is installed before the class runs, and JUnit injects a `@TempDir` field after that
phase — a directory that does not exist yet cannot hold the work of the before-all
phase. The tests that own their whole lifecycle DO use `@TempDir`.

**The environment stops its container whatever the directories did.** The environment
owns two things: the temporary directories it made, and the container it started.
The container is the one that matters — a container that outlives the environment
keeps its port, its memory and its image layer, and the next run of the suite has to
live with it. So it is stopped even when the removal of a directory failed: a
removal of a temporary directory that fails is a problem with a temporary
directory, and it is not a reason to leave a database running.

**The lifecycle belongs to an extension, not to the test classes.** A class that
needs the environment says so — `@SupabaseIntegrationTest` — and a JUnit extension
does the work: it starts the container and applies the chain before the first test
of the class, it closes the environment after the last one, and it hands the
environment to the tests that declare it as a parameter. The alternative — a field,
a `@BeforeAll` and an `@AfterAll` in every class — is the same three lines written
six times, and the six copies are the six places a lifecycle can go wrong: a class
that forgets to stop its container leaves it running for the rest of the suite.

The extension is the one place where ownership is decidable. It closes the
environment even when the class fails, and it closes it even on the path that does
not reach `@AfterAll` — the environment is held by the extension's store, and the
store closes what it holds. Closing twice is closing once: the environment knows it
is closed and does nothing the second time. A class that could not start leaves
nothing behind either: the container it did start is stopped, and the failure of the
stop is attached to the failure that caused it.

The tag stays on the class, not on the annotation: the tag says how long a class
takes, and the gate that reads the tags reads the declaration of the class.

Every directory is attempted, the first failure is the one that is reported and
the others are attached to it, and a failure of the cleanup never replaces the
failure of the test it follows.

## Rationale

**A model of PostgreSQL is a second PostgreSQL, and it is always behind.** The
script modelled creations, drops, moves between schemas, grants and revokes. The
server models all of that and much more: default privileges, row level security,
the policies a bucket needs, the columns an image has. Every rule the script did not
implement was a defect it could not see, and the rule it did implement was a rule
somebody had to think of — which is how the grant with the wrong signature survived
in the first place: the gate that read the migrations said nothing about the grants.

**The integration suite is not more fragile; it is the same fragility with an
authority behind it.** The suite fails when the migrations fail, when the image
lacks a column the migration names, when the CLI cannot apply a file — and it says
which statement failed, because the CLI's output says so. The model failed when the
model was wrong, and it said so in the model's own words.

**The image is the one the project runs against.** The migrations exist because the
app talks to a Supabase project. A plain PostgreSQL would fail on `auth.uid()` and
on `storage.buckets`, and a suite that fails there is a suite about a different
database.

**The CLI is used, not imitated.** A suite that applied the files with its own JDBC
loop would be a second migration runner: it would have its own transaction
semantics, its own idea of what a file is, and its own opinion about a file that
fails halfway. The CLI is the tool the project applies migrations with, and using it
means the suite measures the thing the project does.

**The files are not renamed.** The name of a migration is part of the history a
reader reads: ADRs, deployment logs and this repository's own documents quote the
file names. Renaming them to satisfy a tool would rewrite that history to make a
tool happy, and a symlink in a temporary work directory costs nothing.

## Consequences

- The gate needs Docker, in CI and locally. The CI job that runs the suite pulls
  the pinned image (about 2.9 GB) and downloads the pinned CLI (about 50 MB); both
  are cached by the runner and by the Gradle build directory respectively.
- The suite is slower than a script that reads files: five containers, and a
  migration chain per container. It runs in the same CI job as the JVM suite, and
  its report is part of the evidence index like every other suite's; the fast lane
  runs it in a step of its own, where the image is pulled again.
- `pglast` stays a dependency of the scripts project: `check-sync-allowlist-regenerated.py`
  reads the seed with the PostgreSQL grammar, and
  `check-supabase-migration-conflicts.py` reads the declarations with it. What is
  gone is the SECOND grammar — the one that modelled the server's catalog.
- Two gates read the files instead of the database, and both are narrow: the one
  that reports the declarations PostgreSQL accepts twice, and the one that holds the
  CI lane to the inputs it reads. They run in the static lane, which the migration
  corpus selects — the corpus is an input of the gates that read it.
- The check no longer answers questions about a database nobody has: it answers them
  about a real PostgreSQL, with the real migrations, applied by the real tool.
- The limits are honest and named. The suite does not run the Supabase stack — no
  Storage API, no Auth server, no edge functions — so it proves what the MIGRATIONS
  do to a database, and not what the platform does around them. It does not exercise
  a Supabase project over the network: the bucket's policies are checked in the
  catalog, and the API that serves them is the platform's, not this repository's.
- The `public` column of the newer Storage schema is simulated on the pinned image,
  because the pinned image predates it. A project on a newer image runs the same
  file, and the branch that runs there is the branch this suite executes.

## Links

- `integration-tests/`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/SupabaseExtension.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/SupabaseEnvironment.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/SupabaseCli.kt`
- `integration-tests/src/test/kotlin/com/singularity/todo/integration/ProcessGroups.kt`
- `infra/supabase/migrations/2026-10-07-sync_schema.sql`
- `infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql`
- `docs/decisions/2026-12-16-a-migration-file-is-repaired-where-it-lies.md`
- `docs/architecture/local-stack.md`
