---
title: "Use the standalone Pkl Gradle plugin"
status: accepted
date: 2026-12-28
---

# Use the standalone Pkl Gradle plugin

## Context

The Pkl generator and its real-tool tests can serve independent Kotlin
Multiplatform consumers. Singularity Todo owns the application configuration
schema, allowlist, local fallback keys, and policy fixtures.

## Decision

Apply the standalone plugin by ID from a Gradle included build. The shared CI
setup checks out the revision pinned in `gradle/pkl-plugin-revision.txt`. Local
Gradle builds can use a sibling checkout or the `pklPluginCheckout` property.
Translate the consumer's TSV declarations into the plugin's typed environment
API and select the existing policy fixtures by their manifest.

## Consequences

The Pkl source modules, generated AppConfig API and production validation remain
consumer-owned. Updating the pinned revision runs the plugin's TestKit suite and
the application configuration gates. A worktree of the parent application commit
can exercise the earlier included implementation until the migration merges.

## Links

- [Standalone publication and migration issue](https://github.com/gazon1/pkl-kotlin-gradle-plugin/issues/9)
- [Pkl code generation in Singularity Todo](../architecture/pkl-codegen-plugin.md)
