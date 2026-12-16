# Koog inventory (issue #3564)

> **Closed.** This is the record of what the removal touched, kept for the history. Every
> file listed below is gone or rewritten, and the gate that keeps it gone is
> `shared/src/jvmTest/kotlin/com/singularity/todo/arch/KoogRemovalGateTest.kt`. The plan is
> ADR `docs/decisions/2026-12-16-koog-removal-migration.md`.

Generated from production/test sources on 2026-12-16. All Koog imports below were scheduled
for removal by issues #3565-#3569. No production behavior change in this step.

## Production (commonMain)

- `core/ai/ToolCallLoop.kt` — Prompt, ToolDescriptor, StreamFrame, MessagePart, JSONSerializer, KoogClock
- `core/ai/AiToolFilters.kt` — Tool, LLModel
- `core/ai/RecordingTool.kt` — Tool, JSONSerializer
- `core/di/PromptExecutorPort.kt` — ToolDescriptor, LLModel, Message, StreamFrame
- `core/di/KoogPromptExecutorPort.kt` — ToolDescriptor, LLModel, Message, StreamFrame
- `core/llm/KnownModels.kt` — LLModel, OpenAILLMProvider
- `feature/ai/KoogAgentService.kt` — AIAgent, ToolRegistry, Prompt, KoogClock
- `feature/ai/KnownModels.kt` — LLModel
- `feature/ai/McpToolCatalog.kt` — Tool
- `feature/ai/tools/*` — SimpleTool, TypeToken, plus model-powered tools use Prompt, PromptExecutor, LLModel, Message, MessagePart, KoogClock

## Platform

- `core/di/AiToolsModule.android.kt` — LLModel
- `core/di/AndroidPromptExecutorPort.kt`
- `core/di/AiToolsModule.jvm.kt`, `JvmKoogFactory.kt`
- `mcp/ToolRegistrar.kt`, `mcp/schema/KoogJsonElementAdapter.kt`, `KoogJsonSchemaBuilder.kt`

## Tests

- `ToolCallLoopTest.kt`, `AiToolFiltersTest.kt`, `ToolCallActivityTest.kt`, `ScopedToolsetEvaluationTest.kt`, `ProjectReviewToolTest.kt`, `WeeklyPlanToolTest.kt`, `ModelResolverTest.kt`, `ToolRegistrarTest.kt`, `KoogJsonSchemaBuilderTest.kt`, `KoogCheckpointApplicabilityTest.kt`, `TaskReadSurfaceTest.kt`, wiring tests.

## Decision

Migration proceeds per parent #3563 delivery order; contracts introduced in #3565.
