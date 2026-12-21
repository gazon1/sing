package com.singularity.todo.feature.ai

import com.singularity.todo.core.llm.resolveModel
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies the model-id → [com.singularity.todo.core.llm.contract.ModelId] mapping
 * the app asks the provider for. Compares the id the app sends against the literal
 * expected id, so a model that quietly changed its name would fail here.
 */
@Tag("fast")
class ModelResolverTest {
    @Test fun resolvesAllKnownModelIdsToNonEmptyModelIds() {
        val ids =
            listOf(
                "gpt-4o",
                "gpt-4o-mini",
                "gpt-4.1",
                "gpt-4.1-nano",
                "gpt-4.1-mini",
                "o1",
                "o3",
                "o3-mini",
                "o4-mini",
                "gpt-5",
                "gpt-5-mini",
            )
        for (id in ids) {
            val model = resolveModel(id)
            assertEquals(expected = id, actual = model.model, message = "id mismatch for $id")
            assertEquals(expected = "openai", actual = model.provider)
        }
    }

    @Test fun selectedModelIdIsPreservedAndBlankIdUsesDefault() {
        assertEquals(expected = "claude-3", actual = resolveModel("claude-3").model)
        assertEquals(expected = "gpt-4o-mini", actual = resolveModel("").model)
        assertEquals(expected = "provider/model", actual = resolveModel("provider/model").model)
    }
}
