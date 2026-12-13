# Dependency inventory

This directory is the reproducible dependency inventory for issue
[#3505](https://github.com/gazon1/sing/issues/3505). It is an investigation
artifact, not an architecture gate.

Regenerate and verify:

```bash
./gw :writeSourceRootsModel -PwithPro=true
python3 scripts/package-dependency-graph.py --write --commit HEAD
python3 scripts/package-dependency-graph.py --check
```

`config/source-roots.tsv` is the affected-test selector's fail-closed inventory,
not the full Gradle build. The generator therefore also reads the source-set
model written by `:writeSourceRootsModel`. The model must be generated with
`-PwithPro=true`: `:pro` is a real production variant, while the default model
does not carry it.

`--write` is intentionally strict: the tracked worktree must be clean and the
pinned revision must be `HEAD`. Commit source changes first, generate the
artifacts on that clean commit, then commit the generated files. `--check`
verifies the pinned revision is an ancestor and that the digest over the model,
inventory, loader, analysis and source inputs still matches.

The model also names CLI, detekt-plugin and KSP-processor production roots. The
report lists those as auxiliary roots but keeps them out of the application
package graph; `:pro` is included as a conditional application root.

The report keeps three projections separate:

1. the Gradle modules named by the existing inventory, including modules with
   no Kotlin file;
2. Kotlin package references inside those source roots;
3. declared project dependencies found in `build.gradle.kts` files.

Generated files:

- `report.md` - source revision, input digest, modules, roots, package graph,
  SCCs, package-level candidates and declared Gradle dependencies.
- `package-graph.tsv` - package edges with import, qualified-reference and
  source-file counts.
- `package-fan.tsv` - package fan-in, fan-out and file count.
- `sccs.tsv` - strongly connected package and cluster components.
- `package-cut-candidates.tsv` - package-level candidate edges with the source
  modules, source sets and platform labels that constrain an extraction.
- `gradle-project-dependencies.tsv` - project-dependency declarations grouped
  by configuration class and declaration file.
- `unresolved-internal-imports.tsv` - imports in the project namespace that did
  not resolve to a declared source package.
- `source-inputs.sha256` - the source files and bytes covered by `--check`.
- `analysis.md` - the hand-written ownership, runtime/generated relationship and
  cut-viability analysis rendered into `report.md`.

The import scan is lexical. It handles ordinary imports, wildcard imports,
aliases, nested type names and conservative fully-qualified references, and it
removes comments and string/char literals before collecting those references.
It cannot see Koin runtime bindings, KSP/Room generated code, reflection,
annotations or string-based lookup. The Gradle table is a projection of
declarations, not a resolved production dependency graph. The manual analysis
names the runtime/generated relations that the lexical scan cannot prove.

A package SCC is not a recommendation to create a Gradle module. Candidate
edges are inputs to #3506-#3509, not an approved module-cut plan.
