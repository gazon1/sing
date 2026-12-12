---
title: "The ViewModel picks the hour of the greeting, and a port picks the words"
date: 2026-12-12
tags: [i18n, agenda, architecture, testing]
status: accepted
---

## Context

The agenda's greeting was three hardcoded English literals in `AgendaViewModel`:
"Good morning", "Good afternoon", "Good evening". A Russian-facing user read
"Good morning" where the rest of the app says "Доброе утро".

The ViewModel is the right place for *one* of two things, and the code was doing
both. Which hour belongs to which of the three is the user's own setting
(`GreetingSettingsRepository`), and the ViewModel is where the clock and the
settings meet — that part was right. But the *words* are the bundle's, and a
ViewModel that spells a sentence out in English has to be edited again for every
language the app ships.

The words are also read in a place where the language is not known by accident:
the greeting is written when the clock crosses an hour boundary, off the
composition, and the resource API there reads in whichever environment its
caller names.

## Idea

**Put the words in the ViewModel's state as an enum.** `AgendaUiState.Loaded`
would carry `Greeting.Morning` and the screen would look the word up. The state
stays a data value, but the screen now owns a lookup table of sentences.

**Read the bundle in the ViewModel.** The ViewModel would call the resource
system directly. A ViewModel is not a composable, and the resource API it would
have to use is either a `@Composable` function or a suspending one whose result
depends on the scope it was called from.

**A port.** The ViewModel keeps choosing the hour and asks a port for the words.
The production port reads the bundle; a test's port says whatever the test needs.

## Decision

`Greeting` is an enum of the three times of day, and `GreetingLocalizer` is a
port with one method:
`
suspend fun localize(greeting: Greeting, environment: ResourceEnvironment): String
`

`AgendaViewModel` decides the hour from the clock and the configured boundaries,
and degrades to no greeting when the settings cannot be read. It does **not** read
the words: `AgendaUiState.Loaded.greeting` carries the `Greeting?` — the hour — and
the screen says it.

`AgendaScreen` holds the composition's resource environment
(`rememberAppResourceEnvironment()`) and asks `GreetingLocalizer` for the words
with it. The production port is `BundleGreetingLocalizer`, which reads the bundle
with `getString(environment, …)`, and it is registered in `CoreDiModule`.

The port is asked in the composition because that is where the language is
known. The environment is an argument because a read that does not name one
reads in the process's default locale, which on Android is not necessarily the
language the screen is drawn in — see
`docs/decisions/2026-12-12-the-app-reads-its-words-in-one-environment.md`.

## Rationale

The port keeps the two facts apart. The ViewModel knows *when* it is; the port
knows *what that is called*. A ViewModel that also knew the language would have
to be edited for every language, and the hour it computes would be untestable
without also pinning a locale.

The port is what makes the existing tests mean what they say. They are about the
hour boundary — "9am is a morning, 11am with an early cutoff is an afternoon" —
and a test that injects a localizer can assert on the hour without the words
being the machine's. A test that read the real bundle would pass or fail with
the locale of the box that ran it.

The words are read in the screen rather than in the ViewModel for two reasons.
The first is the environment: the screen knows the language, and the ViewModel
does not. The second is staleness: the language can change while the screen is
up, and a greeting read in the ViewModel keeps the words it was read with. Read
in the composition, the greeting follows the language it is shown in.

## Consequences

- The three words live in the bundle. A new language is a bundle entry, not a
  Kotlin edit.
- `AgendaUiState.Loaded.greeting` changed shape: it is a `Greeting?` now, not a
  ready-to-draw string. The screen draws the words, and the body takes them as
  a string.
- `AgendaDeps` lost its `greetingLocalizer` field: the ViewModel does not ask
  the port, so it does not carry it. The port is a dependency of the screen.
- A caller that wants a greeting in a language other than the app's has to say so
  through its own port and its own environment; there is no way to ask the bundle
  for one language and the screen for another.
- The port is a seam: a screen that wants to show a greeting of its own can take
  one without knowing about the bundle.
- The words appear one frame later than the hour does, because reading the bundle
  is a suspending read. The screen shows no greeting until it has one.

## Links

- Issue #1960 in `gazon1/sing`.
- `docs/decisions/2026-12-12-the-app-reads-its-words-in-one-environment.md`
- `docs/decisions/2026-12-12-the-date-labels-reach-the-genui-registry-as-data.md`
