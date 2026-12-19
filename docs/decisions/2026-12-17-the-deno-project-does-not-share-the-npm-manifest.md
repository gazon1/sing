---
title: "The Deno project does not share the npm manifest"
date: 2026-12-17
status: accepted
tags: ["ci", "tooling", "deno"]
issue: "#3674"
---

# The Deno project does not share the npm manifest

## Context

The release pipeline brought an npm project to the repository root:
`package.json` and `package-lock.json` hold semantic-release and commitlint,
the two tools the release policy and the pull request title check run.

Deno reads an ancestor `package.json` as its own workspace. With one at the
root, Deno switched to its manual `nodeModulesDir` mode: every npm package it
resolves has to exist in a `node_modules` directory, and it stops resolving
them from its own cache. The Edge Function's test imports `node:assert`, whose
types come from `npm:@types/node`, so the check stopped at the
type-resolution step:

```
error: Could not find a matching package for 'npm:@types/node' in the node_modules directory.
```

The `static` CI job runs the Edge Function's tests, so every pull request
failed there. The failure was invisible before: the job had been failing
earlier, on the tooling's own tests, and a job stops at the first failing
step.

## Idea

Two projects, two owners. The npm manifest belongs to the release tooling;
the Deno project belongs to the Edge Function, and neither may decide how the
other resolves its dependencies.

## Decision

The repository root carries a `deno.json` that declares the Deno project's
own policy:

- `"nodeModulesDir": "none"` — Deno resolves npm specifiers from its own
  cache and never writes into the npm project's `node_modules`.
- `"lock": false` — the Edge Function kept no lock file before the npm
  manifest existed, and a lock written at the root would list the release
  tooling's dependencies as workspace members.

The command that runs the tests does not change:
`deno test infra/supabase/functions/google-oauth-exchange/` still finds the
configuration from the working directory, exactly as
`docs/decisions/2026-12-04-one-owner-per-tool-and-openspec-validation-on-its-inputs.md`
records.

## Rationale

The alternatives were considered and rejected:

- **Add `npm:@types/node` to the npm project.** The `static` job does not
  install the npm project, so the type would have to be installed for the
  Deno check alone: a second owner for the same dependency.
- **`"nodeModulesDir": "auto"`.** Deno would then install npm packages into
  the root `node_modules`, next to the release tooling's own installation.
  The two projects would share one directory.
- **A `deno.json` next to the Edge Function, with `--config` on the command.**
  This puts the project boundary in the right place, but it changes the
  command that the earlier decision fixed, and the configuration a reader of
  the CI step meets first is the one the working directory finds.

`"none"` restores the behaviour the Edge Function had before the npm
manifest existed, and says so in one file.

## Consequences

- The Edge Function's tests run unchanged and pass: 14 tests.
- The npm project and the Deno project no longer share a resolution mode.
- The Edge Function still keeps no lock file. If one is wanted, it belongs to
  the Edge Function's own directory, not to the root.

## Links

- `docs/decisions/2026-12-04-one-owner-per-tool-and-openspec-validation-on-its-inputs.md`
- `infra/supabase/functions/google-oauth-exchange/`
- `.github/workflows/ci.yml` — the `static` job
- Issue #3674
