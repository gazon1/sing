# Maestro/scripts

## Deleted scripts (2026-10-18)

These scripts have been removed. Their functionality lives elsewhere.

| File | Replaced by |
|---|---|
| `wait-for-boot.sh` | `scripts/src/emulator/_startup.wait_for_device_ready()` — called by `python3 -m emulator` inside `scripts/run-maestro-e2e.py` |
| `check-tags.sh` | `scripts/ci/validate-maestro-selectors.py` — called from the `validate-selectors` job of `e2e.yml` |

## Current canonical tools

The single source of truth for device management is `scripts/src/emulator/`:

- `ensure-emulator` → `uv run --project scripts/src ensure-emulator`
- `run-maestro` → `uv run --project scripts/src run-maestro`

For Maestro flow validation, use `scripts/ci/validate-maestro-selectors.py` (the blocking gate in CI).
