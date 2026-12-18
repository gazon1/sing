---
title: 'The tool catalogue, the rights over it and the wording of a failure are ADK''s'
date: 2026-12-18
status: accepted
tags: [ai, adk, tools, llm]
issue: '#3777, #3778'
---

# The tool catalogue, the rights over it and the wording of a failure are ADK's

## Context

The first cut of the ADK runtime kept the tool catalogue in the app: the DI module
listed every `AppTool`, the kill switches were filtered by an app-side helper, and the
tool error was worded by an app-side wrapper that caught the exception and returned a
string.

That split was drawn from the ADR that chose ADK
(`2026-12-18-the-agent-runtime-is-google-adk.md`), which said the app owns "the tool
catalogue, the kill switches" and that ADK owns the run. It turned out to be the
wrong line in three places, all of them about the *call* rather than about the
*tool*:

- **The catalogue.** ADK asks a `Toolset` for the tools of a request
  (`getTools`) and puts exactly what it got into the request. A tool that is not
  in that list is neither declared to the model nor callable. The catalogue is
  therefore not a list the app keeps and ADK reads — it is the answer to a
  question ADK asks, and it belongs to the runtime.
- **The rights.** Which tools may be called *right now* is a question about the
  request being built. ADK asks the toolset on every request, so a kill switch
  that is turned off between two turns takes effect on the next request — a
  property the app cannot have while the filtering happens elsewhere.
- **The wording of a failure.** A tool that fails is not a transport accident: it
  is the model being told that its call did not work. ADK catches the failure and
  asks its `OnToolErrorCallback` what to tell the model, so that the answer is
  part of the run rather than a string the app had to smuggle out of a wrapper.

What stayed the app's: the tools themselves. Every tool is an `AppTool` — its
name, its description, the schema of its arguments and its behaviour — and there
is one implementation per tool. The toolset translates them and does nothing
else. Its JSON argument bridge restores integral numbers within the safe integer
range from ADK 2.1.0's Gson-decoded doubles before invoking the typed application
decoder. Original integer precision beyond that range cannot be recovered from
those doubles. The Chat Completions schema renderer in this ADK version omits
`additionalProperties`; the application still decodes its own argument types.

## Idea

1. Keep the catalogue, the rights and the error wording in the app, and let ADK
   call what it is given.
2. Give ADK the catalogue as a `Toolset`, let the toolset decide what a request
   may call, and let ADK's error callback word a failed call.

## Decision

Option 2. **ADK holds the catalogue and the rights; the app holds the tools.**

`AdkToolSet` is a `Toolset`: it holds the app's `AppTool`s, answers ADK's
`getTools` with the tools that may be called right now, and strips the
declarations of the disabled ones out of the request it is given. The kill
switches are read per request, from the remote configuration, so a switch that is
turned off takes effect on the next request.

`AdkToolErrorHandler` is an `OnToolErrorCallback`: it words a failed call the way
the app worded it before — "the arguments did not fit the tool" for a call the
tool cannot read, "the tool failed" for a call whose tool broke — and returns it
through `CallbackChoice.Break`, which makes that wording the result of the call.
The model sees it and can try again.

Cancellation propagates through the coroutine hierarchy. ADK 2.1.0 already
rethrows a direct cancellation from a tool; a wrapped cancellation or a
tool-local timeout can reach its error callback. `AdkToolErrorHandler` rethrows
the cancellation from the cause chain and checks the coroutine's active state
before returning a diagnostic. `AdkTextGen` propagates cancellation of the
runner's merged flow to the enclosing turn scope. A cancelled tool produces
no diagnostic response, further model call or `TurnCompleted`.

The app's own `AppTool` contract is unchanged, and there is still exactly one
catalogue in the app: the DI module lists the tools, and the toolset wraps them.

## Rationale

The line that matters is not "who lists the tools" but "who decides what a request
may do". ADK decides that by asking, and it asks on every request. A catalogue
that is filtered somewhere else has to be pushed into the request and kept in sync
by hand, and the moment a second caller asks ADK for the tools of a request, the
hand-kept copy is the one that is wrong.

The error wording moved for the same reason. The wording is what the model is
told, and what the model is told belongs to the run that made the call. A wrapper
that catches the exception and returns a string also has to decide what a
failure *is* — and it decides it differently from the runtime that catches the
same exception, which is how a tool failure turns into a successful tool result
in one path and into an error in the other.

The tools stayed the app's because they are the app's domain: a task tool reads
tasks, a project tool reads projects, and none of that is the runtime's business.

## Consequences

- The app keeps one catalogue and one implementation per tool; ADK holds the
  handle to it.
- A tool that is switched off is not declared to the model at all, and the
  switch takes effect on the next request rather than on the next run of the app.
- A failed tool call is worded by ADK's error callback, and the model can retry
  with better arguments.
- The app-side wrapper that caught tool failures is gone: the exception travels
  to ADK, which catches it and asks the callback.
- The kill switches are still the app's settings — ADK holds the handle to them,
  the app decides their values.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolSet.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolErrorHandler.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolBridge.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/ai/AppTool.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
