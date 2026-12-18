---
type: Architecture
title: AI Core
description: The ADK agent runtime and the app's tool bridge.

canonical_for:
- K-aicore-001

sources:
- id: adk-text-gen
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt
- id: adk-tool-bridge
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolBridge.kt
- id: adk-tool-error-handler
  resource:
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolErrorHandler.kt
- id: adk-tool-set
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolSet.kt
- id: adk-session-service
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkSessionService.kt
- id: adk-retrying-model
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkRetryingModel.kt
- id: adk-model-catalog
  resource: 
    repo:/shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkModelCatalog.kt
generated:
- by: agent
  source_state:
    tool-call-loop: 5a263337b8aec7ec0a691674326f6a0a84a76918
  body_state: 35dd8dbf5e49fcd18d2cdec8eda25f15933b52b63a1508033d5ed0c63c8b05e9
- by: agent
  source_state:
    adk-text-gen: f117349e0945303d4628f3d26f7f1ba96d172d55
    adk-tool-bridge: fb40c3cb95a8b80cbc3abcbc802c740e3198e881
  body_state: 093ea0f413d63603c18370d57375e2e89ec64bbd6e851c8cdf43cf16d3e658f2
- by: agent
  source_state:
    adk-text-gen: b015a21e4a45134eecf6e8bdeac1784194af05bd
    adk-tool-bridge: d33610a1eadc9e3b4def733bdeeace9a81ad7fc1
    adk-tool-set: bd8a89807803ac3117d7273c1e466be7cc25128d
    adk-session-service: d2a8fc0bd9a97327db51315ff06c0bc1b9350563
    adk-retrying-model: 5208940b2cb9813b427ffdfcd43eaeaada81db8d
    adk-model-catalog: e65fd24f1c70295d7e8a5c255ecbe7dce213d9d7
  body_state: 4d41dc5c8e6eac8fe9420e36a1687c6509bc168f8dfd57ec1f301b8ce46c7581
- by: agent
  source_state:
    adk-text-gen: add28920bcb6f945eea2423642db6197d4defc01
    adk-tool-bridge: d33610a1eadc9e3b4def733bdeeace9a81ad7fc1
    adk-tool-set: bd8a89807803ac3117d7273c1e466be7cc25128d
    adk-session-service: 25ca72be14fbc9460d210b42d8fbfa1cb3dc57b8
    adk-retrying-model: c7fb31f80d9938551164f0176eb5ce1044d649f6
    adk-model-catalog: 48d5fd3920c1f9bb103cd0452eda915a8f78d89d
  body_state: 1e1b936533112f290eb46619b2b1b4e0cb42b073c354e80b182bbaa427a0984c
- by: agent
  source_state:
    adk-text-gen: e0215aff74635e2778adf188e89a31a42dc84d93
    adk-tool-bridge: d33610a1eadc9e3b4def733bdeeace9a81ad7fc1
    adk-tool-error-handler: 1abc130923c91f8775a9079df944ac16c0386915
    adk-tool-set: bd8a89807803ac3117d7273c1e466be7cc25128d
    adk-session-service: 25ca72be14fbc9460d210b42d8fbfa1cb3dc57b8
    adk-retrying-model: c7fb31f80d9938551164f0176eb5ce1044d649f6
    adk-model-catalog: 48d5fd3920c1f9bb103cd0452eda915a8f78d89d
  body_state: 36f75cf1c9266d11769911a3232ed7b19715c0c9df66c403a24b2c872b2bfb0c
- by: agent
  source_state:
    adk-text-gen: d0f9ee6d4378757948e1306e2a866964faeb2e8d
    adk-tool-bridge: 68c3d8d1ab8a3d19d95ad936cc31ea9547d4cdc6
    adk-tool-error-handler: 1abc130923c91f8775a9079df944ac16c0386915
    adk-tool-set: bd8a89807803ac3117d7273c1e466be7cc25128d
    adk-session-service: da0b6afbdd1be6c8477007d20eff46e1712b9d2e
    adk-retrying-model: c7fb31f80d9938551164f0176eb5ce1044d649f6
    adk-model-catalog: 4b9d3145fbf66b94b1c236b86e033e18ed50b057
  body_state: 14cba2963c919301414e097d0a203521b83078bd24f82616892013ac435bc7a1
- by: agent
  source_state:
    adk-text-gen: d0f9ee6d4378757948e1306e2a866964faeb2e8d
    adk-tool-bridge: 68c3d8d1ab8a3d19d95ad936cc31ea9547d4cdc6
    adk-tool-error-handler: 1abc130923c91f8775a9079df944ac16c0386915
    adk-tool-set: bd8a89807803ac3117d7273c1e466be7cc25128d
    adk-session-service: da0b6afbdd1be6c8477007d20eff46e1712b9d2e
    adk-retrying-model: c7fb31f80d9938551164f0176eb5ce1044d649f6
    adk-model-catalog: ed91460a41df3236d89dc537d261d1c30a993f58
  body_state: 14cba2963c919301414e097d0a203521b83078bd24f82616892013ac435bc7a1
verified:
- by: human:maintainer
  source_state:
    tool-call-loop: 5a263337b8aec7ec0a691674326f6a0a84a76918
  body_state: 35dd8dbf5e49fcd18d2cdec8eda25f15933b52b63a1508033d5ed0c63c8b05e9
- by: human:maintainer
  source_state:
    adk-text-gen: f117349e0945303d4628f3d26f7f1ba96d172d55
    adk-tool-bridge: fb40c3cb95a8b80cbc3abcbc802c740e3198e881
  body_state: 093ea0f413d63603c18370d57375e2e89ec64bbd6e851c8cdf43cf16d3e658f2
---

# AI Core

AdkTextGen runs the AI agent on Google ADK: an LlmAgent over the app's own
tools, driven by an InMemoryRunner. AdkToolBridge is the app's AppTool seen by
ADK as a tool it may call. The catalogue of the turn and the rights over it are
ADK's (AdkToolSet), the memory of the conversation is an ADK session
(AdkSessionService), and the provider's model list and the visible retries live
next to the runtime (AdkModelCatalog, AdkRetryingModel). The architecture as a
whole is in specs/017-ai-agent-architecture/spec.md.

ADK sessions retain live tool events in process memory. Room stores the local
transcript, and a bounded text seed restores missing sessions after restart or
backup restore. The session key includes the scoped conversation owner and
stable conversation id; creation installs the initial seed atomically. Room
identity changes release deleted or reassigned sessions. One-shot turns own
their temporary stores. The Sync Engine does not synchronize chat history.

ADK 2.1.0 owns the two retries per model call; AdkRetryingModel reports each
actual retry through the public headers callback. A turn uses one captured
configuration, including the selected catalogue model identifier.
AdkModelCatalog filters advertised routes to those compatible with Chat Completions.

ADK asks AdkToolErrorHandler to describe ordinary tool failures to the model.
Cancellation, including cancellation wrapped in a tool error, propagates through
the runner and AdkTextGen to the caller without a diagnostic or TurnCompleted.

The fifth model request offers no tools. If its response nevertheless asks for
one, an ADK after-model callback rejects it before execution.
