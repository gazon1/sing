---
title: "Worktree-scoped Git config hooks replace shared core.hooksPath"
date: 2026-11-30
tags: [git, hooks, worktree, tooling, hk]
status: accepted
supersedes: 2026-10-19-core-hookspath-absolute-only
---

## Context

The repository declares `pre-commit`, `post-checkout`, and `post-merge` workflows in `hk.pkl`, but hook installation still used `just setup-hooks` to write a shared `core.hooksPath` (absolute or relative) into Git config. That duplicated hook management and conflicted with worktree isolation: a shared absolute `core.hooksPath` made every worktree run another checkout's hooks, and `hk install` was not worktree-safe in the pinned hk 1.23.0 / tested 2.14.0 configurations.

Git 2.54 introduced repository-local config hooks (`hook.<name>.command` + `hook.<name>.event`) in `config.worktree` when `extensions.worktreeConfig=true`. Git appends hook arguments to the configured command; hook stdin is preserved. This repository requires Git >= 2.54 for hook installation and enforces the minimum in `just setup-hooks` and `scripts/check-hooks-path.py`.

## Idea

1. **Keep shared `core.hooksPath=.githooks`.** Simple, but one shared config value still couples worktrees and the old absolute-path defect reappears when a path is absolute.
2. **Use `hk install` per worktree.** hk 1.23.0 failed in linked worktrees (`.git` file / gitdir hooks path error). hk 2.14.0 config install wrote to shared config in a worktree test and generated a `--from-hook` pre-commit command incompatible with its `run pre-commit` CLI.
3. **Install Git config hooks in each worktree's `config.worktree`.** Repo-local, worktree-scoped, no shared hooksPath, no global git config. Hooks run through the repository's existing `.githooks/` scripts and hk/task machinery.

## Decision

Install required hooks as worktree-scoped Git config hooks in each checkout's own `config.worktree`:

- `extensions.worktreeConfig=true` in shared config (inert switch).
- `hook.hk-pre-commit.command = bash .githooks/pre-commit`, event `pre-commit`.
- `hook.hk-post-checkout.command = bash .githooks/post-checkout`, event `post-checkout`.
- `hook.hk-post-merge.command = bash .githooks/post-merge`, event `post-merge`.
- `hook.hk-pre-push.command = bash .githooks/pre-push`, event `pre-push`.

`.githooks/pre-push` remains the specialized hook: it consumes pushed-ref stdin and evaluates pushed commit trees via temporary worktrees. `post-checkout` and `post-merge` wrappers invoke their task scripts directly, preserving git hook arguments; hk 1.23.0 did not forward hook args through `hk run post-*` in experiments.

`just setup-hooks` installs this worktree-scoped config, removes obsolete shared `core.hooksPath=.githooks` or the checkout's own `.githooks` path, and keeps SSH keepalive setup as separate shared-config behavior. `scripts/doctor.sh --fix`, `scripts/setup-worktree.sh`, and checkout invariants were updated to the same model.

### The migration is fail-closed, and it prepares every worktree

`extensions.worktreeConfig` is repo-wide: the moment it is on, every worktree reads `core.bare` from its OWN `config.worktree`. A worktree whose file does not say `core.bare = false` falls back to the shared value — and where the shared value says `true`, that worktree becomes a bare repository and `git status`, `git add` and `git commit` refuse there, while the checkout that switched the extension on still looks fine.

So the migration, in every place that performs it (`just setup-hooks`, `scripts/setup-worktree.sh`, `scripts/doctor.sh --fix`):

- writes `core.bare = false` into the config file of EVERY worktree — this one, every linked one, and the PRIMARY one — BEFORE the switch is switched on;
- READS those files before it writes into them, and refuses a file that holds a boolean Git cannot read: the write repairs the value it writes, but it cannot repair the booleans BESIDE it, and the switch would be turned on over a worktree that Git refuses to start in;
- is FAIL-CLOSED: a worktree whose config file refuses the write keeps the switch off, and the migration names the file it could not write. A repair that leaves the switch on anyway is a repair that breaks the worktrees it did not prepare;
- refuses to write `core.bare = false` into the main entry of a BARE repository: that file is the common dir's own `config.worktree`, and the write would un-bare the repository for every worktree at once;
- refuses when the main entry of the repository cannot be identified from where it runs: nothing is written, the switch stays off, and the operator is told where to run it instead.

The primary worktree is the work tree the repository was cloned into, and its own config file is the common dir's `config.worktree` — the same file the bare repository's own main entry would use. The two are told apart by the SHAPE of the tree and by ONE record the repository keeps of how it was created:

- the SHAPE of the tree: the main entry is a work tree if some directory's own `.git` entry names the common dir. A bare repository that stands on its own has no such directory — the common dir IS the repository directory, and the directory above it holds no `.git` at all. This is a structural fact, it is visible from a linked worktree of the repository as well, and it depends on no config value;
- `core.logallrefupdates`: Git writes this key when it creates a repository WITH a work tree (`git init`, `git clone`, `git init --separate-git-dir`) and does NOT write it for a repository created without one (`git init --bare`, `git clone --bare`, `git clone --mirror` — measured on git 2.56). It writes it as the boolean true. The key is the repository's own record of what it was created as, and it survives the corruption this migration repairs: a checkout whose `core.bare` was set to `true` by hand still records it.

BOTH are needed, and the reason for each is different. The record alone is not enough: reflogs are a SETTING, and an operator can switch them on in a bare repository — such a repository then records them exactly like a checkout does, while it still has no work tree. A migration that repairs on the record alone writes `core.bare = false` into the bare repository's own main entry, and un-bares it for every worktree at once. So a repository is repaired only where the record says there IS a work tree AND the shape of the tree shows one.

The shape alone is not enough either, and the case where it is not is named rather than glossed over: a bare repository that IS the `.git` directory of a directory looks exactly like a checkout — the directory holds the `.git` entry that names the common dir, and nothing in the files tells the two apart. There the record decides, and a bare repository behind a `.git` whose operator switched reflogs on is read as a checkout with a broken flag. That is the residual risk of this migration, and it is locked down by a test.

That residual risk is ACCEPTED, with its blast radius and its undo named. The write lands in the common dir's own `config.worktree` — the bare repository's own main entry — and once the switch is on, that key decides the main entry's flag for EVERY worktree of the repository at once, and nothing in the tree reports it (measured on git 2.56: with `extensions.worktreeConfig` on, a `core.bare = false` in the common dir's `config.worktree` makes the main entry answer `false` to `git rev-parse --is-bare-repository`). The undo is one line — `git config --file <common dir>/config.worktree --unset core.bare` — and the repository is bare again for every worktree of it (measured on git 2.56).

It is accepted rather than refused because refusing it would refuse the ordinary repair of a checkout whose `core.bare` was set to true by hand — the case this migration exists for — and because the two layouts cannot be told apart from the files at all: a directory that holds a `.git` and a checkout look the same, and neither of them records which it is.

So a repository that claims to be bare, records reflogs AND shows a work tree in the shape of the tree is a checkout with a broken flag, and the migration repairs it. A repository that claims to be bare and records NO reflogs says nothing about how it was created, so nothing is prepared for its main entry and it is left alone.

A repository that claims to be bare, records reflogs, and shows NO work tree is neither of those: its main entry cannot be identified from where the migration runs. Two layouts look exactly the same from a linked worktree of it:

- the bare repository stands on its own, and the caller is in a linked worktree of it — the main entry is the repository itself;
- the repository was created with a separate git dir (`git init --separate-git-dir`), and the caller is in a linked worktree of it — the main entry is a CHECKOUT somewhere else, whose path git records NOWHERE: measured on git 2.56, that layout gets no `core.worktree`, and `git worktree list --porcelain` names the GIT DIR as the main worktree in it and in the bare repository's layout alike.

So the main entry's status there is UNKNOWN, and the migration REFUSES: it writes nothing, it does not switch the repo-wide extension on, and it tells the operator to run it in the repository's own main entry — the checkout it was created in, or the bare repository's own directory — or to fix `core.bare` by hand. The write that would tell the two layouts apart is the destructive one — `core.bare = false` into the common dir's `config.worktree`, which is BOTH the primary's own config file and the bare repository's own main entry: it repairs a checkout in one reading and un-bares a repository in the other, so it is not written on a guess. `config/git-layout.sh` resolves that fact (`GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE`, `GIT_LAYOUT_PRIMARY_WORKTREE_ROOT`) without asking Git, so a checkout Git already considers bare still resolves.

What is read is the VALUE of `core.logallrefupdates`, not the presence of the key. A repository that records NO reflogs — the key absent, or set to `false` by hand — says nothing about how it was created, and a bare repository whose operator switched reflogs OFF must not be read as a checkout because of it: the write that would follow lands in the bare repository's own main entry and un-bares the repository for every worktree at once.

The value `always` says the same thing as `true`. Git compares that string itself, outside the boolean set, so a repository configured with it works — while `git config --type=bool` refuses to read the very same file ("bad boolean config value"). A reader that uses the boolean converter alone turns a repository that records reflogs into one that records none, and that is the difference between repairing a checkout and leaving a bare repository alone. So the raw value is read, and the one string Git compares outside the boolean set counts as "records reflogs".

The INDEX of the main entry is NOT evidence. A bare repository can have one — a `git add` run against it with a work tree points at writes the index into it — and a checkout that was initialized and never staged anything has none. A migration that repairs on the index un-bares a bare repository, and the write lands in the bare repository's own main entry, where it affects every worktree at once. The repair is therefore made ONLY on positive evidence.

And "not on positive evidence" is not ONE answer but three, because the three cases are different facts and not one absence of a fact:

- the record says there IS a work tree and the shape of the tree agrees: the "bare" claim is a corrupted flag, and the migration REPAIRS it;
- the record says NOTHING — the key absent, or `false` by hand: the main entry is left ALONE, and nothing is prepared for it, so the migration leaves no half-done work behind;
- the main entry cannot be IDENTIFIED at all — the record says there is a work tree, and no work tree of the repository is visible from where the migration runs: the migration REFUSES. It writes nothing, it does not switch the repo-wide extension on, and it tells the operator where to run it instead. The write that would tell the two apart is the destructive one, so it is not written on a guess.

A value Git cannot read at all is not an answer either. Git itself refuses to start in a repository whose `core.bare` is not a boolean it can read ("fatal: bad boolean config value"), so the migration REFUSES there as well and writes nothing: a guess made about a repository Git cannot read is how a bare repository gets un-bared for every worktree at once.

The bare flag is validated in EVERY layout, not only in the branch that reads it: the bare repository's own main entry holds the very file the migration is about to write into, so a `core.bare` that Git cannot read is refused there too, and nothing is written into a repository Git itself refuses to start in.

The same is true of the reflog record, and it is validated in EVERY layout as well. A `core.logallrefupdates` that Git cannot read is not the absence of a record — it is a record that cannot be READ, and the difference decides whether a checkout is repaired or a bare repository is left alone. So the migration refuses there as well, names the value that has to be fixed, and writes nothing. (Git itself tolerates such a value in this key; the refusal is the migration's own — it will not decide about a record it cannot read.)

The record is not read only where the bare flag is the discriminator. Git reads `core.logallrefupdates` ITSELF whenever it writes a reflog, and a value it cannot read makes those commands fail ("fatal: bad boolean config value" — measured on git 2.56: `git commit` in such a repository fails, while `git status` still passes). So an ordinary checkout — one whose shared config says `core.bare = false` — is refused for an unreadable record as well. A validation that only ran in the branch that needs the record would let that repository through: the record is not the discriminator there, and the value would have slipped past unnoticed.

The PER-WORKTREE files are validated the same way, and for the same reason. Once the switch is on, Git reads every worktree's own `config.worktree` — and it refuses to start in a worktree whose file holds a boolean it cannot read (measured on git 2.56: a worktree whose `config.worktree` holds `core.logallrefupdates = bogus` fails every command that reads that key, `git commit` among them). Until the switch is on, those files are INERT — so such a value is not a broken repository yet: it is one the MIGRATION would break, by switching the repo-wide extension on. And the write that repairs the value the migration writes — `core.bare = false` — cannot repair the other booleans in the same file (measured: `git config --file <file> core.bare false` replaces a broken `core.bare` and leaves a broken `core.logallrefupdates` beside it, and the write succeeds).

So the per-worktree files are read BEFORE the first write, in the ONE place all three implementations read them from, and a file that holds a value Git cannot read stops the migration there: nothing is written, the switch stays off, and the operator is told which value has to be fixed. The keys read are the ones this tooling acts on — `core.bare`, `core.logallrefupdates` and `extensions.worktreeConfig` — and `core.logallrefupdates = always`, the one string Git compares outside the boolean set, is a value Git ACCEPTS: it is not a broken config, and a reader that used the boolean converter alone would refuse a repository that works.

### One order in all three implementations, and the switch goes on LAST

The three implementations agree on one order: every worktree's `core.bare = false` is written first, then the obsolete `core.hooksPath` values are removed — this worktree's own and the shared one — then this worktree's hook entries are written, and `extensions.worktreeConfig` goes on LAST.

The switch sits where it sits because of WHAT IT MAKES VISIBLE. Until the switch is on, the per-worktree config is INERT — Git does not read `config.worktree` at all — so the hook entries written before it are not the ones Git runs yet.

And a checkout that has BOTH the old hooks path and the new entries runs its hooks TWICE: git runs the configured hook first and the hook in the hooks directory last (git-hook(1), git 2.54+; measured on git 2.56 — the pre-commit hook of such a checkout runs twice). So the paths have to be gone before the switch goes on — and the switch is the last write, because the switch is what makes the new entries visible.

The paths go before the ENTRIES, and not only before the switch. The reason is the same case with the switch ALREADY on: while the extension is off, an entry written into the per-worktree config is inert — but with the extension on, the very same entry is LIVE, and a live entry next to the old hooks path runs the hook twice. So an implementation that wrote the entries first left a checkout that ran its hooks twice for as long as the old path was there — and a removal that failed afterwards left that double run behind, because the migration had already written the entries. The order is therefore the same in BOTH cases: the paths, then the entries, then the switch.

That leaves a window between the removals and the switch, and the window is handled rather than hoped away: the removed values are kept, and a switch that cannot be written PUTS THEM BACK. So the state the three leave behind when the switch cannot be written is the state they found: the hook entries are in the worktree's own config and stay inert, the switch is off, the obsolete hooks path is back in place, and the checkout keeps running the hooks it ran before. A checkout whose old hooks are gone and whose new hooks are invisible would run NO hooks at all — that is worse than running them twice, and it is what the rollback prevents. Inside the window itself the checkout runs no hooks: the old path is gone, and the new entries are not written yet. The switch being on does not fill the window — it makes the config hooks that ALREADY EXIST live, not entries that have yet to be written. So a checkout that had no config hooks before the migration runs no hooks during the window, and a checkout that had them keeps running them. The window is the price of an order that never runs a hook twice, and it is bounded by a rollback on every failure inside it.

The hook entries are made REVERSIBLE before anything is taken away: the values they are about to overwrite are recorded while the checkout still holds them, so an entry that was not there before can be taken away again, and one that was there can be put back with the values it had — ALL of them, because a hook key can hold several values (`hook.<name>.event` is a multi-valued key) and a rollback that kept only the last one would drop the other registrations. That matters because the entries are written LAST of the two — with the extension already on, a half-written entry is LIVE, and a live entry next to the old hooks path runs the hook twice. An entry that cannot be written is therefore taken away again, and the removed paths are put back, so the checkout is left the way it was found.

The paths are put back ONLY when the entries really are back: a checkout whose entries could not be restored and whose old hooks path is back would run its hook twice for as long as the old path is there. So a rollback that could not restore the entries leaves the paths away, the checkout runs no hooks, and the operator is told so in those words.

The rollback covers the failures the migration HANDLES — a command that refuses the write. It is not a transaction: a process killed between the removal and the entry installation leaves the checkout without hooks, and nothing puts the path back. There is no journal and no signal handler, so a migration that is interrupted has to be run again.

A removal that did not happen stops the migration BEFORE the entries are written: the old path is then still in place, the old hooks keep running, and no entry is written next to it. So a checkout never has the old path and the new entries visible at the same time, and it never has neither.

The rollback is CHECKED as well: a config file that refuses the write leaves the checkout without hooks, and the doctor says so in those words instead of reporting a repair that did not happen.

The three used to disagree about that order — the doctor and the recipe wrote the switch FIRST, the script wrote it last, and the script prepared the OTHER worktrees after it had already installed its own hooks — so the same failure left three different states behind. A new implementation of the migration has to keep this order.

The two cases are IDENTICAL on disk: `git init` and `git init --bare` write the same files into the same places, so what tells them apart is the SHAPE of the tree and the config. The residual risk is therefore named: a bare repository that IS the `.git` directory of a directory is indistinguishable from a checkout, and one whose operator switched reflogs on is read as a checkout with a broken flag, and its main entry is prepared. A bare repository that stands on its own is told from a checkout by the shape of the tree — and where the shape tells the two apart, the migration leaves it alone: it records no reflogs, so nothing is prepared for its main entry and its bare flag survives. Where the shape CANNOT tell them apart — the caller stands in a linked worktree of it — the migration refuses instead of preparing anything.

Both readings are locked down by tests: a bare repository with reflogs switched off keeps its bare flag through a migration run from its own main entry, and through a migration run from a linked worktree of it — and a bare repository whose operator switched reflogs ON keeps its bare flag too, because a migration run from a linked worktree of it REFUSES: nothing is written, the switch stays off, and the bare flag is untouched.

### Every config the migration touches is read with Git's own parser

The migration reads the shared config and every per-worktree config file with `git config --file <path>`, never with a hand-written parser. `git config --file` resolves no repository, reads no global and no system config, and works in a checkout Git already considers bare — the checkout the migration exists for. What it buys is Git's OWN reading of a config file: the LAST value of a repeated key, a key written without a value is the boolean true, and `yes`, `on` and `1` are true as well. A parser that disagrees with Git about any of that is a migration that acts on a different repository than the one Git sees.

### An absolute shared `core.hooksPath` is removed, not only a recognised one

The old installation wrote an ABSOLUTE path into the shared config: the canonical checkout's `.githooks` (or its `.git/hooks`), resolved to a real path. A migration that only knows its own checkout does not recognise that value, so it survived the migration — and the gate rejects EVERY absolute shared hooksPath, so the migration that was supposed to repair the checkout did not.

So the migration removes an absolute shared `core.hooksPath` whatever it names, and removes the relative `.githooks` as the obsolete value it is. A relative value that is neither is left alone. The removed value is printed, so a value that was somebody's own can be restored.

The removal is CHECKED, in all three implementations (`just setup-hooks`, `scripts/setup-worktree.sh`, `scripts/doctor.sh --fix`). `git config --unset-all` answers 5 when the key is not there — that is the state the migration wants — and 255 when the file refuses the write. The second answer used to be swallowed (`2>/dev/null || true`), and the migration reported success while the old absolute path was still in place: every worktree of the repository kept running another checkout's hooks, and the gate kept rejecting every absolute shared hooksPath. So the key is removed, the file is read back, and a removal that did not happen names the file that refused it and fails.

The same key in a WORKTREE's own config is a defect for the same reason, and there it is worse: git runs the hooks of the path it names, so the worktree config hooks never run at all — while the checkout looks healthy and reports its hooks as installed. The gate says so (`scripts/check-hooks-path.py`), and the doctor says so too: a gate and a doctor that disagree about the same key are two policies.

The switch `extensions.worktreeConfig` is read the way Git reads it — "yes", "on" and "1" are the boolean true — before it is written. A repository that already has the switch on is not written to again, so a shared config that refuses writes is not a failure there, and a repair does not report a failure that did not happen.

The same rule governs the READ side: the doctor and both gates read the switch with Git's own conversion too. The switch is a boolean for Git, so a repository whose switch is written in another spelling is switched ON — and a raw `--get` answers "true" for one spelling only, and reports a repository that works as broken.

A switch whose value Git cannot read is NOT read as "off". Git refuses to start in such a repository ("fatal: bad boolean config value"), and the difference between "not switched on" and "not readable" is the difference between a repository to install hooks in and a repository to report. So the doctor and the gates report the broken value — and they name it in Git's OWN words, because the operator has to fix that value by hand: "bad boolean config value 'bogus' for 'extensions.worktreeconfig'" says what has to change and what it is called.

The read is per FILE and per KEY, and it stays that way on purpose. `git config --file <path> --type=bool --get <key>` converts only the key that was asked for, so a broken boolean in ANOTHER key of the same file does not hide this one (measured on git 2.56). The `--file` form is used for THREE reasons, and none of them is that Git would refuse more than it does: it resolves NO repository, so it works in a checkout Git already considers bare — the checkout this migration exists for; it reads NO global and NO system config, which are none of the migration's business; and it reads EXACTLY ONE file, the file the migration writes into. The price of the narrower scope is named here: a boolean key that the migration does not read, and that Git cannot read either, is a repository Git itself refuses to start in, and the migration does not diagnose it — it reads the keys it acts on (`extensions.worktreeConfig`, `core.bare`, `core.logallrefupdates`) in the shared config AND in every per-worktree config file it writes into, and acts on what it read.

## Rationale

Config hooks give worktree-local hook installation without hk install's worktree incompatibilities and without shared `core.hooksPath` coupling. Keeping hook scripts in `.githooks/` preserves existing hook behavior and makes the pre-push stdin/ref semantics explicit. SSH keepalive remains separate because it is connection hardening, not hook installation.

## Consequences

- Hook installation is per worktree: fresh clone and linked worktrees must run `just setup-hooks` / `scripts/setup-worktree.sh`.
- `core.hooksPath` is obsolete for this model; shared absolute hooksPath is a defect and is removed by the migration, and shared `.githooks` hooksPath is removed by setup.
- `check-hooks-path.py` is now a blocking gate that validates required hooks in `config.worktree`; it skips in CI where worktree hooks are not installed.
- `check-checkout-invariants.py` validates worktree hook installation outside CI and still rejects shared absolute hooksPath.
- Pre-push behavior remains in `.githooks/pre-push`; do not route pushed-ref stdin through a wrapper that loses stdin/args semantics.
- Post-checkout/post-merge task scripts receive git hook args directly; do not reintroduce `hk run post-* "$@"` unless hk forwards args.
- The main entry of a bare repository is told from a checkout with a broken bare flag by the SHAPE of the tree — a directory whose own `.git` entry names the common dir — AND by the repository's own record of how it was created (`core.logallrefupdates`). A bare repository that stands on its own has no work tree in the shape of the tree, so it is left alone when it records no reflogs, and the migration cannot un-bare it through a linked worktree of it. The one case the shape cannot tell is a bare repository behind a `.git`, where a repository with reflogs switched on is still read as a checkout. The record is read as a VALUE: "always" counts as recording reflogs, and the index is not evidence at all. The repair is made only on positive evidence, and the cases that are NOT positive evidence are different from each other: a repository whose record says nothing is left alone, a main entry that cannot be identified is refused outright rather than guessed about, and a repository whose `core.bare` Git cannot read is refused too.
- The per-worktree config files are validated like the shared one, and BEFORE the first write: a file that holds a boolean Git cannot read stops the migration — nothing is written, the switch stays off, and the value that has to be fixed is named in Git's own words. The price of that refusal is named too: the write repairs the `core.bare` it writes, but it cannot repair the booleans beside it, so a file with a broken `core.logallrefupdates` is refused rather than prepared.
- The shared config's reflog record is validated in EVERY layout, not only where the bare flag is the discriminator: Git reads `core.logallrefupdates` itself whenever it writes a reflog, so an ordinary checkout whose shared config holds a value Git cannot read is refused as well. The price of that refusal is named: the record is also the discriminator between a checkout and a bare repository, and a repository that cannot state it is one this migration does not decide about.
- A migration run from a place where the main entry cannot be identified REFUSES: a bare repository whose operator switched reflogs on and a checkout created with a separate git dir look the same from a linked worktree of it, and the write that would tell them apart is the one that un-bares a bare repository for every worktree at once. So nothing is written, the switch stays off, and the operator is told to run the migration in the repository's own main entry. The price of that refusal is named: a checkout with a separate git dir cannot be prepared from a linked worktree of it — it has to be prepared where it lives.
- The removal of an obsolete `core.hooksPath` is checked in all three implementations: a shared config that refuses the write is named, and the migration fails instead of reporting a success it did not achieve.
- The switch is written by all three implementations in ONE order — the bare flags, then the removal of the obsolete hooks paths, then the hook entries, and `extensions.worktreeConfig` LAST. The switch goes on after the entries because it is what makes them visible, and a checkout that has both the old hooks path and the new entries runs its hooks twice. The entries go after the removals because with the extension ALREADY on they are live at once — writing them first left a checkout running its hooks twice until the old path was gone, and left the double run behind when a removal failed. The three used to disagree about that order, and the same failure left three different states behind; they now leave the same one: the hooks are written but inert, the switch is off, the old hooks path is back in place — a switch that cannot be written PUTS THE REMOVED PATHS BACK, so the checkout keeps running the hooks it ran before — and the failure is reported. A removal that did not happen stops the migration before the entries are written, so a checkout never has the old path and the new entries visible at the same time, and never has neither. An entry that cannot be written is taken away again and the paths are put back. A new implementation of the migration has to keep that order.
- `extensions.worktreeConfig` is read as the boolean Git reads it, in the doctor and in both gates; a value Git cannot read is reported as a broken value — named in Git's own words — and never read as a switch that is off.

## Links

- #3261
- `justfile` (`setup-hooks`)
- `scripts/check-hooks-path.py`
- `scripts/check-checkout-invariants.py`
- `scripts/doctor.sh`
- `scripts/setup-worktree.sh`
- `scripts/src/sgate/gate_controls.py`
- `docs/decisions/2026-10-19-core-hookspath-absolute-only.md`
- `docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md`
- `config/git-layout.sh`
