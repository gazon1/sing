---
title: "The publication caps follow the measured branch, not the estimate of last month"
date: 2026-12-26
status: accepted
tags: [ci, allure, github-pages]
---

# Context

The nightly publication of the Allure report failed on 2026-12-26, and it had
been failing every night since the branch grew past the helper's cap:

    {"error": "tarball holds 4346510769 bytes, more than the 4294967296 allowed",
     "extracted": false, "http_status": 200, "status": "malformed-tarball"}

The fetch before it had answered `http=200 bytes=577138101` — the branch was
there, and the helper refused to unpack it.

The caps in `scripts/ci/allure_pages.py` were sized in November against the
branch of that day: the legacy root-level reports (~25 000 files) plus the
retention window of twenty reports per population, estimated at ~4 900 files
each — "about 220 000 files and 1.2 GB". The estimate is what went stale, and
it went stale for a reason the estimate did not carry: **a published report
carries its own Allure history**, so a report grows with the suite instead of
staying at the size it was when it was written.

Measured on the branch of 2026-12-26 (the tarball the failing job fetched):

| Fact | Value |
|---|---|
| tarball members | 289 858 |
| regular-file bytes | 4 346 510 769 (4.05 GiB) |
| compressed tarball | 577 138 101 (550 MiB) |
| per-run publications | 19 (`fast`) + 20 (`full`) — the retention window |
| one publication | 7 216 files, 121 932 343 bytes (116 MiB) |

The caps in the helper were 500 000 members and 4 GiB of bytes. The byte cap is
below the steady state the retention window itself produces, so the pipeline
fails on the day the history reaches it — which is exactly what
`docs/decisions/2026-11-11-the-publication-helper-owns-retention.md` calls out
as the failure a cap must not have: *"A cap that normal operation reaches is
not a safety feature; it is a pipeline that fails on the day the history grows
past it."* That record also says what to do when it happens: *"A history that
grows past them needs a new number and a reason, not a bigger constant."*

# Idea

1. **Raise the numbers.** The cap is a disk guard, not a size contract; a guard
   that the normal operation reaches has to move.
2. **Keep the guard, sized against the branch.** Measure the branch, publish the
   measurement, and let a test hold the cap above it.
3. **Bound the tree by bytes instead of by count.** The retention window counts
   publications (twenty per population); the bytes of those publications are
   not bounded by the count, because every report carries a growing history.
   Lowering the window would bound the bytes, and it would change a published
   contract — the number of reports the site keeps.
4. **Fail the job loudly.** A tarball that is far past the cap is not the
   branch this repository published, and unpacking it is how a disk gets filled.

# Decision

**The caps are re-sized against the measured branch: 1 000 000 members and
16 GiB of bytes** — twice the measured steady state of 2026-12-26, so the
pipeline keeps working while the reports keep growing.

The measurement is a dated fact and lives in two places: the comment above the
constants and the test that holds the cap above it. The test asserts the caps
against the measured numbers, so the moment the branch outgrows them again the
test fails and the numbers are re-measured in the same commit. The guard stays:
a tarball far past these numbers is refused, and it is refused loudly.

The retention window (twenty reports per population) is **not** changed here.
It is a published contract of
`docs/decisions/2026-11-10-allure-publication-latest-history-and-retention.md`,
and lowering it to bound the bytes is a decision about what the site keeps —
not a decision a failing job gets to make.

# Rationale

- The publication job is advisory by decision
  (`2026-11-19-the-allure-publication-does-not-block-a-merge-or-a-release.md`),
  but a nightly job that fails every night is a job nobody reads. The failure
  hid the fact that the branch had outgrown the cap, and it would have hidden it
  for as long as nobody read the log.
- The numbers in the helper are the ones the previous decision asked to keep
  honest: *"sized against the branch, not against a guess"*. The guess was
  four months old and the branch had doubled since; the measurement is the
  branch of today.
- Twice the measured steady state is a margin, not a target. A report grows
  with the suite, so the next doubling is a question of weeks, not years — and
  the test above the cap is what turns that question into a failing test rather
  than a failing publication.
- The window is left alone because the bytes it produces are the consequence of
  a decision the maintainer made about the site, and the helper is not the place
  to undo it.

# Consequences

- The nightly publication unpacks a tree of ~4.8 GB (measured on the branch of
  2026-12-26: 289 565 files extracted in 64 s) and the report build copies it
  into the publish tree, so the job needs ~10 GB of disk on the runner. The
  branch was already at that order of magnitude before this change — the last
  successful publication handled a tree of the same size and the copy with it.
- The caps are dated numbers in a comment and in a test. When the branch grows
  past them again, both are updated in one commit with the new measurement —
  and the reason for the new number is recorded there.
- The byte growth of the branch is not bounded by the retention count. The
  count is bounded (twenty per population); the bytes are not, because every
  report carries its own Allure history. A branch that has to be bounded by
  bytes needs either a smaller window or reports without their own history, and
  both are decisions about the published site — they are recorded here as the
  open question, not settled by this change.
- Nothing about the publication contract changes: the same tree is published,
  the same state is written, and the same guard refuses a tarball that is far
  past the branch.

# Links

- Failing run: `CI` schedule on `dev`, run 51911730720, job `Publish Allure Pages`
- Code: `scripts/ci/allure_pages.py`, `scripts/tests/test_allure_pages.py`
- Prior decisions:
  - `docs/decisions/2026-11-11-the-publication-helper-owns-retention.md` — the
    caps, and the rule that a history growing past them needs a new number and a
    reason
  - `docs/decisions/2026-11-10-allure-publication-latest-history-and-retention.md`—
    the retention window the measurement is made against
  - `docs/decisions/2026-11-19-the-allure-publication-does-not-block-a-merge-or-a-release.md`—
    the publication is advisory
