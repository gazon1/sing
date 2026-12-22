"""sgate — unified CLI package for singularity-todo gate scripts.

The public API is `__all__`, and nothing else: the names in it are the names
a caller may use. The modules behind the package are not listed here — a list
of them written by hand is a list that loses a module, and the one this
docstring used to carry had been missing `gatekit`, `controls`,
`gate_manifest`, `models` and `gate_reachability` for weeks.

One place holds the inventory, and it reads it from the files:

  * `scripts/tests/test_sgate_module_inventory.py` — that every module
    imports, and that no module is shadowed by a package of the same name.

`KIWI_UNAVAILABLE` (4) is still defined for compatibility with the scripts
that used to be dispatched as gates, but no check emits it: the Kiwi TCMS
stand is gone, and the three traceability checks that used to declare
themselves Kiwi-dependent never needed it. A soft skip that reads as a pass
is worse than a hard failure.
"""

from __future__ import annotations

__version__ = "0.1.0"

from sgate import log, output, repo
from sgate.commands.base import (
    CLEAN,
    CONFIG_ERROR,
    INTERNAL_ERROR,
    IO_ERROR,
    KIWI_UNAVAILABLE,
    VALIDATION_FAILURE,
    GateCommand,
)

# Public re-exports
click = __import__("click")

logger = log.logger  #: loguru.logger — structured logging
gate_fail = output.gate_fail
gate_warn = output.gate_warn
is_ci = output.is_ci

__all__ = [
    "__version__",
    "click",
    "logger",
    "gate_fail",
    "gate_warn",
    "is_ci",
    "GateCommand",
    "CLEAN",
    "VALIDATION_FAILURE",
    "IO_ERROR",
    "CONFIG_ERROR",
    "KIWI_UNAVAILABLE",
    "INTERNAL_ERROR",
    "log",
    "output",
    "repo",
]
