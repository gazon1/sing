# Shell inventory

Every tracked shell entrypoint in this repository, with its disposition and its owner.

Why this file exists: issue #3355 asked for the shell surface to be reduced and for
every remaining shell file to have a documented reason it cannot be deleted. A reason
that lives only in a reviewer's head does not survive the next change; this file is
where the reason lives, and `scripts/check-shell-inventory.py` is the gate that
keeps it true — a new tracked shell file that is not listed here fails that gate.

## The policy this file applies

From #3355:

- Bash is allowed only for genuinely tiny glue that cannot be expressed more simply by
  a direct executable invocation or native tooling.
- No business rules, policy decisions, registries, argument parsing, filesystem
  traversal, retries, rollback or multi-step orchestration in Bash.
- GitHub Actions YAML owns CI orchestration; Gradle owns build and test tasks; hk owns
  the local check profiles; mise owns tool installation and version pinning.
- Python is the default for repository-specific automation that needs logic,
  diagnostics and unit tests.
- Every retained shell file states why it cannot be deleted or replaced by a direct
  command.

## Dispositions

| Disposition | Meaning |
|---|---|
| `DELETE` | Removed; its callers call the tool it wrapped directly. |
| `DIRECT` | Removed; its callers invoke the underlying tool directly. |
| `MIGRATE` | Its logic moves to a focused, tested implementation. `deferred` means the migration is tracked, not done. |
| `KEEP` | Retained. The reason column says why the shell is the smallest form. |
| `OUT OF SCOPE` | Not repository-owned tooling: vendored or throwaway material. |

Owners name the surface that owns the file: *local loop*, *CI*, *tooling*, *release*,
*emulator*, *skills*, *vendored*.

## Resolved in this change (2026-12-04)

| Entrypoint | Was | Disposition | Owner | Where it went |
|---|---|---|---|---|
| `.githooks/pre-push` | 1561 lines of Bash | MIGRATE | tooling | `scripts/pre-push-hook.py`; the hook file is now a 43-line Python entrypoint. Unit-tested for argument handling, environment isolation, touched-file selection, gate-suite scope and error propagation. |
| `scripts/check-detekt-registrations.sh` | 164 lines | MIGRATE | tooling | `scripts/check-detekt-registrations.py`. Six registry invariants, now unit-tested. |
| `scripts/ci/preflight-gate-tools.sh` | 192 lines | MIGRATE | tooling | `scripts/ci/preflight-gate-tools.py`. Tool presence, foreign-install detection and the hk/mise version lockstep, now unit-tested. |
| `scripts/check-doc-links.sh` | 60 lines | DIRECT | docs | The lychee invocation is now the doc-links step in `hk.pkl` and the `static` job. |
| `scripts/ci/check-actionlint.sh` | 22 lines | DIRECT | CI | The actionlint step calls actionlint directly and passes the shellcheck binary explicitly — actionlint disables that pass silently when the binary is absent, so the step refuses to run without it. |
| `scripts/ci/check-yaml-syntax.sh` | 13 lines | DIRECT | CI | The yamllint step calls yamllint directly over the tracked YAML files. |
| `scripts/ci/print-test-failures.sh` | 14 lines | DELETE | tooling | `hk.pkl` calls `scripts/print-test-failures.py` directly. |
| `scripts/refresh-decisions-digest.sh` | 5 lines | DELETE | tooling | The Python script it wrapped was already the documented entry point. |

## Resolved in the deferred follow-up (#3370)

The rows that #3355 marked `MIGRATE (deferred)` and #3370 resolved. Each one is a
shell file that either became a tested Python implementation or became a direct
invocation of the tool it wrapped — a wrapper around a command is not worth a file.

| Entrypoint | Was | Disposition | Owner | Where it went |
|---|---|---|---|---|
| `scripts/session-start-check.sh` | 17 lines of Bash | MIGRATE | tooling | `scripts/session-start-check.py`: it fetches `origin`, counts the divergence and asks `sgate` what the checkout carries. It is a report, not a gate — a checkout that cannot answer reports "?" instead of failing. |
| `.githooks/singularity-adr` | 62 lines of Bash | MIGRATE | tooling | The wrapper around the ADR CLI is a Python script now: it finds the build of *this* checkout, rebuilds it when the sources are newer than the binary, and runs it. The rebuild stays conditional — an unconditional one triples the cost of a command that takes 250 ms. |
| `.githooks/pre-rebase` | 165 lines of Bash | MIGRATE | tooling | The hook is a Python script now: it reads the repository with git and decides — the unpushed-commits rule warns, the stale-base rule blocks. It still does not fetch; a hook that fetches changes the repository behind the user's back. |
| `scripts/generate-hk-pkl.sh` | 40 lines of Bash | MIGRATE | tooling | `scripts/generate-hk-pkl.py`: it reads the pinned hk version out of `mise.toml` and rewrites the `amends` line of `hk.pkl` in place. The config is still maintained by hand — the generator only keeps the version in lockstep, and refuses a file that does not hold exactly one `amends` line. |
| `scripts/ci/install-ktlint.sh` | 55 lines of Bash | DIRECT | tooling | The autofix job asks mise for the pinned formatter (`jdx/mise-action` with `install_args: ktlint`) and calls `scripts/ktlint-lint.py --format`; the download script is gone, and the pin still lives in `mise.toml` only. |
| `scripts/gw-progress.sh` | 36 lines of Bash | MIGRATE | local loop | `scripts/gw-progress.py`: it shows the running task and an elapsed-time counter while Gradle is quiet, and replays the build log on stdout. The teardown that removes the temporary log file is now in Python, where an interrupt cannot leave it behind. |
| `wait-for` | 151 lines of Bash | MIGRATE | tooling | `wait-for` is a Python entrypoint now: it waits for the pattern, prints the tail once and reports the verdict. The default timeout is the measured cost of the longest run in this repository, not a round number. |
| `rm` | 92 lines of Bash | MIGRATE | tooling | `rm` is a Python entrypoint now: it binds the checkout, refuses a package that resolves elsewhere and hands over to the Maestro, emulator or traceability entry point. The routing that was a Python heredoc inside Bash is `scripts/checkout-entry.py`. |
| `sg` | 55 lines of Bash | MIGRATE | tooling | `sg` is a Python entrypoint now: it binds the checkout and hands over to the gate CLI. The routing that was a Python heredoc inside Bash is `scripts/checkout-entry.py`, which the entrypoint loads by path. |
| `scripts/setup-gradle-home.sh` | 203 lines of Bash | MIGRATE | tooling | `scripts/setup-gradle-home.py`: it builds the worktree-private Gradle home, keeps the daemon state private, shares the heavy caches and keeps the configuration-cache keystore per worktree. The layout is a nested tree of links, and the rules for it are policy — a policy a shell cannot unit-test. |
| `scripts/ci/detekt-auto-fix.sh` | 97 lines of Bash | MIGRATE | CI | `scripts/ci/detekt-auto-fix.py`: it asks the build which modules to judge, corrects them in one Gradle invocation, commits the result onto a branch of the run and pushes it. The verdict still comes from the separate diff step; the script exits 0 unless the push failed. |
| `scripts/ci/setup-local-tools.sh` | 59 lines of Bash | MIGRATE | tooling | `scripts/ci/setup-local-tools.py`: the external binaries come from mise, but the venv does not — it belongs to the checkout that installed it, and the script refuses to take over one that serves another checkout, or one it cannot prove is its own. That refusal is policy, and policy a shell cannot unit-test, so the disposition moved from the planned DIRECT to MIGRATE. |
| `scripts/lint-autofix.sh` | 182 lines of Bash | MIGRATE | CI | `scripts/lint-autofix.py`: it asks the build which modules to judge, corrects them one module at a time (a task option on the command line reaches only the last matching task) and reports the files that changed. The shell's inline Python heredoc is gone — the module graph is loaded by path, as the other gates load it. |
| `config/git-layout.sh` | 244 lines of Bash | MIGRATE | tooling | `scripts/git_layout.py`: the layout of the checkout, resolved by reading the files rather than by asking Git — a checkout Git already considers bare answers no questions. Both callers are Python now and import the module by path, so the knowledge lives in one place: the doctor that judges a checkout and the script that prepares one read the same answer. The `--exports` CLI stays — it is the module's shell interface, and the tests hold it. |
| `scripts/ram-bench.sh` | 89 lines of Bash | MIGRATE | tooling | `scripts/ram-bench.py`: it measures the running desktop app — RSS, peak, swap, threads, the JVM heap and the native memory — and prints the report. The parsing of the /proc and pmap tables is the part that was untestable in shell, and it is unit-tested now. |
| `scripts/gradle-daemons.sh` | 62 lines of Bash | MIGRATE | local loop | `scripts/gradle-daemons.py`: it prints one line per Gradle daemon — pid, age, version, worktree — and a total. It reads `/proc` itself instead of shelling out to `pgrep`, which matched the grepping shell as well. |
| `scripts/gradle-stop-all.sh` | 153 lines of Bash | MIGRATE | local loop | `scripts/gradle-stop-all.py`: it finds the Gradle daemon registries across the worktrees and stops the daemons of the private homes only. The confirmation prompt, the dry run and the refusal to stop a daemon that belongs to a running build are the same, and the output was diffed byte for byte against the shell version. |
| `scripts/gradle-slot.sh` | 246 lines of Bash | MIGRATE | local loop | `scripts/gradle-slot.py`: it runs a command inside a slot-locked pool so that at most N Gradle builds overlap, and it reports the occupancy, the memory headroom and the daemon count on `--status`. The lock is held by the parent while the child runs, and the child never inherits it. |
| `scripts/fetch-ci-failures.sh` | 132 lines of Bash | MIGRATE | CI | `scripts/fetch-ci-failures.py`: it downloads a run's artifacts and reads them with the repository's own JUnit reader (`scripts/src/traceability/junit_xml.py`) instead of the inline parser the shell version carried — one parser, one answer about what a failure is. |
| `scripts/ci/provision-avd.sh` | 209 lines of Bash | MIGRATE | emulator | `scripts/ci/provision-avd.py`: it creates the system image and the AVD, idempotently, and it keeps the GPU policy apart from the capture device's own ask. The env and the command runner are seams, so the provisioning rules are unit-tested without an SDK. |
| `scripts/probe-packaged-tool-server.sh` | 314 lines of Bash | MIGRATE | tooling | `scripts/probe-packaged-tool-server.py`: it reads the packaged application image, reports what the launcher puts on the classpath, which classes the jars carry, whether the tool server can be started from that classpath and where the application jar lives. The report is the evidence behind the delivery-mechanism decision, and the parts that can go wrong quietly -- which jar is the application jar, whether a start probe failed because the class was missing -- are exactly the parts the decision rests on. The output was diffed against the shell version: identical, except the wording of an unknown argument. |
| `scripts/acp-bridge-probe.sh` | 91 lines of Bash | MIGRATE | tooling | `scripts/acp-bridge-probe.py`: it starts a bridge and drives this application's own client against it, and the exit code is the verdict. Three answers stay apart — the build failed, the probe did not finish, the handshake completed — because the build's own failure code is not the probe's verdict. The command line travels into a file, one argument per line: the daemon's environment is not the shell's. |
| `scripts/setup-local-supabase.sh` | 93 lines of Bash | MIGRATE | tooling | `scripts/setup-local-supabase.py`: it clones the stack, generates the .env with the JWT keys the stack verifies, fetches the database init files, starts compose, applies this repository's migrations and prints the anon key. The .env generation was an inline Python heredoc inside a Bash script — a Python program no test could reach; it is the script now. The `| tail` pipes are gone: a pipe into `tail` kills `docker compose` with SIGPIPE, and the pipeline exit code is `tail's, not the command's. |
| `scripts/release/install-and-smoke.sh` | 101 lines of Bash | MIGRATE | release | `scripts/release/install-and-smoke.py`: it installs the packaged build in a throwaway container and proves four things — the package manager installs the file, the launcher is where the package database says it is, the launcher runs, and it reports the tag's version. The container installs python3 first: `ubuntu:24.04` and `fedora:41` carry no interpreter. |
| `scripts/setup-worktree.sh` | 338 lines of Bash | MIGRATE | tooling | `scripts/setup-worktree.py`: it repairs the per-worktree config (bare flag, hooks path), copies the .env from the canonical checkout, creates the per-checkout venv and resolves the private Gradle home. The order of the repairs is the contract -- the extension is switched on last -- and a script cannot hold an order it does not check, so the sequence is now in the code and in the tests. |
| `scripts/doctor.sh` | 464 lines of Bash | MIGRATE | tooling | `scripts/doctor.py`: the diagnosis report -- bare checkout, lost hooks path, lost keepalive, missing remote, shared Gradle wrapper, gate tooling that serves another checkout -- with a data model and a repair that writes this worktree's own config and never the shared one. The report is data, not text: the shell version could only print it. |

## Entrypoints that remain

| Entrypoint | Lines | Disposition | Owner | Reason |
|---|---|---|---|---|
| `gw` | 97 | KEEP | local loop | Sets the worktree-private `GRADLE_USER_HOME` and execs Gradle. Environment glue with no policy in it. |
| `check.sh` | 96 | KEEP | local loop | The human entry point: it picks a profile and hands over to `hk`. Which steps run lives in `hk.pkl`, not here. |
| `.githooks/pre-commit` | 26 | KEEP | local loop | Delegates to `hk`; the steps live in `hk.pkl`. |
| `.githooks/post-checkout` | 13 | KEEP | local loop | Delegates to the hk lifecycle hook. |
| `.githooks/post-merge` | 20 | KEEP | local loop | Delegates to the hk lifecycle hook. |
| `scripts/hooks/post-checkout-tasks.sh` | 31 | KEEP | local loop | Two guarded calls — the digest rebuild and the Gradle home — with a failure message. |
| `scripts/hooks/post-merge-tasks.sh` | 12 | KEEP | local loop | One guarded call — the digest rebuild. |
| `scripts/git-env.sh` | 32 | KEEP | tooling | The sanctioned way to drop the git environment a hook exports. `scripts/check-git-environment.py` enforces its use; the hooks are Python now, so this stays only for shell that still needs it. |
| `scripts/push.sh` | 47 | KEEP | tooling | Exists because piping git output into `tail` kills it with SIGPIPE and the push leaves with exit code 141. The wrapper is the workaround; the reason is documented in `AGENTS.md`. |
| `.agents/skills/diagnosing-bugs/scripts/hitl-loop.template.sh` | 48 | KEEP | skills | A template the agent copies into a scratch directory; it is not a repository gate. |
| `.specify/scripts/bash/*.sh` (5 files) | 1831 | OUT OF SCOPE | vendored | Upstream spec-kit tooling, not repository-owned. |
| `build-investigation/**/*.sh` (7 files) | 408 | OUT OF SCOPE | — | Investigation artifacts, not tooling anyone runs. |
| `docs/research/task-detail-ux/.tools/shot.sh` | 13 | OUT OF SCOPE | — | A research artifact kept with its write-up. |
| `gradlew` | 250 | OUT OF SCOPE | vendored | Generated by the Gradle wrapper; not repository-owned source. |

## The deferred migrations

There are none left. #3355 left a remainder: every shell file whose logic belongs in
Python, tracked in [#3370](https://github.com/gazon1/sing/issues/3370). That
follow-up is finished — each of those files became a tested Python implementation or
a direct invocation of the tool it wrapped, one file per change, and the table above
says where each of them went. The decision that created this inventory is
`docs/decisions/2026-12-04-the-shell-surface-has-a-disposition.md`.

What is left in this file is the shell that earned its place: the environment glue,
the two wrappers whose reason is a defect in a standard tool, and the files the
inventory marks `OUT OF SCOPE` because the repository does not own them.

## What was deliberately not done

- **No mechanical translation.** `check-detekt-registrations.sh` and
  `preflight-gate-tools.sh` became Python because they were policy. The four
  thin wrappers became direct invocations instead, because a wrapper around a
  command is not worth a file. The same rule held in the follow-up: the ktlint
  installer became a direct invocation of mise, while `setup-local-tools.sh`
  moved from the planned `DIRECT` to `MIGRATE` -- the per-checkout venv is
  policy, and policy a shell cannot unit-test.
- **No new orchestration framework.** The gate registry, the verdict writer and the
  ratchet were already Python (`scripts/src/sgate/`); the Bash layers duplicated
  their policy, and the duplication is gone rather than re-implemented.
- **The selection contract of the pre-push hook did not change.** Which files a push
  validates is unchanged; only the implementation moved. #3286 is the place where
  the selection itself is discussed.
