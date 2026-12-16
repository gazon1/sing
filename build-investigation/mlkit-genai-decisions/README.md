# ML Kit GenAI Decisions API — spike harness

An **isolated experiment** for issue [#3587](https://github.com/gazon1/sing/issues/3587):
evaluate Google's ML Kit GenAI Decisions API (`com.google.mlkit:genai-decision`)
on Android before any production dependency or UI feature is added.

`build-investigation/` is the repository's home for standalone probe builds (the FlowMVI
spike and the Room KSP reproducer live there). Such a build pins its own toolchain and its
own dependency versions instead of reading `gradle/libs.versions.toml`, which is why the
version-catalog gate excludes the directory (`scripts/build-version-catalog-gate.py`).

## What this is NOT

* Not a module of the application. The root `settings.gradle.kts` of the repository does
  **not** include this directory, so `:androidApp`, `:shared` and every other module of the
  repository never see the ML Kit artifact on their classpath.
* Not a production feature, not a background job, not a `commonMain` abstraction.
* It contains no user data: the Russian corpus in `Corpus.kt` is synthetic text written for
  the spike.

## Build and run

The spike is a standalone Gradle build that reuses the repository's wrapper and Gradle home:

```bash
# from the repository root
./gw -p build-investigation/mlkit-genai-decisions :app:assembleDebug
adb install -r build-investigation/mlkit-genai-decisions/app/build/outputs/apk/debug/app-debug.apk

# run the full experiment (status, download, warm-up, corpus, failure probes)
adb shell am start -n com.singularity.todo.spike.mlkitdecision/.MainActivity

# the foreground-only probe: start it, then send the app to the background
adb shell am start -n com.singularity.todo.spike.mlkitdecision/.MainActivity --es phase background
sleep 1 && adb shell input keyevent KEYCODE_HOME

# the results
adb shell run-as com.singularity.todo.spike.mlkitdecision cat files/spike-results.json
adb logcat -d -s MLKitDecisionSpike
```

`MainActivity` runs the phase it was started with and writes the JSON result into the app's
private files directory (`files/spike-results.json`) and into logcat under the tag
`MLKitDecisionSpike`.

## The phases

| phase | what it measures |
|---|---|
| `full` (default) | `checkStatus()`, model `download()`, `warmup()`, the corpus over three question designs, the failure probes, one multi-question request |
| `background` | one `decide()` issued while the app is in the background — the foreground-only restriction |

## The corpus

`Corpus.kt` holds 30 synthetic Russian task/note texts with the labels they are scored
against (category, priority level, task-or-note) and an adjudication note per item. The items
cover the hard shapes on purpose: ambiguous items, a multi-intent item, a typo-heavy and
colloquial item, and open-world items whose correct answer is the explicit `"Другое"` class.

Three question designs are asked about every item:

* **Choice** — one `ChoiceQuestion` with seven mutually exclusive labels (the last one is the
  explicit "none of the above").
* **Boolean** — one `BooleanQuestion` ("is this a task that has to be done?").
* **Score** — one `ScoreQuestion` with four ordinal priority levels.

The runner reports accuracy, mean confidence, the expected calibration error over five
confidence buckets and the share of answers that are decisive (confidence ≥ 0.8).
