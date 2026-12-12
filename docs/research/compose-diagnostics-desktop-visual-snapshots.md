# Compose diagnostics (Desktop) — visual UI snapshots

Status: solution sketch, 2026-12-10. The tracker item for this feature is not fixed yet; the
closest existing work is [#2887 "spike(test): evaluate maintainable screenshot regression testing
for Task Detail"](https://github.com/gazon1/sing/issues/2887).

**Update — 2026-12-11.** The three defects this sketch depends on have landed, and they
changed the premises of the "Facts" table below:

- [#3431](https://github.com/gazon1/sing/issues/3431) — the failure bundle's attempt directory
  is now **invocation-scoped**: `build/diagnostics/<TestClass>/<invocationId>/attempt-N/`.
  Nothing deletes a directory any more, and the bundle's consumers (the skill,
  `docs/architecture/tests.md`) follow the new path.
- [#3432](https://github.com/gazon1/sing/issues/3432) — the bundle collects its artifacts one by
  one: an ordinary failure is reported, a cancellation and an `Error` propagate, and the
  directory preparation no longer runs outside the guarded collection.
- [#3430](https://github.com/gazon1/sing/issues/3430) and
  [#3433](https://github.com/gazon1/sing/issues/3433) — the frame clock is restored after the
  capture, and one classification decides the retry (the JUnit extension is gone).

The decisions of the sketch stand; the reasons that named the bundle's directory lifecycle
have to be read with the new one: the bundle's directory is no longer deleted, so the
snapshots' own subtree is no longer needed to *keep the bundle's artifacts safe* — it is
needed because a snapshot is a **named artifact of a chosen point in the flow**, which the
failure bundle is not.

## Question

How should the Desktop target produce **visual UI snapshots** — pixel images of what Compose
actually drew — as a *diagnostic*? The word "diagnostic" is load-bearing: the target is a human
or an agent looking at "what did the screen look like", not a golden-image regression gate that
fails a build on a one-pixel diff. Three sketches below — **A** (checkpoints inside the existing
Desktop flow suite), **B** (a catalogue runner) and **C** (the existing `compose-preview` CLI).
Nothing here is implemented; the note exists to choose, and it fixes the decisions an
implementation task would otherwise have to re-derive.

## Facts (verified in this repo)

| Fact | Where | Consequence for this feature |
|---|---|---|
| The Desktop failure bundle already writes a **PNG of the last composed frame** on failure (`screenshot.png`), plus an annotated copy with node bounding boxes | `test/helpers/FailureBundle.kt` (`capture()`), `test/helpers/SemanticOverlay.kt` (`captureAnnotated()`) | Pixel capture on Desktop is **not** new technology here; it is proven |
| Capture is `DesktopComposeUiTest.captureToImage()` → `bitmap.toAwtImage()` → `ImageIO.write(png)`; the frame clock is frozen (`mainClock.autoAdvance = false`) **before** the capture, and **not** restored | `FailureBundle.capture()` (the freeze, then the capture and the write), `SemanticOverlay.captureAnnotated()` (the annotated copy) | A checkpoint must reuse the freeze-first discipline — `captureToImage` blocks on `EventQueue.invokeAndWait` and a never-idle composition hangs it — and must **restore** the clock afterwards, because the checkpoint's test continues. The freeze the failure path leaves behind is a **pre-existing** defect, filed as [#3430](https://github.com/gazon1/sing/issues/3430) |
| The failure path bounds the capture with a **watchdog that interrupts the calling thread**, not a coroutine timeout; the watchdog clears the thread's interrupt flag in its `finally` | `FailurePathTimeout.kt` — `withFailurePathTimeout()` (its doc, the watchdog, the `finally`) | Its own doc calls the limit a **diagnostics budget, not a test budget**. It does not transfer to a live test thread (see A6) |
| The bundle's own error handling is inconsistent: its artifact writes swallow a `Throwable`, its directory preparation can replace the original test failure, and an `InterruptedException` inside a bundle operation is turned into a diagnostic failure with the interrupt flag lost | `FailureBundle.prepareOutputDir()` (the directory), `FailureBundle.writeFile()` (the swallowed write), `runCatchingCancellable()` in `RunCatching.kt` (an `Exception` — an `InterruptedException` among them — becomes a `Result.failure`) | The bundle is **out of scope** here, and the note promises nothing about it; the defect is filed as [#3432](https://github.com/gazon1/sing/issues/3432) |
| The bundle's attempt directory is keyed by **class and attempt number only**, the class name comes from a stack-frame lookup, and the bundle **deletes** that directory before it writes its own artifacts | `DesktopAppHarness.currentTestClassSimpleName()` (the stack-frame lookup), `FailureBundle.prepareOutputDir()` (the directory it prepares) and `FailureBundle.capture()` (the directory it deletes), `runPostBodyDiagnostics()` in `DesktopAppHarness.kt` (the other artifacts of the same `attempt-N/`) | Two methods of one class share `attempt-1/`, and the second one destroys the first one's diagnostics. A **pre-existing** defect, filed as [#3431](https://github.com/gazon1/sing/issues/3431); the snapshots therefore get a subtree of their own, which the bundle never touches |
| The harness's retry loop catches **every** `Throwable` and repeats the attempt while attempts remain — there is **no** exception kind that is excluded today | `runDesktopAppTest()` in `DesktopAppHarness.kt` (`catch (t: Throwable)`) | The retry policy for an interrupt, a cancellation and a fatal error is **not** today's behaviour: it is a **change to the harness and to the JUnit extension** that the **prerequisite** pull request makes |
| There is a **second retry layer**: the JUnit extension `RetryExtension` is an `InvocationInterceptor` that catches **every** `Throwable` and calls `invocation.proceed()` again while `retry.maxAttempts` allows | `test/RetryExtension.kt` — `interceptTestMethod()` (the loop), `META-INF/services/…/Extension` | **The extension retry does not work, and JUnit says why.** An `Invocation` may be proceeded **exactly once**: the engine throws a `JUnitException` on the second call, verified on this repository's JUnit 5.12.2. The extension catches that complaint like any other throwable, keeps looping and ends the test with it, so a failing desktop test fails with **that** message instead of its own error, and the body is **not** re-run. The suite has **one** working retry layer today — the harness loop — and a broken second one; the prerequisite repairs or removes the extension |
| The harness installs a **scoped context** for the `StepRecorder` (`setStepRecorder` / `stepRecorder()`) **once, before the retry loop**; the recorder deliberately **accumulates steps across retries**, and the context is cleared only in the outer `finally`. The `ThreadLocal` holds a `StepRecorder?` — a recorder, not a diagnostics context | `test/helpers/StepRecorder.kt` — `currentRecorder`, `setStepRecorder()`, `clearStepRecorder()`; `runDesktopAppTest()` in `DesktopAppHarness.kt` (installed once, before the retry loop, cleared in the outer `finally`) | The snapshot owner is created **once, before the retry loop**, and the **attempt is switched inside it** — a context bound once would give all attempts of one invocation the same attempt directory. The `ThreadLocal`'s *value* changes from a recorder to a small context object (A3) |
| The opt-in test switches are forwarded from the Gradle CLI into the forked test JVM through an **explicit allow-list**; a key that is absent on the command line is still set, to the empty string | `desktopApp/build.gradle.kts` (the forwarding list) | A new switch has to join that list, and the gate must read the empty string as **off**. It also means a `-D` on the Gradle command line reaches the test JVM — the path by which a switch could leak into a CI job |
| The screenshot is written **only on failure**, and the existing `-Dsingularity.test.screenshot` switch defaults to **on** (only the literal value `false` skips the capture) | `FailureBundle.capture()` (the switch) | There is no way to ask for a **named snapshot at an arbitrary point of a passing flow** — that is the gap this feature fills. A new property must therefore have a **different name** and default **off** |
| A related but insufficient capability exists: `-Dsingularity.test.baseline=true` makes a **passing** run write `screenshot-annotated.png` + `nodes.txt` + `tags.txt` into `build/diagnostics/<TestClass>/baseline/` | `runPostBodyDiagnostics()` in `DesktopAppHarness.kt`, `writeBaseline()` in `SemanticOverlay.kt` | The baseline is one end-of-test picture, **class-scoped** and not attempt-scoped, with no name and no choice of point in the flow. It stays where it is |
| `compose-preview` (upstream CLI, **not** a repo dependency) renders existing `@Preview` composables in `:shared` to PNG on the Desktop/Skia lane today | skill `singularity-todo-compose-preview-cli`, ADR `2026-11-20-compose-preview-cli-spike.md` | Sketch C costs zero repo code. It also renders *components*, not screens |
| Roborazzi was **considered and closed** (ADR `2026-09-30-roborazzi-not-built-superseded.md`); Paparazzi is Android-only, and the project is Android **and** JVM Desktop | decisions | Re-introducing Roborazzi as an *assumed* dependency is a decision the repo already refused to make, and Paparazzi cannot serve the Desktop half |
| The headless screen inspector is a **state/actions** transport, not a pixel transport; Compose Multiplatform is `1.12.2` and Desktop rendering is Skia/AWT | `docs/architecture/screen-inspector.md`, `gradle/libs.versions.toml` | The inspector is complementary, not a substitute. Desktop pixels come from Skia into an AWT image — deterministic in principle, sensitive to fonts and to the host in practice |

**Determinism, stated plainly.** A Desktop snapshot is a function of: the Compose tree, the theme,
the fonts installed on the host, the Skia version, the window size, and the density. Two hosts with
different font sets produce different bytes for the same tree. Therefore a *pixel* snapshot is a
reasonable **diagnostic artifact** and a fragile **gate**. Every sketch below is deliberately
shaped as an artifact, not as a gate; a gate is a separate, later decision (and #2887 already owns
that question).

**The four problems Sketch A has to solve:** the path (it must identify a test *invocation*, not a
class, and it must live where the failure bundle cannot delete it); the ownership (one lazy owner
for the snapshot subtree, and nothing else in the diagnostics storage moves); the live-test contract
(the checkpoint must not change the test's frame clock, must not swallow the framework's interrupt and
must not turn an interrupt into a retry); and the write (a published PNG must be a finished PNG, and
a failed write must be reported as a failed write).

## Decision

**Sketch A + Sketch C together; Sketch B stays deferred.**

- **A** is the smallest thing that turns the Desktop failure bundle's existing (and proven) pixel
  capture into an *on-demand* visual diagnostic. Today there is no way to photograph a *correct*
  screen **at a chosen point of a passing flow** (the baseline mode writes one end-of-test picture,
  unnamed and outside the attempt directories). It comes with two honest limitations: the capture has
  **no time bound** (A6) and the snapshot path is **new** — but the change is **additive**: the
  failure bundle, `a11y.txt`, `steps.txt` and the Allure attachments keep their paths, their names
  and their content, so no consumer of `build/diagnostics` has to change. Only the skill and the one
  new subtree are new. Sketch A also **depends** on one change in the test infrastructure, and that
  change lands **first, in its own pull request**: an interrupt, a cancellation and a fatal error must
  stop being retried — in every retry layer the suite has (see the prerequisite below).
- **C** is free: the tooling already exists and is already documented. It covers the component layer
  that A does not reach, at zero repository cost.
- **B** pays off only if a consumer appears — an agent that must answer "what does the task detail
  screen look like" without knowing which test to run. Its cost (a route and a manifest that drift)
  is real and recurring, and it is a *second* navigation harness to keep working. B stays **deferred**
  until a real screen-name-lookup consumer exists, not before.
- **No sketch makes a pixel comparison a build gate.** That decision stays with #2887 and with the
  ADR that closed it.
- **The scope is Desktop only** — Android already has Maestro/device screenshots, and the Desktop half
  is what has no on-demand visual answer. The snapshots are **not committed** (neither the PNGs nor a
  manifest describing them), matching `shared/build/compose-previews/renders/`; the retention is the
  **Gradle build output** — `./gw clean` removes the artifacts, and pruning by age would be a task of
  its own.

| | A — checkpoint snapshots | B — catalogue runner | C — preview CLI |
|---|---|---|---|
| Photographs a whole screen | Yes | Yes | No |
| Photographs an empty/edge state | Only if a flow visits it | Yes, by design | Only if a preview models it |
| New repo code | A lazy `SnapshotArtifacts`, a UUID, one capture function, one PNG-write function, one `snapshot(name)` | New test class, route, manifest | None |
| New dependency | None | None | None (CLI is external) |
| Agent can ask "what does screen X look like?" | Needs the test name — the console line names it | Yes, directly | No (components only) |
| Cost when unused | Zero (opt-in property) | Zero (not run by default) | Zero |
| Carries a maintenance burden | Low | Medium (route + manifest drift) | None in-repo, some in the CLI's hands |
| Time bound on the capture | **None** — the capture is synchronous on the test thread, and the risk is accepted explicitly (A6) | n/a | n/a |

## Sketch A — Checkpoint snapshots inside the existing Desktop flow suite

Add one helper to the Desktop test harness: `snapshot("agenda-populated")`, which captures the
current frame to
`desktopApp/build/diagnostics/<TestClass>/snapshots/<invocationId>/attempt-<N>/<name>.png`
**whether the test passes or fails**. It is off unless `-Dsingularity.test.snapshot=true` is set (and
it is off in a CI environment, whatever the property says — A6), so a normal suite run pays nothing
for the checkpoint — no snapshot directory, no snapshot file, no render. The other opt-in diagnostics
keep their own behaviour.

### A1. The path: one UUID per invocation, in a subtree of its own

```
build/diagnostics/
  <TestClass>/
    <invocationId>/              # the failure bundle, invocation-scoped since #3431
      attempt-1/
        screenshot.png
      attempt-2/
    snapshots/                    # the snapshots, in a subtree of their own
      <invocationId>/
        attempt-1/
          agenda-populated.png
        attempt-2/
          agenda-populated.png
```

- The id is a **UUID drawn once per harness invocation**, before the retry loop. The retries of one
  invocation share it; the next invocation — another test method, another run — gets a new one. The
  UUID is the identity: it keeps the artifacts of two runs apart, so nothing else is needed — no
  counter, no run token, no explicit name, no lookup of the test method. The id is
  **collision-resistant, not collision-proof**: two invocations share a directory only if a 122-bit
  random draw collides. Such a collision costs a picture, not a verdict: the no-replace publication
  keeps the two runs from overwriting each other, the invocation that loses the race ends its
  checkpoint with an ordinary diagnostic write failure (A5), and **no** test changes its result
  because of it.
- A **retry inside the harness loop** reuses the invocation directory and gets its own `attempt-N/`;
  a second invocation gets a new UUID and a new directory. The attempt number is unique inside the
  invocation, so an existing `attempt-N/` is this attempt's own directory.
- **The console says where the pictures went** — one line per invocation, and only in a run that
  asked for snapshots (the rule is in A2):

  ```
  [SNAPSHOT] TaskEditorFlowTest -> build/diagnostics/TaskEditorFlowTest/snapshots/8f14e45f-…/
  ```

  That line is the discovery mechanism. There is **no metadata file**, no JUnit identifier, and no
  `ThreadLocal` that carries one from the JUnit extension into the Compose test body: the UUID
  directory holds the pictures, and the console line binds the directory to the test that wrote it.
  A consumer that has to find a PNG *by test name* — a parameterised run, a repeated run, a screen
  catalogue — is a **separate task** with its own consumer (see the deferred list).
- The snapshots live in the **Gradle build output**: `./gw clean` removes them, and that is the whole
  retention story for an opt-in diagnostic mode. The owner never deletes an artifact of another
  invocation; a retention policy (keep the last N runs, prune by age) would be a task of its own, not
  logic inside the owner.

### A2. The owner: one lazy owner per invocation, for the snapshot subtree only

The owner is narrow: one `SnapshotArtifacts` per **invocation**, created by the harness before the
retry loop, which touches the filesystem only when somebody asks for a directory. Its separation
from another invocation rests on the id alone, and that id is **collision-resistant, not exclusive**
(A1): the owner never checks whether the directory is its own, because on a fresh random id it is.

- the `build/diagnostics/<TestClass>/snapshots/` parent, the **invocation** directory and the
  **attempt** directory are created with `Files.createDirectories(...)` — idempotent, never deleting
  anything;
- the owner **never deletes** a directory or a published artifact — not another invocation's
  artifacts, not its own earlier files. The only deletions anywhere are the **temporary files** of a
  failed write, and those belong to the writer that created them (A5);
- the owner is **thread-confined**: the Desktop test body runs on the test thread, so the owner's
  per-attempt state (the attempt number and the reserved names) needs no synchronization and no
  lock — a checkpoint is called from the test thread, not from a worker;
- the owner holds the **per-attempt state** — the attempt number and the reserved names — and the
  **invocation-level flag** `noticePrinted`, which says that this invocation has already printed its
  one line (the rule is below; A1 and A6 refer to it). The harness
  **switches the attempt** inside the owner before each iteration of the retry loop; the switch
  touches no filesystem, it only selects the attempt number and resets the per-attempt state, so the
  names reserved in one attempt never leak into the next.

**The one logging rule.** An invocation prints **exactly one** line, and the flag `noticePrinted`
says whether it has printed it already. There is **one** logging place — the first `snapshot()` call
of the invocation — and the two gates decide what that line says:

1. the property is **off** — the run never asked for a snapshot, so **nothing** is printed at all;
2. the property is **on** and CI is **off** — the first `snapshot()` prints the path of the pictures
   (`[SNAPSHOT] TaskEditorFlowTest -> …`, A1);
3. the property is **on** and CI is **on** — the first `snapshot()` prints the reason the mode is
   disabled in CI (A6), and takes no picture;
4. every **later** `snapshot()` of the same invocation prints **nothing**.

The flag belongs to the invocation, so a second test in the same JVM prints its own line, and the
feature introduces **no process-global state** (A6).

The owner holds no policy: a directory owner with policy methods (`writeBestEffort`, `writeRequired`,
`captureOrSkip`) is a diagnostics framework, and this feature is not one. Each writer keeps its own
policy; the owner only owns the directory and the per-attempt state.

| Case | What happens |
|---|---|
| the checkpoint asks for the directory | the directories are created; the PNG lands in them |
| the test fails before any checkpoint | the failure bundle writes its own `attempt-N/` as it does today; the snapshot subtree is never created |
| the checkpoint ran and the test failed afterwards | the bundle deletes and rewrites its own `attempt-N/`; the snapshot subtree is a different directory, so the PNG survives |
| the test passed and no checkpoint was taken | nobody asks; the **snapshot subsystem** performs **no filesystem operation at all** |
| the invocation is retried **by the harness loop** | the invocation directory and the id are reused; a retry that takes a snapshot gets its own attempt directory |

Those rows are about the **snapshot subsystem only**. The other opt-in diagnostics keep their own
behaviour: `-Dsingularity.test.steps=true` still writes `steps.txt`, and the accessibility check still
writes `a11y.txt` when it finds violations — so a run with those switches on still touches the
filesystem without a single snapshot. The claim is only that the *snapshot* path stays free until a
checkpoint asks for it.

### A3. The scoped context becomes a small object

The existing `ThreadLocal` holds a `StepRecorder?` — a recorder, not a place for the snapshot owner.
So the refactoring **replaces the value** of that one `ThreadLocal` with a small context:

```kotlin
internal data class TestDiagnosticsContext(
    val stepRecorder: StepRecorder,
    val snapshotArtifacts: SnapshotArtifacts?,   // the invocation's owner, null when unused
)
```

`stepRecorder()` keeps returning the recorder **from the context**, so every existing call site stays
as it is. The harness installs the context **once, before the retry loop**, with the recorder and the
invocation's `SnapshotArtifacts` — the owner exists before the retry loop, but it touches the
filesystem only when a checkpoint asks it to. Before each iteration the harness **switches the
attempt inside the owner** (`beginAttempt(n)`), which resets the per-attempt state (A2); the outer
`finally` still clears the `ThreadLocal` after the whole invocation. The recorder itself is untouched
and keeps accumulating steps across retries.

This is **one** diagnostics context — not a second context mechanism — and no scope framework, no
generic context registry and no DI: the value of an existing `ThreadLocal` becomes a two-field
object.

### A4. The frame clock: freeze, capture, restore

The failure path leaves `mainClock.autoAdvance = false` behind (the annotated capture freezes the
clock inside itself and never restores it, `SemanticOverlay.kt:82`), and the harness retries **inside
the same receiver** — so a retry inherits a frozen clock today. That is a **pre-existing** defect of
the failure path, filed as [#3430](https://github.com/gazon1/sing/issues/3430), and it is **out of
scope** here.

The checkpoint therefore restores **the value it found**, not the value the attempt started with: it
does not repair a clock the failure path froze, and it must not pretend to. What it guarantees is
narrower and still the one that matters: **the checkpoint does not change the clock state of the
scenario it runs in** — whatever the attempt started with, the attempt still has after the checkpoint.
The restore happens in a `finally`; it does not advance the clock (the frame is photographed, not
played); and the checkpoint touches **no other** Compose test-clock setting.

**One access path.** `snapshot(name)` is an extension on the **current `DesktopComposeUiTest`**: the
test body already runs as `runDesktopAppTest { … }` with the `DesktopComposeUiTest` as its receiver,
so the clock is `this.mainClock` — the receiver owns the clock, and there is no clock manager, no
provider and no new global. The snapshot's directory comes from the diagnostics context the harness
already keeps for the `StepRecorder` (A3).

**The helper is harness-only.** The owner — the UUID, the invocation directory, the attempt number —
comes from the diagnostics context, and only the harness installs that context. A checkpoint called
**outside** `runDesktopAppTest` (another Compose test entry point, a helper of its own) has no owner
and no place to write: it is a **test-code error**, and the test fails with a clear message. There is
no fallback directory and no second context mechanism — a snapshot without an owner is a bug in the
test, not a diagnostic to absorb. That rule applies **while the mode is on**: the gate is checked
first, so with the switch off (or in CI) the call is a complete no-op wherever it happens.

**The capture and the write live in different windows.** The frozen clock is needed only for the
frame itself; converting the bitmap and writing the file need no Compose clock at all. So the
checkpoint does: save the `mainClock.autoAdvance` it finds; set it to `false`; call
`captureToImage()`; restore the saved value in a `finally` — on capture failure as well as on
success; and **only then** run `toAwtImage()` and write the PNG. The shorter the window in which the
test's clock is altered, the smaller the risk of changing the behaviour of the scenario that
continues after the checkpoint.

### A5. The name contract and the write contract

The write is a small, local responsibility of one internal function — plain `java.nio.file` is
enough, no library:

1. the PNG is written to a **temporary file in the same directory**, then closed;
2. the `Boolean` result of `ImageIO.write(...)` is **checked** — a `false` means no writer was found,
   and it is *not* an exception;
3. the file is published with a plain `Files.move(temp, target)` — **without** `REPLACE_EXISTING`, so
   an existing target is never overwritten;
4. on any error the cleanup **deletes the temporary file** — and nothing else: the target is **never
   deleted** by the cleanup, because portable `java.nio.file` cannot prove that a file at the target
   name was created by this attempt. The guarantee is **scoped**: a failure **before** the publication
   step leaves the target **untouched**; the **move itself** is the one step that may leave an
   incomplete target on a provider whose move is implemented as a copy, and portable NIO cannot
   prove, prevent or repair that. The cleanup **never masks the throwable that caused it**, and the
   **precedence is fixed** — the two failures are classified, and the more severe one propagates
   while the other is attached to it as a **suppressed** exception, so neither is lost:
   - a cleanup failure that is an **ordinary exception** does not displace the original: it is
     attached to the original as a **suppressed** exception and reported on the console, and the
     original keeps propagating;
   - a cleanup failure that is an **`InterruptedException`** (or the NIO
     **`ClosedByInterruptException`**) carries its own policy — **no** further attempt, the interrupt
     flag re-asserted, and the failure bundle **kept**, because an interrupt is an ordinary test
     failure in that respect (#3433) — so **it** propagates and the original is attached to **it** as
     a suppressed exception;
   - a cleanup failure that is a **`CancellationException`** or a **fatal `Error`** carries its own
     policy — **no** further attempt and **no** bundle (#3433) — so **it** propagates and the
     original is attached to **it** as a suppressed exception: the checkpoint cannot turn a
     cancellation into an ordinary failure, and it cannot hide a fatal error behind a suppressed
     one;
   - a cleanup failure that is a **non-fatal `Error`** — every `Error` that is neither a `VirtualMachineError`
     nor a `ThreadDeath`, an `AssertionError` among them — is
     **not** demoted to a best-effort note either: it propagates, and the original is attached to
     **it** as a suppressed exception. Only an ordinary exception is attached to the original;
   - the attachment is guarded against **self-suppression**: if the two failures are the same
     throwable, it is not attached to itself (a `Throwable.addSuppressed()` of an exception to itself
     throws `IllegalArgumentException`, which would mask the original all over again) — it is only
     reported on the console.

   The precedence is a **total order**, from the most severe to the least: **fatal `Error`** →
   **`InterruptedException` / `ClosedByInterruptException`** → **`CancellationException`** →
   **non-fatal `Error`** → **ordinary `Exception`**. Of the two failures the more severe one in
   this order propagates, and the less severe one is attached to it as a **suppressed** exception;
   a failure is never attached to itself. The order is fixed so that **both directions** of every
   pair have one expected outcome: without it, the relative severity of an ordinary `Exception`
   and a non-fatal `Error` would be decided by whichever handler happens to run first. The order
   governs only **which of the two failures propagates**; the retry and the bundle of each kind are
   its own row of the error table.

   A `finally` that threw would replace the original with the cleanup exception and turn an
   interrupt into an ordinary `Exception`, which the handler would then absorb as a best-effort
   diagnostic failure — exactly the masking this rule forbids;
5. the guarantee is scoped to **one owner per invocation writing into one attempt directory** — the attempt owns its directory
   and writes its own snapshots into it. That is a statement about **who writes**, not a claim of
   **exclusive directory ownership**: the owner never verifies that no other invocation shares the
   directory, and the id makes that unlikely rather than impossible. It holds as long as no two invocations share a directory,
   and the invocation id makes that **overwhelmingly likely, not certain** (A1): in the rare case of
   a collision, two writers share one directory, the no-replace publication keeps them from
   overwriting each other, and the loser of the race ends its checkpoint with an ordinary
   diagnostic write failure instead of a picture. Portable no-overwrite and portable atomic publication are
   *not* claimed: `ATOMIC_MOVE` would give up the no-replace behaviour, and a copy-based move can
   expose a partially written target. What is promised is therefore exactly this: the target is
   **never overwritten**, the cleanup **never deletes** it, and a failure **before** the move leaves it
   untouched — not that a failed move leaves it intact.

**The write takes two parameters, and no API takes any.** The write function takes the PNG writer and
the removal of the temporary file as parameters — `write: (RenderedImage, Path) -> Boolean` and
`deleteTemporary: (Path) -> Unit` — and the production call passes an **adapter** that writes the
image through `ImageIO.write(...)` and returns its result, and `Files.deleteIfExists`. The
parameters exist so that the **cleanup failure** rows are proved by a test that injects a failing
deletion, instead of by a test that hopes the filesystem fails.

**The four phases are internal functions, and the test calls them directly.** The preparation, the
capture, the conversion and the write are four `internal` functions of the helper — the helper lives
in the **JVM test source set** (`desktopApp/src/jvmTest/.../test/helpers/`), beside the harness it
serves, so a test of that source set sees them. Each of them takes the collaborator it needs as a
**parameter with a production default**: the preparation takes the creation of the directories, the
capture takes the source of the image, the conversion takes the conversion of the image, the write
takes the writer and the removal of the temporary file. `snapshot(name)` calls the four with the real
collaborators and grows **no** parameter, flag, mode or service locator; the test calls the phase it
wants to fail **with a double that throws** — a preparation that throws, a capture that throws, a
conversion that throws, a writer that throws. The double is an argument of an internal function of
the helper, not a seam in any API a test calls: a seam that reached the checkpoint API would be a
framework, and this is one helper.

**The orchestration is an internal function too, and it is what the test proves.** The four phases
are not the whole behaviour: something has to call them in order and decide what an ordinary
failure of a phase means. That is a fifth `internal` function, and it takes the four phases as its
**parameters with production defaults** - the defaults are the real phases. `snapshot(name)` calls it
with the defaults and grows nothing; a test calls it with a phase that **throws** and observes the
orchestration itself: the failure is **reported**, it does **not** propagate out of the checkpoint, a
passing test stays passing, and a test that already failed keeps its own failure as the reported
one. Without that boundary the controls would prove only that four functions throw, and not that the
checkpoint absorbs an ordinary failure of a phase - which is the promise the error table makes.

A **duplicate name** is a test-code error, and it is detected **before** anything is written: the
owner keeps a small set of the names **reserved** in this attempt — a name is reserved on the first
request, whether or not the capture and the write that follow succeed — and a second request for the
same name fails the test with a clear message. That set lives inside `SnapshotArtifacts`; it is not a
registry or a service. (The no-replace publication stays as a second line of defence, but the error
it raises is an ordinary diagnostic write failure, not the duplicate contract.)

**The order is fixed**, because the reservation has to mean one thing: validate the name → reserve
it in the attempt's per-attempt state → prepare the directories → capture → write. The reservation
happens **before** the filesystem is touched, so a failure in the preparation, in the capture or in
the write does **not** free the name: the second request for it is rejected either way, and the
reserved name is never silently reused.

A **name** is one safe filename component: non-empty, no `/`, no `\`, no `.` / `..` component, so it
can never walk out of the artifact directory on **any** platform (both separators are rejected
explicitly, not only the one the host happens to use); the implementation appends the `.png` extension
itself. The contract guarantees **path containment**, not validity on every filesystem: a name that a
host reserves (a Windows device name such as `CON`) would still be rejected by that host's own write,
which lands as an ordinary diagnostic failure. The names `.` and `..` are rejected as **complete**
names as well, not only as path components. An invalid name is a **test-code error** — a naming
mistake must never be absorbed as "best effort", because it is a scenario bug, not a diagnostic
problem.

### A6. The capture has no time bound — a decision with a stated risk

**Decision: the first variant captures synchronously on the test thread, with no timeout, and the
risk is accepted explicitly.**

The capture blocks: `captureToImage()` waits on `EventQueue.invokeAndWait`, so a wedged event queue
never releases the caller, and the failure path had to interrupt the calling thread to survive it
(`FailureBundle.capture()`). A coroutine `withTimeout` around the synchronous call is **not** the
answer — a coroutine timeout cannot cancel a blocking EDT wait. The failure-path watchdog
(`withFailurePathTimeout`) cannot be carried over either: it is a *diagnostics* budget that by its own
docstring only ever runs after the test has already failed, it clears the thread's interrupt flag in
its `finally`, and it cannot tell its own interrupt from a foreign one — a thread carries one flag, so
when the watchdog and the framework interrupt at the same moment the watchdog may absorb a
cancellation it never owned. No timestamp makes that decidable.

So the note **does not extend the failure-path watchdog for the checkpoint** and does not ship a
watchdog of its own. In a snapshot-enabled run **a wedged EDT hangs the test** — that is the price of
the first variant, and it is stated here, in the skill and in the checklist rather than discovered in
production. The risk is **accepted** — and the note does not pretend it away: the test JVM hangs until
something outside the test ends it.

To keep that price out of the shared infrastructure, the mode is **disabled in a CI environment**:
the helper looks at the `CI` environment variable — GitHub Actions sets it to `true` on every
runner, and this repo's CI is GitHub Actions — and turns the checkpoint into a **no-op** there, with
**one line per invocation** saying why — the CI case of the one logging rule (A2). The notice has no
new state of its own: it uses the invocation-level flag `noticePrinted` that the owner already holds
(A2), and the rule that prints the path of the pictures when CI is off prints this reason when CI is
on. **No process-global state** is introduced — the ADR `2026-09-30-desktop-compose-ui-flow-tests.md`
rejects it for the Desktop flow suite, because a value two tests swap is a value they race on, and a
logging-only global is not worth an exception to that rule. A switch that leaks into a CI
configuration — the forwarding list in `desktopApp/build.gradle.kts` hands a Gradle `-D` to the forked
test JVM — then produces no snapshots and a visible note in the log, instead of a CI job that hangs
until the runner's external timeout. The check is one environment lookup: no watchdog, no worker pool
and no cancellation framework, none of which would help against an event that is already in the AWT
queue anyway.

**The two gates and their order.** The **property** is read first: with the switch off the
checkpoint is a complete no-op and it prints nothing — not even the CI notice, because the run never
asked for a snapshot. The **CI** variable is read second, and only a run that asked for a snapshot
can be suppressed by it: the notice is printed then, once per invocation, and it says that CI
suppressed the mode. There is no third gate and no order in which a suppressed run would print the
notice of a gate it never reached. The two gates decide the **one line** the invocation prints, and
the rule is the one in A2.

**The CI check is exact, and it is part of the contract.** The mode is disabled when the variable is
**present** and its value is not the literal `false`: `CI=true` disables the mode, `CI=false` and an
**unset** `CI` leave it enabled, and `CI=` (present, empty) disables it. The test asserts both
directions — a run with `CI=true` writes no snapshot, a run with `CI=false` does — because "present"
and "truthy" are not the same question and the implementation must answer one of them.

**Only the literal value `true` turns the mode on.** The value the fork reads is trimmed of the
surrounding whitespace and compared to the exact string `true`; **every** other value — `false`,
`yes`, `1`, `TRUE`, a whitespace-only string and anything malformed — is **off**, exactly like an
absent property. There is no truthiness to argue about: the gate asks one question, "is this
exactly `true`?", and answers it the same way in every phase of the run.

**The switch itself is read as off when it is absent or empty.** The forwarding list in
`desktopApp/build.gradle.kts` hands an allow-listed key to the forked test JVM as an **empty string**
when the key is absent from the Gradle command line, so the value the fork actually reads is the
empty string — and the empty string is **off**. A JVM in which the property is not set at all is off
as well; the two are the same case for the gate, and the test proves both: the forked JVM with the
forwarded empty value, and a JVM without the property, each perform no snapshot filesystem
operation at all. A snapshot-enabled run is one that asks for it **explicitly**.

**No worker pool.** A bounded pool plus a bounded queue is infrastructure of its own, and it does not
fix the real problem: `captureToImage()` **hides its dispatch**, so an `InvocationEvent` that is already
in the AWT `EventQueue` can still run later — after the test thread restored the clock and the scenario
moved on — and an abandoned worker stays alive until the JVM ends. Building a dispatcher or a
cancellation system of our own to work around the limits of the Compose API would be a second timeout
system, with its own races; a new library would not help either, because none of them cancels a
blocking EDT call.

**If the hang ever becomes unacceptable**, the way out is a **separate spike on the public Compose
Desktop `1.12.2` API** — whether an operation already in the AWT `EventQueue` can be removed, and
therefore whether a capture can be *guaranteed* not to run after the frame clock was restored. Until
such a spike shows the cancellation **on the public API**, Sketch A ships without a bound.

## The ownership boundary

| Component | Responsibility |
|---|---|
| `SnapshotArtifacts` | the lazy lifecycle of the **snapshot subtree**: create the invocation and the attempt directories idempotently (never deleting anything), and hold the **per-attempt state** — the attempt number and the reserved names — plus the **invocation-level flag** `noticePrinted` (the invocation's one line is printed). The *decision* that a duplicate name is a test-code error belongs to the checkpoint API — the owner only stores the names |
| the frame capture | one internal function that returns the current Compose image — nothing else |
| the PNG write | one internal function that writes a ready image into a given path — the safe write, nothing else |
| `FailureBundle` | the failure diagnostics, unchanged: its own directory, its artifacts, the Allure attachments, the freeze-first capture on the failure path. It is not migrated and it does not know about snapshots |
| the checkpoint API | `snapshot(name)`: the opt-in gate, the name contract, and the binding of a capture to the test scenario |
| the harness | the **retry decision** — changed by the **prerequisite** harness pull request: an interrupt, a cancellation or a fatal error from the test body is not retried, and no further attempt ever starts with a stale interrupt flag. The harness is the **only** retry layer that survives: the JUnit extension's own loop is removed with the extension (see the prerequisite) |

That is the whole surface: **one lazy artifact owner, one capture function, one write function, one
`snapshot(name)`**, plus the retry rule of the **harness**, the only retry layer that survives, which
the prerequisite pull request establishes. No `SnapshotProvider`, no registry, no strategy, no renderer
abstraction, no DI bindings, no screen catalogue, no universal snapshot API, no worker pool.
`FailureBundle.capture()` is **not** copied wholesale into the checkpoint API: what is reused is the
capture core, not the failure path around it — and the failure path keeps its own directory, its own
files and its own behaviour.

## Error behaviour

One table. Every row is a phase of the checkpoint: the **preparation** (the directories), the
**capture**, the **conversion** and the **write**.

| Situation | Inside the checkpoint | What the test — and JUnit — sees |
|---|---|---|
| the switch is off, or the run is in CI | a complete **no-op** — no directory, no capture, no file | the test's own result, unchanged; the CI case prints the **one line** of the rule in A2 saying why |
| the name is invalid (empty, a path separator, `.`, `..`) | a **test-code error**: nothing is written | the test **fails** with a clear message |
| the name is already reserved in this attempt | a **test-code error**, raised before anything is written | the test **fails** with a clear message |
| an ordinary `Exception` in the preparation, the capture, the conversion or the write | the diagnostic is **skipped** and the failure is reported on the console | the test keeps **its own** result: a passing test stays passing, a failing test keeps its own failure |
| an `InterruptedException` (or the NIO `ClosedByInterruptException`) in any phase | the interrupt **escapes the checkpoint**: the flag is re-asserted, the exception propagates, and it is never absorbed as a best-effort diagnostic failure | the test **fails with that exception**; **no** retry layer starts another attempt and **no** attempt starts with the flag cleared (#3433); the failure bundle is **kept** — an interrupt is an ordinary test failure in that respect, unlike a cancellation or a fatal error (#3433) — and the exception reaches JUnit as the test's failure |
| a `CancellationException` in any phase | it **propagates untouched** — never absorbed | the run is **not green**: the cancellation reaches the framework as an uncaught `CancellationException`, **no** further attempt starts and **no** bundle is collected (#3433). JUnit reports an uncaught exception as a **failed** test — an *aborted* one needs JUnit's own abort exception — so the verdict is **failed**, and the checkpoint promises nothing beyond that: not a pass, not a retry, and no diagnostic of its own in the way |
| a **non-fatal** `Error` — every `Error` that is neither a `VirtualMachineError` nor a `ThreadDeath`, an `AssertionError` among them — in any phase | it **propagates unchanged**, exactly as an ordinary exception would; it is never folded into a best-effort result | the test **fails with that error**, and the **ordinary-failure** policy applies (today: a retry while attempts remain, and a bundle). The checkpoint neither hides the error nor promotes it to a fatal one |
| a **fatal** `Error` (`VirtualMachineError`, `ThreadDeath`) in any phase | it **propagates unchanged** | the test **fails**; **no** further attempt and **no** bundle collection — a second run of the same failing operation would only repeat the condition (#3433) |
| a cleanup failure while removing a temporary file | it is classified like any other failure of that phase, and the precedence between the two failures is the **total order** of A5: the more severe failure propagates and the less severe one is attached to it as a **suppressed** exception | the throwable that **propagates** is the winner of the order of A5, and **its own row** decides the verdict — its retry and its bundle — while the other throwable is attached to it as a suppressed exception; the throwable that did not propagate never decides the verdict, and neither of the two is lost |

Two rules behind the table. First, **the diagnostics of the test and the diagnostics of the
diagnostic are different things**: a missing or a failed PNG must not turn a passing test into a
failing one, while an invalid or a duplicated name is a mistake in the test code and fails the test.
Second, **the bundle's own error handling is not this table's business**: the bundle swallows a
cancellation inside an artifact write, it can lose an interrupt, and its directory preparation can
replace the original failure. Those are today's behaviour of a component that is out of scope, filed
as [#3432](https://github.com/gazon1/sing/issues/3432); the note promises nothing about them.

The third column is the **verdict**, and it is owned by the harness's retry loop, not by the checkpoint: the
checkpoint decides only **what escapes it** — an ordinary diagnostic failure escapes as nothing at
all, an interrupt and a cancellation escape as themselves, and an `Error` escapes as itself. The
retry layer then applies the classification of the prerequisite. Until that prerequisite lands,
the second half of the third column is **not** today's behaviour — today every `Throwable` is
retried — which is exactly why the prerequisite is **blocking** (see below).

## Prerequisite — the retry-policy change lands in its own pull request

The exclusion of an interrupt, a cancellation and a fatal error from the retry is a change to the
**harness**, not to the checkpoint. It applies to **every** Desktop test, with the snapshot switch on
or off, so it is **not** smuggled into the snapshot pull request: it lands **first**, in a **separate
pull request**, and Sketch A builds on the contract it establishes.

The work is tracked as [#3433](https://github.com/gazon1/sing/issues/3433) and is **blocking** for
Sketch A: without it, the third column of the error table is a promise about behaviour the harness
does not have, and a checkpoint that re-asserts an interrupt flag would be followed by a retry that
runs with the flag set.

The first item is not about the policy but about the layer the policy is applied to: the extension
retry **does not work today**, because JUnit allows an `Invocation` to be proceeded **exactly once**
(the facts table). A policy written for a layer that cannot re-run anything would be a policy about a
fiction, so the extension goes away first, and the exclusion is written against the layer that is
actually there — the **harness**.

- [ ] **The JUnit extension retry is repaired or removed before the policy changes** — JUnit allows an
      `Invocation` to be proceeded **exactly once**; the engine throws a `JUnitException` on the
      second call, so the extension's loop cannot re-run the test body and ends the test with that
      complaint instead of the real failure. **The harness loop stays the only retry layer**: the
      extension proceeds **once** and its loop is removed — the extension has no other duty today,
      so it goes away with its registration. A test through the **registered** extension asserts that
      a failing desktop test reports **its own** failure and not the framework complaint.
- [ ] **One retry mechanism, with one classification** — the harness loop classifies the throwable:
      an ordinary `AssertionError` and every other **non-fatal** `Error` keep today's retry policy; an
      `InterruptedException` (and the NIO `ClosedByInterruptException`) starts **no** further attempt; a
      `CancellationException` starts **no** further attempt and **no** bundle collection; a fatal
      `Error` (`VirtualMachineError`, `ThreadDeath`) starts **no** further attempt and **no** bundle
      collection. The harness **classifies the throwable before it collects the bundle** — the bundle
      runs *before* the retry decision today, so the retry condition alone would not deliver it.
- [ ] **An interrupt never leaves the flag in the wrong state** — the flag is cleared before the
      harness's own failure-bundle work, **no** further attempt starts, the flag is re-asserted and the
      exception rethrown. Two responsibilities meet here, and they are not the same one: the **checkpoint**
      restores the flag when it propagates an interrupt, and the **harness** preserves that state across
      the failure diagnostics. The second one is needed because the failure path's own watchdog clears
      the calling thread's interrupt flag in its `finally` (`Thread.interrupted()` in
      `FailurePathTimeout.kt`), so the bundle's work undoes what the checkpoint did — the harness
      therefore re-asserts the interrupt state **after** the diagnostics and **before** it propagates the
      failure to JUnit. The promise is therefore about the state at the boundary with JUnit, not only
      inside the checkpoint.
- [ ] **The exclusion is verified through the real JUnit path**, not only through a direct call of the
      harness: a registered test with `retry.maxAttempts=2` asserts **exactly one** execution of the
      body for an interrupt, a cancellation and a fatal error — and asserts the **final JUnit status**
      as well, not only the execution count: an interrupt ends as a **failed** test carrying the
      `InterruptedException`, a cancellation ends as a **failed** run carrying the
      `CancellationException` (JUnit reports an uncaught exception as a failure; an *aborted* run
      would need JUnit's own abort exception, which this note does not ask for) — never as a pass —
      and a fatal error ends as a **failed** test carrying the error.
- [ ] **The bundle is skipped for the kinds that must not be followed by diagnostics**: a fatal `Error`
      and a `CancellationException` from the test body produce **no** bundle artifact — no
      `screenshot.png`, no `a11y.txt`, no `steps.txt` — and the test asserts that the **collector is
      not called at all**, not merely that no artifact appeared. An `InterruptedException` **keeps** the
      bundle.

## Acceptance checklist (Sketch A)

One row per acceptance criterion. The second column names the section where the contract is
specified — the row does not restate it — and the third says what a reviewer looks at, so the
checklist cannot be satisfied by an implementation alone.

| Criterion | Contract | How it is verified |
|---|---|---|
| the switch is off by default, off in CI, and a no-op when off | A6, A2 | the property is **off** when it is absent or empty, and only the literal `true` — trimmed — turns it on; the CI variable disables the mode when it is **present** and its value is not `false`. Both rules are one comparison each, so a **finite set of representatives** of them is proved: the **unset property in the forked test JVM** (the property is absent there, and the mode is off), the empty forwarded value, the malformed values, the **unset `CI=`** variable and the `false` one among them. The **order** of the two gates is proved as well: with the property off there is no filesystem operation, no capture and **no line at all** — the notice belongs to the CI gate. The **one logging rule of A2** is proved with it: the invocation prints **exactly one line** — the path of the pictures with CI off, the reason the mode is disabled with CI on, nothing with the property off — and a test that takes **several** checkpoints prints it once; the count is asserted. The property joins the forwarding list in `desktopApp/build.gradle.kts` |
| the path identifies the invocation, not the class | A1 | two harness invocations inside one test run produce two different UUID directories and neither file is lost; the collision case is **not** forced — the id is a random draw with no seam to inject it — and is covered by the publication contract of A5 instead: a second publication into an occupied directory fails, and the occupied target is neither replaced nor deleted |
| the owner is lazy and never deletes | A2 | a passing run with no checkpoint leaves no snapshot directory; the directories are created with `Files.createDirectories(...)`; nothing is deleted except the temporary file of a failed write; a published snapshot survives a later checkpoint in another attempt and a later invocation of the same test; `./gw clean` removes the tree |
| a checkpoint in a **passing** test publishes a picture | A1 | a passing desktop test that calls the checkpoint produces a **valid PNG** at the exact path `build/diagnostics/<TestClass>/snapshots/<invocationId>/attempt-<N>/<name>.png` — the file exists and the platform decodes it as an image; a snapshot is taken whether the test passes or fails, so the passing case is proved and not only the failing one |
| a checkpoint survives a later failure | A1, the ownership boundary | a test takes a checkpoint and **then fails**: after the bundle has been collected the PNG is **still there** and still readable — the bundle writes into its own class-scoped `attempt-N/` and never touches the snapshots subtree |
| the scoped context becomes a small object | A3 | the existing `ThreadLocal` holds the context, `stepRecorder()` still returns the recorder from it, and a checkpoint in the first and in the second attempt lands in two different attempt directories |
| the clock is restored in every case | A4 | a checkpoint with the clock set to `true` and one set to `false`, each with a successful and with a failing capture, leaves the clock at the value it found |
| a checkpoint in a retried attempt restores the value it finds | A4 | the first attempt fails, the bundle freezes the clock, the second attempt runs **on the same receiver** and calls the checkpoint: the value of `mainClock.autoAdvance` after the checkpoint equals the value before it — **whatever that value is**; the frozen clock of [#3430](https://github.com/gazon1/sing/issues/3430) is a defect of the failure path, not of the checkpoint |
| the write contract holds | A5 | `ImageIO.write(...)` returning `false` publishes no target and leaves no temporary file behind; the target is published without `REPLACE_EXISTING`, and a pre-existing target is neither replaced nor deleted; the **precedence** of a cleanup failure is proved in both directions, with the failure injected through the deletion parameter of A5: an ordinary cleanup failure leaves the original propagating, with the cleanup failure attached as **suppressed** and reported on the console, while an interrupt, a cancellation, a fatal error and a non-fatal error propagate **themselves** and carry the original as their suppressed exception; the order is proved in **both directions** for every adjacent pair of it; a failure is never attached to itself |
| the name contract holds | A5 | an invalid name — empty, a separator, `.`, `..` — and a name already reserved in this attempt fail the **test** before any file is created; a reservation survives a failed write, a failed preparation and a failed capture: the name is requested again in each of the three phases, and the second request fails the test |
| the error table holds | Error behaviour | each classification is injected in turn and the outcome asserted; the four phases are failed by calling the internal phase with a double that throws — and not by a seam in the checkpoint API; the **orchestration** is proved to absorb an ordinary failure, in each of the four phases, so a passing test stays passing and a failing test keeps its own failure; an interrupt fails the test with **one** execution and the flag re-asserted; a cancellation reaches the framework as an uncaught `CancellationException` — the run is **not green** — and collects no bundle; a plain `AssertionError` keeps the ordinary-failure policy; a fatal error fails with **no** retry and **no** bundle |
| a checkpoint outside the harness is a test-code error | A4 | a call with no owner in the context fails the test with a clear message and creates no directory |
| the capture has no time bound, and the risk is stated | A6 | the skill says a wedged EDT hangs the run; the mode is a **no-op in CI**, with one line per invocation saying so, and no process-global state; a **source review** of the implementation shows that the capture runs **synchronously on the test thread**, that **no timeout, watchdog, executor or worker pool** was introduced, and that the implementation does **not** claim that interrupting a blocking EDT operation cancels the queued capture |
| nothing else moves | the ownership boundary | the same failing desktop test is run with the switch off and with it on: the bundle's artifacts (`screenshot.png`, `a11y.txt`, `steps.txt`) and the Allure attachments have the same **names**, the same **contents** and the same **attachment metadata** in the same directory in both runs |
| the prerequisite has landed | [#3433](https://github.com/gazon1/sing/issues/3433) | the retry classification is in force in the **harness loop, the only retry layer**, so the third column of the error table is true rather than aspirational; an ordinary `AssertionError` and every other **non-fatal** `Error` still retry, and an interrupt, a cancellation and a fatal error start no further attempt and collect no bundle |

## Deferred decisions and rejected alternatives

**The failure path's own defects are filed, not fixed here.** The bundle's class-scoped
`attempt-N/`, the clock the failure capture leaves frozen, and the bundle's own error handling are
[#3431](https://github.com/gazon1/sing/issues/3431),
[#3430](https://github.com/gazon1/sing/issues/3430) and
[#3432](https://github.com/gazon1/sing/issues/3432). All three are pre-existing, all three are outside
this feature, and the snapshots depend on none of them.

**Finding a PNG by test name is a separate task.** The UUID directory and the console line are enough
to find the pictures of a run, so no `invocation.txt` is written and no JUnit identifier is carried into
the Compose test body (the alternative is rejected below).

**Sketch B stays deferred.** A separate test class (`DesktopSnapshotCatalogueTest`), run on demand and
filterable by name, seeds one deterministic dataset and walks a scripted route — agenda, task detail,
task editor, calendar, projects, settings — capturing one named PNG per screen into
`desktopApp/build/snapshots/desktop/<name>.png`, with a `manifest.json` next to them (screen name, route
taken, window size, theme, dataset id). The sketch is recorded so the decision survives, but nothing is
built now: no consumer needs screen-name lookup yet, and a catalogue runner is a second navigation
harness to keep working. The rules it would have to follow, if it is ever built: the manifest and the
PNGs are generated **together**, into the same output directory, and **neither is committed**; a screen
the runner cannot reach for a *recoverable* reason is recorded as "missing" with that reason, and the
runner continues; an **unexpected infrastructure failure ends the run with a failing result**, not a
green one — a failed photographer is not a photograph.

**Sketch C** is the existing `compose-preview` CLI: zero repo code, already documented in the skill.

Rejected alternatives:

- **extend `FailureBundle` to capture unconditionally** — rejected. The bundle explains *a failure*; a
  PNG of every passing run doubles the artifact volume.
- **reuse the baseline machinery (`writeBaseline`) for checkpoints** — rejected. One end-of-test picture,
  no name, no chosen point in the flow, and it lands in a class-scoped `baseline/` directory.
- **keep the class-scoped `attempt-N/` directory** — rejected. The reason has changed since
  [#3431](https://github.com/gazon1/sing/issues/3431) landed: the bundle no longer **deletes** that
  directory, so a PNG written there would survive the failure capture. The snapshots still get a
  subtree of their own — a snapshot is a **named artifact of a chosen point in the flow**, and the
  failure bundle is a bundle of a failure; one directory cannot be both without the bundle's files
  and the snapshot's files arguing about who owns it.
- **move every attempt-scoped artifact onto the invocation-scoped path** — done, for the bundle.
  `#3431` moved the failure bundle, `a11y.txt`, `steps.txt` and the Allure attachments onto
  `build/diagnostics/<TestClass>/<invocationId>/attempt-N/`, and its consumers — the skill, the
  Allure wiring, the CI upload glob, `docs/architecture/tests.md` — follow it. The snapshots follow
  the same convention rather than introducing a second one.
- **derive the invocation id from the test method, a JUnit identifier, a run token or a counter** —
  rejected. The id only has to keep the artifacts of different invocations apart, and a UUID does that
  without a lookup, a counter, a run token, an explicit name or a test for each of them.
- **take the test method from the stack frame** — rejected. The harness has only one frame, and it proves
  the class, not the method (in a suspend test it may be an `invokeSuspend`); a guessed method name that
  looks authoritative is worse than none.
- **a metadata file (`invocation.txt`) with the JUnit identifier** — rejected. It is auxiliary navigation,
  not a source of truth: the PNGs and the JUnit report are. It would need a second thread-confined value
  inside the JUnit extension, a publication protocol, a publication on a second interception path for
  parameterised and repeated runs, and an integration test for a value the extension may not be able to
  hand to the Compose test body — all of it to replace a line in the console.
- **a collision net for the invocation directory** — rejected. It is an exclusive-creation protocol, an
  ownership flag and a hard error for an event that needs two invocations to draw the same 122-bit random
  id. The consequence of not detecting it is two invocations sharing a directory — and then the
  no-replace publication keeps them from overwriting each other (A1, A5).
- **clean the attempt directory before writing into it** — rejected. With a fresh id the directory can only
  hold this attempt's files, so a recursive delete can only destroy somebody else's artifacts.
- **a `ClockManager` / clock provider service for the checkpoint** — rejected. The `DesktopComposeUiTest`
  receiver *is* the clock's owner.
- **bound the capture with the failure-path watchdog, with `withTimeout`, with a worker pool, or with a
  watchdog of our own** — rejected; **A6** says why, and it is the one place that explains it. The first
  variant has **no** bound.
- **a golden-image comparison inside the flow suite** — rejected *for this feature*. It re-opens the
  decision closed by `2026-09-30-roborazzi-not-built-superseded.md` and needs a tolerance policy and
  per-host font pinning. That is #2887's question, not this one's.
- **a new `SnapshotScreen` composable in production code, or capturing the real OS window (AWT `Robot`,
  `xwd`, Wayland screenshot portal)** — rejected. A diagnostic surface that ships to users is a feature with
  its own maintenance and its own UI review, and a native-window screenshot needs a display server and
  cannot run in headless CI.
- **reuse the Maestro flows, or let a catalogue runner fail the build on a missing screen** — rejected.
  Maestro drives Android, and driving Desktop through it buys nothing the Compose UI harness does not
  already have; and failing the build on a missing screen turns a *photography* task into a
  *reachability* assertion, which the flow tests already own.
- **render the catalogue from `@Preview` functions** — that is Sketch C, a different artefact (components,
  not screens); a preview cannot show the shell, the drawer or a populated list.
- **a dedicated Gradle task with its own source set** — rejected as the first move. The existing
  `:desktopApp:test` task already maps `jvmTest` onto `test`; a new source set means a new dependency
  surface, a new CI wiring question, and a second place where the Koin graph can break.
- **add the `ee.schimke.composeai` plugin, use the preview CLI as the *only* visual diagnostics surface,
  enable the CLI's Robolectric/Android lane, or treat the renders as golden images** — rejected. The skill
  is explicit: the CLI route is the agreed one, the plugin is not pinned and must not be added; the CLI
  cannot photograph a screen (the shell, the drawer, the bottom bar, a populated and an empty agenda are
  all outside a component preview); the Android lane is blocked by three stacked upstream problems
  (Robolectric 4.18 API removal, missing `isIncludeAndroidResources`, `ComponentActivity@exported`
  manifest merge) and the skill forbids working around them to make a render look green; and pixel
  comparison is #2887's decision, not this feature's.

**Non-goals** for this feature: no Roborazzi and no Paparazzi, no new dependency, no custom image-diff,
no screenshot catalogue, no MCP tool, no Screen Inspector and no production Compose changes, no Android
workaround, no new CI infrastructure, and no pixel gate (#2887 owns that).

## Sources

- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/FailureBundle.kt` — capture core,
  freeze-first discipline, timeouts, artifact list, Allure attachment.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/SemanticOverlay.kt` — annotated
  capture and baseline tag diff.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/DesktopAppHarness.kt` — the
  per-test Koin app, the retry loop, the class-name lookup and the failure path that calls the
  bundle.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/FailurePathTimeout.kt` — the
  watchdog that bounds the failure-path capture, and the interrupt semantics a live-test capture
  path does **not** inherit.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/StepRecorder.kt` — the scoped
  context the harness already installs, which the snapshot-owner context rides.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/RetryExtension.kt` — the JUnit-level retry
  layer, whose loop calls `Invocation.proceed()` more than once, which JUnit forbids.
- JUnit 5.12.2 — `org.junit.jupiter.api.extension.InvocationInterceptor.Invocation.proceed()`: the
  invocation is proceeded **exactly once**; the engine enforces it in
  `InvocationInterceptorChain.ValidatingInvocation`, whose second call throws
  `JUnitException: Chain of InvocationInterceptors called invocation multiple times instead of just
  once`.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/error/RunCatching.kt` — the error helper
  the checkpoint mirrors, and the `InterruptedException` case it does not cover.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/flows/HarnessConventionTest.kt` — the
  convention gate over the Desktop flows and its `test/helpers` exemption.
- ADR `2026-09-30-roborazzi-not-built-superseded.md` — Roborazzi rejected; the entries in
  `libs.versions.toml` were removed.
- ADR `2026-11-20-compose-preview-cli-spike.md` — the CLI route, the Desktop lane, the blocked
  Android lane, and the measured cost of a render.
- Skill `singularity-todo-compose-preview-cli` — flags, exit codes, artefact paths, conventions.
- Skill `singularity-todo-desktop-compose-ui-tests` — the Desktop harness contract, the failure
  bundle format, the `-D` flags, the loading-order and load-bearing rules a new helper must not
  break.
- `docs/architecture/screen-inspector.md` — the state/actions transport that complements (and does
  not replace) a pixel transport.
- Issue [#2887](https://github.com/gazon1/sing/issues/2887) — the open spike that owns the
  screenshot-*regression* question.
- Issues [#3430](https://github.com/gazon1/sing/issues/3430),
  [#3431](https://github.com/gazon1/sing/issues/3431) and
  [#3432](https://github.com/gazon1/sing/issues/3432) — the failure path's own defects, filed out of
  this feature.
