---
title: 'Keep ADK''s sessionLoadConfig disabled: a window is not a context policy'
date: 2026-12-23
status: accepted
tags: [ai, adk, sessions, memory, context]
issue: '#3902, #3911, #3912, #3913'
---

# Keep ADK's sessionLoadConfig disabled: a window is not a context policy

## Context

ADK Kotlin 2.2.0 (merged in [#3891](https://github.com/gazon1/sing/pull/3891)) can load a
session through a `GetSessionConfig`: the last N events, or only the events at or after a moment
in time. Sing's `AdkSessionService` ignored that config and always handed the runtime the whole
session, so the feature was unavailable - not because the API was missing, but because the
service did not implement it.

The question [#3902](https://github.com/gazon1/sing/issues/3902) asked was whether that filter
could bound what the model sees without losing history or breaking the events that matter. The
upgrade made the API available; it did not make a bound safe.

### The verified ADK 2.2.0 contract

The exact upstream 2.2.0 implementation and tests establish:

- `RunConfig.sessionLoadConfig: GetSessionConfig?` is passed by `AbstractRunner.getOrCreateSession`
  to `SessionService.getSession`.
- `GetSessionConfig` supports `numRecentEvents` and `afterTimestamp`; when both are set, both
  filters apply. A negative `numRecentEvents` is rejected; zero deliberately returns an empty
  event list.
- `InMemorySessionService.getSession` creates a detached session copy containing the selected
  events. `Session.detachedCopy` copies the state and the event list but shares the individual
  `Event` objects; it does not truncate the canonical stored session. Code must not mutate
  previously stored event objects through a filtered view.
- Events produced during the run are appended through `SessionService.appendEvent`. A custom
  service that returns a detached view must therefore persist each final event to the canonical
  session as well as update the run's view. Returning a filtered copy without implementing that
  lifecycle would lose new history.
- ADK documents that the selected window must contain the whole in-progress invocation, the
  latest compaction event and any active rewind target. Compaction and `Context.addSessionToMemory`
  see only the loaded events. A non-null config bypasses `BufferedSessionService`'s read cache.

This is an event selection boundary, not a token budget, summarizer, relevance selector or
retained-memory limit. Event sizes vary substantially.

### What was known before any measurement

- A filtered view is a *view*. The canonical history stays whole, so the window shrinks the
  prompt and nothing else - it is not a memory mechanism, and it costs a copy on every run.
- An event count cannot preserve an arbitrary older correction. The thing the user said four
  turns ago is simply not in the window, and no fixed number of events changes that.
- A static event count also cannot guarantee a whole invocation: one turn can produce several
  tool calls and results, and the app's four tool-round limit does not bound the number or the
  size of the tool events within a round. A window must not silently split a tool call from its
  response.

## Idea

1. Enable a fixed window in production now - 64 events, say - and let the prompt shrink.
2. Implement the detached-view adapter, prove its semantics with service and runner tests,
   measure the candidate windows, and decide the rollout afterwards.
3. Keep the full history forever, and never bound the prompt.

## Decision

Option 2, with the rollout answer **NO-GO**.

The adapter is implemented and proved: `AdkSessionService` returns a detached view for a
non-null config - the selected events, a state of its own - and every event that ends a run is
written to the view *and* to the canonical history, exactly once each, for as long as that
history is still the history of the conversation. `RunConfig.sessionLoadConfig` stays unset in
production.

The measurements say why. A window of 32, 64 or 128 events does what it says - the prompt
shrinks by the size of the events it drops - and it costs a copy of the state and the filtered
list on every run. The canonical history is the same size with or without a window, so the
memory is untouched: the saving is in the prompt only.

On the long fixture of the benchmark (200 turns, 480 events) the prompt falls from 151 KB
(about 37.7K tokens) to 8.8 KB (about 2.2K tokens) with a window of 32, while the canonical
history stays at 480 events and 151 KB. The copy itself is cheap - microseconds per run, next
to the milliseconds the prompt takes to build. The prompt is the saving; the memory is not.

And the semantics are the reason to wait. A window of events cannot keep an older correction,
and Sing's runtime configures no compaction, so nothing summarises the events that fall out of
the window: they are simply not there. The current turn survives the window - the invocation is
appended to the view as it happens, so a tool call and its answer stay together - but the
conversation before it does not, and neither does an older tool pair.

### What the tests prove, and what they do not

Four things are easy to confuse here, and the tests keep them apart:

- **The canonical history stays whole.** Every event that ends a run is written to the canonical
  history exactly once, in order, and the history of a filtered run equals the history of an
  unfiltered one. A window changes what the model sees, never what the conversation holds.
- **The current invocation stays whole.** The events of the invocation being run are appended to
  the view as they happen, so a tool call and its answer are both in the request that answers the
  call, even in a window of one event. That is a property of *how the run writes*, not of the
  window.
- **An earlier tool pair need not survive.** A window counts events, and the count can end between
  the two halves of a pair that was completed before the run. The test says so explicitly: with a
  window of four over six events, the call is out of the window while its answer is in it, and
  ADK 2.2.0 then hands the model that answer as plain context text rather than as a response. The
  pair is not a pair any more. The adapter is not at fault - it applies the filters ADK applies -
  but the guarantee "a tool call and its answer stay together" holds for the current invocation
  and **not** for arbitrary historical pairs.
- **An old correction does not survive.** A window of two events cannot keep what the user said
  four events ago, and no window size fixes that.

The consequence is the point of this decision: **counting events is not a context policy.** It
bounds the prompt, and it bounds it by cutting the conversation at an arbitrary place. A safe bound
needs a policy about what is compacted, into what, and what the model is told about the summary.
That is a separate decision, and it is not made here.

## Rationale

The upgrade was the trigger, not the argument. What the research showed is that the feature is
available and *not yet safe*: a filter is a mechanism, and a mechanism is not a policy.

The service and runner tests are what turned that into a decision. They show that the adapter
applies the filters the way ADK's own `InMemorySessionService` applies them - the last N events
first, then the inclusive timestamp - and that a filtered load is a detached view of the stored
session. They also show that the canonical history survives a filtered run whole and without
duplicates, and they show the limits: a correction from outside the window does not reach the
model, and no window size fixes that; and a window can end between the two halves of a tool pair
that was completed before the run, so the answer of that pair arrives as text rather than as a
response.

The benchmark was kept separate from the semantics on purpose. It measures the adapter under a
known synthetic shape: how much prompt a window saves, what the copy costs, and how much memory
is retained. Those numbers justify the *cost* of a window; they say nothing about the quality of
an answer, and the report says so where it publishes them.

The work that the decision rests on:

- the adapter and its service contract - `AdkSessionServiceViewTest`;
- the runner semantics - `AdkFilteredSessionRunnerTest`, a real `InMemoryRunner` with a
  recording model and a real tool;
- the measurement - the `:shared:adkSessionLoadingPerf` harness and its report.

## Consequences

- `AdkSessionService` supports `GetSessionConfig`: a non-null config returns a detached view,
  a null config returns the canonical session, as before.
- A run that loaded a view writes every final event to the view and to the canonical history,
  exactly once each. The canonical history of a filtered run equals the history of an unfiltered
  one.
- `temp:` state reaches the run and nobody else; the rest of the delta reaches both the view and
  the canonical state, once each.
- A partial event is not history, in a view as in the canonical session.
- A view belongs to the session it was cut from. A view of a deleted conversation cannot write
  into the conversation that took its name: the event stays in the view and goes nowhere else,
  and the link between the two is dropped with the deleted session.
- The current invocation stays whole; an earlier tool pair need not. Counting events is not a
  context policy, and no number of events turns it into one.
- A window narrows what a run sees, not what a session holds: a session that does not exist yet is
  created fresh, and a fresh session has no history to narrow.
- ADK asks a window to hold the whole in-progress invocation, the latest compaction event and any
  active rewind target. Sing's runtime configures neither compaction nor rewind - ADK 2.2.0's
  `InMemoryRunner` has no such knobs, and the app sets none - so those boundaries do not exist
  today. The day one of them is enabled, a window must carry it, and that is a change to the
  adapter rather than a larger number.
- **Production keeps `RunConfig.sessionLoadConfig` unset.** No event count is a production
  default, and the adapter is not wired into the chat path.
- A window is a bound on the prompt, never on the memory. Any future claim of a memory saving
  from a session window is false by construction.
- The next step, if one is taken, is a compaction policy - what is summarised, and how the model
  is told about the summary - and not a larger window.

## Links

- Issue: [#3902](https://github.com/gazon1/sing/issues/3902) - the research, and its three
  implementation issues ([#3911](https://github.com/gazon1/sing/issues/3911),
  [#3912](https://github.com/gazon1/sing/issues/3912),
  [#3913](https://github.com/gazon1/sing/issues/3913)).
- The research PR that established the contract above:
  [#3907](https://github.com/gazon1/sing/pull/3907).
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkSessionService.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkSessionServiceViewTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkFilteredSessionRunnerTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/performance/AdkSessionLoadingPerformanceHarness.kt`
- `docs/architecture/adk-session-loading-performance.md`
- Related decision: `docs/decisions/2026-12-18-the-conversation-memory-is-adks-session.md`
