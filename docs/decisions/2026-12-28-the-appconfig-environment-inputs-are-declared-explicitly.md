---
title: "The environment inputs of the AppConfig generation are declared explicitly, and the application owns no allowlist"
date: 2026-12-28
status: accepted
tags: ["build", "pkl", "gradle", "architecture"]
---

# The environment inputs of the AppConfig generation are declared explicitly, and the application owns no allowlist

## Context

The application configuration reads the environment, and the environment is the
one input of the configuration that a build does not carry in its checkout. The
question "what may this read" therefore needs an answer, and the repository
carried two of them:

- the **allowlist** (`config/app-config/approved-environment.tsv`): a file with
  a line per variable, and a **classification** per line — `secret`,
  `public-identifier`, `publishable-client-config` — that the build script
  enforced before the value reached the plugin;
- the **declaration** of the names, which the external plugin
  (`dev.gazon1.pkl-kmp`) reads from the consumer through its `environment`
  property.

The allowlist was a second policy beside the plugin's own: the plugin refuses a
value that has the **shape** of a secret, and the build script refused a
variable that was **classified** as one. Two answers to one question, one of
them written in a format nobody reads by eye — a tab-separated file whose
columns are a policy of the application.

The allowlist also cost a subsystem of its own: a parser in the build script, a
**fingerprint** check that ran real builds to prove that a changed value
invalidates the generation, and a CI gate of its own. The fingerprint answered a
question the plugin had already answered: the values of the environment are an
`@Input` of the generation task, so a changed value invalidates the task and
the build cache key.

## Idea

- Keep ONE declaration of the environment inputs: the names the generation
  reads, and the key of the checkout's own file each of them falls back to.
- Write that declaration down in the build script that owns the generation, so
  a reviewer reads it where the generation is declared.
- Let the plugin keep the guarantees it already has: the sanitized environment,
  the refusal of a secret-shaped value, the redaction of the diagnostics, and
  the fact that the values are inputs of the task.

## Decision

**The environment inputs are a literal map in `shared/build.gradle.kts`.** The
map `appConfigEnvironmentInputs` names the six variables of the configuration
and the key of the checkout's own file each of them falls back to, and it is
handed to the plugin through the `environment` property of the registration —
the contract of the plugin, unchanged.

**There is no classification of the variables.** A variable is either declared
or not declared, and the safety of the inputs comes from that explicit contract
and not from a homemade classification of the names. The plugin refuses a
value that has the shape of a secret, whatever the variable is called, and the
policy fixtures prove that it does.

**The allowlist, its parser, its fingerprint and its gate are gone.** The file
`config/app-config/approved-environment.tsv`, the function
`approvedEnvironment()` and the build property `appConfig.allowlist` are
deleted, and with them the script `scripts/check-app-config-env-fingerprint.py`
and its suite. The generation is invalidation-correct because the plugin takes
the values as a `MapProperty` of a cacheable task.

**The checks that were about something else stay.** The schema of the
configuration, the channel of the checkout's own file, the variants, the
release gate and the runtime graphs are contracts of their own, and they are
proved by the same checks as before — the fixture of the channel now reads the
declared variables of the application instead of variables of its own.

## Rationale

A classification is a policy that only this repository can enforce, and the
enforcement was a parser of a file: a line with a name nobody reviewed, a
classification nobody explained, and a key of a file that is somewhere else.
The plugin's own guards are stronger — a value that has the shape of a secret
is refused whatever it is called, and the diagnostics are redacted — so the
classification added a rule that could be wrong without catching anything the
plugin did not catch already.

The declaration is enough, and it is the smallest thing that says it: the
names are written in the build script that declares the generation, the plugin
reads the declared names and nothing else, and the environment of the
evaluator is replaced by them. A name that is not declared is not readable by
a module, and the file of the checkout answers only for the keys the
declaration names.

The alternative — moving the classification into the external plugin — was not
taken: the plugin would then own a policy of the application, and the
application would own nothing but a schema. The alternative of keeping the file
with a different format (YAML, JSON, Pkl) was not taken either: the
classification would be the same policy in another spelling, and the cost of
the subsystem would stay.

## Consequences

- The declaration lives in `shared/build.gradle.kts`, next to the registration
  that hands it to the plugin. The checks that need to know the names read
  them from there, so a check and the build cannot drift apart
  (`scripts/tests/app_config_environment.py`).
- A check that has to prove what the channel of the checkout's own file reads
  cannot declare variables of its own any more: the declaration is the one of
  the application. The channel check reads the declared variables instead, and
  the forms of the format are covered by as many variables as the declaration
  has.
- The fingerprint gate is gone, and with it the CI step, the hook step and the
  script. The invalidation of the generation is the plugin's contract: the
  values are an `@Input` of a cacheable task.
- The gate of the release build still names the variables and the keys of the
  production and the development project. It is the second reader of the
  names, and a check says that the two agree.

## Links

- ADR `2026-12-28-the-pkl-codegen-is-an-external-plugin.md` — the plugin is external, and the application owns the policy
- ADR `2026-12-16-the-pkl-app-config-boundary.md` — the boundary of the configuration
- ADR `2026-12-21-the-checkouts-own-file-is-a-channel-of-the-build.md` — the channel of the checkout's own file, and the mapping it preferred in the build script
- ADR `2026-12-21-the-pkl-pipeline-runs-no-python.md` — the pipeline runs no Python
- `docs/architecture/pkl-codegen-plugin.md` — the architecture of the integration
