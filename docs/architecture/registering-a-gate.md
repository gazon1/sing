# Registering a gate

**What this file is:** the order in which a gate is declared. A gate lives in
three places, and each of them answers a different question; reading them in
the wrong order is how a gate ends up in CI and missing locally, or the other
way round.

| Where | The question it answers |
|---|---|
| `.github/workflows/ci.yml` — a step in the `static` job | *Where* it runs in CI |
| `hk.pkl` — a `gate: <name>` step | *Where* it runs locally |
| `scripts/tests/test_check_<name>.py` | *That* it can fail: a case that plants the defect it exists to catch |

Without the third, a gate nobody has seen fail is a gate that is green by
accident.

There is no registry and nothing is generated: both surfaces are written by
hand, so a gate that lives on one and is forgotten on the other is a defect the
review has to catch. CI owns its own orchestration, and `hk.pkl` owns the
local selection (ADR
`docs/decisions/2026-12-04-ci-declares-its-own-checks.md`).

## 1. The script — `scripts/check-<name>.py`

Click, not argparse; a `--quiet` flag; distinct exit codes (0 clean, 1 findings,
2 = the tool could not read its input). Its own unit test goes to
`scripts/tests/test_check_<name>.py`.

## 2. The CI step — `.github/workflows/ci.yml`

```yaml
- name: My gate says something
  run: python3 scripts/check-my-gate.py --quiet
```

The `static` job is the CI declaration: one readable step per retained check,
and no step calls a runner. A step that needs a binary (actionlint, yamllint,
lychee) calls it directly — the actionlint step passes the shellcheck binary
explicitly, because actionlint disables that pass without saying so.

## 3. The local step — `hk.pkl`

```pkl
["gate: my gate says something"] {
  exclusive = true
  check = "python3 scripts/check-my-gate.py --quiet"
}
```

`exclusive = true`: the steps run one after another, so the loop does not
start fifty interpreters at once, and a failure is the failure of the step that
found it. A step without a `profiles` line runs in every lane — `full`,
`affected` and `fast` — so the gate is part of the local loop whatever the
lane is.

## 4. The test

```bash
python3 scripts/tests/test_check_my_gate.py
```

## 5. A check that is not about the application

A check about the RELEASE pipeline is not an application invariant, and putting it
in the static lane makes every unrelated pull request depend on release
bookkeeping. Such a check is declared where the thing it judges lives:

- the release being published is checked in `.github/workflows/release.yml`, in
  the job that stages it (`publish`), against the files the release is made of:
  `python3 scripts/check-release-tags.py --dist dist --tag "$GITHUB_REF_NAME"`;
- a committed record of past releases is checked where that record changes. The
  snapshot check runs in CI only when `config/docs/releases-snapshot.json`
  changed, so a pull request that does not touch it does not pay for it.

In the local lane the snapshot check stays unconditional: it reads one committed
file, costs less than a second, and gives immediate feedback to whoever edits
the snapshot.

## Traps

- **The names are not the same string.** CI names the step after the gate in
  prose (`My gate says something`); the local step is prefixed (`gate: my gate
  says something`) so it sorts with the other gates and is recognisable in
  `hk --step`.
- **The pre-push hook is a separate list.** A gate that must run against the tree
  being pushed is a `PrePushStep` in `PRE_PUSH_STEPS`
  (`scripts/src/sgate/gatekit/pre_push.py`); the hook runs those steps with
  the environment `tree_env()` builds — the repository names removed, the
  object store of the commits being pushed kept — so a rule that reads a tree
  of its own must build its own environment — see
  `scripts/src/sgate/gatekit/gitenv.py` (`tree_env()`, the owner of that answer).
