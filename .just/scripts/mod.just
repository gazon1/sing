# ==============================================================================
# 📜 SCRIPTS — bench, refresh-decisions, android-ui-tests, os-validate
# Wrappers around existing project scripts in ./scripts/
# ==============================================================================
#
# There is deliberately no OpenSpec path constant here. An earlier version had
# `OPENSPEC_BIN := "/home/<user>/.nvm/..."`, which was wrong twice over: it named
# one developer's machine, and the `os-validate` recipe reads a *shell* variable
# (`${OPENSPEC_BIN:-}`) rather than a just variable (`{{OPENSPEC_BIN}}`), so the
# constant never reached the recipe at all. The recipe resolves the CLI itself —
# env override → PATH → `npx` — which is what the comment in the recipe says.

[group('scripts')]
[doc('Measure RSS/VmPeak of running desktop app (auto-detects PID)')]
[working-directory(justfile_directory())]
bench pid="":
    #!/bin/bash
    set -euo pipefail
    if [ -z "{{pid}}" ]; then
        ./scripts/ram-bench.py
    else
        ./scripts/ram-bench.py {{pid}}
    fi

[group('scripts')]
[doc('Backtest the docs index: which concepts a commit range affects (CSV)')]
[working-directory(justfile_directory())]
docs-backtest range="HEAD~30..HEAD":
    #!/bin/bash
    set -euo pipefail
    # The consumer is whoever asks "would the docs index have flagged the right
    # concepts for the last N commits?" — the harness existed with no way to
    # reach it, which is not a tool. The range is an argument so the question
    # stays reproducible: the same range gives the same CSV.
    python3 scripts/documentation/backtest.py {{ quote(range) }}

[group('scripts')]
[doc('Rebuild docs/decisions/DIGEST.md from dated entries')]
[working-directory(justfile_directory())]
refresh-decisions:
    #!/bin/bash
    set -euo pipefail
    python3 scripts/refresh-decisions-digest.py

[group('scripts')]
[doc('Run Android UI Automator tests (auto-detects adb device)')]
[working-directory(justfile_directory())]
android-ui-tests serial="":
    #!/bin/bash
    set -euo pipefail
    if [ -z "{{serial}}" ]; then
        python3 scripts/run-android-ui-tests.py
    else
        python3 scripts/run-android-ui-tests.py {{serial}}
    fi

[group('scripts')]
[doc('Validate all OpenSpec change artifacts (advisory — does not block)')]
[working-directory(justfile_directory())]
os-validate:
    #!/bin/bash
    set -euo pipefail
    # Resolve the CLI instead of hardcoding one developer's nvm path, which made this
    # recipe fail on every other machine. Order: an explicit override, a global
    # install on PATH, then npx (what CI uses).
    if [ -n "${OPENSPEC_BIN:-}" ] && [ -f "${OPENSPEC_BIN}" ]; then
        node "${OPENSPEC_BIN}" validate --all --json --strict
    elif command -v openspec >/dev/null 2>&1; then
        openspec validate --all --json --strict
    else
        npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
    fi

[group('scripts')]
[doc('Fetch GitHub issues into config/docs/issues-snapshot.json (needs network)')]
[working-directory(justfile_directory())]
issues-refresh:
    #!/bin/bash
    set -euo pipefail
    python3 scripts/refresh-issues-snapshot.py

[group('scripts')]
[doc('Show where the detekt suppressions actually are (baseline composition)')]
[working-directory(justfile_directory())]
baseline-composition top="":
    #!/bin/bash
    set -euo pipefail
    # The consumer is a human reading a baseline change: the baseline file
    # carries no marker saying which rules are live, so "which of these 53
    # suppressions are for a rule that cannot report?" was a hand computation,
    # and the hand computation was wrong once already. This prints the numbers
    # instead, from the same parser the ratchet gate uses.
    if [ -z "{{top}}" ]; then
        python3 scripts/measure-baseline-composition.py
    else
        python3 scripts/measure-baseline-composition.py --top {{top}}
    fi
