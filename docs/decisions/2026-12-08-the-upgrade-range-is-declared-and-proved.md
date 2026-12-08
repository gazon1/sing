---
title: "The upgrade range is declared once, and proved with a populated database on both tiers"
date: 2026-12-08
status: accepted
tags: ["database", "migrations", "testing"]
issue: "#3395"
---

# The upgrade range is declared once, and proved with a populated database on both tiers

## Context

The app's schema is at version 56. Every version below it was, at some point, a
real database on a developer's machine, and the chain from the oldest of them is
what a real upgrade runs.

Two things about that chain were true and neither was written down where the code
could read it.

The first is the **range**. `scripts/check-room-schema-integrity.py` has held a
`SUPPORTED_FROM_VERSION = 5` and has asserted that it equals the lowest
`AutoMigration` — but the number lived in a Python gate. The app's own code did
not say which databases it could carry, and the tests, which were the only things
that could prove the promise, had no constant to read. A chain that grew below the
floor would have been caught by the gate and nowhere else.

The second is the **claim**. `MigrationRoundTripTest` opens every exported version
and checks that the schema it lands on is the schema the code declares. It carries
one row, in `tasks`. That is a *schema* claim: a migration that empties a table
the user had rows in, or rewrites a link between two rows, passes it. The round
trip was never asked whether the data survived.

Both tiers had the same gap. The JVM tier ran the chain on the JVM's own SQLite,
which is not the SQLite a user's phone opens a file with. Nothing ran the chain on
a device at all.

The concurrency claim had the mirror problem. `TaskRepositoryAtomicWriteTest`
proves on the JVM that a read-modify-write inside a write transaction sees the
writer before it — but it does it by inspecting a stack frame of the driver, and
it runs on one Room instance, where the second writer waits inside Room's own
connection pool where a test cannot see it.

## Idea

- Declare the range once, in the code the app ships, next to `SCHEMA_VERSION`, and
  hold it against the chain with the gate that already exists.
- Prove the range with a **populated** database: the rows, the links between them,
  the foreign keys, the unique indices and the full-text index — not one anchor row.
- Prove it on the JVM *and* on a device, against the same exported schema.
- Prove the concurrency claim on a device too, with two independent Room instances
  over one file, with the contention observed where it happens — a refused write,
  not a timeout — and without reading a private stack frame.

## Decision

**The range is declared in the code.** `AppDatabase.kt` declares

```kotlin
const val OLDEST_SUPPORTED_SCHEMA_VERSION = 5
```

next to `SCHEMA_VERSION`. The gate reads it and requires it to equal
`SUPPORTED_FROM_VERSION` and the lowest migration of any kind — the lowest
`AutoMigration`, and the lowest hand-written one, as the gate's list of manual
steps states it — so the declaration, the chain and the gate are one fact, and
a chain that grows below the floor makes the declaration a finding rather than a
stale comment. A step written by hand can no longer slip under the floor
unnoticed: the rule that holds the floor reads both kinds of step. The list of
manual steps and the classes that implement them are held to each other — a
class that does not exist, or whose name says another step, is a finding — so a
version nobody migrates across cannot hide behind a list that disagrees with the
code. The tests read the code's constant, not a number of their own.

**The manual migrations are registered from one list, and their versions are
read off the instances.** `AppDatabaseFactory.manualMigrations` is the list of
hand-written migrations; the factory registers exactly that list, and the JVM
in-memory entry point registers it too. `Migration` states the step it covers in
`startVersion` and `endVersion`, so `ManualMigrationRegistrationTest` reads the
versions off the very instances Room is given and holds them to the step the
class is named for — `Migration45To46` has to cover `45 → 46`.

The gate does not read Kotlin. It holds its own list of manual steps to the same
names, and the two sides agree through the name instead of through a parser:
reading a version out of a Kotlin declaration would make the gate a second
parser of a language it does not own, and a parser that quietly stops matching
reports success having checked nothing. The names are a contract, not a
coincidence: a class is named after the step it covers, and both sides check it.

**A database below the floor is refused, not wiped.** There is no
`fallbackToDestructiveMigration` on the builder, and there never will be one in a
release build: a database the chain cannot carry raises `IllegalStateException`,
the file keeps its rows, and the app does not open it. Both tiers assert this
explicitly — the refusal, *and* that the rows are still in the file afterwards.

**A step that cannot carry a database refuses it, and the rows are still there.**
The v47 to v48 step re-points every link that named a duplicate tag at the
survivor of its group. A task linked to both the survivor and the duplicate
would be left with the same link twice, and `task_tags` says a task is linked
to a tag once — so the re-pointing trips the primary key and the upgrade is
refused. The step is not changed here: this change declares the range and
proves it, and a step that carries a database is a different piece of work.
What the test holds is the property the app depends on either way — the upgrade
refuses the database, and the rows are still in the file when it does: nothing
is wiped, and the file is there to be repaired. The scenario files cannot say
this: they describe what a step does to the data of a database it carries, and
a step that refuses the database carries none.

**The populated claim is made twice, from one fixture.** `PopulatedUpgradeTest`
(JVM) and `AndroidDatabaseUpgradeTest` (device) plant the same database: Room's
own export of the version being tested, with the rows a user of that version
would have had. The *rows* live in one file — `core-database/fixtures/oldest-v5.sql`
— which the JVM tier reads from the repository and the device tier reads from the
test APK's assets, so the two tiers plant the same rows by construction rather
than by agreement. The two tiers also ask the same questions of those rows: the
same columns, the same links, the same foreign keys. A column the JVM tier
checks and the device tier does not is a column the device has not proved — and
the device is the tier that exists because the device is not the JVM.

**The device fixture is Room's export, built by Room's own helper.** The exported
schemas are packaged into the instrumented test APK as assets
(`androidApp/build.gradle.kts`, `androidTest` source set), and the old database
is built by `androidx.room3:room3-testing`'s `MigrationTestHelper`: it reads the
export, applies the entities, their indices and the setup queries, and sets the
version. The test writes no DDL of its own — a hand-written parser of the same
export would be a second answer to "what does v5 look like", and it would drift
exactly where it matters: in the fixture. The helper is used for the *schema*;
the *upgrade* is still run by the production `AppDatabaseFactory`, so the chain
that runs is the one a user's phone runs.

**Every manual migration carries data.** The manual steps — the ones an
`AutoMigrationSpec` cannot express — are the steps that move data, so each of
them has a scenario file under `shared/src/jvmTest/resources/migrations/` that
plants rows and states what the step does with them. The generated
`GeneratedMigrationScenarioTest` reads them, so a manual step without a claim
about its data is a gap in the fixture, not a silent pass. The gate holds that:
`check-room-schema-integrity.py` has a `manual-migration-has-a-scenario` rule,
and a manual step whose scenario file is missing is a finding rather than a gap
nobody notices until the migration loses data in the field.

**The concurrency claim is made on the device without reading a private frame.**
`AndroidConcurrentWriteTest` opens two independent Room instances over one file.
The first holds its write transaction open; the second asks for the write lock
*while the first holds it* — and is **refused**. The refusal is the proof: the
lock is exclusive, and a write from another connection cannot succeed while the
transaction is open. The observation is made on the test's own thread, so no
scheduling decision can make it vacuous — nothing is inferred from a signal
raised *before* a call, because a thread that says "I am about to write" proves
nothing about the lock. The row must be unchanged after the refusal, the writer
is released in a `finally`, and both threads are joined before the databases are
closed. A writer that is still alive when the wait is over is a test that has
already failed, and the databases are then left open rather than closed under
it: a closed database fails the writer in a way that has nothing to do with the
property under test, and the next test finds a database with a transaction in
it. The first writer holds its transaction until the test says so — it does
not let go of the lock on a timer, because a writer that released it by itself
would have released it before the test looked at the second writer, and the
contention would have been observed after the commit instead of during it. The
claim itself is then made from the **values** the two writers read:
the second writer must read what the first wrote, and the row must carry both
changes. A read outside the transaction — the negative control — must see the old
value.

The refusal is a **refusal, not a queue**. SQLite answers a write that meets a
held lock with `SQLITE_BUSY` once the connection's busy timeout is over, and the
timeout bounds a wait — it is not a queue of writers served one after another.
So the claim is that the lock is held against the second writer while it is
held, and that the write which *follows* the commit sees what the commit
wrote. It is not that a writer which already started waits its turn and then
goes on to write: making that happen would take a retry, which is a policy
about the application rather than about SQLite, and it is not made here.

**A scenario file that says nothing is a finding.** The scenario files under
`shared/src/jvmTest/resources/migrations/` are the claims about what each manual
step does to the data. A file with no scenarios, or a scenario with no
expectation, states nothing — and the gate would have called it covered. The
loader therefore refuses such a file, and the gate holds two more rules: the
file's name must be the `from`/`to` it declares, and the pair must be a step of
the chain. The chain itself still runs to the head — `to` says which step the
scenario is about, not where the execution stops.

**An expectation answers with one row.** A scenario's expectation is a query and
the value its first column must hold. The query must return **exactly one
row**: a query that returns none has lost the row the scenario planted, and
reading it as a value would let the loss pass as the expectation — a scenario
that expects `null` would accept a row that is simply gone. A query that
returns more than one row has no single first column to speak of, and the extra
rows would be ignored. A SQL NULL is a value of its own: it reads as the text
`null`, which is what `equals: null` declares. The failure names the step, the
scenario and the query.

**A number is compared as a number.** The scenario file writes a real in its
own notation (`1e+20`) and SQLite prints it in its own (`1.0e+20`), so the two
texts were compared as texts and a scenario that declared a real and read the
same real back failed over the spelling. Two texts that both denote a real are
one value when the numbers are equal; a real is not an integer, so `1` and
`1.0` are still two values, and a column that turned from an integer into a
real is a change a scenario is here to notice.

**The populated upgrade test answers under the same contract.** Its rows are read
one at a time — through Room's own transactor, and through the file itself for
the database Room refused to open — and both readers insist on exactly one row.
A query that returned no row means the row the fixture planted is gone, and a
reader that answered "" for it would have let the loss pass as a value; a query
that returned two has no single first column to speak of, and the second row
would have gone unnoticed. A SQL NULL reads as the text `null` there too, and a
missing row is a failure.

**A scenario file is checked before it is read.** The format rules cover the
entries, not only the file: a `seed` is a list, and every entry in it is
exactly one of `sql`, `task` or `row` — an entry that is two of them is
ambiguous, and an entry that is none of them plants nothing. A `sql` entry
carries a statement, a `task` entry an id and the columns that are the point of
the row, a `row` entry the table it plants into and the values it plants. An
`expect` entry carries a query, as a string, and a value, as a scalar. A file
that breaks a rule is a gate violation with a message that names the file and
the scenario — not a Python exception out of the generator.

**A number that is not finite is not a value.** YAML writes `.nan`, `.inf` and
`-.inf`, and they are numbers as far as the reader is concerned — so they
would be planted as `VALUES (nan)`, and the statement would fail at the
database instead of at the gate that reads the file. A value a column can hold
is a scalar with a finite number in it: the number is checked where the file is
read, and the message names the file, the scenario and the column.

**A number the database cannot hold is not a value either.** SQLite stores an
integer in a signed 64-bit one, and a number outside that range is read as a
real number — so the value the column keeps is not the value the file wrote,
and nothing said so until the test failed. The same check refuses it: the
number has to be one SQLite can store, in a row and in an expectation alike.

**Every string from YAML is escaped for one.** The scenario's name, a task's
id, the names of the columns, a query and an expected value all reach the
generated Kotlin as string literals, and all of them go through one encoder: the
quote, the backslash, the dollar sign, the newline, the carriage return, the tab
and the backspace are written as the language writes them, and the control
characters the language does not name are written as unicode escapes. A name
that holds a quote is a name the test report shows — not one that breaks the
file the report is about, and not one where `$name` reaches the generated code
as a template over a variable that is not there.

**A string that carries a NUL is not a string SQLite can read.** SQLite reads a
statement as text, and a NUL ends the text it reads: a value that carries one
is a statement the database cannot prepare, and a file that writes one is a
file the gate can refuse where it is read — in a row, in an expectation, in a
statement and in a query alike — and in a task's id and columns, which the
fixture writes into a statement of its own.

**The shape of a seed is stated once.** The names of a row's columns are names:
they are strings, and a file that calls a column by a number is caught where it
is read rather than where it is rendered into SQL. A task carries its columns
in one place only — beside the id when the task is written as an id, inside the
mapping when it is written as one — because the loader reads one of the two and
drops the other, and a file that says both says one thing and means another. A
scenario that plants nothing may leave `seed` out or write `seed: []`; a `seed:`
with nothing after it is a mistake rather than another way of saying nothing,
and the validator says so.

**A name that is not an identifier is not a name.** The generator writes the
table and the column names of a row seed into its statement as they are, so a
name that carries a space or a quote is a statement that says something else —
and the file that says it is a file nobody wrote on purpose. A table and a
column are names SQLite reads as identifiers: letters, digits and underscores,
and not starting with a digit. The validator says so where the file is read —
for the columns of a task seed as well, so that the two ways of planting a row
are held to one rule and not to two.

**A column the schema does not declare is not a column.** The task fixture asks
the old schema what it wants and fills the row from the answer, so an override
it does not recognise is dropped — silently. A scenario that wrote `titel`
instead of `title` would have planted no value at all, and the expectation that
was supposed to read it would have read the row the fixture filled by itself,
so the scenario would have passed while proving nothing. The fixture now refuses
an override the schema of that version does not declare, and the refusal names
the column and the columns that are there.

**A key written twice is refused.** PyYAML keeps the last value of a key that
is written twice and says nothing about it, so a file that writes `from: 31`
and `from: 32` reads as `from: 32` — and the scenario the file describes is
not the one it says. The scenario files are therefore read by a loader that
refuses a duplicate key at every level: the file, the scenario, the seed entry,
the row, the expectation. It is PyYAML's safe loader with one difference — no
new library, no second format — and the message names the file, the key, the
line it is written on, and the scenario it belongs to when the file says which
one it is.

**A key that cannot be looked up is not a key.** A mapping is indexed by its keys,
so a list written where a key belongs cannot be the key of anything — and
PyYAML's loader answers that with a `TypeError`, which is a traceback where a
gate violation belongs. The loader refuses such a key where the file is read, with
the same kind of message a duplicate key gets: the file, the line, and the entry it
is about.

**A key that is not a string is not a name.** YAML lets a mapping be keyed by a
number as well as by a string, and the reader that looks for the keys the format
names has to compare those keys with the names — a number and a string cannot be
compared, and the comparison raises a `TypeError` where a gate violation belongs.
The format of a scenario names its fields, and a field's name is a string: a key
that is not one is refused where it is read, at every level — the file, the
scenario, the seed entry, the task and the expectation — with a message that
names the file and the entry it is about.

**A file that cannot be read is refused with a message too.** A scenario file is
read as UTF-8, and a file that is not UTF-8 raises a `UnicodeDecodeError` out of
the reader — a traceback where a gate violation belongs, and the same for a file
that cannot be opened at all. The reading is inside the same guard as the parsing,
so the file is named and refused instead of crashing the run.

**A file that nests deeper than the reader can follow is refused as well.**
PyYAML answers a file nested thousands of levels deep with a `RecursionError`,
and a `RecursionError` is not a `YAMLError` — so it left the reader as a
traceback where a gate violation belongs. It is caught where the file is read,
and the message says the file nests deeper than a scenario file may.

**The device tier carries the links too.** The oldest schema is the first
version the chain can carry, and it predates half the tables; the step that
rebuilds the `tasks` table (Migration45To46) is where a link to a task can be
lost, and it is a rebuild — the kind of step a device may answer differently
from the JVM (its filesystem, its page size, its process). The rows of that
version have their own fixture,
`core-database/fixtures/relationships-v45.sql`, which the JVM tier reads as
well: the note that points at its task, the dependency, the profile, the sync
bookkeeping and the attachment annotation, carried on a device and checked
against `pragma_foreign_key_check`.

**The device tier fills the same four indexes.** The v42 to v43 step creates four
full-text indexes and fills each of them from the rows that are already on disk.
The JVM scenario checked one of the four, and the device tier checked the same
one — so a step that created the other three and forgot to fill them would have
passed every check the suite had. The device tier now looks the note, the project
and the tag it planted up in their own indexes, next to the task: a search that
finds the task and misses the note is the failure this catches, and it is caught
on the SQLite a user's phone opens the file with.

**A refusal is a code, not a word.** The concurrency test recognises SQLite's
refusal by the **result code** it carries — `SQLITE_BUSY` (5) or `SQLITE_LOCKED`
(6) — read from the message SQLite writes it in, and not from the word "busy" or
"locked" appearing in it. The chain of causes is walked, so a refusal that Room
or the driver wrapped is still a refusal; a failure that carries neither a code
nor SQLite's own wording is not one, and the test says so rather than passing.

## Rationale

**A number nobody can read is a comment.** The floor was already gated; it was
gated *as a Python constant*. The tests could not read it, so a test that wanted
to upgrade from the oldest supported version had to write `5` — and would have
kept writing `5` after the floor moved. The declaration is now where the other end
of the range already is, and the gate that already existed checks it.

**The refusal is the behaviour worth pinning.** "Upgrade from v4" cannot be
supported — nothing migrates 4 → 5, and the app has never been distributed. The
two things that must then hold are that the app does not silently empty the file
and that the rows are still there afterwards. Both are asserted, in both tiers. A
refusal that wiped the file would satisfy "the app does not open it" and still be
a data-loss bug.

**The device is where an upgrade is met.** A migration is the one thing in this
app that a user meets on a device: the same bundled SQLite the app ships opens
the file there, in the device's filesystem, with the device's page size and the
device's process behind it. A chain that works on the JVM and breaks on a device
is not hypothetical — it is what an upgrade bug looks like from the user's side.

**One export, two tiers.** The JVM fixture has always read Room's export from the
repository. The device fixture reads the same bytes, packaged as assets, and lets
Room's own helper apply them. A second copy of the DDL inside the test would be a
second answer to "what does v5 look like", and the two would drift exactly where
it matters — in the fixture.

**The helper builds the schema; production runs the chain.** `MigrationTestHelper`
is Room's own answer to "create a database of an older version, and check what
Room makes of it". Its `runMigrationsAndValidate` would need a second
registration of the manual migrations, and a second registration is a second
answer to "which steps exist" — so only its `createDatabase` is used, and the
upgrade runs through `AppDatabaseFactory`, the single registration.

**A refusal is an observation; a timeout is not.** The first version of the
concurrency test waited half a second for the second writer's transaction *not* to
finish, and called that a proof of the lock. It proved nothing: the second writer
could have been paused by the scheduler before it ever asked for the lock. The
refusal cannot be arranged that way — the first writer's transaction is open, so
the lock is held, so the write fails — and it is observed on the test's own
thread.

**A test must not promise more than SQLite gives.** The busy timeout is the
bound on how long SQLite waits for a lock, and after it SQLite refuses. A test
that called this "two writers serialized" would be describing a queue that
does not exist: the second writer is refused, and the row it tried to write is
not written. Naming the test for what it observes keeps the next reader from
building on a guarantee that was never made.

**A missing row and a NULL are different answers.** The expectation's query was
read as "the first row, or `null` if there is none" — so a row the migration
had lost was indistinguishable from a column that is NULL on purpose, and a
scenario expecting `null` would pass on a lost row. The query must answer with
exactly one row now, and the NULL it may hold is a value of its own.

**The reader has to answer, whatever the file is.** Every refusal in the loader
is a message that names the file: a file that is not UTF-8, a file that cannot
be opened, a file that says a key twice, a key that cannot be looked up, a key
that is not a name, a file that is not valid YAML — and now a file that nests
deeper than PyYAML can follow. The loader is the place where a broken file is
named, and a traceback out of it is the one answer that names nothing.

**A claim that states nothing is not a claim.** The scenario files are the only
place the data behaviour of the manual steps is written down. A file with an
empty `scenarios` list, or a scenario with an empty `expect`, was accepted by the
loader and read by the gate as coverage. The loader now refuses it, and the gate
holds the pair to the chain — a scenario about a step that does not exist is a
finding, not a claim.

**The generator writes what the file says.** The scenario's name, the task's id
and the names of the columns were written into the generated Kotlin as they
stood in the YAML — so a quote in a name ended the literal, a `$` opened a
template over a variable that is not there, and a newline ended the line the
literal was on. A scenario file is data a person writes, and a person may write
a quote in a name; the file that holds it has to stay a file that compiles. One
encoder for every string out of YAML is what makes that true, and the validator
is what says so when a shape of the file has no meaning.

**Two shapes of the same thing are one thing too many.** A row's column that is
called by a number was accepted by the validator and then failed inside the
generator, where the failure is a `TypeError` rather than a message naming the
file. A task that carried its columns both inside the mapping and beside it was
accepted too, and the loader read one of the two and dropped the other. The
validator now agrees with the loader about what the format means, so a file that
means nothing is a finding rather than an exception.

**A scenario that plants nothing is not a scenario.** The task fixture fills the
row from the schema it finds, and a column it does not find is a column it does
not write — so a name that was wrong was a value that was never planted, and an
expectation that read that value would have read the fixture's own default
instead, and the scenario would have passed while proving nothing. The check is
where the value is written, and it names the column.

**The generator does not half-write the tree on its way to a complaint.** The
`--write` path read the scenario files after it had already written the round-trip
test, so a file that did not parse ended the run with a Python traceback and a
rewritten file behind it; and the round-trip test was written before the scenario
test had been rendered and checked, so a scenario file that produced Kotlin the
conventions reject left one file rewritten and the other not. Both files are now
rendered and checked before either is written, and a file that does not parse is
the format rule's finding — a message naming the file — where the generator
writes nothing at all.

**A file that says a key twice describes something else.** The duplicate key is
the one thing a YAML file can write twice and still read as a mapping, and
PyYAML resolves it silently — the reader never learns that a column, a query
or a version was lost on the way. A scenario file is a claim about what a step
does to the data, and a claim that reads differently from what it says is not a
claim; it is refused where it is read, with a message that names the file and
the key.

**The rebuild is where a device differs.** The driver is the same on both tiers —
the bundled SQLite the app ships — but a table rebuild on the JVM and a table
rebuild on a device are the same migration and not the same code path: the
filesystem, the page size, the process and the time a transaction may hold are
the device's. The step that rebuilds the `tasks` table is the one that can take a
note's point at its task with it, so the rows that carry that point are carried
on a device as well as on the JVM, from the version that has them.

**A word in a message is not a code.** The refusal was recognised by "the
message mentions locked or busy", which accepts any failure that happens to
say so — somebody else's bug, described in the same words. The claim is about
SQLite's answer, and SQLite's answer has a number in it: the busy error is 5,
the locked one is 6, and a failure that carries no number is not a refusal this
test can claim.

**A number in somebody else's words is not a code either.** Reading the code out
of the message with a regex accepted any failure that happened to quote one: an
`IllegalStateException` that says "Error code: 5" and means nothing by it. The
refusal is SQLite's, and it arrives as SQLite's own exception type, in the
driver's own message format, carrying a result code. The check now asks for all
three — the type, the format, the code — and the code has to agree with the
symbolic name when the driver names it. Both drivers the app can be built with
are recognised: the bundled one (`android.database.SQLException`, "Error code:
5, message: …") and Android's own (`SQLiteDatabaseLockedException`, "… (code 5
SQLITE_BUSY)"). Neither driver exposes the code as a field, so the message is
where it is read from, and the check says so rather than pretending otherwise.
The whole message has to be the driver's own wording: a message that ends in the
driver's words but says something else in front of them is not a message the driver
wrote, and accepting it would accept any failure that quotes the format. The
bundled driver's wording is SQLite's too — "database is locked", "database
table is locked", "database schema is locked" — because a result code in
somebody else's words is not a refusal either: "Error code: 5, message: unrelated
failure" is a number and a sentence, and neither of them is SQLite's.

**One row, or the query did not answer.** The device tier's helper read the first
row of a query and ignored the rest, so a query that returned two rows passed on
the first one — and a dependency the migration had duplicated would have gone
unnoticed. The device tier now holds the JVM tier's contract: exactly one row, a
NULL read as the text `null`, a missing row or a second row a failure rather than
a value.

**The same looseness was in the JVM tier's own reader.** The populated upgrade
test read the first row of a query and answered "" for a row that was not there,
so a row the chain had lost read as an empty string rather than as a failure.
The strict reader is now one function, and both tiers use it: the scenario
runner, the upgrade test through Room, and the upgrade test through the file.

**An index that was never filled is an index that finds nothing.** The v42 to v43
step creates four full-text indexes and rebuilds each of them; the scenario
checked one of the four. A step that created the other three and forgot to fill
them would have passed every check the suite had. The scenario now plants a row
in each of the notes, the projects and the tags before the step, and reads each
index back afterwards — the records the user had, not the tables' existence.

**A line cut in two is still the line.** The generator wraps a long statement
into pieces the generated Kotlin joins, and the join dropped the space the cut
fell on — a note about "the kangaroo" turned into "thekangaroo", and the query
was no longer the query the file said. The pieces now concatenate back to the
statement they were cut from.

**A table of data is not a class.** The scenarios were a companion of the
generated test class, and the class grew with every migration until the gate
that watches for oversized classes caught it. The class is a test; the table is
data, and the data now sits beside it, at the file's own scope.

**Data is what the user had.** The schema claim and the data claim are different
claims, and the round-trip test only ever made the first. `Migration37To38`
empties the queue tables, and that is a decision: a queued patch cannot be
attributed to an account. The populated test says so out loud — the queue is empty
after the upgrade, and everything else is not.

**The concurrency claim was made on a private detail.** The JVM test proves the
writer is blocked by looking at a driver's stack frame. That is a fact about the
driver's internals, and it is not the property: the property is that the second
writer *read* the first writer's value. On a device, with two instances, that is
directly observable — and the negative control (the same read outside a
transaction sees the old value) is what makes the observation a claim rather than
a coincidence.

## Consequences

- `OLDEST_SUPPORTED_SCHEMA_VERSION` is the number the tests and the gate agree
  on. Changing the floor means changing it there, and the gate fails if the chain,
  the gate and the code disagree.
- The instrumented test APK carries the exported schemas as assets (about 3.6 MB).
  That is the test APK, not the app.
- The instrumented test APK depends on `androidx.room3:room3-testing` — a test
  scope dependency, not a runtime one. It is what builds the old database, so
  the DDL is Room's own rather than the test's.
- The instrumented floor moves: two classes and eight tests are added, and
  `config/docs/instrumented-test-floor.txt` records the new count (24 classes, 70
  tests).
- The relationships of the version before the tasks are rebuilt are planted by one
  fixture file (`core-database/fixtures/relationships-v45.sql`), read by the JVM tier
  from the repository and by the device tier from the test APK's assets. One fixture,
  two readers, no second copy of the SQL.
- Every manual migration now has a scenario file. Adding a manual migration means
  adding one — the gate says so; the generated scenario test is regenerated with
  `python3 scripts/check-room-schema-integrity.py --write`.
- Adding a manual migration means editing two lists: the gate's `MANUAL_MIGRATIONS`
  and `AppDatabaseFactory.manualMigrations`. The gate says when they disagree —
  the class name has to name the step it covers — and the Kotlin test says when a
  registered instance covers a step its name does not.
- The device tier can fail where the JVM tier cannot: the instrumented tier runs
  against one emulator, and the known instabilities in that tier (the menu sheet's
  stale `UiObject2`, the task detail's IME measurement) are older than this change
  and are not fixed by it.
- One populated database the chain cannot carry is known and is now named: a
  task linked to a tag and to that tag's duplicate. The v47 to v48 step
  re-points the link at the survivor, the primary key of `task_tags` says the
  same link twice is not allowed, and the upgrade is refused. The rows are
  still in the file, and the step that would carry the database is a separate
  piece of work.
- A database older than the floor is refused with Room's `IllegalStateException`.
  That message does not name the floor; making it name it would mean reading the
  file's `user_version` before opening it, which is a larger change than this one
  asks for.

## Links

- Issues #3395 (the populated upgrade, on both tiers) and #3388 (the concurrent
  write, on a device)
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt`
  — `SCHEMA_VERSION`, `OLDEST_SUPPORTED_SCHEMA_VERSION`
- `scripts/check-room-schema-integrity.py` — `SUPPORTED_FROM_VERSION`, the
  `floor-declared-in-code`, `manual-migration-has-a-scenario` and
  `manual-migration-names` rules, the scenario generator
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabaseFactory.kt`
  — `manualMigrations`, the one list of hand-written migrations
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/ManualMigrationRegistrationTest.kt`
  — the versions of the registered instances
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/PopulatedUpgradeTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/PopulatedFixture.kt`
  — the reader of the shared rows file
- `core-database/fixtures/oldest-v5.sql` — the rows both tiers plant
- `core-database/fixtures/relationships-v45.sql` — the rows both tiers plant
  for the version before the `tasks` table is rebuilt
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/MigrationRoundTripSupport.kt`
- `shared/src/jvmTest/resources/migrations/` — the scenario files
- `scripts/src/sgate/gatekit/scenarios.py` — the scenario loader and its format
  rules
- `androidApp/src/androidTest/kotlin/com/singularity/todo/core/database/AndroidDatabaseUpgradeTest.kt`
- `androidApp/src/androidTest/kotlin/com/singularity/todo/core/database/AndroidConcurrentWriteTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskRepositoryAtomicWriteTest.kt`
