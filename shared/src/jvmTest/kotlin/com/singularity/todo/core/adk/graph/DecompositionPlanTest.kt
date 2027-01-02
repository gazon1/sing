package com.singularity.todo.core.adk.graph

import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The pure part of the decomposition: what the model answered, and what the plan does with it.
 *
 * ## What is under test
 *
 * The reading of the model's answer (the JSON answer, the plain-text answer, the answer that
 * holds nothing), the cut of the plan at the cap, the branch a plan takes, and the trip of the
 * request into the run and back.
 *
 * These are pure functions: they read an argument and answer a value. They are tested apart
 * from the graph because the graph is where they are used, not where they are decided.
 */
@Tag("fast")
class DecompositionPlanTest {
    @Test
    fun `the sub-tasks of a JSON answer are read`() {
        assertEquals(
            listOf("Buy milk", "Buy bread"),
            parseTitles("""{"subTasks":["Buy milk","Buy bread"]}"""),
            "the answer holds two sub-tasks",
        )
    }

    @Test
    fun `an answer that holds more than the sub-tasks is still read`() {
        assertEquals(
            listOf("Buy milk"),
            parseTitles("""{"subTasks":["Buy milk"],"note":"the model added a field"}"""),
            "a field the model added does not make the answer unreadable",
        )
    }

    @Test
    fun `an answer that is not JSON is read line by line`() {
        assertEquals(
            listOf("Buy milk", "Buy bread"),
            parseTitles("- Buy milk\n- Buy bread"),
            "a model that answered in plain text is read the way the tool always read it",
        )
    }

    @Test
    fun `the brackets of a JSON answer are not titles`() {
        assertEquals(
            listOf("Buy milk"),
            parseTitles("[\n  \"Buy milk\"\n]"),
            "the brackets are punctuation and not a title, and the title inside them is a title",
        )
    }

    @Test
    fun `a title that holds nothing is no title at all`() {
        assertEquals(
            listOf("Buy milk"),
            parseTitles("""{"subTasks":["Buy milk","","   "]}"""),
            "an empty sub-task is not a sub-task",
        )
        assertNull(normalizeTitle("  "), "a title of spaces is no title")
    }

    @Test
    fun `the list form of a plan is read as the titles it names`() {
        assertEquals("Buy milk", normalizeTitle("* Buy milk"), "the list marker is not part of the title")
        assertEquals("Buy milk", normalizeTitle("\"Buy milk\""), "the quotes are not part of the title")
    }

    @Test
    fun `the plan is cut at the cap and the cut is counted`() {
        val titles = (1..25).map { "Sub-task $it" }

        val plan = buildPlan(request(), titles, cap = 20)

        assertEquals(20, plan.titles.size, "the plan holds twenty sub-tasks")
        assertEquals(5, plan.dropped, "the five beyond the cap are dropped, and the drop is counted")
    }

    @Test
    fun `a plan that fits the cap drops nothing`() {
        val plan = buildPlan(request(), listOf("Buy milk"), cap = 20)

        assertEquals(0, plan.dropped, "nothing was dropped")
    }

    @Test
    fun `a plan that names nothing takes the branch that does not propose`() {
        assertEquals(ROUTE_EMPTY, routeFor(emptyList()), "there is nothing to propose")
        assertEquals(ROUTE_FOUND, routeFor(listOf("Buy milk")), "there is something to propose")
    }

    @Test
    fun `the request survives the trip into the run and back`() {
        val request =
            request().copy(
                title = "Buy groceries",
                description = "for the weekend",
                priority = "High",
                projectId = "project-1",
                tagIds = listOf("tag-1", "tag-2"),
                parentTaskId = "task-1",
            )

        assertEquals(request, requestFromMessage(request.toRunMessage()), "the request comes back as it went in")
    }

    @Test
    fun `a message that is not a request is a failure and not a guess`() {
        assertFailsWith<SerializationException> {
            requestFromMessage("this is not a request")
        }
    }

    private fun request(): TaskDecompositionRequest = TaskDecompositionRequest(title = "Buy groceries")
}
