---
title: Remove the dedicated gate-tooling CI job
status: accepted
date: 2026-12-04
tags: [ci, gates, testing]
---

# Remove the dedicated gate-tooling CI job

## Context

CI carried a standalone job, `meta` ("Gate tooling"), whose only subject was the
gate tooling's own tests. The job had its own environment: JDK 21 (Zulu) via
`setup-java`, a pinned Maestro install, the Python tooling venv, and a bespoke
runner invocation:

```
python3 scripts/run-gate-tests.py --junit-xml reports/gate-tests.xml
```

followed by an artifact upload of that JUnit XML.

Three things were wrong with that shape:

- the suite it ran needs neither a JVM nor Maestro — the Maestro usages in the
  tests are fakes, and the one Gradle-armed test skips itself unless
  `INSPECTOR_RELEASE_BOUNDARY_GRADLE=1` is set, which CI never set;
- it duplicated the Python setup the `static` job already performs;
- it made a *report* the job's product, so the question "did the tooling's tests
  run?" was answered by an artifact rather than by an exit code.

The tests themselves are worth keeping: they are behaviour tests of the retained
tools (`check-*`, the pre-push hook, the ratchet, the workflow shape). What is
worthless is a dedicated lane and a bespoke runner for them.

## Idea

The tooling's tests are ordinary tests. Run them the way every other test suite
runs — standard discovery, an exit code, no artifact — in the lane that already
owns the Python tooling. Keep the bespoke runner only where it has a consumer.

## Decision

- Delete the `meta` job from `.github/workflows/ci.yml`, together with its JDK and
  Maestro setup and its JUnit artifact upload. `ci-gate` no longer waits on it.
- Run the retained suite in the `static` lane with standard discovery:

  ```yaml
  - name: the tooling's own tests
    run: python3 -m unittest discover -s scripts/tests
  ```

- Widen the `static` lane's condition with the existing `gates` corpus filter
  (`scripts/**`, `config/**`, `.github/**`, `.githooks/**`), so a config-only or
  hook-only change still runs the suite. The `scripts` filter alone would not.
- Keep `scripts/run-gate-tests.py` and its custom JUnit writer: the concrete
  consumer is `.githooks/pre-push`, which runs the suite for the touched modules
  and hands the report to `scripts/pre-push-ratchet.py`. CI needs no report and
  therefore does not ask for one.
- The pre-push hook keeps its behaviour: same modules, same report, same policy.

## Rationale

- A test suite that needs no JVM should not buy a JVM. Every extra toolchain in a
  lane is a version to pin, a download to cache and a failure mode that has
  nothing to do with the code under test.
- Standard discovery is the whole integration: `python3 -m unittest discover -s
  scripts/tests` needs no runner script, no report format and no artifact upload.
  The existing `hk.pkl` step and `just tests::gate-scripts` already run the same
  corpus.
- One lane per subject is a habit, not a requirement. The `static` lane is the
  lane for the Python tooling; a second lane for the same tooling's tests was a
  split without a difference, and it was the split that forced the duplicate
  setup and the artifact.
- The JUnit writer is not the problem — an unused report format is. It has a
  reader (the pre-push ratchet, which compares failing test ids against the base
  tree), so it stays, and its reader is now named in the runner's docstring.

## Consequences

- CI no longer installs a JDK or Maestro for a Python suite, and no longer
  uploads a JUnit artifact.
- The `static` lane's runtime grows by the duration of the Python suite
  (roughly four minutes locally).
- The suite is no longer a separately named CI check; a failure in it appears in
  the `static` lane. The stable required check `CI gate` still covers it, because
  `static` remains in `ci-gate`'s needs.
- The Gradle-armed inspector release-boundary test still skips in CI (no Gradle
  in the Python lane); `hk.pkl` continues to arm it locally.

## Links

- Issue #3352 (parent #3354)
- `docs/decisions/2026-12-04-remove-the-destructive-gate-wiring-harness.md`
- `.github/workflows/ci.yml`
- `scripts/run-gate-tests.py`
- `scripts/pre-push-ratchet.py`
- `.githooks/pre-push`
- `docs/architecture/tests.md`
