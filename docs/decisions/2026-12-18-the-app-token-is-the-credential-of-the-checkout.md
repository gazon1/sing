---
title: 'The App token is the credential of the checkout — the tag is pushed by the App'
date: 2026-12-18
status: open
tags: ['release', 'ci', 'security']
issue: '#3674'
---

# The App token is the credential of the checkout — the tag is pushed by the App

## Context

`semantic-release.yml` is the version authority: it decides what a release is
called, it pushes the tag and it creates the draft release. The tag is pushed
with a **GitHub App installation token**, because a tag pushed with
`GITHUB_TOKEN` does not trigger another workflow — the release would never
build itself.

The workflow did not keep that promise. It checked out first, and
`actions/checkout` was left with its default `persist-credentials: true`, which
saves the credential of the checkout in the local Git configuration. The App
token was minted afterwards and handed to semantic-release as `GITHUB_TOKEN`,
which is what `semantic-release` uses for the GitHub API — but the Git push goes
to the remote of the checkout, and the credential of that remote was the one the
checkout had saved.

Two things make the fallback silent. First, the caller grants the reusable
workflow `contents: read`, so the workflow's own token cannot create a tag at
all: a push with it fails, and the run dies on a permission error instead of on
the missing credential. Second, the repository's `package.json` names the
repository URL, so semantic-release pushes to a plain URL and falls back to the
environment token — but the checkout's saved `extraheader` applies to that URL
as well, and which credential ends up in the request depends on git's
precedence rather than on the workflow's intent.

The consequence is the one the architecture forbids: **the identity that
creates the tag is not pinned down**. The workflow says the App creates the
tag; the checkout says the workflow's token is in the repository. The tag is the
trigger of the whole publication, so the credential that creates it is a
security boundary, not a detail.

## Decision

The App token is minted **before** the checkout, and it is the credential of the
checkout:

- the step that mints the token runs before `actions/checkout`, so the
  credential that the checkout saves is the App token;
- `actions/checkout` receives it through `with.token`, and the expression is
  the App token for a publication and the workflow's own read-only token for the
  dry run;
- a step between the two **refuses an empty App token**. The expression falls
  back to `github.token` when the App token is empty, and a tag pushed with
  `github.token` is a tag nobody ever builds — so the empty token ends the run
  before the checkout, before the tag and before the release;
- the dry run keeps `github.token`: it writes nothing, so it needs nothing to
  write with, and the App token is not even minted for it.

The workflow's own token therefore never pushes a tag, in any run.

## Rationale

The alternative — configuring git by hand, or removing the saved credential
after the checkout — would mean a second credential system next to the one
GitHub Actions already ships. `with.token` is the standard way to tell the
checkout which identity it may use, and it makes the workflow's claim
checkable: the credential in the repository is the credential the workflow
named.

`persist-credentials: false` was considered and rejected. It would leave the
checkout without any credential, and the workflow's own `git fetch` of `main`
would then depend on the repository being public. The repository being public is
a fact of today, not a property the pipeline should rest on.

The guard step exists because the expression cannot express "no fallback":
GitHub's `&&`/`||` chain falls back to the right-hand side when the left-hand
side is empty. Making the empty token an error, before the checkout, is what
turns the fallback from a hole into a dead branch.

## Consequences

- The tag of a production release is created by the release App, and the release
  App is the identity the tag ruleset allows. The workflow's own token cannot
  create a tag: it has `contents: read`.
- The dry run holds no write credential of any kind.
- The step order is now load-bearing: the token step has to stay before the
  checkout. The test that failed when it did not was removed in PR #3674, so
  the order is kept by review, not by a gate.

## Links

- `docs/how-to/release.md` — the pipeline, the token and the permissions
  matrix.
- `.github/workflows/semantic-release.yml` — the order of the steps.
- The test module that held the order and the guard was removed in PR #3674.
