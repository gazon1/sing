---
title: "One owner per tool, and OpenSpec validation on its own inputs"
status: accepted
date: 2026-12-04
tags: ["ci", "tooling", "gates"]
issue: "#3367"
---

# One owner per tool, and OpenSpec validation on its own inputs

## Context

The `static` job installed Deno twice. The first installation was the
`jdx/mise-action` step, which installs the tools `mise.toml` pins — and
`mise.toml` pins `deno = "2.9.5"`. The second was a later step:

```sh
npm install -g deno@2.9.5
```

Same version, second owner. The npm package is the official binary, so the
two installations are interchangeable — which is exactly why the duplication
was invisible: nothing broke, and nobody was told which of the two paths was
the real one.

The same job also set up Node 22 for a single command:

```sh
npx --yes "@fission-ai/openspec@${SPECKIT_VERSION}" validate --all --json --strict
```

OpenSpec validation reads the OpenSpec corpus — the specs, the changes and
the config. A pull request that changes Kotlin or Compose does not change
any of it, and still paid for the Node setup and the package download.

## Idea

A tool has one owner. A check runs when the thing it checks changes.

## Decision

- Delete the `npm install -g deno@2.9.5` step. Deno comes from mise, at the
  pinned 2.9.5, and a `deno --version` step says so where the install used
  to be.
- The Edge Function tests keep running unchanged:
  `deno test infra/supabase/functions/google-oauth-exchange/`.
- Add an `openspec` output to the `changes` job, computed by the existing
  `dorny/paths-filter` step, covering `openspec/**` and `.specify/**` — the
  corpus `openspec validate --all --strict` reads. No second path registry
  and no custom detector.
- The `actions/setup-node@v6` step and the `Speckit validate` step run when
  the `openspec` filter fired, on `main`, or on a manual run. The validator
  itself is unchanged: the same pinned package, the same `--all --json
  --strict` flags.

The separate `adr-gate` job installs the same CLI globally through npm and
runs the spec-kit ADR workflow. It has its own trigger and its own job, and
it stays as it is.

## Rationale

- Two owners for one tool means two places to update when the pin moves, and
  a pull request that changes one of them fails in a way that reads like a
  network problem. The repository already decided that the pins live in one
  file (`docs/decisions/2026-10-20-the-toolchain-pins-live-in-one-file.md`);
  the second installation path contradicted that decision without being
  covered by it.
- The pin does not move: mise installs deno 2.9.5, the same version the npm
  package carried.
- The `dorny/paths-filter` step is already the repository's one answer to
  "did this part of the tree change". A check that answers the question a
  second way is a second list to keep in step.
- `main` and the manual run keep the full validation, so the corpus is
  checked end to end at least once per merge.

## Consequences

- App-only pull requests no longer install Node or download the OpenSpec CLI.
- Deno is installed once, by mise. The `Verify Deno` step fails the job if
  the mise-managed binary is missing.
- The OpenSpec corpus is validated on the pull requests that change it, on
  `main` and on manual runs. A pull request that changes nothing in the
  corpus no longer validates it — the nightly `main` run does.
- The `CI gate` still waits for the static lane, which is where the step
  lives.

## Links

- Issue #3367 (parent #3354)
- `docs/decisions/2026-10-20-the-toolchain-pins-live-in-one-file.md`
- `.github/workflows/ci.yml`
- `mise.toml`
