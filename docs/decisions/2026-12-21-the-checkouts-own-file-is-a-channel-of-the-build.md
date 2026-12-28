---
title: "The checkout's own file is a channel of the build, and the plugin owns it"
date: 2026-12-21
status: accepted
tags: ["config", "pkl", "build", "architecture"]
issue: 3832
---

# The checkout's own file is a channel of the build, and the plugin owns it

## Context

The build-time configuration of the application has TWO channels: the environment of
the build, and the checkout's own `local.properties`. The environment comes first, and
the file is the fallback — a developer puts the project their build talks to in the
file, and CI puts the values in the environment instead.

The channel used to live in `shared/build.gradle.kts`, next to the tasks that read it,
and it was read by a hand-written parser: a line, a `=`, and a value. That parser was
wrong in a way that is quiet: `local.properties` is a Java PROPERTIES file, and the
Android plugin reads it with `java.util.Properties` — so `key: value`, `key value`, the
escaped characters and the continued lines are all valid in the file the developer
writes, and all of them were silently dropped by the parser of the build.

PR #3833 moved the whole Pkl pipeline into the Gradle plugin `singularity.pkl` and
removed the Python scripts from it. The channel had to move with the pipeline: a
channel that is read in the build script and a policy that is applied in the plugin are
two places that answer the question "what does this value mean", and the ADR
`2026-12-21-the-pkl-pipeline-runs-no-python.md` says there is one.

## Idea

- The plugin reads the checkout's own file, and the build script only says WHICH file
  the channel uses.
- The allow-list grows a column: the name of the environment variable, its
  classification, what it is, and the key the checkout's own file uses for it.
- The file is read with `java.util.Properties` — the parser of the format is the one
  the platform reads it with everywhere else.

## Decision

**The plugin owns the channel.** The DSL of the plugin grows `localProperties`: a
regular file that the consumer points at the file of its checkout. The file is
OPTIONAL, and only the keys the allow-list names are read: the file holds the keys of
the whole checkout — the path of the SDK among them — and a value that no approved
variable names is neither configuration nor an input of the build.

**The allow-list names the local key.** `config/app-config/approved-environment.tsv`
carries a fourth column: the key of `local.properties` the variable falls back to. A
variable without such a key is read from the environment and from nowhere else. The
column is the whole of the mapping, and it lives in the ONE file that already declares
which environment variables the build may read.

**The environment wins, and an EMPTY environment variable does not.** The value of a
variable is the environment's value when it is set to something, and the file's value
when the environment says nothing at all. A variable that is set to an empty string
says nothing, and a channel that took it as the answer would drop a value the checkout
does carry. A variable that is set to something wrong stays the answer: a wrong value
has to fail the validation loudly, and a fallback would hide it.

**The file is read with `java.util.Properties`, and its values are trimmed.** The
parser of the format is the one the platform uses everywhere else, and the values are
trimmed as they were before the channel moved: a file that says
`supabase.url=https://example.supabase.co` and a space after it says the URL with
a space at the end of the line, and a URL with a space at the end of it is not a URL.

**The file is read through a provider.** The values are an INPUT of the tasks that
evaluate the configuration, and they are read when the inputs are snapshotted and not
when the build script is evaluated: a value read at configuration time is captured by
the configuration cache, and a build that reused the entry would keep the value of the
build before it.

## Rationale

The alternative was to leave the channel in the build script and to hand the plugin the
values it needs. That splits the rules of the channel in two: the build script would
decide which file to read and the plugin would decide what a value in it means, and the
two would drift — the file would be read with one parser and the allow-list with
another.

The four-column allow-list is the second choice against a mapping in the build script:
the build script would have to carry the key of every variable, and the allow-list would
say which variables may be read without saying where their values come from. One file
that says everything about a variable is one file to read.

## Consequences

- The values of the checkout's own file are an input of the evaluation, and a build
  that ran with another file must not reuse the result of the build before it.
- A check that has to prove what the channel reads points the channel at a fixture with
  the `appConfig.localProperties` build property: a check never writes to the file of
  the developer who runs it.
- The channel is Kotlin now, and its rules are proved by the suite of the plugin that
  owns it (`PklPolicyTest.kt`), where they are functions and not the lines of a build
  script.

## Links

- ADR `2026-12-16-the-pkl-app-config-boundary.md`
- ADR `2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md`
- ADR `2026-12-21-the-pkl-pipeline-runs-no-python.md`
- `docs/architecture/pkl-codegen-plugin.md`
- Issue #3668, #3832

## Supplement (2026-12-28) — the allow-list is gone, the mapping is in the build script

The four-column allow-list is no longer there: the file, its parser and its
classification are deleted, and the mapping of every variable to the key of the
checkout's own file is a literal map in `shared/build.gradle.kts`
(`appConfigEnvironmentInputs`). The choice this decision made — that the
build script is the second answer to "what may this read" — is the choice the
repository makes now, and the file is not.

Everything else of this decision stands: the environment wins over the file,
the file answers for an absent or an empty variable, the values are trimmed,
and a check points the channel at a fixture with the `appConfig.localProperties`
build property. The decision that says so is ADR
[`2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md`](2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md).
