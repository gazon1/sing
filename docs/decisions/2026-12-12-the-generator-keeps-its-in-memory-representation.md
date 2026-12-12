---
title: "The generator keeps its in-memory representation"
date: 2026-12-12
status: accepted
tags: [performance, measurement, generator, import-cli]
---

# The generator keeps its in-memory representation

## Context

The synthetic dataset generator of #3090 materializes the whole dataset in
memory: it builds the payload, validates it, encodes it to JSON bytes and
publishes it as a backup archive or as a dataset directory. Three changes
landed on top of that and each of them was suspected of making the
representation too expensive:

- #3446 introduced a prepared-dataset boundary: the payload and the manifest
  are encoded once, and the encoding is what the manifest's checksum covers.
- #3450 replaced the hand-written text templates with Datafaker providers.
- #3451 replaced the hand-written graph algorithms with JGraphT
  (`GnmRandomGraphGenerator`, a cycle detector), which materializes a graph
  of the dependency edges.

The suspicion was reasonable: the generator is asked for datasets of ~100k
tasks, and both libraries add work inside the hot loop. #3449 was opened to
measure the cost before deciding, explicitly, whether streaming or a
specialized graph store is warranted — and explicitly allowing the answer to
be "neither".

The measurements are in
`docs/architecture/generator-resource-usage/README.md`, with the raw reports
next to it.

The reports are merged by kind, not by a single rule over every number: a
**time** is the minimum of the runs (the fastest run is what the code costs
on that machine), a **peak** of heap or RSS is the maximum (the hungriest run
is what the generator occupies), and everything else — the seed, the resolved
parameters, the counts, the sizes, the versions — is the value the runs must
agree on. Taking the minimum of a peak would understate the memory by exactly
the spread the repeated runs exist to expose.

## Idea

Measure the phases of the path (generate, validate, prepare, publish) with a
fixed heap and a fixed seed, on the same profile before and after the three
changes, and let the numbers decide.

## Decision

The generator **keeps its in-memory representation**. There is no streaming
mode, no specialized graph storage, and no partial-encoding pipeline.

The measurement also becomes a permanent part of the repository: the `bench`
command of the CLI, the `:import-cli:generatorBench` Gradle task and
`scripts/measure-generator-resources.sh` are how the question is asked again
when the numbers change.

## Rationale

At the largest provided profile (100k tasks, seed 4242, `-Xmx8g`):

- the generator path (generate + validate + prepare) costs 865 ms, against
  837 ms before #3446/#3450/#3451 — the three changes together cost the
  generator **nothing**: generation got 2.6 times faster, validation got
  3.6 times slower, and the two cancel out;
- the peak heap is 2.5 GB and the peak RSS is 2.8 GB;
- Datafaker's share is 56 ms (~2 % of the whole path);
- JGraphT's share is 5 ms for the dependency graph and 331 ms for the
  validator's adapter and cycle detection;
- the largest practical fixture (200k tasks as a dataset directory) costs
  3.3 s and 4.3 GB of heap.

Streaming would break exactly the things the generator is for: the
byte-exact checksum of the manifest, the equivalence of the archive form and
the directory form, and the verified atomic publication of #3428. It would
buy the removal of a few seconds and a couple of gigabytes on a machine that
has 64 of them.

The measurements do not say "this is free". They say the cost is small
compared with what a change would cost, and they say what the cost is, in
numbers a reader can check.

## Consequences

- The generator's memory use grows roughly linearly with the number of tasks:
  2.5 GB at 100k, 4.3 GB at 200k. A dataset of a million tasks would need
  roughly 20 GB and would not fit in the 8 GB heap the measurement uses.
  That is the point at which this decision is revisited — along with a
  generator that has to run on a machine with less than 4 GB of RAM, or a CI
  job that runs 100k regularly enough for 2.8 GB of RSS to matter.
- The measurement is a number, not a gate. No CI threshold depends on it, and
  the numbers in the document belong to the machine that produced them.
- The numbers are noisy: the machine is shared, and the same measurement
  differs by up to half between runs. The protocol (several JVMs, the minimum
  of the times and the maximum of the peaks, the spread written next to the
  numbers, and the before/after pair measured run after run so both sides see
  the same load) is part of the evidence.
- The generator keeps the exact-byte, manifest and publication contracts it
  has today. None of them is at risk, because nothing in the representation
  moved.

## Links

- Issues: https://github.com/gazon1/sing/issues/3449,
  https://github.com/gazon1/sing/issues/3446,
  https://github.com/gazon1/sing/issues/3450,
  https://github.com/gazon1/sing/issues/3451
- The measurements and the raw reports:
  `docs/architecture/generator-resource-usage/README.md`
- The command: `import-cli/src/main/kotlin/com/singularity/todo/importer/GeneratorBenchCommand.kt`
- The script: `scripts/measure-generator-resources.sh`
- The publication this decision does not touch:
  `docs/decisions/2026-12-11-generated-datasets-are-published-atomically.md`
