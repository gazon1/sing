# The ADK test pyramid

What the tests of the in-app agent prove, and at which level each of them is proved.

The agent runtime is ADK's; the tools, the catalogue, the kill switches, the write policy
and the vocabulary of the events are the application's. Which of those a test proves decides
what the test has to start up -- and a test that starts the whole runtime to learn what a
parser does with a body pays for the runtime on every run of the suite.

## The rule

A check sits at the **lowest level that can still see what it asserts**. The levels are not
a quota and not a percentage: they are a statement about what the check needs.

| Level | What it starts | What it may assert |
|---|---|---|
| **unit** | the class under test and its own collaborators | application-owned logic: the mapping of data, the rules of a proposal, the kill switches, the diagnostics, the error handling, the cancellation |
| **component** | several of the application's own pieces, wired together | an interaction between the application's pieces, or between the application's pieces and a boundary of theirs (ADK's runner, a real socket) |
| **integration** | the production wiring, end to end | the contracts that only the real wiring can show: what ADK's transport puts on the wire, and what each platform's own DI list wires |

Three rules ride on top of it:

- **the same scenario is asserted once.** A copy at a second level is a second answer to the
  same question, and the two answers drift. Where a rule needs two levels -- the app's rule
  and the way the app's rule is wired into ADK -- the two checks assert different things, and
  the ownership table says which is which.
- **a platform is not a more expensive way to say the same thing.** A check runs on Android
  only when what it asserts is about Android. The device lane is not a place to re-run the
  JVM's claims.
- **the security checks do not move.** A promise that the agent cannot write without the user
  is proved where the write would happen, and a promise that a failed call is not a write is
  proved where the failed call is worded. Neither is traded for a faster run.

## The inventory

| Class | Lane | Level | What it owns |
|---|---|---|---|
| `AdkToolBridgeTest` | shared JVM | unit | the arguments the model sent, as the JSON the app's tools read; the declaration ADK shows the model |
| `AdkToolSetTest` | shared JVM | unit | the kill switches: which tools exist, which may be called now, and that the switches are read every time the tools are asked for |
| `AgentTurnDiagnosticsTest` | shared JVM | unit | the recorder of a failed turn: one record per turn, safe metadata, a cancellation is not a failure, a broken sink changes nothing |
| `AdkSessionServiceTest` | shared JVM | unit | the memory of a conversation: its scope, its seed, its deletion, and the races around them |
| `AdkModelCatalogTest` | shared JVM | unit | the models an endpoint offers: the route and the bearer it asks with, the route filter, a malformed answer, and the refusal as the kind the app acts on |
| `AdkCompletionPortTest` | shared JVM | component | the app's completion port: the question as it was asked, the order of the history, the refusal |
| `AdkToolProposalBoundaryTest` | shared JVM | component | every proposal-gated tool of the *wired* catalogue proposes its change and writes nothing -- the whole of the user's data, every kind of row, compared before and after |
| `AdkToolFailureBoundaryTest` | shared JVM | component | the call that fails and the call that is cancelled: neither writes, neither leaves a proposal |
| `AdkRuntimeSmokeTest` | shared JVM | component | ADK's runner against the app's own toolset: the path to a tool, the arguments on it, the failed call, the cancelled run, the switch read per request |
| `AdkGraphPrototypeTest` | shared JVM | component | the typed graph of the spike, which lives in the test sources: the order of the steps, the branch, the failing step, the cancelled step, the app's own vocabulary |
| `AdkToolSurfaceParityTest` | shared JVM | integration | the JVM wiring: the catalogue and the DI list of the production graph name the same tools, and the same classes |
| `AdkRuntimeTest` | shared JVM | integration | the wire: the request and its key, the stream, the tool round trip, the refusals, the retries, the round bound, the conversation's memory, the cancellation |
| `AdkToolSetWiringTest` | android host | integration | the Android wiring: the Android DI list and the catalogue name the same tools, and the same classes |

The device lane is empty: the graph prototype is the app's own spike and it does not ship
in the app -- it lives in the test sources -- so there is nothing on a phone that the JVM
lane cannot see.

`AdrDirectWriteToolsTest` (shared JVM, `slow`) owns the two tools that write without a
proposal: they write a decision file and nothing of the user's data.

## What each platform's lane is for

The catalogue is the app's own and lives in `commonMain`, so it is one list on both
platforms. Each platform's DI list is a file of its own, and a tool wired on one and
forgotten on the other is invisible to a check that reads only one of them. So:

- the JVM lane compares the JVM wiring with the catalogue, by implementation class;
- the android host lane compares the Android wiring with the same catalogue, by
  implementation class.

Both are equal to the same list, so the two platforms' surfaces are equal to each other --
and the check that says so is one check per lane, not one check per platform per behaviour.

## What was removed, and why

| What | Where it was | Why it is gone |
|---|---|---|
| the graph prototype on the phone | `AdkGraphPrototypeDeviceTest` (android device) | the graph is a spike that does not ship in the app. Its claims are the app's own claims about its own graph, and the JVM lane proves all of them. A phone run of the same claims is the same claims, paid for with a device. |
| the cancellation of a turn on Android | `AdkCancellationAndroidTest` (android host) | three scenarios that called the JVM lane's own cancellation tests: the same rules, on the same artifact, reached through the JVM lane's own methods. The rules are the app's; the artifact they ran on is not a contract the app has. |
| the whole-entity snapshot | `UserDataSnapshot` | a mechanism that encoded every row of every entity into JSON to compare them. The checks now compare the whole of the user's data before and after -- every row of every kind of row, as the domain holds them, without a serialization of their own. |
| the confirmation and the refusal, in the ADK lane | `AdkToolProposalBoundaryTest` | the decisions belong to the applier: `ApplyProposalItemUseCaseTest` owns who may confirm what, and the per-entity contract tests own the round trip at the unit level. The ADK lane keeps what only it can see -- the *wired* tool proposes and writes nothing. |
| the id of a tool call across the round trip | `AdkRuntimeTest` | ADK's own guarantee. The app's claim -- that the answer to a call names the call -- is asserted in the smoke lane, where two calls of one tool are told apart by their id. |
| two tool calls in one model response | `AdkRuntimeTest` | the dispatcher's semantics are ADK's. What the app owns is the bound on the rounds, and that is asserted in the lane that owns the wire. |
| the JSON decoding of a tool's arguments | `AdkRuntimeTest` | the app's claim -- that the arguments reach the tool as the tool's own JSON -- is asserted in `AdkRuntimeSmokeTest` and in `AdkToolBridgeTest`, at levels that open no socket. |
| the live history inside an ADK session | `AdkRuntimeTest` | the state inside ADK's session is ADK's. The app's claim -- that the app's transcript is handed to the runtime -- stays in the lane that owns the wire. |

Three things went with them:

- the scenario class that ran the graph's claims in three runtimes (`AdkGraphPrototypeScenarios`)
  is folded back into the JVM test class, which is now the only lane that runs them;
- the JVM lane's classes are no longer compiled into the android host lane: the lane that
  runs one wiring check does not need the other lane's doubles on its classpath;
- the global `System.getProperty("user.name")` mutation is gone -- nothing in the app
  reads it, and the toolbox resolves without it.

## What moved, and what it bought

The rule was applied to the checks that were standing on the runtime because the runtime was
nearby, not because the runtime was needed.

| Check | Was | Is now | Why |
|---|---|---|---|
| the kill switches: a tool that is switched off is not offered, and the switches are read per request | the runtime lane and the two parity lanes | `AdkToolSetTest` (unit) | the rule is the app's own: a flag says off, the toolset says no. The runner lane keeps the other half -- that ADK asks the toolset per request, and that a call to a tool that is not there is answered with an error and not with a result. |
| the recorder of a failed turn: one record, safe metadata, a cancellation is not a failure, a broken sink changes nothing | the runtime lane | `AgentTurnDiagnosticsTest` (unit) | the recorder decides all of that by itself. The runtime lane keeps the two halves that need the runtime: that a refusal reaches the recorder, and that the plugin's report and the turn's own failure make one record between them. |
| the models an endpoint offers, and the refusal it answers with | the runtime lane | `AdkModelCatalogTest` (unit) | the catalogue is one HTTP request and one parser, and the HTTP transport is the only part of it that is not the app's -- so that is the only boundary that is a double here. The runtime lane keeps the half that needs the runtime: that the catalogue's answer and the transport's answer reach the same place. |
| the completion port: the question, the order of the history, the refusal | the runtime lane | `AdkCompletionPortTest` (component) | the port is one request with no tools and no rounds -- the agent's runtime is not needed for it, and the app's own contract says so. |
| the toolset the agent is given is the wired toolbox, and a switched-off tool is not in it | the JVM parity lane and the Android wiring lane | `AdkToolSetTest` (unit) | one rule, two lanes: it was asserted twice and neither copy needed the platform. What the parity lanes keep is the *other* half -- that the catalogue and the platform's own DI list name the same tools. |
| the cancellation of a turn on Android | eight copies of the JVM lane's cancellations | three mechanisms on the Android artifact | the JVM lane owns the cancellation *rules*; the Android lane owned the *artifact*. The five copies were the same rules on the same artifact, and the three that stayed were then removed as well: the artifact is not the app's contract. |

## What stayed at the integration level, and why

These are the contracts that only the real wiring can show. None of them is a check that
could have been written one level down without losing what it asserts.

- **what is on the wire.** The request's route, model and bearer key; the stream; the tool
  result that goes back to the model. The transport is ADK's, and the endpoint is a real socket.
- **the refusals and the retries.** A refused endpoint fails the turn with the kind the app
  acts on; the transport retries a rate-limited request twice and does not retry a
  permanent one; a broken stream is not restarted after partial output. The retry budget
  belongs to ADK's transport.
- **the app's bound.** Four rounds of tool calls and a closing round that carries no tools --
  and a closing response that asks for another tool is refused rather than obeyed.
- **the conversation's memory.** The second turn carries the first one; a conversation the
  runtime does not know is restored from the app's transcript.
- **the cancellation of a turn.** The turn's own coroutine says so, and nothing that was
  half-written stays written.
- **the two wirings.** The JVM DI list and the Android DI list are two files, and each is
  compared with the common catalogue by implementation class.

## The cost

The counts are exact. The times are the class times of a warm run of the lane, and the
machine this was measured on is shared -- two identical runs of the same code differed by
up to 20%, so the times below are read as a band, not as a number to the millisecond.

### The shape

| Level | Before the pyramid | After the pyramid | After the cut |
|---|---|---|---|
| unit | 9 scenarios in 2 classes | 26 scenarios in 5 classes | 26 scenarios in 5 classes |
| component | 22 scenarios in 4 classes | 25 scenarios in 5 classes | 22 scenarios in 5 classes |
| integration | 71 scenarios in 5 classes across 3 lanes | 52 scenarios in 5 classes across 3 lanes | 39 scenarios in 3 classes across 2 lanes |
| **total** | **102** | **103** | **87** |

The scenarios that need a runtime or a platform artifact fell by almost half (71 -> 39), and
the levels that need nothing but the application's own code grew to carry them. The device
lane is gone: there is no third platform left to keep in sync, and nothing the app does was
only visible there.

### The lane, class by class

| Class | Lane | Scenarios | Class time |
|---|---|---:|---:|
| `AdkToolBridgeTest` | shared JVM | 3 | 0.6 s |
| `AgentTurnDiagnosticsTest` | shared JVM | 7 | 0.6 s |
| `AdkToolSetTest` | shared JVM | 6 | 0.9 s |
| `AdkModelCatalogTest` | shared JVM | 4 | 1.0 s |
| `AdkSessionServiceTest` | shared JVM | 6 | 1.0 s |
| `AdkCompletionPortTest` | shared JVM | 3 | 2.3 s |
| `AdkRuntimeSmokeTest` | shared JVM | 6 | 3.3 s |
| `AdkToolFailureBoundaryTest` | shared JVM | 3 | 3.3 s |
| `AdkToolProposalBoundaryTest` | shared JVM | 2 | 3.7 s |
| `AdkGraphPrototypeTest` | shared JVM | 8 | 1.6 s |
| `AdkToolSurfaceParityTest` | shared JVM | 2 | 3.3 s |
| `AdkRuntimeTest` | shared JVM | 36 | 5.4 s |
| **shared JVM lane (the ADK classes)** | | **86** | |
| `AdkToolSetWiringTest` | android host | 1 | 4.1 s |
| `AdrDirectWriteToolsTest` | shared JVM (`slow`) | 3 | -- |

The android host lane gets no wall-clock number here, because it does not deserve one: the
same code measured 6.15 s, 7.48 s and 11.56 s in three runs. That lane's cost is the
Android build's own startup -- Robolectric, the AGP variant, the manifest -- and it swamps
the difference between the scenarios. What is exact there is the count: six ADK scenarios
became one.

### What got faster, and why

The cut is not a change of style; it is a change of what a developer has to keep in sync.

- **One lane less to run.** The device lane is gone. It was not in CI, so it cost no CI
  minutes, but it was a third copy of the graph's claims that had to be updated whenever the
  graph changed -- and a copy that no gate runs is a copy that quietly stops being true.
- **The Robolectric lane runs one scenario instead of six.** The android host lane now owns
  exactly one question -- does the Android wiring assemble the catalogue's surface -- and
  says it once. It also no longer compiles the JVM lane's classes into its own source set.
- **The JVM lane lost nine scenarios.** The ADK classes of the shared JVM lane went from 95
  to 86 scenarios, and the class times that go with them.
- **The snapshot machinery is gone.** Comparing the whole of the user's data is a map
  comparison of domain objects; encoding every row of every entity to JSON was a
  serialization step per scenario, and a mechanism that had to be kept in step with the
  entities it encoded.

What did not get faster: `AdkRuntimeTest` still takes about five seconds for its 36
scenarios. The cost is in the starting -- it starts ADK's runner and opens a socket -- not
in the scenarios. That is the cost the pyramid cannot remove; it can only make sure that the
checks which do not need the runner are not paying for it.
