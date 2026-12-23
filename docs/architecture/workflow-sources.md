# The workflow sources

**What this file is:** where a GitHub Actions workflow of this repository is
written, how it becomes the YAML GitHub reads, and what has to be true before
that YAML is allowed to change.

The workflows under `.github/workflows/` are **generated**. Their editable
source is Pkl, under `.github/pkl/`. The committed YAML is a projection of
that source, and the file that says so is the first line of every generated
workflow:

```yaml
# Generated from Pkl. DO NOT EDIT.
```

An edit to a generated file is lost at the next regeneration, and a review
that reads the YAML instead of the source reviews a copy.

## 1. The source tree

| Path | What it holds |
|---|---|
| `.github/PklProject` | The Pantry project: the exact package versions the sources are written against. |
| `.github/PklProject.deps.json` | The resolved dependencies, with checksums. Committed, so that an evaluation needs no network. |
| `.github/pkl/index.pkl` | The entry point: the list of workflows and the file name each one is written to. |
| `.github/pkl/workflows/<name>.pkl` | One module per workflow. |
| `.github/pkl/lib/Workflow.pkl` | The workflow envelope and the job model of this repository. |
| `.github/pkl/lib/Policy.pkl` | The policy every workflow shares: checkouts, permissions, concurrency, artifacts, the local Composite Actions. |
| `.github/pkl/lib/ActionsLock.pkl` | The reader of the action lock file; it renders `owner/repo@<sha> # <version>`. |
| `.github/pkl/lib/CiPathFilters.pkl` | The path filters of `ci.yml`, rendered as YAML. |
| `.github/pkl/lib/WorkflowDocuments.pkl` | The reader of the *generated* YAML, built on the Pantry package `pkl.pipe`. |
| `.github/pkl/tests/Policy.test.pkl` | The tests of the shared policy. |
| `.github/pkl/actions.lock.yml` | The registry of the third-party actions and the commits they are pinned to. |

The workflow model itself is the Pantry package `com.github.actions`; the
envelope around it is project-owned, because the package is stricter than
the platform in four places (ADR
`docs/decisions/2026-12-21-the-workflow-model-is-project-owned.md`).

## 2. Changing a workflow

```
edit .github/pkl/workflows/<name>.pkl
just workflows          # regenerate the committed YAML
just workflows-check    # prove that the committed YAML is what the sources produce
```

`just workflows` is `python3 scripts/pkl-workflows.py generate`. The script
evaluates every workflow into a temporary directory, validates the result,
and only then replaces the committed files. A failed evaluation leaves the
committed workflows exactly as they were: there is no half-published state,
because nothing is published until everything is produced.

The replacement of the committed files is **not atomic**: the filesystem has
no operation that moves a set of files at once, and a reader that looks at
the directory in the middle of a publication may see a mixture of the old and
the new workflows. What the publication does guarantee is the way back. The
original content of every file it touches stays on the disk while the file
is replaced, and a publication that fails — or that is interrupted, by a
`Ctrl-C` or by a signal — puts the files it has already moved back the way
they were. The interruption is raised again after the rollback, so a caller
is never told that a publication happened when it was undone. A rollback that
cannot put a file back says so and names the backup that still holds the
original content, because that backup is then the only copy of it.

The rollback can be interrupted too. It then stops where it was stopped,
says that it did not finish, and keeps the backups of the files it did not
restore: those backups are the only copy of the originals that is left, so
the report names their exact paths and the backup directory stays where it
is until the publication is run again.

`just workflows-check` is the same evaluation with the writing removed. It
is what CI runs, and it never fixes the tree: a CI job that rewrites the
checkout teaches nobody to run the generator.

The Pkl CLI is pinned in `mise.toml`, and the generator refuses to run on a
different version. The pin is the contract: the same sources, the same
dependency lock and the same CLI produce the same YAML, and a generator that
runs on another version is a different generator.

## 3. The action lock file

A workflow source names a third-party action by its base — `actions/checkout`.
The commit it runs is not written in the source: it is read from
`.github/pkl/actions.lock.yml`, and the generator renders the reference as

```yaml
- uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7
```

The lock file is the single registry of that fact. It is the shape Renovate's
`github-actions` manager reads, so Renovate moves an entry to a new commit
and a new version, and the generated workflows follow it (ADR
`docs/decisions/2026-12-21-the-action-lock-file-is-the-canonical-registry.md`).

Renovate reads the lock file and the local Composite Actions — the pins of
the Composite Actions are source, and they have to agree with the registry —
and it does **not** read `.github/workflows/`: those files are a projection
of the lock file, and a bot that edited them would edit a file the generator
owns. The proof is a test that runs the real Renovate CLI and asserts which
files it extracts from (`scripts/tests/test_renovate_action_pins.py`).

To add an action:

```
just actions-lock actions/checkout@v7   # resolve the tag, write the entry
just workflows                          # project the entry into the workflows
```

`python3 scripts/check-action-pins.py` is the gate. It walks every `uses` of
the generated workflows and of the local Composite Actions and rejects a
reference that is not a commit, that is not in the lock file, or that the lock
file pins to a different commit.

## 4. The validation pipeline

| What | Where |
|---|---|
| The workflows are what the sources produce | `just workflows-check` (`scripts/pkl-workflows.py check`) |
| The shared policy behaves as it is documented | `just workflows-test` (`.github/pkl/tests/Policy.test.pkl`) |
| The generated YAML keeps its contracts | `python3 -m unittest scripts.tests.test_workflow_contracts` |
| The generated YAML is valid GitHub Actions | `actionlint .github/workflows/*.yml` |
| The generated YAML is valid YAML | `yamllint .github/workflows/*.yml` |
| The shell of the steps fails closed | `python3 scripts/check-workflow-exit-status.py` |
| Every third-party action is pinned to a commit | `python3 scripts/check-action-pins.py` |

The contract tests read the **generated** YAML, not the Pkl sources: the
contract of a workflow is what GitHub sees, and what GitHub sees is the YAML.

## 5. Reading the generated YAML

The gates read the generated YAML through the Pantry package `pkl.pipe`:
the documents go into the command on standard input and come back as JSON
(`.github/pkl/lib/WorkflowDocuments.pkl`). The parser that reads the
generated YAML is therefore the parser that wrote it, at the version the
generator pins, and the scripts hold no YAML parser of their own.

The stream carries one marker document in front of every file, so that a
document that fails a check can be reported with the file it came from:

```
---
__action_reference_file__: .github/workflows/ci.yml
---
<the contents of the file>
```

Every file contributes two documents, and each of them is opened with a
`---`. Without that separator the marker of a file becomes a key of the
document before it, and the file a document came from is lost.

## 6. Updating the toolchain

The Pkl CLI is pinned in `mise.toml`; the Pantry packages are pinned in
`.github/PklProject`. Both are exactly pinned. Renovate — the one dependency
bot of this repository — updates the CLI (through its `mise` manager) and the
action pins; the Pantry packages are updated by hand, because no manager
reads `.github/PklProject` (ADR
`docs/decisions/2026-12-21-the-pkl-toolchain-is-pinned-and-updated-by-renovate.md`).

The manual procedure for the Pantry packages:

```
edit .github/PklProject                 # the exact package version
cd .github && pkl project resolve       # the resolved dependencies with their checksums
just workflows                          # the generated YAML
just workflows-test                  # the tests of the shared policy
python3 -m unittest scripts.tests.test_workflow_contracts
actionlint .github/workflows/*.yml && yamllint .github/workflows/*.yml
python3 scripts/check-action-pins.py
```

The pin, the resolved dependencies and the generated YAML are committed
together.

An update is a change of three things at once:

1. the pin (in `mise.toml` or in `.github/PklProject`),
2. the resolved dependencies (`.github/PklProject.deps.json`) and the action
   lock file (`.github/pkl/actions.lock.yml`),
3. the generated workflows (`.github/workflows/*.yml`).

The update is reviewed as one change: the generated YAML is the diff that
shows what the new version does to the workflows, and the review is expected
to read it. A pull request that changes a pin without the regenerated YAML is
not a finished update — CI fails on the freshness check.

**Rollback.** A broken Pkl CLI or Pantry package is rolled back by reverting
the commit that carried the update: the pins, the resolved dependencies, the
lock file and the generated YAML come back together, because they were
committed together. The generated workflows of the previous version are
byte-identical to the ones that were working, so the rollback needs no
manual step and no re-generation.

**Recovery from a failed generation.** The generator publishes nothing until
the whole set has been produced and validated, so a failed run leaves the
committed workflows untouched. The fix is in the source: read the error the
evaluation reported, correct the Pkl module, and run `just workflows`
again. If the committed YAML and the sources disagree — because the sources
were changed and the YAML was not regenerated — `just workflows-check` says
so, and `just workflows` resolves it.

## Links

- `docs/decisions/2026-12-21-the-workflow-model-is-project-owned.md` — the
  split between the Pantry model and the project-owned envelope
- `docs/decisions/2026-12-21-the-action-lock-file-is-the-canonical-registry.md`
  — the lock file as the only registry of pinned actions
- `docs/decisions/2026-12-21-the-pkl-toolchain-is-pinned-and-updated-by-renovate.md`
  — the update path and the rollback
- `docs/architecture/ci.md` — the CI surfaces and the gates
- `docs/architecture/registering-a-gate.md` — how a gate is declared
