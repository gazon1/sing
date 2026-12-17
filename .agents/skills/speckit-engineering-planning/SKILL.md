---
name: speckit-engineering-planning
description: 'Run the Engineering SDD PLANNING phase: grill the request, then synthesize plan-artifact.md. Entry point of a pass; owns the order of the two steps and nothing else.'
disable-model-invocation: true
---

# Engineering SDD — Planning

## User Input

```text
$ARGUMENTS
```

`$ARGUMENTS` carries `slug`, `request` and `is_repeat`.

## Target

- Run: `speckit-engineering-grill`, then `speckit-engineering-to-spec`
- Produce: `openspec/changes/<slug>/grill.md` and `openspec/changes/<slug>/plan-artifact.md`

## Goal

Run the two PLANNING steps **in this order, in this agent call**, and hand the workflow a bounded
`plan-artifact.md`. This step is an orchestrator: it holds the order, the inputs and the
completion check. The interview and the synthesis each live in their own skill.

### 1. Grill

Read `.agents/skills/speckit-engineering-grill/SKILL.md` and follow it, passing `slug`, `request`
and `is_repeat` unchanged. It creates the change directory and writes
`openspec/changes/<slug>/grill.md`.

When it stops — a bad slug, or a user who ends the interview — stop here and report. A
half-grilled request is not an input for synthesis.

### 2. Synthesize

Read `.agents/skills/speckit-engineering-to-spec/SKILL.md` and follow it, passing `slug` and
`request`. It reads `openspec/changes/<slug>/grill.md` — the only channel between the two steps,
since neither can rely on the other's memory — and writes `plan-artifact.md`.

### 3. Confirm the handoff

Check that both `openspec/changes/<slug>/grill.md` and `plan-artifact.md` exist and are non-empty,
then report the slug, the count of settled decisions and anything left deferred. The DOING phase
starts from `plan-artifact.md`; a REPEAT pass feeds it back in as the next `request`.

## Forbidden

- Conducting the interview or writing the plan here. Both belong to the step that owns them.
- Skipping the grill because `is_repeat=true`. A repeat pass grills the *next* improvement against
  the previous `plan-artifact.md`; it does not re-run the old one.
- Reordering the steps, or continuing past a stopped grill.

## Done When

- `openspec/changes/<slug>/grill.md` and `plan-artifact.md` both exist and are non-empty.
- The user confirmed the shared understanding during the grill.
- This step wrote no artifact itself.
