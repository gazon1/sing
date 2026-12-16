package com.singularity.todo.core.llm.contract

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("fast")
class ContractSmokeTest {
    @Test
    fun modelIdHoldsValues() {
        val m = ModelId("openai", "gpt-4o")
        assertEquals("openai", m.provider)
        assertEquals("gpt-4o", m.model)
    }

    @Test
    fun toolDefinitionHoldsSchema() {
        val t = ToolDefinition("echo", "Echoes", "{}")
        assertEquals("echo", t.name)
    }
}
