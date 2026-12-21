---
title: "The migration suite guards the merge, and nowhere else"
date: 2026-12-18
status: accepted
tags: [ci, gates, migrations, database]
issue: "#3623"
---

# The migration suite guards the merge, and nowhere else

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
pull request. And the verdict they produce must arrive while the merge can
still be refused: a check that reports after the merge reports on a merge that
has already happened, and the only thing left to do about it is a rollback.

## Idea

CI has two levels, and the expensive one belongs to the second.

The level that decides whether a change may enter `dev` is the everyday level:
static gates, formatting, unit tests. Migration application is a question for
the server, and the server is asked at the merge. That level must stay fast,
because it is the level a developer waits for.

The level that decides whether a merge into `main` is sound is the merge level,
and the migration suite belongs to it: it is the verdict on the tree the merge
would produce. It runs BEFORE the merge and it BLOCKS it, so a merge that
carries a broken migration does not happen until the server has applied the
chain and said it applies.

## Decision

**The suite is a lane of its own, and the lane guards the merge of `dev` into
`main`.** It runs in a workflow that exists for that purpose alone,
`.github/workflows/supabase-migrations.yml`, and in no other workflow and no
other job.

The trigger is the pull request into `main`, before it is merged:

```yaml
on:
  pull_request:
    types: [opened, synchronize, reopened, ready_for_review]
    branches: [main]
```

and the job's condition is where the pull request comes from — the branch AND
the repository it lives in:

```yaml
if: >-
  github.event.pull_request.head.ref == 'dev' &&
  github.event.pull_request.head.repo.full_name == 'gazon1/sing'
```

`head.ref` is the question that distinguishes the merge of `dev` from a hotfix
into `main` — a hotfix is not this lane's merge, and it does not get this lane.
For such a pull request the job is skipped, and a skipped check does not stand
in the way of its merge.

The name of the branch alone is not the whole question. A fork of this
repository can carry a branch called `dev` as well, and a pull request from it
is not this repository's merge of its own `dev` — it is somebody else's change
wearing the same name. The lane reads the whole identity of the source: the
branch is `dev` AND the branch lives in `gazon1/sing`.

A push into `main` is NOT the trigger: a push does not say whether the push
was the merge of `dev` or a hotfix, and a lane that runs for both runs for a
thing it was not written for. `closed` is NOT a trigger either: it is the
event that says the merge HAPPENED, and a verdict that arrives after the merge
cannot block anything.

**The lane runs BEFORE the merge and it blocks it.** The check is a required
status context on `main` — `Migrations` — so GitHub refuses the merge while it
is red. The checkout is the merge ref, the tree the merge would produce, so
the lane judges the same tree the merge would land and not the tip of the
pull request's head.

**The requirement is a fact about the repository, and it is read, not
assumed.** `gh api repos/gazon1/sing/branches/main/protection` answers
`required_status_checks.contexts = ["CI gate", "easement", "Migrations"]`,
`strict: true`, `enforce_admins: true`; the same call for `dev` answers
`["CI gate", "easement"]`, and `gh api repos/gazon1/sing/rulesets` answers
`[]` — the protection is the branch protection, and there is no ruleset beside
it.

**The enabling of the gate is a sequence, and every step of it is
observable.** A required context that nobody reports is not an open gate, it is
a closed one: GitHub holds the merge at "Expected — Waiting for status to be
reported" until the check run arrives. The workflow alone is therefore not
enough; the check run is what the protection reads.

The workflow does not have to wait for `main`. GitHub resolves the workflow
files of a `pull_request` event out of the merge ref of the pull request, so a
workflow that arrives with the branch is a workflow that runs. The proof is in
this repository: `.github/workflows/pr-title.yml` was introduced by pull
request #3674, and its first run (2026-12-17, run 49976514082) happened while
the file was not yet on `dev` — it arrived there on 2026-12-20.

So the sequence is:

1. The workflow is on `dev` — it arrives with this change.
2. The pull request `dev` → `main` is opened; the merge ref carries the
   workflow, and the lane runs on the tree the merge would produce.
3. The name of the check run is read from the API of that commit and compared
   with the required context. The job is named `Migrations` and the context is
   `Migrations`, but the name is read, not assumed. The naming is the house
   convention and it is visible in the repository: the required contexts
   `CI gate` and `easement` are the NAMES of the jobs `ci-gate` and
   `easement`, so the name of a job is the name of the context.
4. A pull request into `main` that carries a broken migration is refused. The
   pattern is pull request #3657, which proved the rule of the previous
   required context.
5. Only after that is the gate a gate. Until then it is configured, and this
   record says so.

**PostgreSQL is the authority on the application of the corpus.** The check that
reported repeated declarations is gone. PostgreSQL can accept an index name
repeated with `if not exists` and a function signature repeated inside a file
with `create or replace function`. Detecting such declarations when the server
accepts them is no longer a guarantee of the merge lane. The suite checks the
application of the chain and the resulting catalog. The separate reader of the
SQL declarations stays removed.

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

**The arrangement is held by the workflow and by the branch protection.**
The workflow itself declares the lane: it is triggered ONLY by a pull request
into `main`, it fires on the events that happen BEFORE the merge, it asks
whether the pull request came from `dev`, and it runs the suite; the required
status context `Migrations` on `main` is what makes its verdict binding. No
gate reads the workflows to check that the arrangement still holds — a second
reader of the wiring is a second thing to keep in step with the first, and the
verdict that matters is the server's verdict on the chain. The gate that used
to read the wiring (`scripts/check-migration-suite-wiring.py`, and after it
`scripts/check-supabase-merge-lane.py`) is gone with it.

## Rationale

**The everyday lane answers a different question than the merge does.** The
question of the fast lane is "what does this change break?", and the answer
has to arrive in minutes. The question of the merge lane is "does the chain
apply?", and the answer may take an hour. Putting the second question in the
first lane does not make the first lane faster; it makes the first lane wait,
and it teaches the reader that the lane's verdict is slow.

**A verdict that arrives after the merge is not a verdict.** The lane exists to
answer one question: may this merge happen? A lane that fires on the closed
event answers it too late — the merge is in `main`, and the answer that arrives
is a request to undo it. The trigger has to be the pull request, and the check
has to be required, or the lane is a report about a decision that was already
taken.

**The cost is not the image alone; it is what the image does to the wait.** A
pull request that changes one migration file paid for a database image and five
containers to learn that the file applies. That is a poor trade for a developer
and a poor use of the runner, and it made the fast lane's timeout a function of
the migration suite rather than of the tests. The lane still pays the price of
the image — once per merge, on the pull request that merges `dev` into `main`,
which is the one event where the answer is worth an hour.

**One verdict about the migrations, from the thing that applies them.** The
corpus has exactly one authority: the server that applies it. A reader in
Python is a second opinion about a chain only the server can apply, and a
second opinion is a second thing to keep in step with the first — and it
reports earlier than the merge, at the cost of every pull request.

## Consequences

- The everyday lanes — a pull request into `dev`, a push into `dev`, the
  nightly run, the manual dispatch — do not apply the migrations to a server.
  The static migration declaration check is removed. Repeated declarations
  accepted by PostgreSQL are outside the guarantees of the merge lane as well.
  The existing sync allowlist contract check retains its own purpose.
- The pull request that merges `dev` into `main` applies the migrations to a
  real PostgreSQL BEFORE the merge, and the lane's verdict is the evidence of
  that run: the number of tests it ran, the number that failed, and the JUnit
  reports it uploaded.
- `Migrations` is a required status context on `main`, next to `CI gate` and
  `easement`. A merge that carries a broken migration is refused by GitHub
  until the lane is green — and a merge that carries a good migration is
  refused too, until the lane has reported on it: a required context that
  nobody reports is a closed door, not an open one.
- The gate is configured on `main` before it has been observed. Until the
  sequence above has run — the lane has produced a check run named
  `Migrations` on a pull request into `main`, and a pull request with a broken
  migration has been refused because of it — the arrangement is a requirement
  without a proof, and this record says so rather than claiming a gate that
  nobody has seen block a merge.
- A pull request into `main` that does not come from `dev` — a hotfix — skips
  the job, and a skipped check does not stand in the way of its merge.
- The quick lane's timeout is back to 25 minutes. It was 40 for the suite's
  sake, and the suite is no longer in it.
- The profile registry carries a fifth profile, `migrations`. The vocabulary of
  profiles is declared in `scripts/src/workflow_gradle.py` and the gate
  `scripts/check-test-profiles.py` holds it: a profile nobody can ask for is a
  paragraph, and a task nobody runs is a report that never arrives.
- The merge lane is a separate workflow, so its result is visible in Actions
  and in the pull request's checks, and it does not slow down any other lane.
- The local `full` lane still runs the suite, so a developer can find out what
  the merge will find out.
- The `2026-12-17` ADR stays in force: PostgreSQL checks the migrations, the
  model is gone, and the image, the CLI, the fingerprint headers and the
  supervision of the CLI are unchanged. What this record replaces is its
  placement in the two lanes, the profile the suite was part of, and the
  declaration and workflow-wiring gates.

## Links

- `.github/workflows/supabase-migrations.yml`
- `scripts/check-slow-tests-ran.py`
- `config/test-profiles.properties`
- `docs/architecture/ci.md`
- `docs/architecture/local-stack.md`
- `docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`
