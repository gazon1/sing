---
title: 'The ADR CLI is built by Gradle and run by `just adr` — no wrapper decides what is stale'
date: 2026-12-15
status: accepted
status-was: superseded
tags: ['tooling', 'adr', 'gradle', 'build']
issue: '#3646'
---

> **Superseded in part (2026-12-15):** CI no longer installs the distribution.
> The `adr-gate` job is gone, and the corpus gate is a step of the `static` lane
> that runs `scripts/check_adr_status.py` - the script the CLI delegates to. The
> Gradle ownership and the `just adr` recipe still stand. See
> [2026-12-15-the-adr-gate-runs-as-a-python-step.md](2026-12-15-the-adr-gate-runs-as-a-python-step.md).

# The ADR CLI is built by Gradle and run by `just adr`

## Context

The repository carried two launchers for the same Kotlin CLI, and both of them
decided whether the built binary was stale without asking Gradle.

`.githooks/singularity-adr` was a Python launcher: it located the checkout, kept a
hand-maintained list of source and build paths, compared their mtimes with the
distribution's, and rebuilt with `:adr-cli:installDist` when it decided the binary
had fallen behind. Its list was not Gradle's task inputs — a build input nobody
remembered to add to it left a stale distribution undetected, and a source path it
did not know about could change the binary without rebuilding it.

`AdrUpgrade` in the CLI itself was the same judgment in a second place: its own
fingerprint of the corpus, its own lock, its own rebuild of the binary it was
running from.

CI never used either. It builds `:adr-cli:installDist` and puts the distribution's
`bin` directory on `PATH`, so the binary that validates the corpus is the one built
from the checkout being validated.

## Idea

One owner for freshness, and one way to invoke the tool:

1. Gradle decides whether the distribution is stale, because Gradle owns the task
   inputs; nothing else keeps a second opinion about them.
2. The developer entry point is an explicit recipe that builds the distribution and
   runs it — no wrapper that guesses, no `upgrade` command that rebuilds the binary
   behind the user's back.

## Decision

- `.githooks/singularity-adr` is deleted, together with
  `scripts/tests/test_singularity_adr_hook.py`.
- `AdrUpgrade` is deleted, and with it the `upgrade` subcommand and its `--force`
  flag. The ADR CLI keeps every ADR command, its storage, its validation rules and
  the MCP ADR tools unchanged.
- A `just adr` recipe runs `./gw :adr-cli:installDist` and then executes
  `adr-cli/build/install/singularity-adr/bin/singularity-adr`. It asks Gradle
  whether a build is needed; it never compares mtimes and never reads a Git diff.
- The justfile turns on `set positional-arguments := true`, because `just`
  otherwise drops a recipe's arguments on the floor — and an ADR title with a space
  has to reach the CLI as one argument, not as two.
- CI keeps installing the distribution explicitly (`:adr-cli:installDist`) and keeps
  putting its `bin` directory on `PATH`.

## Rationale

Two freshness mechanisms cannot both be right. The hand-maintained one is wrong by
construction: it is a list of files, and the build graph is not a list of files.
Keeping it means a decision log can be validated by a binary that answers under
rules the checkout no longer has — a silent wrong answer, which is the failure mode
this repository's gates are built to avoid.

`AdrUpgrade` made it worse by being self-modifying: a command in a decision tool
that rewrites the binary it runs from is a tool that can change its own answers
mid-session. The rebuild it performed was Gradle's job, done by code that could not
see Gradle's inputs.

Gradle's `installDist` is incremental already, so an explicit recipe costs one
up-to-date check and nothing more. The cost the wrapper was avoiding — an
unconditional rebuild — is paid by Gradle's own task graph, correctly.

## Consequences

- The ADR CLI has exactly one build owner: Gradle.
- A developer runs `just adr validate`, `just adr new <slug> <title>`. The spec-kit
  ADR workflows call the `singularity-adr` binary by name; they are unchanged and
  keep working where the distribution is on `PATH` — in CI, where it is installed
  from the checkout, and in a local shell where the developer put it there.
- The justfile now passes recipe arguments as positional parameters. Recipes that
  read `$@` see their arguments; recipes that never read them are unaffected.
- `singularity-adr version --check` still reports a binary built from another
  commit, and its message now names both ways to rebuild.
- The commands that read the ADR corpus are unchanged, so every existing ADR, the
  digest generator and the MCP tools behave exactly as before.

## Links

- `justfile` — the `adr` recipe
- `adr-cli/src/main/kotlin/com/singularity/todo/adr/cli/AdrCli.kt` — the command surface
- `.github/workflows/ci.yml` — the CI install step and `singularity-adr validate`
- Issue #3646 (parent #3641)
