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
sgate whereami         # which checkout the installed sgate belongs to
sgate gate-costs       # what the last cycle cost, step by step
sgate host-load        # how busy the host is
sgate checkout-state   # what this checkout carries
```

## Whose code runs

On a machine with several checkouts of this repository, the `sgate` on PATH is
an editable install of *one* of them. The gate steps bind **this checkout's
package** before they run (`scripts/package-binding.py`), and the preflight
says so when the installed one belongs elsewhere:

```bash
python3 scripts/ci/setup-local-tools.py    # uv venv + editable install of scripts/src
export PATH="$HOME/.venvs/singularity-todo-$(basename "$PWD")/bin:$PATH"
sgate whereami                            # the checkout the sgate belongs to
```

A manual `PYTHONPATH` is not the way: the gate scripts' own unit tests run
them with a minimal environment, and a package that is only on `PYTHONPATH` is
invisible to them.

## The reports

```bash
python3 scripts/detekt-summary.py    # detekt findings by rule and by place
```
