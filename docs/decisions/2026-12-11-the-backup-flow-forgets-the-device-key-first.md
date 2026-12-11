---
title: "The backup flow forgets the device key before it asks for the password"
date: 2026-12-11
status: accepted
tags: [backup, maestro, seed]
issue: 3435
---

## Context

A device seals its archives under a **device key**: a random key generated on
the device, kept in the platform keystore, and wrapped under the person's
password the first time the person gives one. The password is therefore asked
**once per device** — after that the device can push archives on its own, and
the screen says so in a sentence instead of showing the button.

That is the design, and the Maestro flow `backup/02-cloud-password` is the
flow that covers it: it opens the authorisation dialog, types the password,
hands it over, and waits for the button to be gone.

The design and the flow do not fit together. The button the flow waits for is
exactly the thing that disappears after the first successful run, and the key
lives in the platform keystore rather than in the database — so the reset the
suite sends before every flow (`todo-debug://seed?reset=content`) does not
reach it. The profile's rows are gone and the device is still authorised: the
flow waits for a button that is not there and for a dialog that cannot open.

The consequence is that the flow is a flow that can run **once per device**.
The qualification rule wants three consecutive passes on one device, and the
nightly suite runs on one device — so the flow could never be qualified, and a
flow that can never be qualified is a flow nobody can change safely.

## Idea

- **A.** Let the flow branch on the state: drive the dialog when the button is
  there, assert the authorised sentence when it is not.
- **B.** Wipe the app's data (`clearState: true`, `pm clear`) before the flow.
  The keystore goes with it, so the button comes back.
- **C.** Give the debug link a second reset target — `reset=backupKey` — that
  forgets the device key and nothing else, and let the flow send it before it
  starts.

## Decision

**C.** `reset=` names what is deleted, and there are two names: `content` (the
profile's rows) and `backupKey` (the device key and the block the password
wraps). The backup flow sends `reset=backupKey` before it opens the screen, so
the device it drives is unauthorised every time — first run or fiftieth.

The key is deleted from the secure storage, which is where it lives: the flow's
device key is not a row of any table, and the content reset cannot reach it.

## Rationale

- **The flow has to assert something on every run.** **A** keeps the flow
  green on a device that is already authorised, but what it asserts there is
  the absence of a dialog — and the branch it takes is decided by an element
  that has to be *visible* to be recognised. The button sits under the cloud
  section, below the fold on a phone-sized screen, so on a shorter device the
  condition is false in both states and the flow asserts nothing at all. A
  flow that can pass without asserting anything is worse than a flow that
  fails.
- **B destroys the state the suite depends on.** `clearState: true` wipes the
  app's data, and with it the pre-authenticated session the emulator carries:
  every flow would land on the auth screen instead of the agenda. That is why
  `helpers/launch-clean.yaml` says so in its own header. The session is not
  the flow's to spend.
- **C is the same thing `reset=content` already is.** The suite already puts the
  device into a known state before each flow; the device key was the one piece
  of that state the reset could not reach. The debug link is the surface that
  exists for exactly this, and it already has a vocabulary of its own
  (`SeedLinkKeys`).
- **The cost is stated, not hidden.** The archives the device already wrote
  cannot be opened afterwards: the key was their only copy. On a device a test
  fixture owns that is the price of asking for the password again, and it is
  why the reset is a named target rather than a silent side effect of the
  content reset.

## Consequences

- `backup/02-cloud-password` runs the same way on a device that has never been
  authorised and on one that was authorised an hour ago, and it can be
  qualified like any other flow.
- The archives a device wrote before the reset cannot be opened by anybody. A
  flow that resets the key destroys the archives of the device it runs on —
  which is why the target is named, documented, and not a part of
  `reset=content`.
- `reset=` now has a value vocabulary of its own (`SeedResetTargets`), and a
  value nobody knows fails the seed by name instead of being ignored.
- The device key is still asked for once per device **for a person**: the reset
  is a debug link, and it is not reachable from the app.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/seed/SeedLinkKeys.kt`
  — `SeedResetTargets`, the vocabulary of the `reset=` value
- `androidApp/src/debug/kotlin/com/singularity/todo/debug/DebugSeedActivity.kt`
  — the `reset=backupKey` branch
- `androidApp/src/debug/kotlin/com/singularity/todo/debug/DeviceKeyResetter.kt`
  — the forgetting itself, in a class of its own
- `Maestro/flows/backup/02-cloud-password.yaml` — the flow that sends it
- `docs/architecture/wipe-inventory.md` — what the content reset does not
  reach, and the second target
- gazon1/sing#3435
