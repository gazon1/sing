---
title: "The background sync budget lives in the app config: the numbers the app spends in the background are declared in one place"
date: 2026-12-18
status: accepted
tags: ["config", "pkl", "sync", "architecture"]
issue: 3684
---

# The background sync budget lives in the app config: the numbers the app spends in the background are declared in one place

## Context

The sync pipeline has a handful of numbers that say how much work the app may
do in the background: the thirty seconds one HTTP exchange may take, the two
retries a safe read gets, the ten attempts a refused change gets, the half hour
before the first of them and the hour that caps the wait between them, and the
two hundred unreadable remote events one account may keep on the shelf.

Every one of them was a literal in the code that used it: `NetworkTimeouts`,
`SafeReadRetry`, `PatchRetryPolicy` and `PullPhase` each carried their own.
That is four declarations of one policy, spread over two Gradle modules, and
the only place that described them together was the prose of the sync
specification.

The ADR `2026-12-16-the-pkl-app-config-boundary` already names the owner of a
*static application default*: the application code, generated from Pkl. These
numbers are exactly that — the app's own promise about how much background work
it may do, the same for every user, and different from the server's opinion
and from anything the user can set.

## Idea

- Give the budget one declaration: `config/app-config/parts/Sync.pkl`, the
  section of the application configuration, evaluated at build time into the
  generated Kotlin constants the code already reads.
- Let the code read the budget and nothing else. The persistence layer stops
  carrying a second opinion: `PatchRetryPolicy` gets its schedule from the
  caller, because a default there would be a second declaration of the same
  numbers, and the two could disagree about how long a refused change is worth
  retrying.
- Keep the numbers the app runs with unchanged. This is a move of the
  declaration, not a change of the policy: thirty seconds, two retries, ten
  attempts, half an hour, an hour, two hundred rows.

## Decision

- `config/app-config/parts/Sync.pkl` declares the budget, and
  `AppConfig.pkl` imports it as the `sync` section.
- `SyncWorkBudget` (`shared/.../core/sync/SyncWorkBudget.kt`) is the one place
  where the budget becomes a policy: the retry schedule the push phase runs on,
  and the number of rows the shelf keeps.
- `PatchRetryPolicy` has no defaults of its own. Every construction site names
  the budget it runs on: the application names the configured one, and a test
  names the schedule it is about.
- The HTTP timeouts and the safe-read backoff read the same configuration, so
  that the exchange budget and the retry budget cannot be read as two numbers.

## Rationale

- One declaration, one owner. The rule of the ADR on the app-config boundary
  is that a declaration with two owners is a duplication, and the duplication
  is what makes a number wrong: a budget in the persistence layer and a budget
  in the configuration drift apart the first time one of them is changed.
- The budget is not a user setting and not a remote flag. It is the app's own
  promise, so it belongs to the static application configuration — the place
  the build evaluates it and the application reads it, with no runtime
  dependency and no second source of truth.
- The values are read at build time, so a wrong budget is a wrong build
  rather than a runtime surprise, and the tests that pin the budget to the
  configuration fail loudly when the two disagree.
- Moving the declaration changed no number. The behaviour of the sync pipeline
  is the same as before; only the place the numbers are written down moved.

## Consequences

- `core-database` no longer decides how long a refused change is worth
  retrying. A caller of `PatchRetryPolicy` has to say, and the application says
  what the configuration says.
- The shelf cap, the exchange timeout and the retry budget are now one section
  of one file. A change to the policy is a change to that file, and the review
  of that file shows the whole budget at once.
- The budget is still not a promise to the user: nothing in the interface says
  "your change will be sent within five minutes". Whether such a promise is
  made is a separate decision, and it belongs to the change that makes the
  stuck state visible (`2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`).

## Links

- ADR `2026-12-16-the-pkl-app-config-boundary`
- ADR `2026-12-16-the-retry-ownership-is-per-boundary` — the boundaries between the
  three retry mechanisms; this decision says where the numbers of one of them live
- ADR `2026-10-16-koin-singleof-ignores-kotlin-defaults` — the reason the graph builds
  the policy in an explicit lambda; the defaults it quoted now live in the configuration
- Issue #3684
- `config/app-config/parts/Sync.pkl`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncWorkBudget.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncWorkBudgetTest.kt`
