# import-cli

JVM CLI for Singularity backup import workflows.

## Commands

### `convert`

Converts a legacy SingularityApp backup JSON into a native backup ZIP.

```bash
./gw :import-cli:run --args='convert --input /path/to/legacy.json --output /path/to/native.zip'
```

Optional: `--mark-completed` marks legacy `checked==1` tasks as completed.

### `verify`

Verifies a native backup ZIP can be read by the current build.

```bash
./gw :import-cli:run --args='verify --input /path/to/backup.zip'
```

`--sidecar` checks a generator sidecar against the archive next to it. The two are
published as one unit, but they are two files, and a run that died between the two
renames can leave a sidecar that describes another dataset — so the check is a
refusal, not a warning:

```bash
./gw :import-cli:run --args='verify --input /path/to/backup.zip --sidecar /path/to/backup.zip.manifest.json'
```

### `generate`

Generates a deterministic synthetic dataset for performance testing. The payload is built from backup DTOs and serialized with the current `StableJson` + `JvmBackupCodec`.

There are two output forms, and they are different things:

| Form | Flag | What it is | Who can read it |
|---|---|---|---|
| Backup archive | `--format zip` (default) | A native backup ZIP — the artifact the app restores | The app: phone (system file picker / SAF) and desktop |
| Dataset directory | `--format dir` | `manifest.json` + `payload.json` + the `dataset.json` sidecar | JVM test and performance harnesses only |

The directory form is **not** a backup and not a larger backup: it is a fixture. The app cannot restore it, Android SAF cannot pick it up, and nothing in the app reads it. The harnesses read it through the test-only `DatasetDirectoryBackupCodec`, which returns the same bytes an archive codec returns and hands them to the same `BackupImporter` — the load path is the production one, only the container is different. The reasoning is in the accepted decision [Generated datasets live in a dataset directory, not in an archive](../docs/decisions/2026-11-25-generated-datasets-live-in-a-directory-not-in-an-archive.md).

`--output` is the **exact** path of what is written: the command does not append `.zip`, and it does not create a directory for the directory form. `--output /tmp/ds` writes a file at `/tmp/ds` in the archive form and a directory at `/tmp/ds` in the directory form.

Named profiles set defaults; explicit params override them. Actual support for a profile is gated by archive budget checks and `verify`/decoder validation, not by the task count alone.

Profiles: `1k`, `10k`, `50k`, `100k`. A profile is a composition that fits the archive budget, not just a task count — `SyntheticBackupProfileBudgetTest` fails the build if a profile stops fitting or stops round-tripping through the codec. The payload column is what each profile produced with seed `42` (the archive payload, not the compressed ZIP); the budget is 64 MiB of decompressed payload.

| Profile | Tasks | Projects | Tags | Notes | Checklist items | Dependencies | Payload |
|---|---|---|---|---|---|---|---|
| `1k` | 1 000 | 20 | 30 | 100 | 2 000 | 150 | 1.4 MB |
| `10k` | 10 000 | 100 | 100 | 1 000 | 20 000 | 1 500 | 13.9 MB |
| `50k` | 50 000 | 250 | 120 | 2 000 | 25 000 | 5 000 | 48.2 MB |
| `100k` | 100 000 | 300 | 0 | 0 | 0 | 2 000 | 65.8 MB |

`100k` is the largest profile provided and measured, and it is constrained by the archive budget rather than by a task-count limit: the 100k task rows alone are ~61.7 MB of the 64 MiB budget, so that profile carries no tags, notes or checklist items and only a token dependency graph. Nothing forbids a custom dataset above 100k tasks — feasibility is decided by the serialized size, so pass the explicit parameters and the command either produces a smaller-composition dataset or fails the archive budget check with diagnostics, as designed. The limit is a contract the app enforces on import.

That budget — 64 MiB of decompressed payload and 100 000 entries — is a limit on what
the **app** reads out of a file the user picked, so it applies to the archive form
only. The directory form is not bounded by it, and a directory dataset that exceeds
it is not "a bigger backup": it is a fixture that carries rows the archive form
cannot. The `100k` dataset of the ADR, for instance, is 100 000 tasks with 75 034
`task_tags` rows (73 MB) — the archive form refuses to produce it, and the
directory form writes it as what it is.

```bash
# Reproducible 10k profile
./gw :import-cli:run --args='generate --profile 10k --seed 42 --output /tmp/synthetic-10k.zip'

# The same dataset as a dataset directory (a harness fixture, not a backup)
./gw :import-cli:run --args='generate --profile 10k --seed 42 --format dir --output /tmp/synthetic-10k-dir'

# Custom dataset
./gw :import-cli:run --args='generate --seed 7 --tasks 2000 --projects 40 --task-hierarchy-depth 4 --subtask-share 0.25 --tags 60 --dependency-density 0.15 --notes 200 --checklist-items 4000 --output /tmp/synthetic-custom.zip'

# Verify generated archive
./gw :import-cli:run --args='verify --input /tmp/synthetic-10k.zip'

# Verify the archive against the sidecar published with it
./gw :import-cli:run --args='verify --input /tmp/synthetic-10k.zip --sidecar /tmp/synthetic-10k.zip.manifest.json'
```

From a checked-in scenario (the command runs with `import-cli/` as its working
directory, so `--config scenarios/demo.json` is that file and `--output build/demo.zip`
lands in `import-cli/build/`):

```bash
# The archive form of the demo scenario
./gw :import-cli:run --args='generate --config scenarios/demo.json --output build/demo.zip'

# The dataset directory form of the same scenario
./gw :import-cli:run --args='generate --config scenarios/demo.json --format dir --output build/demo-dir'
```

Measuring on either form:

```bash
# An archive: -Pperf.archive
./gw :shared:dependencyQueryPerf -Pperf.archive=$PWD/build/perf/10k.zip

# A dataset directory: -Pperf.dataset
./gw :shared:dependencyQueryPerf -Pperf.dataset=$PWD/build/perf/10k-dir
```

The two properties are two forms of the same input and cannot be combined — a run
that names both has no single answer to what it measured. The harness reads the
form out of the argument, not out of the path: `PerfDataset`
(`shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/performance/PerfDataset.kt`).

Parameters:

| Option | Meaning |
|---|---|
| `--output` | Exact path of the output (required): a ZIP file in the archive form, a directory in the directory form |
| `--format` | Output form: `zip` (default) — a native backup archive; `dir` — a dataset directory for the JVM harnesses. An unknown value is rejected, never silently treated as `zip` |
| `--config` | Path to a versioned JSON scenario config (with `--config`, only `--output` and `--format` may be combined with it) |
| `--seed` | Deterministic seed, default `1` |
| `--profile` | `1k`, `10k`, `50k`, `100k` |
| `--tasks` | Task count (required without profile) |
| `--projects` | Project count |
| `--task-hierarchy-depth` | Max task/project hierarchy depth |
| `--subtask-share` | Share of tasks created as subtasks, `0.0..1.0` |
| `--tags` | Tag count |
| `--dependency-density` | Approx dependency edges relative to tasks, `0.0..1.0`; DAG by construction |
| `--notes` | Note count |
| `--checklist-items` | Checklist item count |
| `--due-date-share` | Share of tasks with a due date, default `0.75` |
| `--due-date-window-start-days` | First day of the due-date window, **inclusive**, default `-30` (negative = before the base epoch, i.e. overdue) |
| `--due-date-window-end-days` | End of the due-date window, **exclusive**, default `120`; a window of `-10..-1` produces due dates for days `-10` through `-2` |
| `--completed-share` | Share of tasks that are completed, default `0.20` |
| `--next-up-share` | Share of the *not-completed* tasks claimed as `next_up`, default `0.19` |
| `--in-progress-share` | Share of the *not-completed* tasks claimed as `in_progress`, default `0.13`; together with `--next-up-share` it must not exceed `1.0` |
| `--priority-weights` | Relative weight per priority, comma-separated in the order `none,low,medium,high,urgent`, default `1,1,1,1,1`. `0,0,0,1,9` gives roughly 10% `high` and 90% `urgent` |

The base epoch is fixed at `2025-01-01T00:00:00Z`, so the same seed and params always produce the same dates on any machine. Nothing reads the current time.

A scenario that needs a mostly-overdue, mostly-completed dataset asks for it directly:

```bash
./gw :import-cli:run --args='generate --seed 7 --tasks 20000 --due-date-share 1.0 --due-date-window-start-days -60 --due-date-window-end-days -1 --completed-share 0.8 --output /tmp/synthetic-overdue.zip'
```

Output:

Archive form (`--format zip`):

- `<output>` — the native backup archive. The path is used as given.
- `<output>.manifest.json` — the sidecar next to the archive (`/tmp/ds.zip` → `/tmp/ds.zip.manifest.json`). The name is built from the *whole* output, so two different outputs never share one sidecar: `/tmp/ds.zip` and `/tmp/ds` get `/tmp/ds.zip.manifest.json` and `/tmp/ds.manifest.json`. It carries the seed, generator version, profile/params, actual counts, schema version, payload checksum and (for `--config` runs) the scenario config version.

Directory form (`--format dir`):

- `<output>/manifest.json` and `<output>/payload.json` — the same bytes the archive form holds, uncompressed.
- `<output>/dataset.json` — the same sidecar, inside the directory, so the whole form appears at the destination in one step.

## How a dataset is published

The final path of a dataset is a promise: whatever is there is a complete, verified
dataset. So the bytes are written to a temporary file next to the destination,
verified there (the archive is read back through the codec, the directory file by
file), and only then moved into place by a rename on the same filesystem — an
atomic one for the archive form.
The sidecar is verified the same way, in both forms, before anything is
published — a broken sidecar means nothing is published.

- The archive form replaces an archive that is already there — the way it always
  did. The previous archive and sidecar are *copied* aside before the first
  rename, so the previous dataset stays readable until the moment it is replaced,
  and are put back if the replacement fails. A failure that cancels the run is
  treated like any other failure: the rollback runs first, the original error is
  the one that is reported, and a failing rollback is attached to it as a
  suppressed exception.
- The directory form refuses a destination that is already there: a dataset
  directory is not overwritten by accident. Remove it yourself and run again.
  The directory is published with one directory rename that asks for no
  replacement: a destination that is there — a directory, a file, or a symlink
  that points nowhere — makes the run fail instead of being replaced, and a
  destination that appears between the check and the rename makes it fail as
  well. There is no copy-in-place fallback, so a filesystem that cannot rename
  the staged directory fails the run instead of publishing something half-way.
  Java NIO does not promise that a directory rename is atomic, so what is
  promised here is the refusal to replace, not the atomicity of the move.
- The archive and its sidecar are two files, and two files cannot be made atomic by
  one rename. What closes the gap is the checksum: a reader that finds a sidecar
  whose checksum is not the one of the archive it holds refuses the pair instead of
  using one half of it. `verify --sidecar` is that check. A process killed between
  the two renames can therefore leave a mismatched pair — it is detected, but it is
  not repaired automatically; there is no recovery journal.
- Concurrent runs are serialized by one publication lock (a coroutine lock inside
  one process, a file lock across processes), so two runs cannot interleave and
  publish a mixed pair. The lock is one lock for every publication and not one
  lock per destination, because a destination is written in more than one way —
  through `..`, through a symlinked directory, or through a name that differs
  only in case — and two spellings of one place that are not told apart are two
  locks of one file. The price is that two runs that publish to two different
  destinations take their turn as well; the staging of the bytes, which is the
  part that takes the time, happens before the lock. The paths of one
  publication are checked as the *files* they are, before anything is written:
  an archive and a sidecar that name one file — through `..`, through a
  symlinked directory, or through a symlink above a directory that is not there
  yet — are refused, because a publication that writes one file twice leaves the
  second half of the pair under the name of the first one. For the files that are
  there, the filesystem itself is asked whether two paths name one file — it is
  the one that knows whether the names it holds differ only in case; for the
  files that are not there yet, the paths themselves are compared, with the
  nearest ancestor that exists resolved through its symlinks.
  Waiting for the lock stays responsive to cancellation: the wait for the file
  lock is the wait of the operating system, on a thread of the IO pool, and a
  cancelled publication interrupts it. The file lock lives in the system temp
  directory, so two processes are serialized against each other only when they
  use the same `java.io.tmpdir`.
- A backup copy that cannot be removed after a successful publication is reported
  (path and reason) instead of being dropped silently; the published pair is not
  rolled back because of it.
- A removal that the filesystem refuses — it returns false and the file is still
  there — is a failure, not a success: the cleanup of a half-written copy, the
  rollback that removes what a failed replacement published, and the removal of
  the copies of the previous files all say so, beside the failure that caused
  them.

The decision is recorded in
[Generated datasets are published atomically](../docs/decisions/2026-12-11-generated-datasets-are-published-atomically.md).

Constraints:

- Deterministic for same seed + params: same logical data, IDs, and relationships. Byte-identical ZIP is not required.
- No current time, no unseeded randomness, no machine-specific data in generated payload.
- Dependency graph is generated acyclic.
- Archive budget is enforced in the archive form; on overflow the command fails with diagnostics and does not bypass/truncate. The directory form is not a backup and is not bounded by it.
- Attachments are not generated in this stage.

## Distribution

`installDist` builds an unpacked JVM distribution at `import-cli/build/install/singularity-import/`.

```bash
./gw :import-cli:installDist
```

Measured on 2026-12-14 (commit `fee29e68`, clean install): **200 MB, 312 jars**. The size is the cost of `:import-cli` depending on `:shared`: the distribution carries the Compose Desktop runtime, the OpenAI client stack, Room/SQLite, and `material-icons-extended` even though the CLI only uses the backup/model/domain surface. Largest jars:

| Jar | Size |
|---|---:|
| `skiko-awt-runtime-all-0.156.1.jar` | 43 MB |
| `material-icons-extended-desktop-1.7.3.jar` | 37 MB |
| `shared-jvm.jar` | 20 MB |
| `foundation-desktop-1.13.0-beta02.jar` | 5.0 MB |
| `material3-desktop-1.13.0-beta02.jar` | 5.0 MB |

Compare: `:adr-cli:installDist` is 5.0 MB / 9 jars because it depends on `:adr-core`/`:core-base` instead of `:shared` (see `docs/decisions/2026-12-14-the-module-graph-stays-as-it-is.md`).

## Scenario configs

`generate --config <path>` runs a checked-in scenario file instead of the flat flags. A scenario is a versioned JSON file; decoding is strict (unknown fields are rejected) and only JSON is supported — no YAML parser, no Python runtime.

A scenario names the seed, an optional named profile, and per-field overrides. The field names mirror `GenerateParams`, so there is no second params vocabulary:

```json
{
  "configVersion": 1,
  "seed": 424242,
  "profile": "1k",
  "overrides": {
    "tasks": 12000,
    "projects": 80,
    "tags": 40,
    "notes": 250,
    "checklistItems": 1200,
    "dueDateShare": 0.8,
    "completedShare": 0.25,
    "nextUpShare": 0.3,
    "inProgressShare": 0.2,
    "priorityWeights": [1, 1, 2, 3, 1]
  }
}
```

Precedence, in one place:

1. A named `profile` contributes its defaults (`SyntheticBackupGenerator.defaultParams`).
2. The `overrides` replace the fields they name, on top of the profile defaults.
3. Without a `profile`, the built-in custom defaults apply and `tasks` must be set in the `overrides`.

`configVersion` must be `1` (the version this build reads). The seed is required in a config. With `--config`, only `--output` and `--format` may be combined with it: `--seed`, `--profile` and every per-field flag are rejected, because the config owns seed and every parameter.

Checked-in scenarios (small examples; large performance profiles stay named `1k`, `10k`, `50k`, `100k` and measured separately):

- `minimal.json` — no profile, explicit small params.
- `demo.json` — the generic `1k` profile with a fixed seed.
- `edge-cases.json` — depth 1 (no subtasks), all tasks with a due date in a negative window, and shares that split the not-completed tasks.

```bash
# The same dataset as the flat-flag command below
./gw :import-cli:run --args='generate --config scenarios/demo.json --output build/demo.zip'

# Equivalent flat command: same seed + resolved params
./gw :import-cli:run --args='generate --profile 1k --seed 424242 --output build/demo.zip'
```

The sidecar records the fully resolved params, the seed and the scenario `configVersion` (`null` for flat-flag runs); the generator version semantics are unchanged.
