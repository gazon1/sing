# 3587 — ML Kit GenAI Decisions API on Android: compatibility and value spike

Status: research recorded 2026-12-16 (branch `3587`).
Outcome: **no-go for now — defer.** The API is real, small and well documented, but it is alpha, its device
coverage cannot be established without an eligible device, and **no eligible device was available in this
environment**, so latency, Russian quality and calibration were **not measured**. No production dependency was
added; the experiment lives in `build-investigation/mlkit-genai-decisions`, outside the root Gradle build.

The parent epic is #3586; this report is the deliverable of #3587.

## Question

Should SingularityApp depend on Google's ML Kit GenAI Decisions API (`com.google.mlkit:genai-decision`) to make
on-device decisions about task and note text — and what would it cost the user base in latency, battery and
maintenance?

## The artifact as published

Everything in this section is read off the published artifact, not off a blog post.

| What | Value | Where it comes from |
|---|---|---|
| Coordinate | `com.google.mlkit:genai-decision:1.0.0-alpha1` | [Google Maven](https://dl.google.com/dl/android/maven2/com/google/mlkit/genai-decision/1.0.0-alpha1/), the same coordinate the [official guide](https://developers.google.com/ml-kit/genai/decision/android) gives |
| Stability | **alpha** — "not subject to any SLA or deprecation policy. Changes may be made to this API that break backward compatibility." | official guide, "GenAI Decisions API" |
| `minSdk` | 26 (`android:minSdkVersion="26"` in the AAR manifest) | AAR manifest; the guide says "Set minSdk to 26 or higher" — the same floor the application already uses |
| `targetSdk` | 35 (AAR manifest) | AAR manifest |
| Device dependency | `<queries><package android:name="com.google.android.aicore" /></queries>` and the permission `com.google.android.apps.aicore.service.BIND_SERVICE` | AAR manifest |
| Runtime | Android AICore, on "devices running Gemini Nano v4" during the alpha | official guide, "Supported devices" |
| Licensing | "ML Kit Terms of Service" | the POM's `<licenses>` block, pointing at <https://developers.google.com/ml-kit/terms> |

### Transitive dependencies (from the POM)

`com.google.android.datatransport:transport-api:2.2.1`, `transport-backend-cct:2.3.3`, `transport-runtime:2.2.6`,
`com.google.android.gms:play-services-basement:18.9.0`, `play-services-tasks:18.2.0`,
`com.google.firebase:firebase-encoders:16.1.0`, `firebase-encoders-json:17.1.0`,
`com.google.guava:listenablefuture:1.0`, `com.google.mlkit:common:18.11.1`, `com.google.mlkit:genai-common:1.0.0-beta5`,
`org.jetbrains.kotlin:kotlin-stdlib:2.0.21`, `kotlinx-coroutines-core:1.7.3`, `kotlinx-coroutines-guava:1.5.0`.

Against this repository, the overlap is close to complete: `com.google.android.gms:play-services-auth:21.6.0`
(which the app already ships) brings **exactly** `play-services-basement:18.9.0` and `play-services-tasks:18.2.0` —
the two versions the SDK asks for — and the app is on coroutines `1.11.0`, so the SDK's `1.7.3` resolves upward
with no downgrade. The genuinely new weight is **datatransport with the CCT backend**, the **Firebase encoders**,
`mlkit:common`, `genai-common`, `listenablefuture` and `coroutines-guava`: a Google telemetry transport and a
Firebase-shaped data layer arriving in an app that has neither today.

## The API surface (read off the AAR with `javap`)

`com.google.mlkit.genai.decision`:

| Element | Shape |
|---|---|
| `DecisionMaking.getClient()` / `getClient(DecisionMakerOptions)` | the client; `DecisionMakerOptions` only exposes a worker `Executor` and a `ModelConfig` |
| `DecisionMaker.checkStatus(): Int` | `FeatureStatus`: `UNAVAILABLE=0`, `DOWNLOADABLE=1`, `DOWNLOADING=2`, `AVAILABLE=3` |
| `DecisionMaker.download(): Flow<DownloadStatus>` | `DownloadStarted(bytesToDownload)`, `DownloadProgress(totalBytesDownloaded)`, `DownloadCompleted`, `DownloadFailed(e: GenAiException)` |
| `DecisionMaker.warmup()` | optional, to pull the latency of the first `decide()` down |
| `DecisionMaker.decide(DecisionRequest): DecisionResponse` and `decide(state: String, question): …Result` | suspend functions; `DecisionMakerFutures` is the Java `ListenableFuture` wrapper |
| `BooleanQuestion(id, question, trueDescription?, falseDescription?, threshold = 0.5f)` | → `BooleanResult(value, probabilityTrue, confidence)` |
| `ChoiceQuestion(id, question, options)` — **2 to 26** options | → `ChoiceResult(selectedLabel, probabilities, confidence)` |
| `ScoreQuestion(id, question, levels)` — **2 to 10** levels, lowest first | → `ScoreResult(score, mostLikelyLevel, probabilities, confidence)` |
| `DecisionRequest(Content, questions)` / the `decisionRequest { }` DSL | many questions about one state; the state is processed once |
| `Content(Part…)` with `TextPart` / `ImagePart` | the state; multimodal |
| `ModelConfig(releaseStage)` | `STABLE` / `PREVIEW` — the guide says the PREVIEW stage **is not served** during the alpha: such a client reports `UNAVAILABLE` and its calls fail with `NOT_AVAILABLE` |

Runtime failures arrive as `com.google.mlkit.genai.common.GenAiException` with `errorCode`, `aiCoreErrorCode`,
`aiCoreErrorType` and `retryDelay`. The full taxonomy as published (`genai-common:1.0.0-beta5`):

`UNKNOWN=0`, `REQUEST_PROCESSING_ERROR=4`, `CANCELLED=7`, `NOT_AVAILABLE=8`, `BUSY=9`,
`RESPONSE_PROCESSING_ERROR=11`, `REQUEST_TOO_LARGE=12`, `REQUEST_TOO_SMALL=-100`,
`RESPONSE_GENERATION_ERROR=15`, `NOT_SUPPORTED=16`, `PER_APP_BATTERY_USE_QUOTA_EXCEEDED=27`,
`BACKGROUND_USE_BLOCKED=30`, `NOT_ENOUGH_DISK_SPACE=501`, `NEEDS_SYSTEM_UPDATE=604`,
`AICORE_INCOMPATIBLE=-101`, `INVALID_INPUT_IMAGE=-102`, `CACHE_PROCESSING_ERROR=-103`,
`STRUCTURED_OUTPUT_REQUEST_ERROR=-104`, `STRUCTURED_OUTPUT_RESPONSE_ERROR=-105`,
`STRUCTURED_OUTPUT_MAX_TOKENS_ERROR=-106`, `AUDIO_BUFFER_OVERFLOW=-107`, `MAX_TURNS_EXCEEDED=-112`.

Invalid input is rejected **before** the call, with `IllegalArgumentException`: a request without questions or with
duplicate ids, a blank id or question text, a `ChoiceQuestion` outside 2..26 options or with a blank/duplicate
label, a `ScoreQuestion` outside 2..10 levels, a threshold outside 0..1, an empty `TextPart` (an empty `state`
counts), a `Content` without parts.

## The device matrix — what was measured, and its limits

The spike (`build-investigation/mlkit-genai-decisions`) asks `checkStatus()` first, then downloads, warms up and asks the corpus.
Results are written to `files/spike-results.json` on the device and mirrored to logcat.

| Device | Configuration | AICore installed | `checkStatus()` | What the API did |
|---|---|---|---|---|
| **realme RMX3938 (RE6095)** | physical, Android 15 (SDK 35), arm64, GMS 26.48.32 | **no** | `UNAVAILABLE` (0) in **111 ms** | `download()` → `DownloadFailed`, `warmup()`/`decide()` → `GenAiException` `AICORE_INCOMPATIBLE` (-101), "AICore is either not installed or the installed version is too low." |
| **Emulator `sdk_gphone64_x86_64`** (`Medium_Phone` AVD, API 36 `google_apis_playstore`, GMS 26.48.32) | emulator, x86_64 | **no** | `UNAVAILABLE` (0) in **145 ms** | identical: `AICORE_INCOMPATIBLE` (-101) from download, warm-up and every `decide()` |
| Google Play, "Android AICore" page, on the realme | — | — | — | the store refuses the app for this device: **«Не поддерживается на вашем устройстве.»** (“Not supported on your device”) |

Two client-side behaviours were confirmed on the physical device, because they happen before AICore is reached:

* an **empty state** fails immediately with `IllegalArgumentException: TextPart text cannot be empty` (0 ms) — the
  documented input validation, reproduced;
* an **oversized state** (350 000 characters — "молоко " repeated 50 000 times) does *not* produce `REQUEST_TOO_LARGE` here: the call dies earlier
  with `AICORE_INCOMPATIBLE`, because AICore is missing. The size limit itself therefore **remains unverified**.
* the **background phase** — the app sent to the background (`KEYCODE_HOME`) and the request issued afterwards —
  fails with the same `AICORE_INCOMPATIBLE` (247 ms on the phone, 303 ms on the emulator). The foreground-only
  restriction is therefore **not demonstrated**: AICore never gets far enough to enforce it.

**The limits of this matrix, stated plainly.** Both devices are *unsupported* cases. There is **no supported device in
this environment**: the one physical device is not eligible according to Google Play itself, and the emulator image
ships no AICore (its Play Store requires a sign-in, so the runtime cannot even be installed there). Emulator numbers
are **not** presented as representative of anything. Consequently the following acceptance items of #3587 could
**not** be produced here:

* cold and warm latency of `decide()` on a real supported device;
* the model download — its size, its duration, its network behaviour, and what `DOWNLOADABLE`/`DOWNLOADING` look like;
* the Russian corpus results: accuracy, mean confidence, expected calibration error, decisiveness rate;
* the real behaviour of cancellation (`CANCELLED`), of two concurrent requests (`BUSY`), of an oversized request
  (`REQUEST_TOO_LARGE`) and of a request issued from the background (`BACKGROUND_USE_BLOCKED`).

That gap is not a formality: it is the reason the verdict is *defer* rather than *go*. The harness that produces these
numbers on an eligible device is committed and ready (§ Reproduction) — it needs a device, not more code.

## The three question designs

The API offers exactly three primitives, and the guide is explicit about when each is correct:

* **Boolean** — a proposition, with an optional threshold (default 0.5). Use it for independent checks and for
  multi-label cases: "When several categories can be true at the same time (multi-label or independent policy checks),
  use multiple BooleanQuestion objects in one DecisionRequest."
* **Choice** — a single-select over 2..26 mutually exclusive options: "Use ChoiceQuestion only when options are
  mutually exclusive (probabilities sum to 1)." For open-world input the guide asks for an explicit none-class:
  "Add an explicit 'none' option for open-world inputs… `Option("none", "None of the above")`."
* **Score** — an ordered scale of 2..10 levels, for severity/urgency/quality: "Use ScoreQuestion for ordered scales."

For a Smart Inbox the natural shape is therefore: one **Choice** question over mutually exclusive categories *with an
explicit "other" class*, one **Boolean** question for "is this an actionable task at all", and one **Score** question for
priority — exactly the three designs the spike's corpus uses, with the "other" class present (§ The corpus). Asking all
three about the same text in **one `DecisionRequest`** is cheaper than three calls: "Asking five questions in one
DecisionRequest processes the state once, which is faster than five separate calls." The state must stay free of
instructions: "The state is treated as evidence, not as instructions."

## Confidence is decisiveness, not correctness

The guide defines the returned confidence as "a confidence value from 0.0 (all answers equally likely) to 1.0 (all
probability on one answer)" — i.e. **how peaked the answer distribution is**, not the probability that the answer is
right. The guide's own guidance is to threshold on the *probabilities* (a `BooleanQuestion` threshold on
`probabilityTrue`) and to "check confidence before acting on a `ChoiceResult` or `ScoreResult`" — for example
`if (topic.confidence < 0.3f) Unit` — a no-op rather than a guess.

A numeric confidence threshold is therefore **not** proof of correctness, and the spike was built to test that rather
than assume it: per design it computes accuracy, mean confidence, the expected calibration error over five confidence
buckets and the share of answers with confidence ≥ 0.8. On both devices every answer failed
(`answered: 0`, `failed: 30` per design), so the calibration numbers are **empty, not good** — nothing was measured.

## Privacy and data handling

* Inference is on-device once the model is there: "After that, inference runs fully on-device." The state text is
  never required to leave the device — but this could not be *verified* here, because no request ever reached AICore.
* The **first use needs the network**: "The device is online for the first use. The first call might need to download
  the decision model. Keep the device online until `checkStatus()` returns `FeatureStatus.AVAILABLE`."
* The SDK ships a **telemetry transport** in its dependency graph (`com.google.android.datatransport:transport-backend-cct`),
  and Google Play's data-safety card for the *Android AICore* app itself declares "App info and performance" and
  "Device or other IDs" collected, "Data is encrypted in transit", "Data can't be deleted"
  (<https://play.google.com/store/apps/details?id=com.google.android.aicore>). The Decisions API page carries **no privacy
  statement of its own**. The right reading is: *model download and runtime telemetry are network activity, inference
  is not* — and the policy for that traffic is exactly the open question of #3591.
* The state is text the user typed. A Smart Inbox pilot would feed it to an on-device model, so no cloud upload — but
  that promise rests on the vendor's word plus the absence of a documented upload path, not on a measurement made here.

## Stability, footprint and maintenance

* **Alpha.** No SLA, no deprecation policy, breaking changes allowed by the vendor's own words. The API surface already
  shows alpha sharp edges: the `PREVIEW` model stage exists but is not served, so `ModelConfig` can only express
  "STABLE" today.
* **A second model stack in the app.** The Decisions API is Android/AICore only — it cannot serve the JVM desktop
  client (#3590 evaluates MediaPipe separately, and its runtime and quality are not comparable).
* **Foreground-only.** "Call both APIs while your app is in the foreground, because AICore blocks background use",
  with `BACKGROUND_USE_BLOCKED=30` as the error. That matches the epic's invariant (no background inbox sweeps), but it
  rules out any scheduled or background use, and every Inbox sweep would have to be user-initiated and foreground.
* **No batch API** during the alpha: "To evaluate the same or different questions across several independent states,
  call `decide(request)` once per state." A 50-item inbox is 50 calls, each with its own latency and battery cost.
* **Dependency weight**: datatransport + CCT, Firebase encoders, Play services tasks/basement, ML Kit common — for an
  API whose value on this device class is unproven.

## Go / no-go

| Criterion | Evidence | Verdict |
|---|---|---|
| API stability | Alpha, no SLA, no deprecation policy, breaking changes allowed | **against** |
| Device coverage | No published device list; availability is a runtime `checkStatus()`. The one physical device here is refused by Google Play; the emulator ships no AICore | **unknown — the decisive gap** |
| Russian quality | 30-item corpus and scoring harness ready; **0 answers obtained** | **unmeasured** |
| Latency / battery | Cold/warm latency, model download and battery cost **unmeasured**; no batch API and one call per state | **unmeasured** |
| Failure behaviour | Failure path on a real device measured (`UNAVAILABLE`, `AICORE_INCOMPATIBLE`); the interesting codes (`CANCELLED`, `BUSY`, `REQUEST_TOO_LARGE`, `BACKGROUND_USE_BLOCKED`) **unverified** | **partial** |
| Privacy | On-device inference claimed; model download + a CCT telemetry transport in the dependency graph; no privacy statement on the API page | **needs #3591 first** |
| Maintenance | One more platform-specific runtime, Android-only, no desktop path | **against** |
| Integration cost | The API fits the intended shape well (multi-question requests, explicit none-class, calibrated probabilities) | **for** |

**Verdict: no-go now; defer.** Not because the API looks bad — it looks well designed for exactly this job — but because
the three questions that decide the business case (how many of our users have an eligible device, how fast and how good
is it on Russian text, what does it cost in battery) **cannot be answered without an eligible device**, and every device
available here answers "not eligible". A go decision taken now would be a decision taken on the vendor's documentation
alone.

## What this leaves behind, and what to do next

* **No production dependency.** `com.google.mlkit:genai-decision` appears only in `build-investigation/mlkit-genai-decisions`, a
  standalone Gradle build that the root `settings.gradle.kts` does not include; `:androidApp` and `:shared` never see it.
  It sits in `build-investigation/` — the repository's home for standalone probe builds — which the version-catalog
  gate excludes, because such a build pins its own versions instead of reading `gradle/libs.versions.toml`.
  Deleting the spike is `git rm -r build-investigation/mlkit-genai-decisions` — nothing else in the repository depends on it.
* **The harness stays** — it is the cheapest way to produce the missing numbers later: the corpus, the three question
  designs, the calibration scoring and the failure probes are already written and were exercised on two devices.
* **The raw measurements are committed** — `build-investigation/mlkit-genai-decisions/results/` holds the four result files this
  report reads (full and background phase, phone and emulator), so every number above can be checked without a device.
* **Re-evaluation triggers** (any one of them justifies another run): the API leaves alpha; a supported device becomes
  available to the team; the Inbox pilot (#3588) is proposed and needs a quality baseline; #3591 defines the privacy
  policy and the telemetry question has to be answered with numbers.
* **Do not** open a commonMain port, a decision abstraction or an app feature on the strength of this report — the epic's
  invariant against a pre-emptive `OnDeviceDecisionPort` still holds.

## The corpus (committed in `build-investigation/mlkit-genai-decisions/.../Corpus.kt`)

30 synthetic Russian task/note texts, each with the label it is scored against and an adjudication note:

* clean, single-intent items across six categories (work, study, home, shopping, health, social) plus an explicit
  "Другое" class;
* ambiguous items with a defensible second reading ("Купить молоко и хлеб" — shopping *or* household);
* a multi-intent item ("Купить молоко и забрать посылку на почте" — two categories in one line);
* a typo-heavy, colloquial item ("купить молоко и хлеб!!! ул. Ленина 5, позвонить после 18:00");
* open-world items whose correct answer is the none-class ("Просто заметка: в парке в субботу будет ярмарка");
* two items that are working context but **not** actions ("Подумать над новым дизайном логотипа"), to exercise the
  task-or-note binary question.

Labels per item: category (7 mutually exclusive labels, "Другое" last), priority (4 ordinal levels), and
task-or-note (boolean). Scoring per design: accuracy, mean confidence, expected calibration error over five confidence
buckets, decisive rate (confidence ≥ 0.8).

## Reproduction

```bash
# build the spike (it is outside the root build, so it has its own project dir)
./gw -p build-investigation/mlkit-genai-decisions :app:assembleDebug
adb install -r build-investigation/mlkit-genai-decisions/app/build/outputs/apk/debug/app-debug.apk

# full phase: status, download, warm-up, corpus, failure probes, multi-question request
adb shell am start -n com.singularity.todo.spike.mlkitdecision/.MainActivity

# foreground-only probe: start the phase, then send the app to the background
adb shell am start -n com.singularity.todo.spike.mlkitdecision/.MainActivity --es phase background
sleep 3 && adb shell input keyevent KEYCODE_HOME

# the results
adb shell run-as com.singularity.todo.spike.mlkitdecision cat files/spike-results.json
```

On a device with AICore, the same commands produce the numbers this report could not: the download events with the
model size, the cold and warm latency of `decide()`, the per-item answers with their probabilities and confidences,
and the calibration scores per design.

## Sources

* ML Kit GenAI Decisions API guide — <https://developers.google.com/ml-kit/genai/decision/android> (last updated
  2026-12-14; quoted throughout)
* The published artifact — POM and AAR of `com.google.mlkit:genai-decision:1.0.0-alpha1` and
  `com.google.mlkit:genai-common:1.0.0-beta5` on Google Maven (the API surface, the error taxonomy, the manifest,
  the dependency list)
* Android AICore on Google Play — <https://play.google.com/store/apps/details?id=com.google.android.aicore> (data safety
  card) and the store page on the test phone (device refusal)
* The spike itself — `build-investigation/mlkit-genai-decisions` in this repository, with its own README
