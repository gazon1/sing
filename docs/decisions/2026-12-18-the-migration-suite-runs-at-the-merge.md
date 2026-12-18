---
title: "The migration suite runs at the merge, and nowhere else"
date: 2026-12-18
status: accepted
tags: [ci, gates, migrations, database]
issue: "#3623"
---

# The migration suite runs at the merge, and nowhere else

## Context

ADR `2026-12-17-the-migrations-are-checked-by-postgresql.md` moved the check of
this repository's migrations from a script that modelled PostgreSQL to an
integration suite that applies the real files to a real server. That decision
stands, and this record does not touch it: PostgreSQL still checks the
migrations.

That ADR also decided WHERE the suite runs, and that part is what this record
replaces. It ran in two lanes, and both of them were everyday lanes:

- the **quick lane** of every pull request into `dev`, selected by a path
  filter on `infra/supabase/migrations/**` and `integration-tests/**` — a
  change to a migration reached CI and was applied to a server, on every pull
  request;
- the **JVM suite** of every full run — the `dev -> main` pull request, the
  nightly run and the manual dispatch — because the suite was one of the tasks
  of the `full` profile, and the profile is a set of tasks.

The suite is the most expensive check in the repository. It needs Docker, it
pulls a 2.9 GB image, and it starts five containers, one per migration chain.
The quick lane's timeout was raised from 25 to 40 minutes for it alone. A check
that costs that much, on the lane that answers "how long until I know", is a
check that changes what the lane is for: a developer waiting for the fast
signal waits for a database image, and the answer that arrives is about a
container rather than about the change.

The use of this repository asked for the split explicitly: the everyday lanes
carry the fast checks — static gates, formatting, unit tests — and the
PostgreSQL/Supabase integration tests run only when the changes arrive in
`main` from `dev`. Not on every migration change in `dev`, and not on every
pull request.

## Idea

CI has two levels, and the expensive one belongs to the second.

The level that decides whether a change may enter `dev` is the everyday level:
static gates, formatting, unit tests. It reads nothing of the migration corpus
— the corpus is a question for the server, and the server is asked at the
merge. That level must stay fast, because it is the level a developer waits
for.

The level that decides whether a merge into `main` is sound is the merge level,
and the migration suite belongs to it: it is the verdict on what `main` now
holds. It is not the guard in front of the merge — `ci.yml` is — it is the
verdict after it.

## Decision

**The suite is a lane of its own, and the lane is the merge of `dev` into
`main`.** It runs in a workflow that exists for that purpose alone,
`.github/workflows/supabase-migrations.yml`, and in no other workflow and no
other job.

The trigger is a closed pull request into `main`:

```yaml
on:
  pull_request:
    types: [closed]
    branches: [main]
```

and the job's condition is the merge itself:

```yaml
if: github.event.pull_request.merged == true && github.event.pull_request.head.ref == 'dev'
```

`closed` is the event that says the merge happened, and `merged` is the
question that distinguishes a merge from a pull request that was closed without
one. The `head.ref` is the question that distinguishes the merge of `dev` from
a hotfix into `main` — a hotfix is a push, it is not this lane's merge, and it
does not get this lane.

A push into `main` is NOT the trigger, even though the merge also produces
one: a push does not say whether the push was the merge of `dev` or a hotfix,
and a lane that runs for both runs for a thing it was not written for.

**The lane runs AFTER the merge, and it cannot block the merge.** This is the
honest limit of the arrangement and it is not hidden: a migration that breaks
the chain is found on the merge that carried it, not on the pull request that
proposed it. The repository's history says that this is where such a defect is
found anyway — the `sync_events_since(bigint, integer)` grant that failed on
every database it was replayed on was found by a replay, and the replay is what
the suite is. A merge that carries a broken migration is caught by the lane
that runs on that merge, and the rollback is a human decision about a merge
that has already happened. The alternative — a lane that runs before the merge
and blocks it — is the arrangement this record replaces, and it costs every
pull request the price of the image.

**The corpus is read by the server, and by nothing else.** The check that
reported the declarations PostgreSQL accepts twice — an index name declared
again, a function signature declared again inside one file — is gone, and the
everyday lanes do not read the corpus at all. The merge lane's server reports
both: a chain that declares a name twice does not apply, and the lane that
applies it is the lane that says so. A reader that reimplemented the server's
verdict in Python was a second place to keep in step with it, and the step it
was reporting was the step the server takes anyway.

**The suite leaves the profiles it was part of.** It is not a task of the `fast`
profile and not a task of the `full` profile: a profile that declares a task
promises a report, and the everyday lanes write no report of the migration
suite. The registry declares a profile for the lane instead — `migrations`,
one task, no population (the suite applies no tag filter) — and the `all` profile is
the union of the five, as it always was.

**The slow-test gate learned about lanes.** `check-slow-tests-ran.py` asks a
source root for a report that the run that owns it produced. The migration
suite's slow classes are owned by the merge lane, so the gate reads them there
(`--lane merge`) and the ordinary lanes stop asking for a report nobody
produces. "No report is not a pass" still holds — in the lane that owes the
report.

**The affected-test selector does not select the suite.** A change in
`integration-tests/**` used to select `:integration-tests:test` in the quick
lane. It no longer does: the selector names what the everyday lane runs, and
the everyday lane does not run the migration suite. The suite's own detekt run
stays — it is cheap, and it is the same rules every other module gets.

**The local loop keeps the suite.** The `full` lane of `hk.pkl` still runs
`:integration-tests:test`, and that lane is the rehearsal of the merge lane: the
way to find out what the merge will find out, before the merge. The local lane
is not a CI lane, and a developer with Docker can pay the price on purpose.

**The arrangement is held by a gate.** `scripts/check-supabase-merge-lane.py`
reads the two workflows and reports: the merge workflow exists, is triggered
ONLY by a closed pull request into `main`, asks whether the pull request was
merged and whether it came from `dev`, and runs the suite; and the ordinary
workflow does NOT run the suite. It replaces
`scripts/check-migration-suite-wiring.py`, whose premise — a path filter that
selects the lane — this record removes.

## Rationale

**The everyday lane answers a different question than the merge does.** The
question of the fast lane is "what does this change break?", and the answer
has to arrive in minutes. The question of the merge lane is "is what `main`
now holds sound?", and the answer may take an hour. Putting the second question
in the first lane does not make the first lane faster; it makes the first lane
wait, and it teaches the reader that the lane's verdict is slow.

**A check that runs everywhere is a check that is never scheduled.** With the
suite in two everyday lanes, there was no lane left for "the merge into
`main`" — the merge was covered by the accident that the `dev -> main` pull
request ran the full suite, and not by a decision about the merge. The split
makes the merge a first-class event: it has its own lane, its own trigger and
its own verdict.

**The cost is not the image alone; it is what the image does to the wait.** A
pull request that changes one migration file paid for a database image and five
containers to learn that the file applies. That is a poor trade for a developer
and a poor use of the runner, and it made the fast lane's timeout a function of
the migration suite rather than of the tests.

**The post-merge limit is named rather than hidden.** The arrangement trades a
gate in front of the merge for a verdict on the merge. That trade is worth
making at this price, and it is only acceptable while it is written down: the
limit is in this record, in the workflow's own comment, and in the gate that
holds the trigger.

**One verdict about the migrations, from the thing that applies them.** The
corpus has exactly one authority: the server that applies it. A reader in
Python is a second opinion about a chain only the server can apply, and a
second opinion is a second thing to keep in step with the first — and it
reports earlier than the merge, at the cost of every pull request.

## Consequences

- The everyday lanes — a pull request into `dev`, a push into `dev`, the
  `dev -> main` pull request, the nightly run, the manual dispatch — do not
  apply the migrations to a server. A migration that does not apply is found on
  the merge that carried it, and the everyday lanes do not read the migration
  corpus either: there is no static check of the declarations in `dev`.
- The merge of `dev` into `main` applies the migrations to a real PostgreSQL,
  and the lane's verdict is the evidence of that run: the number of tests it
  ran, the number that failed, and the JUnit reports it uploaded.
- The quick lane's timeout is back to 25 minutes. It was 40 for the suite's
  sake, and the suite is no longer in it.
- The profile registry carries a fifth profile, `migrations`. The vocabulary of
  profiles is declared in `scripts/src/workflow_gradle.py` and the gate
  `scripts/check-test-profiles.py` holds it: a profile nobody can ask for is a
  paragraph, and a task nobody runs is a report that never arrives.
- The merge lane is not part of `CI gate`, and it does not block the merge. It
  is a separate workflow, so its result is visible in Actions and in the
  branch's checks, and it is not one of the two required contexts (`CI gate`
  and `easement`).
- The local `full` lane still runs the suite, so a developer can find out what
  the merge will find out.
- The `2026-12-17` ADR stays in force: PostgreSQL checks the migrations, the
  model is gone, and the image, the CLI, the fingerprint headers and the
  supervision of the CLI are unchanged. What this record replaces is its
  paragraph about the two lanes and the profile the suite was part of.

## Links

- `.github/workflows/supabase-migrations.yml`
- `scripts/check-supabase-merge-lane.py`
- `scripts/check-slow-tests-ran.py`
- `config/test-profiles.properties`
- `docs/architecture/ci.md`
- `docs/architecture/local-stack.md`
- `docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`
