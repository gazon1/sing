---
title: 'The preview cache bounds its images by bytes and keeps its entries by use'
date: 2026-12-27
status: accepted
tags: ['link-preview', 'cache', 'eviction', 'performance']
issue: '#4082'
---

# The preview cache bounds its images by bytes and keeps its entries by use

## Context

The link-preview cache had one bound: at most 500 entries, evicted oldest-fetch
first. Two things were wrong with that.

The bound was a *count*, and the thing that actually costs disk is bytes. 500 entries
at the per-image limit of 512 KiB is about 250 MiB of preview images — a lot of disk
for a cache of derived, disposable data, and a number nobody had chosen on purpose.

The eviction order was *by fetch time*, which is not the same as by use. A preview
fetched long ago and opened yesterday is worth more than one fetched yesterday and
never opened, and the count bound evicted the first one first.

There was also no age bound at all. The six-hour constant in the cache is a
*freshness* threshold — when to ask the network again — and it was doing duty as a
retention rule, which it is not. A stale entry stayed on disk for ever, as long as
the cache stayed under 500 entries.

## Idea

Three policies, three names, each answering a different question:

- **freshness** — when is the metadata too old to be trusted, and worth asking the
  network again;
- **retention** — how long may an unused entry stay;
- **eviction** — which entry goes when a bound is exceeded.

And a second bound, in the unit that matters: bytes.

## Decision

**Freshness** stays at six hours, unchanged, and still only decides when to
refresh. A stale entry is still served — the stale-while-refresh behaviour is
untouched.

**Retention** is new: `MAX_RETENTION_MILLIS`, 30 days. An entry nobody has used for
a month is removed, even when the cache holds far fewer than 500 entries. Cleanup
runs at bounded lifecycle points — when the cache is read into memory and when it is
mutated — not on a timer and not on a background poll.

**Eviction by count** is now least-recently-used. The order is by `lastAccessedAt`,
with the key as the tie-breaker, so two entries used at the same instant evict in a
fixed order rather than in whatever order the map happened to yield. `fetchedAt` is
not a proxy for last use and is not used as one.

**`lastAccessedAt` is written where the preview is used**, and only there: the slot
publishes a ready preview, and that is what marks the entry as used. Passive
observation — a Flow emitting, a screen recomposing — does not mark anything. The
writes are coalesced over a five-minute window, so a screen that shows the same
preview repeatedly does not write to the DataStore on every recomposition.

**Bytes are bounded separately**: `MAX_IMAGE_TOTAL_BYTES`, 64 MiB, over the image
files. When the total exceeds it, images are evicted oldest-use-first — the same LRU
order — until it does not.

**An evicted image leaves its metadata alone.** The card degrades to text-only. This
is the point of separating the two bounds: an image is the expensive part, and it is
the part that can go. The text of a preview is small and useful.

**A clock that jumps backwards does not make an entry immortal.** An access time
from the future is clamped to the current time, so an entry cannot sit at the back of
the LRU for ever.

The persisted record gained two fields, `imageId` and `lastAccessedAt`. A record
written before them decodes with a defined default — the last-accessed time falls
back to the fetch time — so an existing cache is not thrown away and no migration is
needed.

## Rationale

A count bound is not a disk budget. 512 KiB is the *most* an image may be; the
typical one is far smaller and the distribution is unknown, so a count of 500 means
anything between a few megabytes and 250. A budget that is not in the unit of the
resource is not a budget.

Evicting the image and keeping the text is the only ordering that matches what the
data is worth. The metadata is a title and a description — small, and the reason the
preview exists at all. The image is the expensive part and the part that a slow
network can replace. A cache that drops the whole preview because a picture did not
fit has thrown away the useful thing with the expensive one.

LRU is what "least recently used" is for, and `fetchedAt` was never a stand-in for
it: a preview opened yesterday and fetched last week is in use, and the fetch time
said otherwise.

The access signal is written at the point of use because that is the only place the
question "is this preview being looked at?" can be answered honestly. A collector
that observes the cache is not a reader of the preview; counting observation would
mark everything as recently used and make the LRU order the order of nothing.

Coalescing the writes is what keeps the signal cheap. Without it, a list of fifty
previews would write fifty DataStore records on every recomposition — a disk write
per frame, for a hint that only matters at eviction time.

## Consequences

- The cache documents three policies with three names, and none of them does another
  one's job.
- A preview that was used recently survives count-based eviction ahead of one that
  was not, even if the latter was fetched more recently.
- The retained image bytes stay under 64 MiB after a completed write, and the
  eviction order that gets them there is deterministic and documented.
- The retention age (30 days) is a named internal constant, distinct from the
  six-hour freshness threshold; changing either is a one-line policy change with a
  test behind it.
- Records written by an earlier version decode without a migration and without a
  cache reset.
- `lastAccessedAt` is only as good as the moment it is written: a preview that is
  never shown again is never marked as used, which is the intent.
- The image budget is enforced against the files that are on disk, so a file that a
  failed write left behind counts until the reconciler removes it.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewCache.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/PreviewRecordCodec.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewSlot.kt`
- Issue #4085 (retention and LRU), #4082 (byte budget), #4084 (storage)
