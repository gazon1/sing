# The dependency-analysis plugin spike — sample reports

These are the reports the `com.autonomousapps.dependency-analysis` plugin
3.21.0 produced on this tree during the spike for #3725. **The plugin is not in
the build** — it was applied temporarily, run, and reverted. These files are
the evidence, not a build output.

The measurement, the compatibility matrix and the classification of every
finding are in `docs/architecture/dependency-analysis-plugin-spike.md`; the
decision is in
`docs/decisions/2026-12-20-the-dependency-analysis-plugin-is-not-adopted.md`.

| File | Module | What it is |
|---|---|---|
| `mvi-project-health-report.txt` | `:mvi` | KMP module, `jvm()` + `android {}` |
| `core-base-project-health-report.txt` | `:core-base` | KMP module, the platform facts and the ports |
| `core-domain-project-health-report.txt` | `:core-domain` | KMP module, the neutral contracts |
| `core-database-project-health-report.txt` | `:core-database` | KMP module, Room/KSP/schema/migrations |
| `androidApp-project-health-report.txt` | `:androidApp` | the Android application |
| `shared-project-health-report.txt` | `:shared` | the application module (see the note below) |

The plugin writes each report to
`<module>/build/reports/dependency-analysis/project-health-report.txt`; the
copies here are verbatim.

## How they were produced

```
./gw :mvi:projectHealth
./gw :core-base:projectHealth :core-domain:projectHealth :core-database:projectHealth \
      :desktopApp:projectHealth :androidApp:projectHealth --continue -Pcoverage.enabled=false
./gw :shared:projectHealth -Pcoverage.enabled=false
./gw :pro:projectHealth -PwithPro=true -Pcoverage.enabled=false
```

Two modules needed a build-script patch before the plugin's tasks would run at
all — the plugin reads directories this repository's own code generation
writes, without declaring the dependency. Gradle's task-input validation fails
the build on it:

```
A problem was found with the configuration of task ':desktopApp:explodeCodeSourceMain' (type 'JvmCodeSourceExploderTask').
Property has implicit dependency
  Gradle detected a problem with the following location: '.../desktopApp/build/generated/src/main/kotlin'
    Task ':desktopApp:explodeCodeSourceMain' uses this output of task ':desktopApp:generateDesktopInspectorHostBuildConfig'
    without declaring an explicit or implicit dependency.
```

```
A problem was found with the configuration of task ':shared:findKmpSources' (type 'FindKmpSourcesTask').
Property has implicit dependency
  ... '.../shared/build/generated/pkl/appConfig/types/kotlin'
    Task ':shared:findKmpSources' uses this output of task ':shared:generateAppConfig' without declaring ...
Property has implicit dependency
  ... '.../shared/build/generated/pkl/appConfig/values'
    Task ':shared:findKmpSources' uses this output of task ':shared:generateAppConfigValues' without declaring ...
```

`:desktopApp` has no report because its analysis never finished — the task
above failed first. `:pro` has no report for a different reason: its
`debugAndroidTest` variant's AAR metadata check fails on this tree (`:pro`
compiles against android-37.0 while `:shared`'s Compose 1.13.0 requires 37.1),
and the same check fails without the plugin — it is not the plugin's failure.

## What the plugin printed about this tree's AGP

On every run, at configuration time:

```
> Configure project :
The Dependency Analysis plugin is only known to work with versions of AGP between 8.10.0 and 9.3.1. You are using 9.4.1. Proceed at your own risk.
```
