---
title: "The Renovate gate proves extraction, not updates"
date: 2026-12-21
status: accepted
tags: ["ci", "gates", "renovate"]
issue: "#3690"
---

# The Renovate gate proves extraction, not updates

## Context

The `Static gates` CI job runs the repository's own tooling tests:
`python3 -m unittest discover -s scripts/tests`. One of them asks a real Renovate CLI
(the pinned container image, against a throwaway git fixture) which dependencies the
repository's `renovate.json` extracts from `gradle.properties`. The claim is a closed set:
exactly four — the Android Gradle Plugin, KSP, the Koin compiler plugin and the Kover
aggregation plugin — with the right values, the right datasource, and point replacements
that touch one line and no other.

The test asked Renovate for that set in `--dry-run=lookup` mode and read the
`packageFiles with updates` log message. That message is not the extraction result. It
lists the dependencies that HAVE an update, and a dependency whose registry lookup failed
is simply absent from it: the lookup error is logged, the dependency disappears, and the
set the assertion sees is smaller than the set Renovate extracted. The gate therefore
measured two things at once — the configuration and the reachability of the registries —
and reported the second as if it were the first.

On 2026-12-21, on PR #3690, the Maven lookups for the four Gradle plugins did not answer
on the runner. Renovate spent about five minutes retrying, reported no `regex` package
file, and the gate failed with `unexpected extracted deps: []` — an empty set, which is
the signature of a failed lookup rather than of a broken configuration. The same commit
had passed the same gate minutes earlier, from the same files.

## Idea

Ask Renovate the question the proof is about, in the mode that answers it.

## Decision

**The extraction proof runs Renovate with `--dry-run=extract` and reads the
`Extracted dependencies` message.** Extraction is a local operation over the files: it
applies the regex managers, resolves the templates and reports every dependency it found,
independently of any registry. The set the assertion sees is the set Renovate extracted,
so a missing dependency is a fact about the configuration and never about the network.

**The npm and pep621 proof keeps the lookup mode.** Its assertions are about fields the
lookup stage produces — a dependency disabled by a `packageRule` carries its `skipReason`
there and nowhere else — so extraction alone cannot answer it. That proof still depends
on the npm and PyPI registries, and this ADR does not claim otherwise.

## Rationale

**The instrument has to answer the question that is being asked.** The claim is about
extraction: which dependencies does this configuration produce from this file. Lookup mode
answers a different question — which dependencies have an update — and it answers it only
for the ones the registry confirmed. Using it as the extraction proof made the gate's
verdict depend on a network the gate does not own.

**A dependency that vanishes is not a dependency that was never there.** The failure mode
is the dangerous one: the empty set reads as "the configuration extracts nothing", and the
natural reaction is to change the configuration. The configuration was correct. A gate
whose failure points at the wrong thing teaches the reader to edit the wrong file.

**Extraction is the stronger statement.** In lookup mode a dependency is reported only if
it also has an update, so the negative assertions — that the decoy properties
(`wireVersion`, `otherVersion`, `kspVersionExtra`, `notAgpVersion`) are not extracted — are
weaker than they look: a decoy that happened to have an update would be reported, and one
that did not would be indistinguishable from one that was never extracted. Extraction
reports every match, so the negative assertions now cover the whole extracted set.

## Consequences

- The extraction proof needs no network: the Renovate container image and the fixture are
  enough. A registry that is slow, rate-limited or unreachable can no longer turn this
  gate red.
- The proof is faster. The module runs in about 22 s locally, against about 91 s before,
  because the maven lookups are gone.
- The proof is unchanged in what it accepts: the same four dependencies, the same values,
  the same datasource and versioning, the same `replaceString` shape, and the same
  negative assertions — all read from the real Renovate CLI, not from a re-implementation
  of its matching.
- A broken configuration still fails the gate. Dropping the KSP manager, or loosening the
  AGP manager so that it matches every property, both fail it — measured, not assumed.
- The npm and pep621 proof still needs the npm and PyPI registries, and still fails when
  they are unreachable. That is a known limit of this ADR, not a solved problem.

## Links

- `scripts/tests/test_renovate_gradle_properties_managers.py`
- `renovate.json`
- `.github/workflows/ci.yml`
