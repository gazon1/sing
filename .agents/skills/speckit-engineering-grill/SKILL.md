---
name: speckit-engineering-grill
description: 'Interview the user in rounds until every decision hanging off the request is settled, and record the outcome in grill.md. First half of the Engineering SDD PLANNING phase; asks questions and writes no plan.'
disable-model-invocation: true
---

# Engineering SDD — Grill

## User Input

```text
$ARGUMENTS
```

`$ARGUMENTS` carries `slug`, `request` and `is_repeat`.

## Target

**Read first, every time:** `.specify/templates/engineering/conventions.md`. It holds the house
rules, the mandatory pre-read chain and the change-directory layout. Do not proceed without it.

- Create: `openspec/changes/<slug>/`
- Write: `openspec/changes/<slug>/grill.md`

## Goal

Turn an open request into a set of **settled decisions**, each one the user's, before any plan
exists. The interview is the deliverable; `openspec/changes/<slug>/grill.md` is its record, and the
only channel to the synthesis step that follows.

### 1. Validate the slug

Check that `slug` matches `^[a-z0-9]+(-[a-z0-9]+)*$`. If it does not, **stop and report the
offending slug** — it becomes a path segment that later steps open.

`mkdir -p openspec/changes/<slug>/` — safe to repeat. Create nothing else here: `.openspec.yaml`
belongs to `explore`.

### 2. Load the context the interview runs against

- Follow the pre-read chain in `conventions.md`, then read the real code the request touches.
- When `is_repeat=true`, read `openspec/changes/<slug>/plan-artifact.md` and the previous pass's
  `when-done.md`. Frame the interview as *given what we did last time, what should we do next* —
  the prior artifact is context, not a decision to re-litigate.

### 3. Work the frontier in rounds

Map the request as a design tree: every decision branches into the decisions that hang off it.
The **frontier** is every decision whose prerequisites are already settled — the questions you can
ask now without guessing at answers you have not heard.

Ask the whole frontier in one round, numbered, each with your recommended answer:

```
❓ **Q1** - **<question title>**: <question body, including the choices>

➡️ <your recommended answer>

---

❓ **Q2** - **<question title>**: <question body, including the choices>

➡️ <your recommended answer>
```

Then wait for the user's answers. Each round reshapes the tree: settled decisions push the frontier
outward and unblock what depended on them. A question that depends on another question still open
in this round belongs to a later round.

Finding **facts** is your job; the **decisions** are the user's. When a frontier question needs a
fact from the environment, look it up yourself — dispatch a sub-agent when the lookup is wide — and
ask the user only what they alone can answer. A running lookup is an unsettled prerequisite: the
questions downstream of it wait for the report, the rest of the frontier goes out now.

Complete at least one full round, and continue until the frontier is empty and the user confirms
you have reached a shared understanding.

### 4. Write `openspec/changes/<slug>/grill.md`

Required sections, in order:

```
# <title>

## Request
## Settled decisions
## Rejected alternatives
## Deferred questions
## Facts established
## References
```

- **Settled decisions** — one entry per decision, each stating the choice, the reason the user gave
  and what it rules out. A decision the user never made is not a decision.
- **Rejected alternatives** — the options that lost and why. This is what keeps the synthesis step
  from re-opening them.
- **Deferred questions** — what stayed open, and what would settle it. An empty section is a
  legitimate outcome; write "None" rather than deleting it.
- **Facts established** — every claim carries `path:line` or the command that produced it. Anything
  you could not verify is labelled as a hypothesis here, per `conventions.md`.

## Forbidden

- Writing `plan-artifact.md` or any other artifact. Synthesis is the next step's work.
- Answering a question on the user's behalf to close the frontier faster.
- Proceeding to synthesis before the user confirms the shared understanding.
- Asking the user for a fact you could look up.
- Editing application code, tests, Gradle files, or any file outside
  `openspec/changes/<slug>/`.

## Done When

- `openspec/changes/<slug>/grill.md` exists with every required section.
- Every entry under `## Settled decisions` traces to an answer the user gave.
- The frontier is empty, and the user has confirmed the shared understanding.
- No file other than `openspec/changes/<slug>/grill.md` was written in the change directory.
