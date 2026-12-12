# Dependency inventory

This directory is the reproducible dependency inventory for issue
[#3505](https://github.com/gazon1/sing/issues/3505). It is an investigation
artifact, not an architecture gate.

Regenerate and verify:

```bash
python3 scripts/package-dependency-graph.py --write
python3 scripts/package-dependency-graph.py --check
```

The generator reads the existing production-root inventory
(`config/source-roots.tsv` and its exclusion file) through the same fail-closed
loader as the affected-test selector. A missing or malformed inventory is an
error, not an empty graph.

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

The import scan is lexical. It handles ordinary imports, wildcard imports,
aliases, nested type names and conservative fully-qualified references. It
cannot see Koin runtime bindings, KSP/Room generated code, reflection,
annotations or string-based lookup. The Gradle table is a projection of
declarations, not a resolved production dependency graph.

A package SCC is not a recommendation to create a Gradle module. Candidate
edges are inputs to #3506-#3509, not an approved module-cut plan.
