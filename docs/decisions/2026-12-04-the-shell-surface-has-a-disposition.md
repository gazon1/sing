---
title: The shell surface has a disposition
status: accepted
date: 2026-12-04
tags: [tooling, ci, gates]
---

# The shell surface has a disposition

## Context

Issue #3355 asked for repository-owned Bash to shrink to "the smallest practical
amount": no policy, no registries, no parsing, no orchestration in shell; Python
for repository automation that needs logic and tests; Gradle, hk, mise and GitHub
Actions owning what they are good at; and **every retained shell file stating why
it cannot be deleted**.

The audit named three offenders: `scripts/ci/static-gates.sh` (905 lines, a
generated gate registry), `scripts/ci/preflight-gate-tools.sh` (192 lines of
discovery and diagnostics) and `.githooks/pre-push` (~75 KB of push-tree
selection, environment handling, dispatch and fallback logic). `static-gates.sh`
was already deleted with the gate-runner retirement (#3351).

The other half of the request is harder to satisfy by editing: a list of shell
files that are each *individually* defensible. `gw` sets a private Gradle home;
`check.sh` picks a profile; `scripts/doctor.sh` diagnoses a machine. None of
them is large enough to look like the problem, and all of them add up to a
surface where "is this allowed?" has no answer you can look up.

## Idea

Two moves, in that order.

1. **Delete and de-glue first.** The wrappers around CLI tools are not a policy
   problem, they are a file-count problem: `check-doc-links.sh`,
   `check-actionlint.sh`, `check-yaml-syntax.sh`, `print-test-failures.sh`,
   `refresh-decisions-digest.sh` all disappear because their callers can invoke
   the tool directly.
2. **Migrate only what is policy.** `preflight-gate-tools.sh`,
   `check-detekt-registrations.sh` and the pre-push hook keep their behaviour but
   move to Python, because their behaviour *is* a set of rules that deserve unit
   tests.

And then, so that the answer to "may this file exist?" is not a reviewer's
memory: **every tracked shell entrypoint gets a disposition and an owner, in a
document, enforced by a gate.**

## Decision

- **Inventory.** `docs/architecture/shell-inventory.md` lists every tracked shell
  entrypoint — `*.sh` and suffix-less files with a bash shebang — with a
  disposition (`DELETE`, `DIRECT`, `MIGRATE`, `KEEP`, `OUT OF SCOPE`), an
  owner surface, and the reason it is retained or the place it went.
- **Gate.** `scripts/check-shell-inventory.py` fails when a tracked shell
  entrypoint is not named in the inventory, directly or through an ancestor
  directory. Registered in `hk.pkl` and as a step in the CI `static` job.
  A new shell file cannot land undocumented.
- **Resolved in this change:** the pre-push hook, `check-detekt-registrations`
  and `preflight-gate-tools` migrated to Python; the five thin wrappers deleted
  or replaced by direct invocations.
- **Deferred, not forgotten.** The remaining large shell files
  (`doctor.sh`, `setup-worktree.sh`, `gradle-slot.sh`, `git-layout.sh`,
  the `gw`/`sg`/`rm`/`wait-for` entrypoints and their neighbours) are marked
  `MIGRATE (deferred)` with an owner, and tracked one-file-per-change in #3370.
  Translating them in this change would have produced a diff nobody could read
  and a review that checked nothing.
- **The pre-push selection contract did not change.** Which files a push
  validates is the same. Only the implementation moved. #3286 is where the
  selection itself is discussed.

## Rationale

- **The gate is the point, not the document.** A document drifts; a document with
  a gate in front of it does not. Five lines of `git ls-files` plus a lookup is
  the cheapest thing that makes the inventory true on every commit.
- **Deletion beats translation.** Six of the eight resolved entrypoints were
  wrappers whose only content was a command line. Porting them to Python would
  have created five more files with five more test suites, all of them testing
  that `subprocess.run` works.
- **Migration is for policy.** `check-detekt-registrations.sh` encodes six
  registry invariants; `preflight-gate-tools.sh` encodes a diagnostic contract.
  Those are the kind of thing that deserves a unit test per rule. The pre-push
  hook is orchestration, but the orchestration was *duplicating* the Python gate
  registry under `scripts/src/sgate/` — so the fix was to delete the duplicate,
  not to re-implement it.
- **The actionlint wrapper earned its existence and lost it anyway.** The audit
  note was right that actionlint silently skips shell analysis when the
  shellcheck binary is absent. That behaviour is preserved by the direct command
  (`-shellcheck="$(command -v shellcheck)"`) plus an explicit guard that fails
  when shellcheck is missing — the guard is the part the wrapper actually
  contributed.
- **Deferral with a name is honest; silence is not.** The remaining shell files
  are real work with real risks (worktree setup, Gradle home creation, daemon
  control). Naming them, owning them and filing #3370 keeps the claim "the shell
  surface has a disposition" true without pretending the work is done.

## Consequences

- **The shell surface is now enumerable and checkable.** 59 tracked shell
  entrypoints before this change, 51 after; every one of the 51 is either listed
  in the inventory or explicitly out of scope.
- **Bash policy now lives in one place.** The gate list, the verdict and the
  ratchet were already Python; the Bash layers that shadowed them are gone.
- **New shell is a gate failure, not a review comment.** The cost of adding one
  is now a line in the inventory with a reason.
- **The remaining shell files are known debt, not hidden debt.** #3370 owns them,
  one file per change.
- **The pre-push hook is now unit-tested.** 60 tests cover argument handling,
  environment isolation, touched-file selection, gate-suite scope and error
  propagation; the shell version had none.

## Links

- Issue #3355 — the shell-surface work
- Issue #3370 — the deferred migrations, one file per change
- Issue #3286 — affected-test selection, discussed separately
- `docs/architecture/shell-inventory.md` — the inventory
- `scripts/check-shell-inventory.py` — the gate
- `scripts/pre-push-hook.py` — the migrated pre-push hook
- `scripts/check-detekt-registrations.py`, `scripts/ci/preflight-gate-tools.py` — the migrated diagnostics
- `docs/architecture/registering-a-gate.md` — how a gate is declared
