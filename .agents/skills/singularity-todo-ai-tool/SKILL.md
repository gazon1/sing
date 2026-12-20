---
name: singularity-todo-ai-tool
description: 'AI tool creation pattern for the Singularity Todo KMP app. Use when adding a new tool to the AI agent: the JsonTool<I> subclass, the @Serializable input/output DTOs, the derived JSON Schema, the Koin registration and the single<List<AppTool>> aggregation, the MCP exposure, and the use case that decodes the tool output. Covers read tools and state-modifying write tools.'
---

# AI Tool — adding a new tool

Every AI tool is an app-owned `JsonTool<I>`. The tool's arguments are one `@Serializable`
data class; the schema the model reads is **derived from that same serializer**, so the schema
and the arguments the tool accepts cannot drift apart. The tool's `execute` returns a **JSON
string**; the use case decodes it.

```
User message → AdkTextGen → Google ADK's run → AppTool.execute(json) → JSON string → UseCase.decode → Result
```

There is no Koog in the tree: no `SimpleTool`, no `TypeToken`, no prompt DSL. The run around
the tool is Google ADK's, behind the app's own `AppTool` contract. See
`singularity-todo-ai-agent` for the agent around the tool, and
`docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md` for why.

## The pieces

| Piece | Where |
|---|---|
| `AppTool` | `shared/src/commonMain/.../core/ai/AppTool.kt` |
| `JsonTool<I>` | the same file |
| `JsonSchema` | `shared/src/commonMain/.../core/ai/JsonSchema.kt` |
| `ToolJson` | the same file as `AppTool` — `Json { ignoreUnknownKeys = true }` |
| The tools | `shared/src/commonMain/.../feature/ai/tools/` |
| The DI list | `shared/src/{jvmMain,androidMain}/.../core/di/AiToolsModule.{jvm,android}.kt` |
| The MCP exposure | `shared/src/jvmMain/.../mcp/ToolRegistrar.kt` |

## `AppTool` — the whole contract

```kotlin
interface AppTool {
    val name: String
    val description: String
    val definition: ToolDefinition
    suspend fun execute(arguments: JsonElement): String
}
```

`ToolDefinition` is `name`, `description` and `parametersJsonSchema` — the JSON Schema of the
arguments, as text. The model, the loop and the MCP server all see only this.

## The pattern (4 files per tool)

For a tool named `<Tool>`:

```
feature/ai/tools/<Tool>Tool.kt        — input DTO, output DTO and the tool, one file
feature/ai/use_cases/<Tool>UseCase.kt — decodes the output, exposes Result<T>
feature/ai/prompts/Prompts.kt         — the prompt strings, if the tool asks the model
AiToolsModule.{jvm,android}.kt        — register the tool and add it to the list
```

### 1. The tool

```kotlin
package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RefineTaskInput(val currentTitle: String, val description: String? = null)

@Serializable
data class RefineTaskOutput(val newTitle: String)

class RefineTaskTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<RefineTaskInput>(RefineTaskInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: RefineTaskInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.refineSystem,
                userPrompt = Prompts.refineUser(args.currentTitle, args.description),
                models = models,
            )
        return Json.encodeToString(RefineTaskOutput.serializer(), RefineTaskOutput(text.trim()))
    }

    companion object {
        const val NAME = "refine_task"
        const val DESCRIPTION = "Rewrite the task title to be clearer and more actionable."
    }
}
```

Rules that matter:

- **`NAME` is the name the model calls the tool by**, snake_case. It is also the key the remote
  config's tool kill switch uses, and the name the MCP catalogue declares. One name, one owner.
- **`DESCRIPTION` is what the model reads before calling** — one sentence, saying what the tool
  does and what it answers.
- **The output is a JSON string**, always. The caller decodes it; a tool that returns free text
  where a DTO was promised makes the caller guess.
- **A tool that asks the model a question** uses `completionPort.answer(systemPrompt, userPrompt,
  models)` — the extension in `core/llm/LlmAnswer.kt`. It resolves the model through the
  `ModelResolver` and offers no tools.
- **A tool that does not ask the model** (a read tool, a write tool) takes no `CompletionPort`.

### 2. The use case

```kotlin
package com.singularity.todo.feature.ai.use_cases

import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.feature.ai.tools.RefineTaskInput
import com.singularity.todo.feature.ai.tools.RefineTaskOutput
import com.singularity.todo.feature.ai.tools.RefineTaskTool
import kotlinx.serialization.json.Json

class RefineTaskUseCase(private val tool: RefineTaskTool) {
    suspend operator fun invoke(currentTitle: String, description: String? = null): Result<String> =
        runCatchingResult {
            val json = tool.execute(RefineTaskInput(currentTitle, description))
            Json.decodeFromString<RefineTaskOutput>(json).newTitle
        }
}
```

`tool.execute(typedArgs)` is the typed overload of `JsonTool` — it is the JSON round-trip that the
model and the loop do, skipped for a caller that already has the typed value.

### 3. The prompts

All prompt text lives in `feature/ai/prompts/Prompts.kt` as plain strings — no template engine:

```kotlin
object Prompts {
    const val refineSystem = "You are a productivity assistant. Rewrite the task title to be clearer..."

    fun refineUser(title: String, description: String?): String =
        "Title: $title\nDescription: ${description ?: "(none)"}"
}
```

**Rule**: `const val` only for static strings with no runtime interpolation. Everything else is a
plain function.

## The JSON Schema — derived, not written

`JsonTool` builds the schema from the input's serializer. The supported subset is what a data
class can hold:

| Kotlin | JSON Schema |
|---|---|
| `String`, `Char` | `string` |
| `Boolean` | `boolean` |
| `Int`, `Long`, `Short`, `Byte` | `integer` |
| `Float`, `Double` | `number` |
| an enum | `string` + `enum` of the values |
| `List`, `Set` | `array` with `items` |
| `Map` | `object` with `additionalProperties` |
| a nested data class | `object` with `properties` and `required` |
| a nullable value | `anyOf` with `null` |

A property is **required** when the data class gives it no default; a property with a default is
optional.

A polymorphic or open type (`Any`, a sealed hierarchy) has no honest schema and raises
`IllegalArgumentException` when the schema is built, naming the type that cannot be rendered. A
schema that pretends otherwise is worse than none: the model is told it may send anything, and the
tool fails on what it was promised.

## Registration — Koin 4.x, pure DSL

Two steps, in `AiToolsModule.{jvm,android}.kt`:

```kotlin
// 1. the tool itself
factoryOf(::RefineTaskTool)

// 2. the list the agent and the MCP server are handed
single<List<AppTool>> {
    listOf(
        get<RefineTaskTool>(),
        get<SmartRewriteTool>(),
        // … every tool, on both platforms
    )
}
```

**Both platforms must list the same tools.** The list is explicit rather than `getAll<AppTool>()`:
the tools are addressed by name, and a list that says which tools exist in one place is readable;
the runtime wiring test (`ToolSurfaceWiringTest`, on JVM and on Android) proves the two lists
agree with the catalogue.

`AdkTextGen` takes `allTools: List<AppTool>` and filters them by the remote config's tool
flags; the MCP server's `ToolRegistrar` takes the same list and applies the same rule
(`core/ai/AiToolFilters.kt` — a missing flag means enabled; the switch fails open).

## MCP exposure

`ToolRegistrar(server, tools: List<AppTool>, toolFlags, …)` registers every enabled tool:

- `AppTool.name` and `AppTool.description` — what the client sees;
- `AppTool.definition.parametersJsonSchema` — the schema of the arguments;
- `AppTool.execute` — the call, which takes the arguments as JSON and answers with text.

The result is forwarded as both `text` content and (when parseable) `structuredContent`. A
disabled tool is **never registered**: it does not appear in `tools/list` and it cannot be called.

Tool annotations (`idempotentHint`, `destructiveHint`, `readOnlyHint`) live in the MCP server's
annotation table — see `singularity-todo-cli-tool-surface` for the full contract of a
state-modifying tool and the complete annotation table.

## Write tools

Read tools (get/list/search) follow the pattern above. **Write tools** (create/update/delete) have
extra requirements: authorization against the current user, idempotency, a `dryRun` that
validates without persisting, error mapping to the MCP error model, and usage recording. The full
contract is in `singularity-todo-cli-tool-surface`.

The minimal shape:

```kotlin
@Serializable
data class CreateTaskInput(
    val title: String,
    val description: String? = null,
    val priority: Int? = null,
    val projectId: String? = null,
    val idempotencyKey: String? = null,
    val dryRun: Boolean = false,
)

@Serializable
data class CreateTaskOutput(
    val taskId: String,
    val status: String,
    val dryRunSkipped: Boolean = false,
    val cached: Boolean = false,
)

class CreateTaskTool(
    private val createTask: CreateTaskUseCase,
    private val currentUser: CurrentUser,
) : JsonTool<CreateTaskInput>(CreateTaskInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: CreateTaskInput): String {
        if (args.dryRun) {
            return Json.encodeToString(
                CreateTaskOutput.serializer(),
                CreateTaskOutput(taskId = "(dry-run)", status = "validated", dryRunSkipped = true),
            )
        }
        return createTask(args).fold(
            onSuccess = { id ->
                Json.encodeToString(
                    CreateTaskOutput.serializer(),
                    CreateTaskOutput(taskId = id.value, status = "created"),
                )
            },
            onFailure = { error ->
                Json.encodeToString(ErrorPayload.serializer(), ErrorPayload(error.message ?: "failed"))
            },
        )
    }

    companion object {
        const val NAME = "tasks.create"
        const val DESCRIPTION = "Create a new task. Returns the taskId."
    }
}
```

### Usage recording in write tools

Every write tool records its use via `UsageRecorder` — see `singularity-todo-llm-usage-tracking`.

## Tests

Every tool needs a test in `commonTest`. The tool is exercised through its typed `execute`, and
the JSON round-trip through the `AppTool` one:

```kotlin
class RefineTaskToolTest {
    @Test
    fun `rewrites the title`() = runTest {
        val tool = RefineTaskTool(FakeCompletionPort("A clearer title"), FakeModelResolver())
        val result = tool.execute(RefineTaskInput(currentTitle = "Do stuff"))
        assertEquals("A clearer title", Json.decodeFromString<RefineTaskOutput>(result).newTitle)
    }
}
```

`FakeCompletionPort` and `FakeModelResolver` live in
`shared/src/commonTest/.../feature/ai/tools/FakeCompletionPort.kt`. The repository fakes are in
`shared/src/commonMain/.../test/fakes/FakeRepositories.kt`.

Tools that need no model take a fake repository, not a mock.

## Common mistakes

```kotlin
// WRONG — a framework type, and a hand-written schema that can drift from the arguments
class MyTool : SimpleTool<MyInput>(TypeToken.of(MyInput::class.java), NAME, DESCRIPTION)
val schema = """{"type":"object","properties":{...}}"""

// CORRECT — the schema is derived from the serializer that decodes the arguments
class MyTool : JsonTool<MyInput>(MyInput.serializer(), NAME, DESCRIPTION)
```

```kotlin
// WRONG — the model asked a question, but the tool was handed a whole agent
// CORRECT — one question, no tools
completionPort.answer(systemPrompt = …, userPrompt = …, models = models)
```
