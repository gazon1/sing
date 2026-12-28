---
change: desktop-app-commands-and-command-palette
verdict: pass
date: 2026-12-28
pr: https://github.com/gazon1/sing/pull/4047
reviewed: 6a6cf81872a7155863b1fd1c75f45a7c1840d9a7
documents: sha256:5f93abd0acfad139912afe98ab5851fcb72f4beae1101861406f61f286c63fda
---

## What was reviewed

This verdict re-issues the review of the change on the tree of
`6a6cf81872a7155863b1fd1c75f45a7c1840d9a7`. The earlier verdict named
`46b1455db69f`, fourteen commits behind, and the contract of the change moved
after it, so it said nothing about the code that is on the branch now. The
commit that carries this verdict touches this file only; the code it speaks
about is the code of the reviewed commit.

The review was read-only. Two independent passes read the change: one read the
command model and the adapters — `core/commands/` (`CommandKey`, `CommandId`,
`CommandAction`, `CommandEntry`, `CommandDispatcher`, `CommandScope`), the
Desktop keymap adapter (`DesktopKeymap`, `DesktopKeymapBindings`), the command
palette, the window menu seam and the tests that cover them; one read the same
tree from the outside — the ADR
`docs/decisions/2026-12-27-the-command-model-is-one-thing-with-many-adapters.md`,
the spec delta of the change, and the CI runs of the reviewed commit.

Neither pass changed the repository, and neither ran Gradle: the machine was
loaded, so the review says nothing about the test run. The test run is a
separate fact — the CI run of the reviewed commit is green, and the runs that
were made locally are listed in the pull request.

## What the review is about

The change makes one command model with many adapters, and the identity of a
command is the `CommandKey` instance, not the string `CommandId` it carries.
The review checked that this identity survives every adapter:

- `CommandEntry` keeps the `CommandKey` and carries neither the payload nor
  the handler into the UI projection;
- the dispatcher looks a command up by the key itself, and the ID-based lookup
  and the ID-based execution are gone;
- the palette passes the key to the shell, and the shell runs that key through
  the same dispatcher, which asks the availability again before the handler
  runs;
- the keymap bindings are indexed by the key, and every key instance gets its
  own internal `ActionId`, stable for the life of the `DesktopKeymap` and never
  derived from the name of the command;
- the configuration of the keymap and the map from the internal action token to
  the key are replaced together, so a rejected configuration leaves the
  previous working pair in place and a token of a replaced configuration never
  dispatches;
- the window menu looks its shortcut labels up by the key.

## Findings

No blocking finding. The findings that are not blocking are:

- **[nit] A token of a withdrawn command stays in the map.** The keymap keeps
  the token of a key whose publisher left the scope, so a key pressed after the
  withdrawal resolves to that token; the dispatcher finds no action for the key
  any more and runs nothing. The behaviour is right — nothing runs — and the
  stale entry is a leftover rather than a defect.
- **[nit] The scope holder keeps the actions by key in a map.** The screen
  publishes and withdraws through the same path, so the entry is replaced or
  removed; the identity semantics of the map are what make two commands of the
  same name two commands.

The earlier passes of this change left three items open, and this review
carried them:

- the opt-in declaration of keyboard ownership outside the task screen is
  outside the scope of this change;
- `Ctrl+Q` is resolved by the keymap rather than by a window-level adapter,
  while three documents describe it as the window's own; the documents and the
  code disagree, and the code is the one that was reviewed here;
- the sentence in `docs/architecture/desktop-commands.md` about a collision
  said the opposite of what the code does — the screen on top wins. It is
  corrected in `b516a0985ab`.

## The facts about the reviewed commit

The CI run of `6a6cf81872a7155863b1fd1c75f45a7c1840d9a7` is green: the `CI`
workflow (run `52325624003`) finished with `CI gate`, `JVM tests`,
`Affected tests`, `Static gates`, `Toolchain build` and the Android jobs
successful, the `easement` workflow (run `52325624002`) finished successful,
and `autofix.ci` (run `52325623875`) finished successful.

The digest above is over the contract of the change — `proposal.md` and the
spec deltas under `specs/` — as `contract_documents()` of
`scripts/src/sgate/gatekit/verdicts.py` lists them: each document contributes
its path relative to the change directory, a newline and its bytes, in the
order the function returns them.

## Verdict

Pass. The identity of a command survives every adapter of this change on the
reviewed tree, and the findings that remain are a leftover and two items that
belong to other changes.
