---
title: "The import-cli generate command reads versioned JSON scenario configs via --config"
date: 2026-12-11
status: accepted
---

# The import-cli generate command reads versioned JSON scenario configs via `--config`

## Context

The synthetic dataset generator of #3090 exposes two authoring interfaces:
the flat Clikt flag list of `:import-cli generate`, and the `GenerateParams`
that drive it. The only public interface is the flag list, so a scenario that
needs the same settings repeatedly must copy a long command or write a
wrapper that knows every flag. The `GenerateParams` model, the generator
version and the resolved parameters are already recorded in the sidecar, and
the module already uses kotlinx.serialization.

## Idea

Let the developer keep a named, reviewable scenario file in the repository and
run it with one command, while the flat-flag CLI stays the backward-compatible
interface. The config is a versioned JSON document; it is decoded with the
existing kotlinx.serialization stack (strict: unknown fields are rejected),
resolved into a `GenerateParams` in one place (profile defaults, then the
overrides that name fields), validated with the existing
`SyntheticBackupGenerator.validate`, and passed to the existing
generator/validator/writer.

## Decision

`generate` gains `--config <path>`. A scenario file is:

```json
{
  "configVersion": 1,
  "seed": 424242,
  "profile": "1k",
  "overrides": { "tasks": 1000 }
}
```

- `configVersion` must be `1` (the version this build reads); any other value
  is refused.
- `seed` is required; `profile` is optional; `overrides` is optional.
- Override keys mirror `GenerateParams` field names exactly — no second
  params vocabulary.
- Precedence: a named profile contributes its defaults
  (`SyntheticBackupGenerator.defaultParams`); the overrides replace the
  fields they name. Without a profile the built-in custom defaults apply and
  `tasks` must be set in the overrides.
- With `--config`, only `--output` and `--format` may be combined with it.
  `--seed`, `--profile` and every per-field flag are rejected: the config
  owns seed and every parameter.
- The resolved params are validated with the existing
  `SyntheticBackupGenerator.validate` before any output file is created.
- The sidecar records the fully resolved params, the seed and the scenario
  `configVersion` (`GenerateManifest.configVersion`, null for flat-flag
  runs). Generator version semantics are unchanged.

Checked-in small scenarios: `minimal.json` (no profile, explicit params),
`demo.json` (the generic `1k` profile), `edge-cases.json` (depth 1, no
subtasks, all tasks with a due date in a negative window). Large performance
profiles stay named `1k`, `10k`, `50k`, `100k` and measured separately.

## Rationale

The generator stays the only implementation of entity generation, ID
derivation, seeded randomness, relationship construction, validation,
checksums and output writing. No YAML parser, no Python runtime, no
scripting/eval/callbacks in config: a scenario is data the Kotlin code
decodes. Strict decoding (unknown fields rejected) and an explicit version
keep a config from silently drifting from the schema. Rejecting the
ambiguous mixes (config plus per-field flags) beats silently overriding
config values with flag values. Validating the resolved params before the
output step means a bad config or param set fails without touching the
output path.

## Consequences

- The flat-flag invocations are unchanged; `--seed` loses its implicit
  default of `1` in the option declaration, and the default is applied in
  the param resolution (same effective behavior).
- The `:import-cli:run` task now keeps the working directory of the
  invocation, so the documented repo-root-relative commands (scenario paths,
  relative outputs) resolve from the repository root.
- The sidecar of a flat-flag run gains `"configVersion": null` (the
  `GenerateManifest` field has a default).
- A failed generation (bad JSON, unknown version, unknown field, invalid
  params, conflicting flags) leaves no output file.

## Links

- Issue: https://github.com/gazon1/sing/issues/3426
- Scenario loader: `import-cli/src/main/kotlin/com/singularity/todo/importer/ScenarioConfig.kt`
- CLI wiring: `import-cli/src/main/kotlin/com/singularity/todo/importer/ImporterCli.kt`
- Sidecar manifest: `import-cli/src/main/kotlin/com/singularity/todo/importer/SyntheticBackupGenerator.kt`
- Scenario files: `import-cli/scenarios/`
- Tests: `import-cli/src/test/kotlin/com/singularity/todo/importer/ScenarioConfigTest.kt`, `import-cli/src/test/kotlin/com/singularity/todo/importer/ScenarioConfigCliTest.kt`
- README: `import-cli/README.md`
