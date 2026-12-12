---
title: "The phone is asked to read the bundle in its own language"
date: 2026-12-12
tags: [i18n, testing, android, ci]
status: accepted
---

## Context

The greeting, the date labels and the undo count were moved into the Compose
Multiplatform resource bundle (ADR `2026-12-12-the-app-reads-its-words-in-one-environment.md`).
The proof that they are said correctly lives in the desktop tests: they switch
the process locale and read the bundle in the other language.

On Android the bundle is read through the platform, from the app's own assets,
and the language is the one the resource environment names. That is a different
reader on a different platform, and a desktop test cannot say what the phone
resolves. The Android device tier answers one question on every pull request —
"does the app still start on a device?" — and that question is about the
machine, not about the words.

The device tier itself stays outside the merge gate: an emulator is the
flakiest part of any Android CI, and a flaky device must not hold a merge
hostage (ADR `2026-10-20-android-instrumented-smoke-on-every-pr.md`).

## Idea

**Leave the device tier advisory and prove the bundle on desktop only.** The
desktop tests already read the bundle in both languages, and the phone reads
the same files.

**Copy the desktop language tests onto Android.** Every desktop case runs on the
device too, and the device tier proves the bundle exhaustively.

**Ask the phone one question of its own.** One class reads the bundle in the
language the phone is set to — the greeting, the dates, the count — and it gets
a verdict that can fail the pull request, while the smoke beside it stays
advisory.

## Decision

The device tier runs **two** classes on a pull request, in the same emulator
session, and verdices them differently.

`AppStartupTest` stays advisory: it asks whether the app starts, which is a
question about the machine. `AndroidLocaleResourceTest` asks whether the phone
resolves the app's bundle in the language the phone is set to, which is a
question about the app. A phone that resolves the bundle in the wrong language
is a defect in the app, and a defect must not merge — so the class is read by
`scripts/check-instrumented-class.py`, and a class that ran and failed fails the
pull request.

A class that never ran is not a pass either, and the checker is told what the
run itself did, because the two facts are what tell the answers apart. A class
that ran and failed fails the pull request. A class that is absent from the
report of a run that *succeeded* also fails it: the run was green and the
check did not happen, and a check that did not happen is not a check that
passed. A class that is absent because the device never finished the run is
*inconclusive* — the machine said nothing about the app, and a flaky emulator
must not hold a merge hostage. A run that never started at all is a failure
again: there is no device failure to blame, and a gate that did not run is not
a gate that passed.

The three answers are kept apart on purpose. A red cross that means "nothing
happened" reads like "the app is broken", and a green cross that means
"nothing happened" is worse: it says the app is fine when nothing was
checked.

The test is one class and three cases — the greeting, the dates and the count,
each in English and in Russian — not a copy of the desktop suite. The desktop
tests prove the behaviour of the code; this one proves that the platform hands
the code the right files.

The full tier (main, nightly, tags, the `run-device-tests` label) runs the class
as part of the whole suite, where an ordinary failing assertion already fails
the job.

## Rationale

The bundle is a set of files that each platform reads in its own way. A test
that reads them the desktop way says nothing about the Android way, and the
Android way is the one that ships on phones. The gap was not a theoretical one:
the Android device workflow on the pull request that moved the words ran the
advisory smoke only, so the phone's reading of the bundle was never measured.

The cost of the answer is one class in a session that is already running, so the
emulator — the expensive part — is paid for once.

The verdict is separated from the tier because the two questions are different.
A flaky emulator must not be able to block a merge on a question about the words,
and a wrong word on the phone must not be waved through as "emulator noise". The
gate reads the report the run left on disk rather than the outcome of the Gradle
step, because that step is advisory and would have hidden a failing assertion
behind a green conclusion.

## Consequences

- The device tier has two verdices on a pull request: one advisory, one blocking.
  The blocking one is the locale class alone.
- `scripts/check-instrumented-class.py` is a gate that reads the instrumented
  report and answers about one class; its own tests live in
  `scripts/tests/test_check_instrumented_class.py`.
- The instrumented floor moved (25 classes, 73 tests), because the new class is
  part of the suite the full tier runs.
- A failure of the locale class blocks the pull request even though the device
  tier as a whole is outside `CI gate`. Branch protection is not enabled on
  `main` yet, so this is a convention rather than a server-enforced block — the
  same convention `CI gate` itself rests on.
- The Android class changes the device's own locale list and the configuration
  its resources are read in, and puts both back in a `finally`: on Android the
  resource environment follows the platform's configuration, so the test
  changes that configuration rather than only the JVM's default locale — which
  the app never reads. The test asserts what the phone resolves when it is set
  to English and when it is set to Russian, and that a screen that is already
  running follows the language it is changed to.
- The blocking verdict is the same in both tiers: the class is read from the
  report of the run that the tier made, and the run's outcome is passed to the
  checker so that an absent class is read as what it is.

## Links

- ADR `docs/decisions/2026-12-12-the-app-reads-its-words-in-one-environment.md`
- ADR `docs/decisions/2026-10-20-android-instrumented-smoke-on-every-pr.md`
- `scripts/check-instrumented-class.py`
- `docs/testing/android-tier-runbook.md`
