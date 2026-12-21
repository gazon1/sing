---
title: "The app reads its words in one resource environment"
date: 2026-12-12
tags: [i18n, architecture, compose, testing]
status: accepted
---

## Context

The greeting and the undo notification read their words outside any composition:
the greeting was written when the clock crossed an hour boundary, and the undo
notification is built when an event arrives. The resource API has two forms for
a read that happens there — the suspending `getString(environment, …)` and
`getPluralString(environment, …)` — and both of them take a `ResourceEnvironment`.
A read that does not name one uses `getSystemResourceEnvironment()`.

That default is not the same environment as the one the screen is drawn in.
`rememberResourceEnvironment()` reads the composition's environment, which on
Android is the activity configuration's locale, while `getSystemResourceEnvironment()`
reads the process default. On desktop the two agree; on Android they do not have
to. An app whose language follows the configuration would draw its labels in
one language and say its greeting and its undo notification in another — the
screen in Russian, the sentence in English, on the same phone.

The app has no language setting of its own: the "Language" row in the settings
screen is a placeholder. So the platform's resource environment is the only
source of the app's language, and there is nothing to switch between two
languages yet.

## Idea

**Read every word in the composition's environment.** A composable reads its
words where it composes, and code that reads a word off the composition is given
the environment to read it in.

**Build an abstraction over a language setting.** A `LocaleManager` that owns the
app's language, is consulted by every read, and survives the day the setting
exists.

**Document that the platform's locale is the only source and leave it at that.**
No environment is threaded; every off-composition read uses the system default.

## Decision

The app reads its words in **the composition's resource environment**, and that
environment is named in one place: `core/ui/ResourceEnvironment.kt` holds
`rememberAppResourceEnvironment()`, which is `rememberResourceEnvironment()`.

A word read inside a composition is read there, by `stringResource` and
`stringArrayResource`, which already resolve in that environment. A word read
outside a composition takes the environment as an argument:

- `GreetingLocalizer.localize(greeting, environment)` reads the bundle with
  `getString(environment, …)`. The screen calls it with the environment of the
  composition it draws in.
- The undo notification reads its count with
  `getPluralString(environment, Res.plurals.date_count, …)`, and the environment
  is the one the task detail screen composes in. Its title and its button are
  bundle resources too: the offer is part of the screen, so a screen drawn in
  Russian offers its way back in Russian.

**The environment a collector reads is the current one.** A collector that runs
while the screen is up — the task detail screen's one collector of the
coordinator's events — cannot capture the environment when it starts: the
language can change under it, and a captured value would say the next word in
the language the screen was in when the collector started. The environment is
therefore held in `rememberCurrentResourceEnvironment()`, a `rememberUpdatedState`
over the composition's environment: the collector keeps running, and the words it
reads are the ones of the language that is in force now. The collector is not
restarted for the change — a restart would drop an event that arrived in
between.

The second option — the abstraction over a language setting — was not built. The
app has no such setting, and an abstraction over a switch that does not exist is
an abstraction nobody can exercise. What the one named source buys is the place
where the setting will be read when it exists: one function to change, rather
than a locale read scattered across the resource API's default arguments.

## Rationale

The defect this closes is not visible on the platform where the two environments
agree, and it is not visible at all while the app's language is the system
language. It is closed anyway, because the promise the app makes is that it says
one language, and a promise that holds only while a coincidence holds is not a
promise.

Threading the environment costs one argument at two call sites and one named
function. It buys two things: the words a screen shows and the words the same
screen says off the composition come from the same place, and the rule is
testable — a test can hold a Russian environment under an English process and
see whether the words follow the environment or the process.

The alternative, documenting the limitation, was not enough on its own: the
limitation is invisible from the code, so it would be undone by the next reader
who reaches for `getString` without an environment. A named source makes the
right thing the thing you write.

## Consequences

- Every off-composition resource read takes a `ResourceEnvironment`. A read that
  does not is a read in an environment nobody chose.
- `AgendaUiState.Loaded.greeting` carries the *hour* (`Greeting?`), not the
  words. The words are read in the composition, so a language that changes while
  the screen is up changes the greeting with it.
- The port's signature grew an argument, and every test that used a fake
  localizer now says which greeting it wants rather than which words.
- A `ResourceEnvironment` cannot be built outside the Compose library — its
  constructor is internal — so a test that wants one asks the platform for it
  while the process says the wanted language. That is why the test helper lives
  in both modules rather than in one shared place.
- When the app grows a language setting, the setting changes
  `rememberAppResourceEnvironment()` and the environment it returns; no other
  call site changes.
- A collector that outlives a frame reads the environment through
  `rememberCurrentResourceEnvironment()`. A collector that captures the
  environment instead holds the language the screen was in when it started.

## Links

- Issue #1960 in `gazon1/sing`.
- `docs/decisions/2026-12-12-the-viewmodel-picks-the-hour-and-the-port-picks-the-words.md`
- `docs/decisions/2026-12-12-the-date-labels-reach-the-genui-registry-as-data.md`
