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
| **integration** | the production wiring, end to end | the contracts that only the real wiring can show: what ADK's transport puts on the wire, how the Android artifact behaves, what the phone does |

Two rules ride on top of it:

- **the same scenario is asserted once.** A copy at a second level is a second answer to the
  same question, and the two answers drift. Where a rule needs two levels -- the app's rule
  and the way the app's rule is wired into ADK -- the two checks assert different things, and
  the ownership table says which is which.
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
| `AdkToolProposalBoundaryTest` | shared JVM | component | every proposal-gated tool of the wired catalogue proposes its change and writes nothing; the user's confirmation and the user's refusal |
| `AdkToolFailureBoundaryTest` | shared JVM | component | the call that fails and the call that is cancelled: neither writes, neither leaves a proposal |
| `AdkRuntimeSmokeTest` | shared JVM | component | ADK's runner against the app's own toolset: the path to a tool, the arguments on it, the failed call, the cancelled run, the switch read per request |
| `AdkGraphPrototypeTest` | shared JVM | component | the typed graph: the order of the steps, the branch, the failing step, the cancelled step, the app's own vocabulary |
| `AdkToolSurfaceParityTest` | shared JVM | integration | the JVM wiring: the catalogue and the DI list of the production graph name the same tools, and the same classes |
| `AdkRuntimeTest` | shared JVM | integration | the wire: the request and its key, the stream, the tool round trip, the refusals, the retries, the round bound, the conversation's memory, the cancellation |
| `AdkToolSetWiringTest` | android host | integration | the Android wiring: the Android DI list and the catalogue name the same tools, and the same classes |
| `AdkCancellationAndroidTest` | android host | integration | the cancellation of a turn on the Android artifact of ADK: the transport, a tool and the model |
| `AdkGraphPrototypeDeviceTest` | android device | integration | the typed graph on the phone: the branch that found something, and the cancelled run |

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
| the cancellation of a turn on Android | eight copies of the JVM lane's cancellations | three mechanisms on the Android artifact | the JVM lane owns the cancellation *rules*; the Android lane owns the *artifact*. The five copies were the same rules on the same artifact. |

## What stayed at the integration level, and why

These are the contracts that only the real wiring can show. None of them is a check that
could have been written one level down without losing what it asserts.

- **what is on the wire.** The request's route, model and bearer key; the stream; the tool
  result that goes back to the model; the id of a tool call across the round trip. The
  transport is ADK's, and the endpoint is a real socket.
- **the refusals and the retries.** A refused endpoint fails the turn with the kind the app
  acts on; the transport retries a rate-limited request twice and does not retry a
  permanent one; a broken stream is not restarted after partial output. The retry budget
  belongs to ADK's transport.
- **the app's bound.** Four rounds of tool calls and a closing call that answers -- and a
  closing response that asks for another tool is refused rather than obeyed.
- **the conversation's memory.** The second turn carries the first one; a conversation the
  runtime does not know is restored from the app's transcript.
- **the cancellation of a turn.** The turn's own coroutine says so, and nothing that was
  half-written stays written.
- **the Android artifact.** The Android DI list is a separate file from the JVM one, so the
  Android wiring is checked against the catalogue on its own.
- **the production graph.** The catalogue and the DI list of the shipped graph name the same
  tools, and the same classes: a name is a label, and a wiring that answered a name with
  another class would keep every name-based check green.
- **the phone.** The graph compiles for Android and can still fail to run there.

## The cost

The counts are exact. The times are the class times of a warm run of the lane, and the
machine this was measured on is shared -- two identical runs of the same code differed by
up to 20%, so the times below are the best of three runs and are read as a band, not as a
number to the millisecond.

### The shape

| Level | Before | After |
|---|---|---|
| unit | 9 scenarios in 2 classes | 26 scenarios in 5 classes |
| component | 22 scenarios in 4 classes | 25 scenarios in 5 classes |
| integration | 71 scenarios in 5 classes across 3 lanes | 52 scenarios in 5 classes across 3 lanes |
| **total** | **102** | **103** |

The scenarios that need a runtime or a platform artifact fell by a quarter (71 -> 52), and
the levels that need nothing but the application's own code grew to carry them. The total
did not fall: the moved checks were replaced by cheaper ones, but the checks that stayed
are the expensive ones by nature -- they open a socket and drive ADK's runner -- and the
lower levels now carry seventeen scenarios they did not carry before.

### The lane, class by class

| Class | Lane | Before | After |
|---|---|---:|---:|
| `AdkToolBridgeTest` | shared JVM | 0.28 s | 0.38 s |
| `AdkSessionServiceTest` | shared JVM | 1.03 s | 0.78 s |
| `AdkToolSetTest` | shared JVM | -- | 0.71 s |
| `AgentTurnDiagnosticsTest` | shared JVM | -- | 0.41 s |
| `AdkModelCatalogTest` | shared JVM | -- | 0.73 s |
| `AdkRuntimeSmokeTest` | shared JVM | 2.60 s | 2.33 s |
| `AdkToolFailureBoundaryTest` | shared JVM | 2.61 s | 2.33 s |
| `AdkToolProposalBoundaryTest` | shared JVM | 2.88 s | 2.67 s |
| `AdkGraphPrototypeTest` | shared JVM | 1.32 s | 1.10 s |
| `AdkCompletionPortTest` | shared JVM | -- | 1.63 s |
| `AdkToolSurfaceParityTest` | shared JVM | 2.40 s | 2.19 s |
| `AdkRuntimeTest` | shared JVM | 4.63 s | 4.56 s |
| **shared JVM lane** | | **17.75 s** | **19.82 s** |
| `AdkCancellationAndroidTest` | android host | 8 scenarios | 3 scenarios |
| `AdkToolSetWiringTest` | android host | 5 scenarios | 3 scenarios |
| **android host lane** | | **13 scenarios** | **6 scenarios** |

The android host lane gets no wall-clock number here, because it does not deserve one: the
same code measured 6.15 s, 7.48 s and 11.56 s in three runs. That lane's cost is the
Android build's own startup -- Robolectric, the AGP variant, the manifest -- and it swamps
the difference between the scenarios. What is exact there is the count: thirteen scenarios
became six.

### What got faster, and why

The unit and component levels are not cheaper because the checks were weakened -- they are
cheaper because they no longer start anything. Three checks, measured as a single test run
each (the cost a developer pays to check one rule):

| Check | Before | After | Why |
|---|---:|---:|---|
| the kill switches: a switched-off tool is not offered | 1.69 s | 0.32 s | before, the rule was asked of ADK's runtime, which had to be started for it; now the toolset is asked, and the toolset is the app's own code. Five times cheaper, and the run opens no socket. |
| the catalogue offers the chat-capable models | 1.13 s | 0.71 s | before, the answer came back through a live endpoint; now the transport is a double at the boundary and the parser is exercised directly. |
| the recorder swallows a broken sink | 0.50 s | 0.53 s | unchanged -- this rule never needed a runtime to be proved, only the recorder. It is in the table because it is the kind of check that was *already* cheap, and it was sitting in the runtime lane for no reason. |

Five cancellation scenarios left the android host lane. Each of them started ADK's runner
on the Android artifact and drove a cancellation through it to make the same point the JVM
lane already made on the JVM artifact. The three that stayed are the three mechanisms a
cancellation can travel by -- the transport, a suspended tool, a pending model response --
and each of them is now the only thing its lane is asked to say.

### What did not get faster

`AdkRuntimeTest` still takes about four and a half seconds for 41 scenarios, and it will
keep taking that: it starts ADK's runner, it opens a socket, and it is the lane that owns
the wire. Removing ten scenarios from it did not make it much faster, because the cost is
in the starting, not in the scenarios. That is the cost the pyramid cannot remove -- it can
only make sure that the checks which do not need the runner are not paying for it.
