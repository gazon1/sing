"""sgate.gatekit — the pieces every gate is built from.

Every gate script had its own idea of how to answer the three questions a
caller asks of a command: did it pass, what did it find, and what do I exit
with.

This package holds those three answers once:

  * `sgate.gatekit.findings` — what a gate found, and how sure it is;
  * `sgate.gatekit.gradle` — what a module's build file declares;
  * `sgate.gatekit.paths` — where a gate is allowed to write;
  * `sgate.gatekit.cli` — the shape every gate command has.

ADR `docs/decisions/2026-10-22-the-gate-suite-runs-this-checkout.md`.
"""

from __future__ import annotations

from sgate.gatekit.cli import gate_command
from sgate.gatekit.findings import (
    ADVISORY,
    BLOCKING,
    Finding,
    advisory_findings,
    blocking_findings,
)
from sgate.gatekit.gradle import (
    blocks,
    build_files_of,
    has_block,
    included_modules,
    module_build_files,
    modules,
)
from sgate.gatekit.paths import assert_inside, generated_path, is_inside

__all__ = [
    "ADVISORY",
    "BLOCKING",
    "Finding",
    "advisory_findings",
    "blocking_findings",
    "build_files_of",
    "blocks",
    "assert_inside",
    "gate_command",
    "generated_path",
    "has_block",
    "included_modules",
    "is_inside",
    "module_build_files",
    "modules",
]
