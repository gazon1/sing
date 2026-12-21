#!/usr/bin/env python3
"""test-evidence.py — what failed, and where the evidence for it is.

Thin compatibility wrapper around :mod:`evidence.reporter`. The implementation
lives in `scripts/src/evidence/` so tests and other tools can import it as a
normal package.

See `evidence/reporter.py` (and this file's git history) for the full
behavioural contract.
"""

from __future__ import annotations

import pathlib
import sys

# Make the in-checkout package importable before any installed copy.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

from evidence.reporter import main  # noqa: E402

if __name__ == "__main__":
    sys.exit(main())
