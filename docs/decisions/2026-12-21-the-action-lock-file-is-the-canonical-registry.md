---
title: "The action lock file is the one registry of pinned actions"
date: 2026-12-21
status: accepted
tags: ["ci", "security", "renovate"]
issue: 3577
---

# The action lock file is the one registry of pinned actions

## Context

The workflows of this repository run third-party actions. A tag such as
`actions/checkout@v7` names a release, and a tag can be moved afterwards: the
workflow then runs a commit nobody reviewed. The repository therefore pins
every third-party action to a commit (#3577).

The workflows are now written in Pkl (#3881), and the pin creates a question
the handwritten YAML did not have: a Pkl source names an action, and the pin
is a fact about that action — its commit and the version that commit belongs
to. Where does that fact live?

GitHub offers a workflow dependency lockfile, and the Pantry offers the
package `pkl.github.dependabotManagedActions`, which describes the actions
that a Dependabot-managed repository uses. Both are candidates for the
registry, and both would be a second registry if the workflow source were to
carry the SHA as well.

The repository's dependency bot is **Renovate**, not Dependabot: the
`renovate.json` of this repository is the one that opens the update pull
requests, and a second bot for one file would be two bots.

## Idea

- The commit and the version of every third-party action live in **one**
  file: `.github/pkl/actions.lock.yml`.
- The Pkl sources name an action by its base (`actions/checkout`), and the
  generator projects the base into `owner/repo@<sha> # <version>` while it
  renders the YAML.
- The lock file has the shape Renovate's `github-actions` manager reads, so
  Renovate updates it and nobody else does.

## Decision

- **`.github/pkl/actions.lock.yml` is the canonical registry.** It is the only
  place that holds the commit of a third-party action; the generated
  workflows hold a projection of it, and the Pkl sources hold the base.
- **The file is a workflow on purpose.** It is a YAML file whose steps are
  `uses:` lines with a commit and a version comment — the shape the Renovate
  `github-actions` manager reads, and the shape `just actions-lock` writes.
  A registry in a shape no update tool understands is a registry nobody
  updates.
- **The version lives in the comment next to the reference**, because that is
  where Renovate keeps it and where it reads it back. The file is therefore
  read as text, line by line, and not through a YAML parser that drops
  comments (`.github/pkl/lib/ActionsLock.pkl`).
- **The generator refuses to invent a pin.** A base that is not in the lock
  file fails the evaluation with a message that names the command that adds
  it; there is no fallback to a tag and no default.
- **`scripts/check-action-pins.py` is the gate.** It reads the generated
  workflows and the local Composite Actions through the Pantry package
  `pkl.pipe` and rejects a `uses:` that is not a commit, that the lock file
  does not know, or that the lock file pins to a different commit.
- **The GitHub workflow dependency lockfile and the Pantry package
  `pkl.github.dependabotManagedActions` are not used.** The GitHub lockfile
  would be a second registry of the same fact, and the Pantry package
  describes the actions a Dependabot-managed repository uses — this
  repository's bot is Renovate, and the shape the package expects is not the
  shape this repository writes.

## Rationale

**One fact, one place.** A registry that a workflow source also carries is two
registries that can disagree, and the disagreement is invisible until a run
uses one commit and the review read the other. The generated YAML is not a
registry: it is a projection, and it is regenerated from the registry.

**The registry is in the shape the update tool reads.** Renovate already
manages this repository, already understands `uses:` lines and already writes
the version next to the commit. A file in that shape is updated by the tool
that exists; a file in a shape of our own invention is updated by a script
somebody has to remember to run.

**The gate reads the generated YAML.** The pin that matters is the one that
runs. A check over the Pkl sources would pass while the generated YAML went
on naming a tag, and the generated YAML is what GitHub reads. The check reads
the YAML through the same parser that wrote it, so the two cannot disagree
about what the file says.

**The Pantry package is not a dependency resolver.** It describes actions for
a Dependabot-managed repository. Adopting it here would have meant adopting
Dependabot for one file next to the Renovate configuration of the whole
repository — the second bot that #3885 forbids.

## Consequences

- Renovate opens the update pull requests for the actions, and the pull
  request changes the lock file; the generated YAML follows it in the same
  commit.
- An action that the workflows do not use may sit in the lock file. The
  registry is allowed to be a little larger than its use: the entry is what
  makes the next use of that action a pinned one, and an unused entry is
  removed when nobody uses it anymore.
- A local action (`./.github/actions/...`) is not pinned: it is code of this
  repository, and it is pinned by the commit the workflow runs from. A
  container image (`docker://...`) is not an action reference at all.
- The registry is read as text, and the reading is a small module. A change
  of the shape of the file changes that module and nothing else.

## Links

- #3577 (the immutable references), #3881 (the epic), #3885 (the update path)
- `docs/architecture/workflow-sources.md` — the sources and the pipeline
- `.github/pkl/actions.lock.yml`, `.github/pkl/lib/ActionsLock.pkl` — the
  registry and its reader
- `scripts/check-action-pins.py`, `scripts/update-actions-lock.py` — the gate
  and the writer
