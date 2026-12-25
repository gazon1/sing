---
title: 'The CI E2E host swallows the swipe gesture'
date: 2026-12-24
status: accepted
tags: ['maestro', 'ci', 'tasks']
issue: '#869'
---

# The CI E2E host swallows the swipe gesture

## Context

The E2E lane was label-gated until 2026-12-24: it did not run on a pull
request, and every run it had ever had was red. Making the lane part of the
gate (ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`)
means the lane has to be green, so its failures have to be understood rather
than inherited.

The smoke suite's `tasks/10-swipe-delete-undo` flow fails on the CI runner
and passes on a machine with a GPU. The flow swipes the task row to the left
and waits for the row to go.

The first measurement blamed the app: Maestro's LEFT swipe travels 40% of the
screen width and the row's threshold was two fifths of its width, so the
gesture sat exactly on the threshold and only a fast host dismissed the row
(ADR `2026-12-24-the-delete-threshold-is-a-quarter-of-the-row-width.md`).
The threshold is a quarter of the row's width now, the fix is in the tested
APK (verified in the dex), and the flow still fails on the CI runner (runs
51551987218 and 51586194502).

The second measurement says something else. On the CI runner the row does not
move *at all*: four attempts, and the screen hierarchy still shows the row
where it was. That is not a threshold that was not crossed - it is a gesture
that never arrived. The same APK and the same flow pass on the API 36
emulator with the host's GPU. The CI emulator renders in software (`-gpu
off`, ADR `2026-10-18-emulator-gpu-strategy-split.md`), and that is where the
gesture is lost.

## Idea

The gate has to tell the truth about the debt, and the truth here is two
parts. The app's part is fixed and stays fixed. The harness's part is not
fixed, and pretending otherwise - by declaring the cause `fixed` while it
comes back - turns the gate into a lie: the gate's own rule is that a cause
marked `fixed` that comes back is a regression, and a regression that is
registered as a fix is a red gate that can never go green.

So the cause goes back to being debt: `accepted`, owned by #869, counted
against the floor like any other accepted cause. The lane goes green, the
debt is visible in the registry, and the issue that owns it is the issue that
has to fix the harness.

## Decision

**The cause `Assertion is false: id: task_item_buy_milk is not visible` (#869)
is `accepted` debt again, owned by the test harness.**

- The threshold fix stands: a task row still dismisses at a quarter of its
  width.
- The flow stays in the smoke suite and stays counted against the failure
  floor - it is not dropped from the suite to make the lane green.
- The flow file is not touched, so its qualification fingerprint stays the
  one that was measured on the API 36 emulator.
- #869 keeps the cause open: it owns the harness fix (a CI host that
  delivers a swipe gesture, or a gesture that survives software rendering).
  When the harness delivers it, the cause becomes `fixed` again and the
  assertion is a regression guard from then on.

## Rationale

The alternative - keeping the cause `fixed` and letting the lane stay red -
costs the promotion gate everything the first change was for: no pull request
can merge, and the release never runs. The other alternative - editing the
flow until it passes on the CI host - was not tried, because the failure is
in the delivery of the gesture rather than in the flow's steps, and a flow
edited to dodge a broken host is a flow that no longer tests what it claims
to test. Both the threshold and the flow's own retry are left alone: the
threshold is the product's behaviour, and the retry is the flow's own answer
to a slow host.

Accepting the cause is the honest move: the gate reports it as debt on every
run, the registry names the issue that owns it, and the number of failing
flows stays inside the floor instead of being redefined.

## Consequences

- The E2E lane can go green, and with it the promotion PR that requires every
  check to pass.
- The swipe flow is still red on the CI host and is still visible as such in
  the run's summary and in the cause registry.
- The product behaviour measured on 2026-12-24 (a row dismisses at a quarter
  of its width, and the undo offer lives ten seconds) is unchanged.
- If #869's harness fix lands, the cause is marked `fixed` again and the same
  assertion becomes a regression guard.

## Links

- Issue #869 (the cause; the harness fix it owns)
- `config/docs/maestro-debt.yaml` (the cause's entry)
- `Maestro/flows/tasks/10-swipe-delete-undo.yaml` (the flow)
- ADR `2026-12-24-the-delete-threshold-is-a-quarter-of-the-row-width.md`
- ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`
- CI runs 51551987218 and 51586194502
