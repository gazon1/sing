#!/usr/bin/env python3
# no-sgate: this script measures the configuration cache of one Gradle task — it
# judges nothing about the tree it sits in, it only says whether the cached
# configuration carries the model of the build.
"""verify-source-roots-configuration-cache.py — does the cached configuration
carry the model of the build?

The model of the source roots is collected at CONFIGURATION time — a module's
source sets are final only after every build script has run — and travels to
the task as DATA. The question this script answers is the one a reader of the
ADR has to be able to answer too: does the cached configuration really carry
that data, or is the model collected again on every run?

The answer is MEASURED, not asserted:

  1. the model is written, and its content is remembered;
  2. the model file is DELETED — so nothing on disk can be the answer;
  3. the gate runs with the configuration cache;
  4. the model has to come back, with the SAME content, and the run has to
     say that it reused the cache entry.

A model that is collected again on every run would not come back at all with
the configuration cache switched on — the cached configuration would have no
data to hand to the task.

Usage:
    python3 scripts/verify-source-roots-configuration-cache.py [gradle-entry]

Exit codes:
    0 — the cached configuration carries the model
    1 — it does not (the reason is printed)
    2 — the measurement could not be made
"""

from __future__ import annotations

import hashlib
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
MODEL = ROOT / 'build' / 'source-roots' / 'model.tsv'
LOGS = ROOT / 'build' / 'diagnostics'
TASK = 'verifySourceRootsInventory'
#: The wording of the marker belongs to Gradle, not to us. A gate that knows
#: one sentence breaks when Gradle says it another way — and it breaks
#: SILENTLY, because the run still succeeds.
REUSE_MARKERS = (
    'configuration cache entry reused',
    'reusing configuration cache',
)

CLEAN = 0
FINDINGS = 1
UNREADABLE = 2


def _digest(path: pathlib.Path) -> str:
    """The content of a file, as a digest — the model's identity."""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _run(gradle: str, arguments: list[str], log: pathlib.Path) -> subprocess.CompletedProcess:
    """A Gradle run, with its output in a file of its own."""
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open('w', encoding='utf-8') as handle:
        return subprocess.run(
            [gradle, *arguments],
            cwd=ROOT,
            stdout=handle,
            stderr=subprocess.STDOUT,
            check=False,
        )


def _reused(text: str) -> bool:
    """Did the run say that it reused the cache entry?"""
    lowered = text.lower()
    return any(marker in lowered for marker in REUSE_MARKERS)


def verdict(reuse_log: str, before: str, after: str | None) -> tuple[int, str]:
    """The verdict of the measurement: the exit code and the reason.

    `after` is None when the model is not there at all.
    """
    if not _reused(reuse_log):
        return FINDINGS, 'the second run did not reuse the cache entry'
    if after is None:
        return FINDINGS, 'the model was not written from the cached configuration'
    if before != after:
        return FINDINGS, 'the model from the cached configuration differs'
    return CLEAN, 'the cached configuration carries the model of the build'


def _fail(reason: str) -> int:
    """A measurement that could not be made."""
    print(f'verify-source-roots-configuration-cache: {reason}', file=sys.stderr)
    return UNREADABLE


def main(argv: list[str]) -> int:
    gradle = argv[0] if argv else str(ROOT / 'gw')

    if not MODEL.is_file():
        written = _run(gradle, [TASK, '--quiet'], LOGS / 'cache-first.log')
        if written.returncode != 0 or not MODEL.is_file():
            return _fail(f'the model was not written: see {LOGS / "cache-first.log"}')

    before = _digest(MODEL)

    # The model is DELETED: nothing on disk can be the answer any more.
    MODEL.unlink()
    stored = _run(gradle, ['--configuration-cache', TASK], LOGS / 'cache-store.log')
    if stored.returncode != 0:
        return _fail(f'the gate failed: see {LOGS / "cache-store.log"}')

    MODEL.unlink(missing_ok=True)
    reused = _run(gradle, ['--configuration-cache', TASK], LOGS / 'cache-reuse.log')
    reuse_log = LOGS / 'cache-reuse.log'
    text = reuse_log.read_text(encoding='utf-8') if reuse_log.is_file() else ''
    if reused.returncode != 0:
        return _fail(f'the second run failed: see {reuse_log}')

    after = _digest(MODEL) if MODEL.is_file() else None
    code, reason = verdict(text, before, after)
    if code == FINDINGS:
        print(f'verify-source-roots-configuration-cache: {reason}:', file=sys.stderr)
        print(f'  before {before}', file=sys.stderr)
        print(f'  after  {after}', file=sys.stderr)
        print(text, file=sys.stderr)
        return FINDINGS

    print('The cached configuration carries the model of the build:')
    print('  the model file was deleted, the second run reused the cache entry,')
    print(f'  and the model came back with the same content ({after}).')
    return CLEAN


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
