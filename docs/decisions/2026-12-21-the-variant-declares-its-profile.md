---
title: "The variant declares its profile, and the profile names a pair of the configuration"
date: 2026-12-21
status: accepted
tags: ["config", "pkl", "build", "android", "architecture"]
issue: 3850
---

# The variant declares its profile, and the profile names a pair of the configuration

## Context

The build-time Supabase configuration used to be ONE pair, and every build of the
Android application carried it: the values in `androidApp/build.gradle.kts` were in
`defaultConfig`, so a debug build and a release build pointed at the same project.
PR #3832 moved the pair into the Pkl contract (`config/app-config/parts/Supabase.pkl`)
and kept the behaviour, because the issue it answers (#3668) asks for the values to
move and not for the variants to differ.

Issue #3850 asks for the other half: a debug build talks to the DEVELOPMENT project
and a release build talks to the PRODUCTION one, a release build stops with an
actionable message when the production configuration is missing, and a release never
inherits the development values.

Two facts of this build decide what the answer may be.

The first is that the generated configuration is ONE artifact. The Kotlin Multiplatform
plugin compiles the Android target of the library ONCE — there is no build-type
source set to put a second copy of the generated Kotlin in, and the generated
configuration is registered on `commonMain` so that the Android application and the
desktop application read the same contract. A variant therefore cannot have its own
COMPILED values, and any answer that needs them has to change the architecture of
the generation.

The second is that the Android application has TWO build types and TWO manifests.
The manifest of a variant is the one place a variant says what it is, and the merged
manifest is what the application reads at runtime.

## Idea

- Declare TWO pairs in the schema — the development one and the production one — and
  let the build read them through the allow-list as two different names.
- Let the VARIANT declare which pair it is, through a manifest attribute, and read
  that declaration at runtime. The application then picks the pair its own APK
  names.
- Keep the BUILD honest about it: a release build that names a development project
  and no production one stops, with a message that names the values to supply.

## Decision

**The schema declares two pairs.** `config/app-config/parts/Supabase.pkl` declares
`development` and `production`, each of them the same all-or-nothing pair of a URL
and a publishable anon key, each of them optional. The build reads them through
`SUPABASE_URL` / `SUPABASE_ANON_KEY` and `SUPABASE_PRODUCTION_URL` /
`SUPABASE_PRODUCTION_ANON_KEY`, with the local keys `supabase.url` /
`supabase.anonKey` and `supabase.production.url` / `supabase.production.anonKey`.
The pair rule, the URL rule and the key rule are the rules of the schema, and they
are the same for both pairs.

**The variant declares its profile.** `androidApp/src/debug/AndroidManifest.xml`
declares `com.singularity.todo.buildProfile` as `development`, and
`androidApp/src/release/AndroidManifest.xml` declares it as `production`. The
application reads the attribute from the merged manifest
(`core/config/AndroidBuildProfile`), and the desktop application is a development
project by definition (`core/config/JvmBuildProfile`).

**The profile selects, and it never falls back.** `selectBuildTimeSupabaseConfig`
returns the pair the profile names and nothing else: a release build whose
production pair is absent has NO build-time configuration, and never the
development pair. A build that declares no profile is resolved by what the build IS
— a debuggable build is a development build — so an APK that lost the attribute
still points where it belongs.

**The Google client id is split the same way.** `config/app-config/parts/Google.pkl`
declares a `development` client id and a `production` one, and the build reads
them through `GOOGLE_CLIENT_ID` and `GOOGLE_PRODUCTION_CLIENT_ID`, with the local
keys `google.client.id` and `google.production.clientId`. The profile names the
client id the way it names the pair, and the release never inherits the
development one. The split is not a matter of taste: an OAuth client id of an
installed application is bound to the SIGNING CERTIFICATE of that application,
and a debug build and a release build are signed with different certificates — a
release that carried the debug client id would fail the sign-in with an error that
names no cause.

**The release build stops.** `:shared:checkProductionAppConfig` reads the
EVALUATED configuration and refuses a release that names a development project and no
production one. The task is Kotlin and not a script: the Pkl pipeline of this repository
runs no Python, and a gate that is a script is a gate that needs an interpreter the build
does not control. The release build of the application depends on that task. A build that names NO project at all is a
supported state — the application asks the user for one — and the gate allows it,
unless the packager asks for the strict rule with
`-PappConfig.requireProductionSupabase=true`.

**The release build does not CARRY the development values either.** The gate refuses a
release that names the development values at all — the development Supabase pair and
the development Google client id, with or without the production ones beside them.
The reason is the ONE artifact: the compiled configuration is compiled once, and both
build types of the application link that one copy, so a release that names the
development values ships the development anon key and the development client id inside
the APK. The release READS the production ones alone, and the reader of the APK sees
the development ones as well. A developer who assembles a release to look at can say
so with `-PappConfig.allowDevelopmentValuesInRelease=true`, and the release that the
release pipeline builds names the production values only.

**The release pipeline supplies the production pair.** `release.yml` writes the
pair into `local.properties` before the build, in both of its Android jobs. The pair
comes from the repository VARIABLES `SUPABASE_PRODUCTION_URL` and
`SUPABASE_PRODUCTION_ANON_KEY`, and not from the secrets: the anon key is
publishable and ships inside the APK on purpose, so storing it as a secret protects
nothing and hides a value that a reader of the APK can see anyway. Both variables
are optional — a repository without a production project still builds a release, and
the application asks the user for one.

**The user still wins.** Nothing here touches the precedence of the resolver: a
stored project beats the build-time pair on every platform and in every variant.

## Rationale

- **The pair is the unit, and there are two of them.** One pair with two names was
  the alternative: the same schema, the same shape, one value per environment. It
  cannot carry the requirement: the variant that must NOT have the value would have
  it anyway, and a release that inherited it would talk to the development database.
- **The manifest is the declaration a variant can make.** A build field would put
  the answer of the debug build into every copy of the application; a build-time
  value would need a second generated artifact and a second generation
  architecture. The manifest of the variant is already there, is already merged into
  the APK, and is already per-variant.
- **The gate is the build half of the same rule.** The runtime half decides which
  pair the application reads; the build half says so at build time, when a packager
  can still do something about it. The gate reads the evaluated configuration and
  not the environment, so it judges what the build decided and not what the
  environment happened to carry.
- **Absence stays a supported state.** A checkout without a project is a supported
  checkout, and the application asks the user for one. The gate refuses only the
  state in which the build clearly meant to ship a project and named the wrong one.
- **The gate is the half of the answer this architecture can give.** The compiled
  configuration is one artifact, so the release cannot have a copy of the
  configuration of its own. What the gate can do is refuse to package a release that
  carries the development values — the APK a release build produces then names the
  production values only. A second compiled copy would be the other half, and it
  would need the second generation architecture this ADR refuses.

## Consequences

- The generated Kotlin carries BOTH pairs when the build names both — and the gate is
  what keeps the RELEASE artifact free of the development ones. The compiled
  configuration is ONE artifact: the Kotlin Multiplatform plugin compiles the Android
  target of the library once, and both variants of the application link that one copy.
  A second copy of the generated Kotlin for the release build type would need a second
  generated artifact and a second generation architecture — the change this ADR
  refuses. The gate is therefore the half of the answer that this architecture can
  give: a release that the build packages names the production values only, and the
  APK carries the production anon key and the production client id alone. The
  development values are still IN the compiled library of a checkout that names them,
  and a developer who assembles a release with
  `-PappConfig.allowDevelopmentValuesInRelease=true` gets an APK that carries them.
- The debug and the release builds of the application differ in their manifests and
  in nothing else: the compiled contract is one, and the selection happens at
  runtime.
- A packager who always ships a project passes
  `-PappConfig.requireProductionSupabase=true` and gets a release that stops when
  the production pair is missing.
- The generated Kotlin carries BOTH Google client ids when the build names both, for
  the same reason it carries both Supabase pairs: the compiled contract is one, and
  the release reads the production one only. The gate refuses the release that names
  the development client id, so the release APK carries the production one alone.
- The release build stops when it names the development Google client id and no
  production one, the way it stops for the development Supabase pair: the release
  would sign in with a client id that belongs to the development certificate. The
  release pipeline therefore writes the PRODUCTION client id, and the secret it
  holds is the client id of the release certificate.
- The selection happens at RUNTIME, and not at build time, which is a deviation from
  the literal wording of #3850 ("the variant gets its own `BuildConfig` values").
  The generated configuration is registered on `commonMain` and the Kotlin
  Multiplatform plugin compiles the Android target of the library ONCE, so a
  second copy of the generated Kotlin for the release build type would need a
  second generation architecture and a second source set — the change of
  architecture that the ADR `2026-12-16-the-pkl-app-config-boundary.md` forbids.
  The variant still differs: it differs in its manifest, and the manifest is what
  the runtime reads. The compiled artifact carries both pairs, and the release
  reads one of them.

## Links

- #3668 — the unification of the Android and the Desktop build-time configuration
- #3850 — the variant-specific Supabase configuration
- `docs/decisions/2026-12-16-the-pkl-app-config-boundary.md` — the boundary this
  decision refines
- `config/app-config/parts/Supabase.pkl` — the schema of the two pairs
- `:shared:checkProductionAppConfig` — the gate of the release build
