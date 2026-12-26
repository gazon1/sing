# Sing Configuration Runtime

> **Status: proposed architecture specification.** This document defines the target boundary and v1 contract. It is not an implementation plan by itself; implementation-ready issues should be derived from it after architecture review.
>
> Scope: SingularityApp on Android and JVM Desktop. No iOS/Native target.

## 1. Purpose

Make Sing configurable at runtime in a controlled, inspectable and reversible way, taking inspiration from Doom Emacs without reproducing its process model or exposing application internals.

The intended direction includes user-defined keymaps, command aliases, declarative workflows, lifecycle-managed hooks, validation, diagnostics, atomic activation and reload. Desktop may optionally gain trusted Kotlin scripting as an authoring mechanism. Android and Desktop must share one declarative configuration model.

This is not a commitment to a plugin marketplace, arbitrary user code or an Emacs-compatible Lisp.

## 2. Non-goals

V1 does not introduce:
- a general-purpose third-party plugin ecosystem or marketplace;
- arbitrary access to Koin, Room, DAOs, repositories, ViewModels, Compose internals or filesystem internals;
- arbitrary Kotlin execution on Android;
- a security sandbox for Kotlin scripts (Kotlin scripting is not a sandbox);
- a second command registry or keymap engine;
- a replacement for Pkl, DataStore, Room, secure storage or Remote Config;
- user-defined UI screens, arbitrary Compose code, remote script execution or synchronized executable code;
- a new Gradle module or standalone repository before an independent consumer exists.

User functions, macros, plugin packages, marketplace distribution and third-party permissions are future directions, not v1 commitments.

## 3. Configuration taxonomy and ownership

The application already has multiple configuration authorities. They must remain separate:

| Kind | Owner | Runtime responsibility |
|---|---|---|
| Static application defaults/policies | Sing source, generated from Pkl where applicable | Consume generated values; never evaluate Pkl |
| Build/toolchain config | Gradle, mise and tool-native files | None |
| Environment/build inputs | Build and platform boundary | Consume resolved application ports only |
| Ordinary user settings | Existing DataStore / Room settings subsystem | Read only settings explicitly assigned to configuration |
| Secrets | Secure storage | Never read or serialize secret values |
| Remote configuration | Server and existing Remote Config subsystem | Never override server-owned flags |
| User behavior configuration | Sing Configuration Runtime | Load, normalize, validate, activate, inspect and reload |

The runtime owns only user-customizable behavior documents and registrations. It must not absorb theme, font size, notification preferences, work schedule, AI credentials or other ordinary settings just because they are configurable. Each value has one authoritative owner.

## 4. Placement and dependency direction

Initially this is an application subsystem inside Sing, not a standalone library.

Proposed package boundary:

```text
shared/src/commonMain/.../core/configuration/
    api/          # stable app-owned API and IDs
    model/        # immutable platform-neutral model
    validation/   # structural and semantic validation
    runtime/      # candidate lifecycle, active snapshot, diagnostics
    source/       # source contracts and precedence composition
    workflow/     # declarative workflow contracts
    hooks/        # hook contracts and lifecycle

shared/src/jvmMain/.../core/configuration/script/
    # optional Desktop-only trusted Kotlin Script integration
```

Keep common code free of JVM, Android, Compose, Koin, Room and scripting-engine types. Do not add a Gradle module solely for this subsystem.

```text
Desktop Script (optional) ─┐
Declarative document ──────┴─> Builder / Loader
                                  |
                                  v
                         Immutable Config Model
                                  |
                           Normalize + Validate
                                  |
                                  v
                         Configuration Runtime
                                  |
                 ┌────────────────┼────────────────┐
                 v                v                v
           Keymap adapter   Sing Command API   Sing Event API
                 |                |                |
                 v                v                v
          keymap-runtime     Sing dispatcher   Event owners
```

The runtime depends on narrow application-owned ports. It must not resolve arbitrary dependencies from Koin by class or string. Koin is composition infrastructure, not part of the public configuration API.

## 5. Ownership boundaries and public API

### Sing owns

- command IDs, descriptions, categories, availability and argument schemas;
- command registration and dispatch;
- domain use cases and business rules;
- documented application event IDs and delivery semantics;
- capability authorization and execution;
- configuration persistence, UI contexts and focus ownership;
- settings UI, Command Palette, menus and toolbar.

### keymap-runtime owns

- key identity, strokes, chords, sequences and hierarchical scopes;
- resolution, prefix ambiguity, timeout and cancellation;
- conflict detection and immutable keymap snapshots;
- Compose adapter and event-claim semantics.

Sing Configuration Runtime maps Sing contexts and user declarations into keymap-runtime snapshots, and maps opaque action IDs to Sing command IDs. It must not reimplement keyboard resolution.

### Public API shape

The public API is app-owned, deliberately small and versioned. Conceptual shape only:

```kotlin
interface SingConfigurationApi {
    val apiVersion: ConfigurationApiVersion
    fun keymaps(block: KeymapConfigurationBuilder.() -> Unit)
    fun commands(block: CommandConfigurationBuilder.() -> Unit)
    fun workflows(block: WorkflowConfigurationBuilder.() -> Unit)
    fun hooks(block: HookConfigurationBuilder.() -> Unit)
}
```

The API builds descriptors and immutable data; evaluating configuration must not execute application operations. It exposes no service objects. Only capabilities explicitly registered by Sing may be referenced. Unknown IDs, invalid arguments, unsupported capability versions and conflicts are validation errors.

Introspection must expose effective bindings, aliases, workflows, hook subscriptions, provenance, diagnostics and active generation. This supports future settings UI and Which-key, but those UIs are outside this subsystem.

## 6. Canonical configuration format

### One model, multiple input mechanisms

The canonical representation is a versioned, platform-neutral declarative document. V1 should use a serialization-friendly Kotlin model and stable JSON persistence/import/export.

Mandatory properties:
- explicit `schemaVersion` and `apiVersion`;
- stable string IDs for commands, contexts, events, workflows and aliases;
- no serialized lambdas, class names, reflection handles, JVM object graphs, bytecode or script source;
- deterministic serialization for equivalent normalized configurations;
- explicit unknown-field and forward-compatibility policy;
- unsupported future versions rejected without overwriting the source document.

Illustrative shape (IDs and argument schemas are examples, not a frozen catalog):

```json
{
  "schemaVersion": 1,
  "apiVersion": 1,
  "keymaps": [{
    "scope": "global",
    "bindings": [
      { "sequence": "Space t a", "command": "tasks.add" },
      { "sequence": "Space t c", "command": "tasks.complete" }
    ]
  }],
  "aliases": [
    { "id": "tasks.finish", "command": "tasks.complete" }
  ],
  "workflows": [{
    "id": "tasks.complete-and-archive",
    "steps": [
      { "command": "tasks.complete" },
      { "command": "tasks.archive" }
    ]
  }],
  "hooks": [{
    "event": "task.completed",
    "steps": [{
      "command": "notifications.show",
      "arguments": { "message": "Task completed" }
    }]
  }]
}
```

### Kotlin DSL is an authoring API, not the storage contract

A typed DSL may build the exact same canonical model:

```kotlin
sing.configure {
    keymaps {
        scope("global") {
            bind("Space t a", command = "tasks.add")
            bind("Space t c", command = "tasks.complete")
        }
    }
    workflows {
        workflow("tasks.complete-and-archive") {
            execute("tasks.complete")
            execute("tasks.archive")
        }
    }
}
```

The DSL does not generate Kotlin source and is not a second source of truth. The declarative loader and DSL produce the same immutable model. Duplicate declarations must not be silently overwritten.

### Defaults and overrides

Effective configuration is composed from:
1. built-in Sing defaults;
2. optional user/imported declarative document;
3. explicit user overrides where the schema defines override semantics.

Merge policy is deterministic and documented per section. Collections must not all be blindly concatenated. Duplicate exact bindings are conflicts unless an explicit override operation replaces a known declaration. The result is one normalized immutable candidate.

## 7. Platform boundary and persistence

Both platforms consume the same common model and validation semantics.

- Android supports built-in defaults and declarative documents; it does not execute JVM scripts.
- Desktop supports the same declarative documents and may additionally support trusted local Kotlin Script.
- A Desktop-created document remains readable on Android when it uses Android-supported capabilities.
- Unsupported platform capabilities produce diagnostics with declaration path and platform; they are never silently ignored.

Persist source documents and explicit overrides, not expanded runtime object graphs. Rebuild and validate the effective candidate at startup. Choose DataStore/Room only after checking current storage ownership and document size/update semantics; do not introduce a new store without evidence. Preserve existing profile isolation.

Executable scripts must never be synced, restored from backups and automatically executed, or accepted from AI output, attachments or remote servers.

## 8. Runtime lifecycle

There is one active immutable configuration generation per application configuration host.

```text
Load sources -> Build candidate -> Normalize + Validate
                                      |
                         invalid -----+----> diagnostics
                                      |       keep last-known-good
                                      v
                              Prepare adapters
                                      |
                              Activate generation
                                      |
                              Retire old generation
```

Required states: `NotLoaded`, `Loading`, `Active(generation, apiVersion)`, `Reloading(previousGeneration)`, `Failed(diagnostics, activeGeneration?)`.

A generation owns all registrations it creates: keymap snapshot, aliases, workflow definitions, hook subscriptions and future adapters. Closing it unregisters only its own resources; it must never unregister app-owned commands or another generation's resources.

The lifecycle is serialized by one owner (single-thread confinement or an explicit serialized command queue). Concurrent partial application is forbidden.

### Atomic reload

1. Read source versions.
2. Build and normalize a candidate without changing active behavior.
3. Validate schema/API versions, references, platform capabilities, conflicts and arguments.
4. Prepare all dependent snapshots/registrations without publishing them.
5. On preparation failure, dispose prepared resources and retain the active generation.
6. Activate the candidate as one logical operation.
7. Retire the old generation only after activation succeeds.
8. Publish diagnostics and the new generation.

Observers must never see new keymaps with old hooks/workflows. Adapter activation must be designed so externally visible partial mutation cannot occur. Prefer immutable snapshot replacement. If an adapter cannot support safe prepare/commit, add that protocol or narrow v1 scope.

Successful replacement cancels transient state owned by the old configuration (for example, a pending key sequence) according to adapter semantics. Failed replacement must not disturb it.

V1 reload triggers: application startup, explicit user reload, successful save/import. File watching and automatic script reload are later optional work.

## 9. Workflows, hooks and command authorization

### Declarative workflows

V1 workflow model is a bounded sequential list of registered commands:
- execute in declared order;
- stop on first failure and return the failed step;
- re-check command availability and authorization at execution time;
- do not represent partial completion as atomic;
- do not claim transactionality across unrelated commands.

Execution always goes through the Sing Command Dispatcher. No direct repository/use-case access from the workflow engine. No loops, arbitrary branching, parallel execution, dynamic evaluation or unbounded recursion in v1.

### Hooks

Hooks subscribe to documented typed application events and invoke a declared bounded action/workflow. Registration is generation-owned and disposed on retirement. Hooks do not execute during parse/validation.

Each event owner documents delivery semantics (best-effort, in-process or durable). Do not claim durable exactly-once behavior if the source does not provide it. Prevent synchronous recursive event chains; isolate and report hook failures so they cannot corrupt the originating domain operation.

### Authorization

Configuration grants no privileges. Workflow/hook commands use the same dispatcher, argument validation, availability checks and authorization as UI commands. Destructive operations retain explicit confirmation requirements. A configuration document cannot bypass them.

## 10. Desktop Kotlin Script and security

Kotlin Script may be an optional Desktop-only source that evaluates through the public API and returns a candidate declarative model. It is not the canonical persisted format and is not required on Android. Do not make scripting a commonMain or Android dependency. Prove compiler/host compatibility, packaging and startup cost in a bounded spike before committing to ship it.

Scripts execute trusted code with the permissions of the Sing process. A DSL is not a sandbox. Therefore:
- execution is opt-in and disabled for untrusted/imported documents;
- require explicit user approval before first execution and clearly label executable trusted code;
- never execute scripts from sync, backup, attachments, AI output, external agents or remote servers;
- do not pass Koin, database handles, secure storage, arbitrary filesystem access, process execution, network clients or internal app objects into the script API;
- script evaluation only builds a candidate; the same validation and atomic activation path applies;
- compilation/evaluation errors retain last-known-good and report source location where available.

Because execution is in-process, buggy/malicious trusted scripts may still consume resources or use JVM APIs available through the classpath. If untrusted third-party code becomes a requirement, design a separate process isolation/sandbox boundary. Do not market v1 scripting as safe for untrusted code.

## 11. Diagnostics and versioning

A load/reload returns a structured result, conceptually:

```kotlin
sealed interface ConfigurationLoadResult {
    data class Activated(
        val generation: Long,
        val diagnostics: List<ConfigurationDiagnostic>,
    ) : ConfigurationLoadResult

    data class Rejected(
        val diagnostics: List<ConfigurationDiagnostic>,
        val activeGeneration: Long?,
    ) : ConfigurationLoadResult
}
```

Diagnostics contain stable code, severity, provenance, declaration path, optional line/column, explanation and optional correction. Examples: unknown command with suggestion, duplicate binding, unavailable workflow command, unknown event, unsupported Android capability, unsupported version, script compilation error.

Do not log whole configuration documents or argument payloads. Redact sensitive fields according to command schemas.

Keep versions distinct:
- `schemaVersion`: serialized document shape/migration;
- `apiVersion`: public Sing configuration vocabulary and capabilities;
- `generation`: in-process active snapshot identity, incremented only after successful activation.

Schema migration is deterministic and tested. Unknown future versions are rejected without overwriting source data. Removing/renaming a public command, event, context or capability is a configuration API change; provide compatibility alias/migration where practical, otherwise report a precise diagnostic.

## 12. Testing requirements

Test the subsystem without Compose UI or a real application database:
1. common model serialization round-trip and deterministic normalization;
2. unknown IDs, duplicate declarations, invalid references and unsupported versions;
3. merge precedence and provenance;
4. failed candidate leaves active generation unchanged;
5. successful activation replaces dependent snapshots coherently;
6. old generation cleanup cannot remove new-generation or app-owned registrations;
7. hook registration/disposal and failure isolation;
8. workflow order, failure propagation, authorization and confirmation;
9. Android/Desktop capability matrix;
10. JVM-only script compile/runtime failure and last-known-good retention;
11. commonMain has no Room, Compose, Koin or scripting-engine dependency.

Use fakes for command dispatcher, event source, keymap adapter and configuration source.

## 13. Delivery stages

Derive implementation-ready issues in this order:

1. API and canonical model: IDs, schema/API versions, serialization, DSL and capability catalog.
2. Validation/composition: defaults + user document + explicit overrides, deterministic merge, provenance and diagnostics.
3. Runtime lifecycle: generation ownership, prepare/activate/retire, last-known-good and reload.
4. Sing adapters: dispatcher, event subscriptions and keymap-runtime snapshot adapter.
5. Declarative sequential workflows.
6. Bounded hooks and lifecycle.
7. Persistence and user-facing management, reusing existing storage ownership.
8. Desktop Kotlin Script technical spike: host/compiler compatibility, packaging, startup, diagnostics and trusted-code UX.
9. Desktop script integration only if the spike passes explicit acceptance criteria.

Do not begin with scripting. The common model, validation and lifecycle must work with declarative data first.

## 14. Decisions to settle before implementation

1. One configuration document or profile-scoped documents; preserve current profile isolation.
2. Exact persistence backend after inspecting current settings semantics and document size.
3. Whether workflows/hooks ship with the first usable release or follow keymaps/aliases.
4. Exact atomic activation protocol across keymap, aliases and hook adapters.
5. Initial command/event/capability catalog and Android availability.
6. Whether Desktop Kotlin Script is worth shipping after a bounded spike.
7. Import/export and sync policy; executable scripts are never synced or auto-executed from backups.

## 15. Architecture acceptance criteria

- One canonical, versioned, platform-neutral declarative model.
- Same model and validation semantics on Android and Desktop.
- Desktop script, if supported, is only an optional trusted authoring source producing that model.
- Pkl, ordinary settings, secrets and Remote Config retain current ownership.
- Sing owns command/event/capability vocabulary and execution; keymap-runtime owns keyboard mechanics.
- Candidate validation/activation is atomic from observers' perspective.
- Invalid candidates never replace or damage last-known-good.
- Registrations are generation-owned and safely retired.
- Configuration cannot bypass command validation, availability, authorization or explicit confirmation.
- No untrusted script execution, arbitrary plugin loading or internal service locator access.
- Common runtime is testable without Compose, Room, Koin or scripting engine.
- No new repository or Gradle module is required initially.
