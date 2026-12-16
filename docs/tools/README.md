# The tool surface

The repository is checked by more than forty gate scripts, and each one is a
plain script under `scripts/` that CI and the local loop both run. This page
says what surrounds them and how to work with them.

## The gates

A gate is two things:

| Piece | Where | What it says |
|---|---|---|
| the script | `scripts/check-<name>.py` | what the gate checks |
| the test | `scripts/tests/test_check_<name>.py` | that the gate is a gate |

A gate is declared twice, by hand: one step in the `static` job of
`.github/workflows/ci.yml`, and one `exclusive = true` step named
`gate: <name>` in `hk.pkl`. There is no registry and nothing is generated.
How to add one is in
[`docs/architecture/registering-a-gate.md`](../architecture/registering-a-gate.md).

## The `sgate` utilities

`sgate` is a small CLI over the state of the repository — it is not a gate
runner:

```bash
just sgate whereami         # which checkout the installed sgate belongs to
just sgate gate-costs       # what the last cycle cost, step by step
just sgate host-load        # how busy the host is
just sgate checkout-state   # what this checkout carries
```

## Whose code runs

The Python tools are the uv project at `scripts/src`. Its environment is
`scripts/src/.venv`, so linked worktrees cannot share or overwrite one another's
source. The gate steps also bind **this checkout's package** before they run
The gate scripts also bind **this checkout's package** before they run (each
script puts its own `scripts/src` first on `sys.path`), and the CLI's
`whereami` says what it serves:

```bash
just setup
uv run --project scripts/src --group docs sgate whereami
```

`uv run --project scripts/src` keeps the project environment on PATH for the
child command, so the mise-owned external tools are available there too. A
manual `PYTHONPATH` is not the way: the gate scripts' own unit tests run them
with a minimal environment, and a package that is only on `PYTHONPATH` is
invisible to them.

## The reports

```bash
python3 scripts/detekt-summary.py    # detekt findings by rule and by place
```
