---
title: 'The retry ownership is per boundary'
date: 2026-12-16
status: accepted
tags: ['network', 'architecture', 'calendar-sync']
issue: '#3594'
---

# The retry ownership is per boundary

## Context

This project has five places where "try again" is a decision, and until now
none of them said so in writing. A Ktor client, a Supabase SDK, a Room
outbox, a WorkManager job and a Flow subscription each answer a failed
request in their own way, and a reader of any one of them cannot tell what
the others do - or whether the two overlap.

The overlap is the danger. A retry inside a retry multiplies: a calendar
worker that already backs off exponentially, wrapped around a request that
also retries, has a budget nobody wrote down. And a retry that reaches the
wrong request is worse than no retry at all - a replayed calendar insert is
a second event in the user's calendar, and a replayed OAuth exchange is a
second grant.

The inventory below is what the code actually does today, not what it
should do.

### The clients

| Client | Built by | Used by | Method |
|--------|----------|---------|--------|
| The graph client | `createHttpClient()` | nothing injects it - the binding in `CoreDiModule` has no consumer | - |
| The OAuth client | `createHttpClient()` | `GoogleTokenClient` - the exchange, the refresh and the revoke | POST form |
| The calendar client | `createHttpClient(SafeRead)` | `GoogleCalendarEventSource` - the reads and the writes | GET, POST, PATCH, DELETE |
| The link-preview client | `createLinkPreviewHttpClient()` | `PageFetcher` | GET |
| The agent client | a `by lazy` block in `KoogAgentService` | the AI tool calls | its own |

### The other retry owners

- **Supabase sync** does not travel over Ktor at all. `PostgrestSyncRpc`
  speaks the vendor SDK, and the transport's own retry belongs to the SDK.
- **The outbox** holds a patch until the server has taken it.
  `PatchRetryPolicy` decides how often a patch is attempted and how long
  the waits between the attempts are; a patch that keeps failing is set aside
  in the dead-letter table.
- **WorkManager** retries the whole job with an exponential backoff from
  thirty seconds - the calendar scheduler, the sync scheduler and the
  background scheduler all ask for it.
- **Flow subscriptions** retry in `StatisticsViewModel.retryTransient()`
  - three tries, a growing delay, and a breadcrumb for the attempt.

### What Google answers

Several Google answers are branches of the domain rather than failures: a
`410` means the stored sync token is dead and the calendar must be listed
again, a `412` means another device wrote first and the event must be read
again, and a `403` with `rateLimitExceeded` means the worker must wait.
`GoogleCalendarEventSource` maps each of them onto a
`CalendarSyncException` subtype, so the caller asks "retry?" without
reading a status code.

## Idea

The retry belongs to the boundary that knows whether the operation may be
repeated, and to no other. A read may be asked twice. A write may not, and
the entity that knows that is the domain, not the transport.

So: one HTTP-level retry policy, on the calendar reads only, and a matrix
that says who owns the retry everywhere else.

## Decision

- **The retry policy is a property of the client.** `createHttpClient()`
  takes an `HttpRetryPolicy`, and the only policies are `None` and
  `SafeRead`. The graph client, the OAuth client and the link-preview
  client take `None`; the calendar client takes `SafeRead`.
- **`SafeRead` replays a `GET` and nothing else.** The method is the first
  thing both predicates look at, so the calendar writes and the OAuth form
  submissions are attempted once whatever they answer - even though they
  travel over a client that has the plugin installed.
- **The statuses are an allowlist:** `408` and `5xx`. The transport
  failures are I/O errors, minus the timeouts - a request that ran out of time
  has already spent its budget. `401`, `403`, `404`, `409`, `410` and
  `412` are never retried: they are the answers the calendar domain acts
  on.
- **The envelope is finite:** three attempts in total, a backoff of about
  half a second and then a second, and the `Retry-After` header ignored so
  that the server cannot make the wait an arbitrary number of seconds. The
  client installs its timeouts before this policy, and in Ktor the timeout
  then wraps the retry, so the request timeout covers the whole exchange -
  every attempt and every wait between them. A read is therefore bounded by
  the thirty-second request timeout in total, not by three of them, and the
  backoff adds at most two seconds on top of the attempts (Ktor's
  `exponentialDelay` waits `baseDelayMs * base^(retry - 1)` plus a random
  part of `randomizationMs`: 750 ms and 1250 ms at the most here).
- **Cancellation is never retried.** A cancelled request is not a failed
  request, the wait between the attempts is cancellable, and a cancellation
  does not consume an attempt.
- **The rest of the matrix stays where it is.** The Supabase transport
  belongs to the SDK, the outbox belongs to `PatchRetryPolicy`, the whole
  job belongs to WorkManager, and a Flow subscription belongs to
  `retryTransient()`. None of them is widened by this decision, and none of
  them is nested inside the new policy.

### The ownership matrix

| Boundary | Who retries | How often | Replayable |
|----------|-------------|-----------|------------|
| Google Calendar reads (GET) | the calendar client | 3 attempts, then the terminal answer | yes - a read has no side effect |
| Google Calendar writes (POST/PATCH/DELETE) | nobody at the HTTP level | once | no - a replayed insert is a second event |
| Google OAuth (POST form) | nobody at the HTTP level | once | no - the code is redeemed once |
| Supabase transport | the Supabase SDK | the SDK's own | the SDK's own |
| Per-patch delivery | the outbox and `PatchRetryPolicy` | the policy's attempts, then the dead letter | yes - a patch is identified by its id |
| The whole calendar job | WorkManager | exponential backoff from 30s | the whole operation |
| A Flow subscription | `retryTransient()` | three tries | yes - a read |

### The nested budget

The calendar worker already retries the whole operation with an exponential
backoff from thirty seconds. The in-request retry is therefore kept small:
three attempts inside one request, and the request timeout bounds the whole
exchange, so one worker execution spends at most about thirty seconds on a
read before the job either succeeds or fails. The worker-level backoff is what
spaces the executions out, and it is not touched - the two are separate
budgets and neither waits for the other. The worker itself has no deadline of
its own: the scheduler only says what the next execution waits for.

## Rationale

The alternative - a policy on the shared graph client - was rejected: a
client is shared by everything that asks for one, and a policy installed on
it reaches the OAuth form submissions and the calendar writes as well. The
method gate would have protected them, but a rule that only holds because
every future caller happens to use a safe method is a rule that a future
caller can break without noticing.

The alternative - retrying everything transient - was rejected: it repeats
the domain's own branches, so a `410` would be asked three times before the
full resync it asks for, and a `412` would be asked three times before the
re-read.

The alternative - a separate client for the reads only - was rejected as
unnecessary: the calendar client is already the client of this one feature,
and the method gate makes the writes unreplayable inside it.

The alternative - honouring `Retry-After` - was rejected: the header is
whatever the server felt like answering, and a background sync that sleeps
for an arbitrary number of seconds holds a worker slot for an arbitrary
number of seconds.

The alternative - retrying timeouts - was rejected: the timeout has already
spent the request's budget, and the cancellation it raises would otherwise
multiply the deadline instead of shortening it.

## Consequences

- The calendar reads survive a dropped connection and a server that is
  having a bad minute, without asking the domain to make a decision about
  it.
- The calendar writes and the OAuth calls are sent exactly once, and the
  tests say so.
- The domain's branches - `410`, `412`, `403` - arrive unchanged, with
  their bodies, and reach the code that acts on them.
- A future caller that adds a `GET` to the calendar client inherits the
  retry; a future caller that adds a `POST` does not.
- The Koin graph still binds a client nobody injects. That binding is not
  touched here, but it is the one client whose policy nobody reads.

## Links

The policy itself and its test land with #3595; the decision is recorded
before them, and the inventory above is what the code does today.

- `shared/src/commonMain/kotlin/com/singularity/todo/core/network/HttpRetryPolicy.kt` -
  the policy, the envelope and the predicates.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/network/HttpClientFactory.kt` -
  where the policy is chosen.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/data/google/GoogleCalendarEventSource.kt` -
  the calendar client and the status mapping.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/network/SafeReadRetryTest.kt` -
  what the policy repeats and what it does not.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/calendarSync/data/google/GoogleCalendarEventSourceStatusTest.kt` -
  the branches, unchanged.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/calendarSync/auth/GoogleTokenClientReplayTest.kt` -
  the OAuth calls, sent once.
- Issue #3594 - the characterization baseline.
- Issue #3595 - the safe-read retry itself.
