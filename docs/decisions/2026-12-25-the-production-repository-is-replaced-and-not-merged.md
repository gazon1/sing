---
title: 'The production repository is replaced, not merged'
date: 2026-12-25
status: accepted
tags: ['release', 'tooling']
---

# The production repository is replaced, not merged

## Context

The promotion of the release `v0.3.0` to production stopped at the step
"Promote the tested repository to production". The step copies the tree that
the staging smoke test installed from into the `gh-pages` tree and then
proves that the copy is the same tree:

```
diff -r "$staging_site/rpm/x86_64" gh-pages/rpm/x86_64
```

The diff refused, and it named the reason:

```
Only in gh-pages/rpm/x86_64/repodata: 02aaab28e7664a15877b4bf369a54b49551ba91d2ed5ead35284e8514b47de9a-filelists.sqlite.bz2
Only in gh-pages/rpm/x86_64/repodata: d649a9a1048da1077b9051a4240bbf5fda5c3f261094949039918217e6848fa3-primary.xml.gz
... (six files)
```

Those six files are the metadata of the PREVIOUS release (`0.2.3~rc.7`), and
they are the only difference between the two trees.

The reason they are there is the shape of the copy. `createrepo_c` names
every metadata file after the content it writes, so a new release writes
metadata under NEW names. The staging step starts from the production tree and
regenerates the metadata in it, and `createrepo_c` drops the metadata files
that the new metadata replaced. The promotion step then copied the staged
tree INTO the production tree with `cp -a`, and `cp -a` merges: the files
the staged tree does not have — the metadata of the previous release — stayed
where they were.

So the tree that was about to go live was neither the tree that was tested
nor a tree that any metadata describes. The check caught it, and the release
stopped with the draft unpublished. The check passes only when the production
tree is empty, which is the state of the first release and of no other.

## Idea

1. **Copy the metadata files of the previous release into the staged tree.**
   The promotion would then be a copy that adds nothing, and the tree would
   carry metadata that no longer describes the package. The metadata that a
   DNF client reads would point at files of two releases.
2. **Compare the trees in a way that tolerates the extra files.** The check
   would pass, and the tree that goes live would still be the one nobody
   tested.
3. **Replace the production tree with the tested tree.** The tree that goes
   live is the tree that was smoke tested, file for file, and the check
   proves it.

## Decision

**The production tree is REPLACED by the tested tree.**

`scripts/release/rpm_repository.py` grows a `promote-repository` step:

```
python3 scripts/release/rpm_repository.py promote-repository \
  --staging "$staging_site/rpm" \
  --production gh-pages/rpm
```

It removes the production tree and copies the tested tree in its place. The
unsigned `.repo` file is rewritten to the production URL afterwards, exactly
as before, and the signed RPM and the signed `repomd.xml` are the bytes the
smoke test installed.

The step lives in the script that writes the repository, and not in the
workflow, because a copy that merges is a copy that nobody tested. The
behaviour is stated in the tests of that script: the metadata of the previous
release does not survive the promotion, and the production tree IS the tested
tree.

The rollback keeps its own copy of the previous tree and restores it, so a
promotion that fails after the replacement still leaves production as it was.

## Rationale

The promise of the promotion is that production serves the repository that
was tested. A tree that is the tested tree plus the leftovers of the previous
one breaks that promise in a way no client can see: DNF reads `repomd.xml`
and the files it names, so the extra files are inert — until the next
release, whose metadata has different names again and whose copy leaves yet
another set of them behind.

Replacing the tree is also the only version of the step that says what it
does. The old step copied a tree into a tree, and what came out depended on
what was already there; the new step publishes the tested tree, and the
diff that follows it is a proof rather than a coincidence.

## Consequences

- Every release after the first one promotes the tree that was tested,
  without the metadata of the previous release in it.
- The promotion is a tested unit: `scripts/tests/test_rpm_repository.py`
  states that the previous metadata does not survive it, and
  `scripts/tests/test_release_pipeline_wiring.py` states that the workflow
  calls it.
- The check after the promotion (`diff -r`) still fails if the live tree is
  not the tested tree. It is now a check of a replacement, not of a merge.
- A promotion that fails after the replacement restores the previous tree
  from the copy the step took before it.

## Links

- `scripts/release/rpm_repository.py` — the `promote-repository` step.
- `.github/pkl/workflows/release.pkl` — the promotion step of the publisher.
- `scripts/tests/test_rpm_repository.py` — the tests of the replacement.
- `scripts/tests/test_release_pipeline_wiring.py` — the wiring of the
  publisher.
- `docs/how-to/release.md` — the runbook of the release.
- `docs/decisions/2026-12-19-the-publisher-re-checks-the-release-before-it-publishes.md`
