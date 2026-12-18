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
ADK as a tool it may call.
