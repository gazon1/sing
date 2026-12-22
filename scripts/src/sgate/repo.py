"""sgate.repo - repo-root resolution and path constants.

An editable install can derive the checkout from its source location. A wheel
installed into a clean environment cannot, so imports must not assert that the
package directory happens to sit under a repository. Installed entry points
locate the checkout from the current working directory instead.
"""

from __future__ import annotations

import pathlib


def _is_checkout(path: pathlib.Path) -> bool:
    """Whether `path` carries the repository's two root markers."""
    return (path / ".git").exists() and (path / "scripts").is_dir()


def _repo_root() -> pathlib.Path:
    """The checkout for this process, or the package-relative fallback.

    The source layout is authoritative for an editable install. A non-editable
    wheel is imported only to prove its surface; when it is run from inside a
    checkout, the current directory walk supplies the repository root.
    """
    source_root = pathlib.Path(__file__).resolve().parent.parent.parent.parent
    if _is_checkout(source_root):
        return source_root
    current = pathlib.Path.cwd().resolve()
    for candidate in (current, *current.parents):
        if _is_checkout(candidate):
            return candidate
    return source_root


ROOT: pathlib.Path = _repo_root()

# The importable package root — the directory that holds the `sgate` package.
#
# It is a constant rather than a string repeated in the callers because a path
# written out twice is a path that drifts: the callers that need "this
# checkout's code" all need *this* directory, and the check that they do is
# the check that they point at the same place.
SRC: pathlib.Path = ROOT / "scripts" / "src"

# Performance baselines
GATE_BENCHMARKS_JSON: pathlib.Path = ROOT / "config" / "docs" / "gate-benchmarks.json"

# The published cost of the verification loop
GATE_COSTS_MD: pathlib.Path = ROOT / "docs" / "testing" / "gate-costs.md"
COVERAGE_COST_PROPERTIES: pathlib.Path = ROOT / "config" / "docs" / "coverage-cost.properties"

# The measurement of the cycle that just ran. Untracked: it is a reading of this
# machine at this moment, and the committed baseline is what survives it.
CYCLE_STEPS_JSON: pathlib.Path = ROOT / "build" / "diagnostics" / "cycle-steps.json"
