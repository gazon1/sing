#!/usr/bin/env python3
"""check-traceability-ratchet.py — scenario coverage holes may shrink, never grow.

## Migration note
Migrated 2026-10-17 from argparse to Click (R2.1 of the script conventions).
Uses sgate.commands.base.CLEAN and VALIDATION_FAILURE for exit codes.

Why this exists (2026-10-05): the scenario layer reached 19 specs, 34 claimed
cells and 3 carriers, and nothing anywhere compared the hole count to anything.
A hole is not a mistake — it is the point of the matrix, the honest statement of
what the suite does not verify — but a *growing* hole count is a regression
nobody notices, and that is not a hypothetical here. The 15-spec auth/sync
tranche landed with zero carriers and took the matrix from 2 holes to 32 in one
commit. The diff was large, obvious, and green: no gate reads these numbers,
and `traceability validate` reports holes as information ("это не ошибка — это и
есть смысл матрицы") on the same run that a CI step then treats as a pass.

The contract is one-directional, and deliberately identical to
`check-baseline-ratchet.py` next door: filling a hole is always allowed, opening
one fails and must be justified in review. This is cheaper and more honest than
the alternative the plan rejected — a list saying "every scenario must have a
carrier" — because a hole is a legitimate state. A *ratcheting* hole count
makes growth loud and improvement optional, which is the same bargain the detekt
baseline makes and the only one that works when the honest answer is "not yet".

Two metrics, and the second one is not redundant
------------------------------------------------
`holes` is the count the user asked for. It sums over *cells*, so it cannot see
a change that leaves the number of cells alone while the number of scenarios in
trouble goes up. Measured by brute force over every per-scenario
(claimed, automated) state on both targets: 85 such trades exist, and the
simplest is a spec split. One scenario claiming `[android, desktop]` with no
carrier is 2 holes and 1 dark scenario. Split it into two specs, each claiming
one target, and give neither a carrier: still 2 holes, but now 2 dark
scenarios. Nothing was added to the suite, and one user scenario quietly
became two that nobody verifies. Splitting a spec per platform is exactly the
kind of change that looks like tidying up, so the trade is not hypothetical.

`dark_scenarios` counts rows instead of cells, and moves on that trade. Both
numbers fall when real work lands, and both are cheap to compute from files that
are already the input to `traceability validate` (no stand, no network, no test
run).

The `corpus` block, checked instead of trusted
-----------------------------------------------
The floor file also records the size of the corpus the floors were measured
against: the number of scenario rows, the number of live obligation cells (the
matrix's own denominator — a retired row is not an obligation) and the number
of carriers the scanner resolved. Those three are metadata, and metadata that
is read by nobody rots: the block on `main` said 133 specs / 260 claimed cells
/ 103 carriers while the tree measured 141 / 161 / 92, and every gate stayed
green the whole time. So they are recomputed here from the same traceability
package that renders the matrix, and a mismatch fails the gate. The block
stays in the file because it is the number a reader of a diff wants next to
the floors — but it is a claim the gate checks, not a second copy somebody has
to remember to update.

The block is optional: a floor file without one is still a floor file. A block
that IS there must be well-formed — all three keys, all integers — and a
malformed one is a readable error, not a skipped check, because a corpus claim
that is never compared is the failure this check exists to catch. And a stale
corpus is never excused by `--accept-growth`: that flag exists for the commit
that knowingly opens holes, and it does not cover a number the gate cannot
compare.

What this gate does NOT catch, stated rather than implied
---------------------------------------------------------
Two things, and the first is the deliberate way to accept growth: raising a
floor in the JSON. That edit is legal and is how a commit that knowingly opens
holes is recorded, so nothing here fails on it — the defence is that it is a
one-line diff in review next to the specs that caused it, and the ADR asks for
the reason in the commit message. It is *not* diffed against `HEAD` the way
`check-baseline-ratchet.py` diffs the baseline file, because that check has no
floor to raise: growth there is the file itself growing. Anyone who finds a way
to raise a floor without it showing in a diff has found a real hole, and the
cheapest detector is a reviewer, not another mechanism.

The second is deleting a scenario spec, which lowers both metrics. That is the
intended reading — removing an obligation is not a regression in the coverage of
what remains — but it does mean a commit that deletes specs and adds a carrier
passes here while losing coverage. The spec set is the reviewable artefact, and
`traceability validate` still fails if a spec claims a target with two carriers
or is linked twice, so deletion is visible in the diff and bounded by the
validation rules. What is deliberately not added is a floor on the number of
specs: freezing scenario count would make deleting a wrong spec a gate failure,
and a gate that punishes corrections is a gate people route around.

Usage:
  python3 scripts/check-traceability-ratchet.py [--config <path>] [--accept-growth]

Exit codes:
  0 — no metric grew (or a metric improved); 1 — a metric grew, or the check
  could not run.
"""

from __future__ import annotations

import json
import sys
from dataclasses import dataclass
from pathlib import Path

# The traceability package is installed from `scripts/src/pyproject.toml` and
# imported here rather than shelled out to the CLI, so the numbers this gate
# compares were produced by the same code the matrix was rendered from — a
# subprocess that failed to import would otherwise be indistinguishable from a
# clean run. The path insert covers the case where the repo tools are not
# installed (a bare `python3 scripts/check-traceability-ratchet.py`), and it
# comes before the imports that use it: an import that happens first is already
# bound to the installed package, which may be another checkout's.
_SRC = Path(__file__).resolve().parent / "src"
if _SRC.is_dir() and str(_SRC) not in sys.path:
    sys.path.insert(0, str(_SRC))

import click  # noqa: E402

from sgate.commands.base import (  # noqa: E402
    CLEAN,
    VALIDATION_FAILURE,
    run,  # noqa: E402
)

ROOT = Path(__file__).resolve().parent.parent

DEFAULT_CONFIG = "config/docs/traceability-ratchet.json"


@dataclass(frozen=True)
class Metric:
    """One ratcheted number and the direction that counts as regression."""

    key: str
    label: str
    worse_when: str  # "higher" — a hole count rises by getting worse


def _metrics(coverage) -> tuple[dict[str, int], list[str]]:
    """Compute the ratcheted numbers, and the ids behind the second one.

    `holes` is the matrix's own definition, reused rather than reimplemented: if
    the glyph logic ever gains a state, the hole count and the rendered `○` must
    not be able to disagree, and duplicating the predicate here is exactly how
    they would.

    `dark_scenarios` is defined over the same cells, skipping deprecated rows —
    a retired scenario is not a gap, the same argument that removed them from
    `Coverage.holes()` and, at the time, was itself a bug (a retired scenario
    was being reported as the one hole the system existed to surface). The ids
    come back separately because a failure that says "18" without saying which
    18 is a number, not a work item.
    """
    dark = [
        scenario
        for scenario, row in sorted(coverage.cells.items())
        if coverage.specs[scenario].is_claimed
        and any(cell.state.was_claimed for cell in row.values())
        and not any(cell.state.is_automated for cell in row.values())
    ]
    return (
        {
            "holes": len(coverage.holes()),
            "dark_scenarios": len(dark),
            "unreachable_cells": len(coverage.unreachable_holes()),
        },
        dark,
    )


METRICS: tuple[Metric, ...] = (
    Metric(
        key="holes",
        label="claimed (scenario, target) cells with no automation",
        worse_when="higher",
    ),
    Metric(
        key="dark_scenarios",
        label="declared scenarios with a claim and no automation on any target",
        worse_when="higher",
    ),
    Metric(
        key="unreachable_cells",
        label="claimed cells whose spec declares the tier unable to reach them",
        worse_when="higher",
    ),
)


# The three numbers the optional `corpus` block records about the corpus the
# floors were measured against. Named here so the error messages and the
# comparison read from one list.
CORPUS_KEYS: tuple[str, ...] = ("specs", "claimed_cells", "carriers")


@click.command()
@click.option("--config", default=DEFAULT_CONFIG, help=f"floor file (default: {DEFAULT_CONFIG})")
@click.option(
    "--accept-growth",
    is_flag=True,
    help=(
        "report growth as a warning instead of a failure. This exists for the "
        "commit that knowingly adds holes; the flag must be absent from the "
        "registered invocation, because a permanently-passed escape hatch is "
        "registered invocation, because a permanently-passed escape hatch is "
        "not an escape hatch."
    ),
)
@click.pass_context
def cli(ctx: click.Context, config: str, accept_growth: bool) -> None:
    """Check that scenario traceability metrics never regress (holes only shrink)."""
    config_path = ROOT / config
    if not config_path.is_file():
        click.echo(f"ERROR: ratchet file not found: {config_path}")
        raise ctx.exit(1)
    try:
        cfg = json.loads(config_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        click.echo(f"ERROR: {config_path} is not valid JSON: {exc}")
        raise ctx.exit(1)

    # Imported here, after the config check, so a missing config reports itself
    # rather than surfacing as an ImportError from inside a try/except below.
    from traceability import SCENARIOS_DIR  # noqa: PLC0415
    from traceability.coverage import build_coverage  # noqa: PLC0415
    from traceability.links import scan_all  # noqa: PLC0415
    from traceability.spec import load_specs  # noqa: PLC0415

    specs = load_specs(SCENARIOS_DIR)
    links = scan_all(specs, ROOT)
    coverage = build_coverage(specs, links)
    # The second return value is the dark-scenario id list. It is not used here —
    # the failure listing is written per cell (see below) — but `_metrics` returns
    # it because the gate's own unit tests assert on the metric computation
    # directly, and changing that signature to suit one caller would make the
    # tests worse rather than the gate.
    measured, _dark_ids = _metrics(coverage)

    # The `corpus` block records the size of the corpus the floors were measured
    # against. It is metadata, and metadata nobody reads rots: the block on
    # `main` still said 133 specs / 260 claimed cells / 103 carriers while the
    # tree measured 141 / 161 / 92, and every registered gate stayed green the
    # whole time. So the three numbers are recomputed here from the same
    # traceability package that renders the matrix, and a mismatch fails the
    # gate. The definitions are the matrix's own: `specs` is the number of
    # scenario rows, `claimed_cells` the number of live obligation cells (the
    # matrix's denominator — a retired row is not an obligation, and the
    # definition lives on `Coverage` so the renderer and this gate cannot count
    # different corpora), `carriers` the number of links the scanner resolved.
    #
    # The block is optional — a floor file without one is still a floor file —
    # but a block that IS there must be well-formed. A malformed block that was
    # skipped would be the same failure this check exists to catch: a corpus
    # claim that is never compared.
    corpus_drift: list[str] = []
    # Presence is checked by key, not by value: `"corpus": null` is a block that
    # is there and broken, not an absent block.
    if "corpus" in cfg:
        corpus = cfg["corpus"]
        if not isinstance(corpus, dict):
            click.echo(
                f"ERROR: the `corpus` block in {config_path} must be an object with "
                f"the keys {', '.join(CORPUS_KEYS)}, not {type(corpus).__name__}."
            )
            raise ctx.exit(1)
        missing = [key for key in CORPUS_KEYS if key not in corpus]
        if missing:
            click.echo(
                f"ERROR: the `corpus` block in {config_path} has no "
                f"{', '.join(missing)}. A corpus claim that cannot be compared is "
                f"not a claim."
            )
            raise ctx.exit(1)
        invalid = [
            key
            for key in CORPUS_KEYS
            if isinstance(corpus[key], bool) or not isinstance(corpus[key], int)
        ]
        if invalid:
            click.echo(
                f"ERROR: the `corpus` block in {config_path} has a non-integer "
                f"{', '.join(invalid)}. The corpus is counted in integers."
            )
            raise ctx.exit(1)
        computed = {
            "specs": len(coverage.cells),
            "claimed_cells": len(coverage.obligation_cells()),
            "carriers": len(links),
        }
        for key, actual in computed.items():
            recorded = corpus[key]
            if recorded != actual:
                corpus_drift.append(f"{key}: recorded {recorded}, measured {actual}")

    floors = {f["metric"]: f for f in cfg.get("floors", [])}
    missing = [m.key for m in METRICS if m.key not in floors]
    if missing:
        click.echo(
            f"ERROR: {config_path} has no floor for {', '.join(missing)}. A ratchet "
            f"metric without a recorded number cannot fail."
        )
        raise ctx.exit(1)

    grew: list[tuple[Metric, int, int]] = []
    for metric in METRICS:
        floor = floors[metric.key]
        allowed = int(floor["max"])
        actual = int(measured[metric.key])
        if actual > allowed:
            grew.append((metric, allowed, actual))
        elif actual < allowed:
            click.echo(
                f"check-traceability-ratchet: {metric.key} is {actual}, below its "
                f"floor of {allowed} — lower the floor in {config} so a later "
                f"regression is caught at this level"
            )

    if not grew and not corpus_drift:
        # Built from METRICS rather than written out: the third metric was
        # added to the tuple and to this gate's comparisons, and the success
        # line went on naming only the first two. A green run that does not
        # print a number cannot be read, and the line that quietly stopped
        # counting is how a metric becomes decorative.
        measured_parts = ", ".join(f"{measured[metric.key]} {metric.key}" for metric in METRICS)
        click.echo(
            f"check-traceability-ratchet: OK — {measured_parts}, "
            f"{len(links)} carrier(s) across {len(specs)} spec(s)"
        )
        raise ctx.exit(CLEAN)

    if grew:
        click.echo("")
        for metric, allowed, actual in grew:
            click.echo(
                f"check-traceability-ratchet: FAIL — {metric.key} grew from {allowed} "
                f"to {actual} (+{actual - allowed})"
            )
            click.echo(f"  {metric.label}")
        click.echo("")
        click.echo("These are scenarios the suite claims to verify and does not. Holes are")
        click.echo("normal — a matrix with none of them is a matrix nobody believes — but a")
        click.echo("count that only ever goes up is a queue nobody drains:")
        # Iterated over the CELLS, not over `dark_ids`. Listing only fully-dark scenarios
        # was correct while every scenario was either fully covered or fully uncovered, and
        # stopped being correct the moment a scenario got one target and not the other:
        # `CAL-SYNC-SYSTEM-01` has a desktop carrier, so its android hole — an ordinary
        # hole, and one a reader is expected to go and close — never appeared in this
        # listing at all. The number said 40 and the list showed 34, with the difference
        # being exactly the holes that a partial fix had made easy to forget. The cell is
        # the unit the matrix is drawn in, so it is the unit this list is written in too.
        for scenario in sorted(coverage.cells):
            for target, cell in sorted(coverage.cells[scenario].items()):
                if cell.state.was_claimed and not cell.state.is_automated:
                    click.echo(f"  {coverage.glyph(scenario, target)} {scenario} [{target}]")
        click.echo("")
        click.echo("Either attach a carrier (the cheapest path is a reachability probe")
        click.echo(
            "first — see .agents/skills/singularity-todo-scenario-traceability/SKILL.md), or"
        )
        click.echo("state the growth in the commit message and re-run with --accept-growth.")
        click.echo("Note that the spec's own comment header is the only place the plan is")
        click.echo("recorded, so a hole opened here can be opened without anyone noticing.")

    if corpus_drift:
        click.echo("")
        click.echo("check-traceability-ratchet: FAIL — the `corpus` block does not match")
        click.echo("the corpus this tree actually has.")
        for line in corpus_drift:
            click.echo(f"  {line}")
        click.echo("")
        click.echo("The block records the corpus the floors were measured against, and it is")
        click.echo("recomputed here from the same package the matrix is rendered from — so a")
        click.echo("mismatch means the recorded numbers are stale. Update them in the floor")
        click.echo("file, or drop the block: a number nobody checks is a number nobody reads.")

    # `--accept-growth` excuses a metric that grew. It does NOT excuse a stale
    # corpus: the escape hatch exists for the commit that knowingly opens
    # holes, and a corpus claim that does not match the tree is not a hole
    # someone accepted — it is a number the gate cannot compare. The two
    # conditions are independent, so the exit code is decided on both: with
    # growth accepted AND a stale corpus, the run still fails, because the
    # alternative is a gate that prints a corpus failure and exits 0.
    exit_code = CLEAN if (accept_growth and grew and not corpus_drift) else VALIDATION_FAILURE
    raise ctx.exit(exit_code)


if __name__ == "__main__":
    raise SystemExit(run(cli))
