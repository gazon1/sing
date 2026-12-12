---
title: "One validator owns the hideKeyboard rule"
date: 2026-12-13
status: accepted
tags: ["ci", "gates", "maestro", "tooling"]
issue: "#3365"
---

# One validator owns the hideKeyboard rule

## Context

Two gates read the Maestro flows to judge where a `hideKeyboard` may stand:

- `scripts/check-maestro-keyboard-commands.py` parses the flow as YAML,
  walks the commands in order and keeps the keyboard's state: `inputText` and
  `eraseText` raise it, `hideKeyboard` lowers it, and a `hideKeyboard` that
  finds the keyboard already down is a finding.
- `scripts/check-maestro-hidekeyboard.py` scanned raw lines and asked whether
  one of the previous twenty non-blank, non-comment lines mentioned
  `inputText`.

Both were blocking: the second had a step in `.github/workflows/ci.yml` and a
`gate:` step in `hk.pkl`. Two answers to one question, and the weak one was
the lenient one — it read a word in a line, so `eraseText` did not count, and
its twenty-line window said nothing about the order of the commands.

## Idea

Keep the YAML-aware, stateful validator and delete the line-oriented one. The
survivor's rule is a superset: a hide must follow a keyboard-raising text
input, and there is one hide per such input.

## Decision

- `scripts/check-maestro-keyboard-commands.py` owns the rule alone.
- `scripts/check-maestro-hidekeyboard.py` and its unit test are deleted, and
  their steps leave `.github/workflows/ci.yml` and `hk.pkl`.
- The canonical validator's tests carry the cases the deleted gate's tests
  held: a dismissal that precedes the input is a finding, a dismissal that
  follows it is clean, and a dismissal named in a comment is not a command.
- The canonical validator says what it cannot see: a helper flow (`runFlow`)
  is not resolved, so a helper that typed would raise a keyboard the gate
  cannot know about. No helper in `Maestro/helpers` types today, and a test
  asserts it — the statement stays true while the helpers change.
- The guard that keeps that statement true reads the helper files and stops
  there: every YAML file under `Maestro/helpers` is asked for a
  keyboard-raising command, and the guard does not follow a `runFlow` out of
  that directory or along a chain of helpers. A test pins that boundary. The
  limit is safe in the direction that matters: a helper the gate cannot read
  is read as "no keyboard was raised", so the dismissal after it is reported,
  never silently accepted. Resolving the helper graph would need a Maestro
  interpreter, which this change does not build.
- A finding names the command it is about: the line comes from the YAML node
  of that command, so a flow with two dismissals points at the second one and
  not at the first.
- The inventory row for the deleted gate
  (`docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`,
  #86) becomes **DELETE**, and the inventory's counts follow.

## Rationale

- The keyboard's state is a property of the command sequence, and only a
  parser of that sequence can keep it. A line scan re-approximates the order
  it needs, and its approximation is the lenient one: the second gate called
  a flow clean that the first calls a finding.
- Two gates that answer the same question can disagree, and then a reader has
  to know which one ran. One gate cannot disagree with itself.
- The deleted gate's only unique behaviour was tolerating prose: a comment
  that mentions `hideKeyboard` is not a command. A YAML parse has that for
  free, and the test for it moves to the canonical validator.
- The limit stays explicit rather than being inferred away. Resolving a
  `runFlow` would need the helper's commands, and a gate that guesses across
  a call it has not read is the same defect the deleted script had.

## Consequences

- One gate fewer in the static lane and in the local loop; the rule is
  unchanged for the flows in the tree, which the canonical validator's own
  test asserts against the real flows.
- A flow that hides the keyboard after a helper typed into a field is a
  finding, until the parser resolves helper flows. The failure message says
  so, and a helper that types into a field fails the validator's own test.
- The helper guard is a file scan, not a graph walk: a helper that types only
  through another helper, or through a file outside `Maestro/helpers`, is
  outside the guard. The gate reports such a call rather than accepting it,
  so the gap shows up as a finding, not as a false pass.
- The inventory counts change: 50 KEEP, 10 MOVE, 28 DELETE, 1 REPLACE.

## Links

- Issue #3365 (parent #3354)
- `docs/decisions/2026-10-28-the-keyboard-was-already-down.md` — why a second
  `hideKeyboard` dismisses the editor
- `docs/decisions/2026-10-21-one-implementation-per-question.md` — the rule
  this decision applies
- `docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
- `scripts/check-maestro-keyboard-commands.py`
