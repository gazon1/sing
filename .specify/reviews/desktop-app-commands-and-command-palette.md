---
change: desktop-app-commands-and-command-palette
verdict: pass
date: 2026-12-29
pr: https://github.com/gazon1/sing/pull/4047
reviewed: bcaa0c7dfa92c4cb976b3fff1c37dd0f50f8a501
documents: sha256:0b8552c1177bc2255ce7a2ebf1fa308a42dbc1599857ba1860a74c2e5646bce2
---

## What was reviewed

This verdict re-issues the review of the change on the tree of
`bcaa0c7dfa92c4cb976b3fff1c37dd0f50f8a501`. The previous verdict named
`162790df6216c257c12d2638d202f00c041c5d12`, which is five commits behind, and
two things moved after it: the contract of the change (`proposal.md` and the
spec delta) and the sentence of `docs/architecture/desktop-commands.md` that
describes when the palette gives the focus back. The commit that carries this
verdict touches this file only; the code it speaks about is the code of the
reviewed commit.

The review was read-only. Nine independent passes read the change, each with
the same brief and each against the same contract: the first pass read the
whole change, the two defects and the documents that describe them; the
second, third and fourth passes read the follow-ups that answer the findings
of the pass before; the fifth pass ended with a pass, and the sixth found a
blocking defect in the wait of the scheduling test; the seventh, eighth and
ninth passes read the follow-ups that answer the findings of the pass before.
Each pass read the contract as it stood at that tree — the contract itself
moved while the review went on, and a verdict that names a digest of the
contract is a verdict about the contract of that tree.

No pass changed the repository and no pass ran Gradle: the machine was loaded,
so the review says nothing about the test run. The test run is a separate fact
— the runs made locally are listed in the pull request, and the CI run of the
reviewed commit is the one the branch protection reads.

## What the change is about

Two defects of the Desktop command subsystem, and the documents that
described the change as it was written rather than as it was built.

**A scheduling command carried the day the screen was opened on.** The task
detail resolved "today" when it was composed and the payload of the command
kept that date, so a detail that stayed open across the local midnight wrote
yesterday's date, and "schedule for tomorrow" wrote today. The payload of a
scheduling command is now the day the command *means* (`ScheduleDay.Today`,
`ScheduleDay.Tomorrow`), and the date is resolved from the injected `Clock`
and the app's own `TimeZoneProvider` — through the project's
`todayAt(clock, zone)` — at the moment the command runs. The write still goes
through the coordinator's own `TaskDetailIntent.Domain.SetSchedule`, and no
second time source was introduced.

**The palette handed the focus back under a sheet it had opened.** The three
commands that open a field or a sheet own the focus while that surface is up,
so they declare `takesFocus`: `task.title.edit`, `task.schedule.open` and
`task.priority.open`. The palette runs such a command before it closes and
hands nothing back. `navigates` was not faked to get the same effect, and the
commands that do not own the focus — and a palette dismissed without a
command — still get the focus restored.

## What the review checked

- The command model is unchanged: the `CommandKey` instance is the identity,
  the `CommandId` is the name, and the dispatcher resolves by the key. A
  lookup by name would run the handler of the other command, and the two
  commands that carry the same id are two commands.
- No ID-based dispatch, no bespoke keymap matcher, no new dependency, Gradle
  module or version, no change to the Android behaviour, and no Desktop code
  moved into `commonMain`.
- The new tests are behavioural and deterministic: the zone is pinned, the
  clock is a fake, and the waits are bounded.
- The documents match the implementation: the design no longer says that an
  adapter hands over a command id, the fallback of the focus is the menu
  button of the shell and not the content of the screen, and the menu rows
  the proposal names are the rows the window menu shows.
- The rule of the hand-back is stated once and is the rule the code follows:
  the focus goes back to the captured control when the palette is dismissed
  or when the command that ran neither took the focus for itself nor
  navigated.

## Findings

The fourth pass returned one blocking finding — the wait of the scheduling
test ran on the harness's virtual clock, so it could pass or fail on the
virtual clock rather than on the write — and three items about the documents.
The next follow-up answers all four: the wait runs on a real dispatcher now,
and the three sentences of the documents say what the code says.

The seventh pass returned a pass with two items to fix and two niceties: the
proposal named the navigation but not the command that takes the focus for
itself, the requirement REQ-CMD-005 said "without navigating" where it had to
say "without running a command that takes the focus for itself and without
navigating", and the table of the shortcuts had no column for the focus. The
follow-up answered all of them.

The eighth pass returned a pass with one item to fix and one nicety: the
sentence of the hand-back in `docs/architecture/desktop-commands.md` said that
a command that leaves the person on the same screen gives the focus back,
which is wrong for the commands that open a field or a sheet — they stay on
the same screen and take the focus for themselves — and the order of the two
exceptions in the proposal could be read as ambiguous for a command that both
takes the focus and navigates. The last follow-up answers the item: the
sentence now reads "a command that neither takes the focus for itself nor
navigates", which is what `runPaletteCommand` does. The order of the two
exceptions in the proposal is left as it is: the focus exception is already
named first, which is the precedence the code has.

No blocking finding remains. What is left is a nicety:

- **[nit] The message of the "schedule for today" test reads the same whether
  the command wrote the wrong day or wrote nothing.** The stale date and the
  unchanged date are the same value, so the poll cannot tell the two apart.
  The test fails in both cases and never passes falsely; only the wording of
  the failure is less exact than it could be.

## The facts about the reviewed commit

The digest above is over the contract of the change — `proposal.md` and the
spec deltas under `specs/` — as `contract_documents()` of
`scripts/src/sgate/gatekit/verdicts.py` lists them: each document contributes
its path relative to the change directory, a newline and its bytes, in the
order the function returns them.

## Verdict

Pass. The two defects are fixed without a change of the command model, the
new tests reproduce them, the documents say what the code says, and the two
items that are left are a wording of a failure message and the order of the two
exceptions in the proposal — the second of which the review read as
acceptable and left as it is.
