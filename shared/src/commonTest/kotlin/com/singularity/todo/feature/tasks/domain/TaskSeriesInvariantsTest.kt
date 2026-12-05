package com.singularity.todo.feature.tasks.domain

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesInvariants
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.model.TaskSharedField
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * Tests for [TaskSeriesInvariants] — the rules a series keeps.
 *
 * The invariant is that the fields describing *the work* say the same thing on
 * every row of a series. These tests pin what "the same thing" means, what
 * breaks it, and what a repair looks like.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Domain")
class TaskSeriesInvariantsTest {
    private val alice = UserId("alice")
    private val seriesId = TaskSeriesId("series-1")
    private val fixedInstant = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000)

    private fun member(
        id: String,
        title: String = "Pay the rent",
        priority: TaskPriority = TaskPriority.None,
        series: TaskSeriesId? = seriesId,
        description: String? = null,
        descriptionHtml: String? = null,
    ) = Task(
        id = TaskId(id),
        title = title,
        description = description,
        descriptionHtml = descriptionHtml,
        priority = priority,
        seriesId = series,
        userId = alice,
        createdAt = fixedInstant,
        updatedAt = fixedInstant,
    )

    // ─── A series that agrees ─────────────────────────────────────────────

    @Test
    fun `a series whose rows agree has no divergence`() {
        val members = listOf(member("s1"), member("s2"), member("s3"))

        assertEquals(
            emptyList(),
            TaskSeriesInvariants.divergedFields(members),
            "three rows that say the same thing about the work are one work",
        )
    }

    @Test
    fun `a series of one member agrees with itself`() {
        assertEquals(emptyList(), TaskSeriesInvariants.divergedFields(listOf(member("s1"))))
    }

    // ─── A series that disagrees ──────────────────────────────────────────

    @Test
    fun `two titles are a divergence`() {
        val members = listOf(member("s1"), member("s2", title = "Pay the rent in full"))

        assertEquals(
            listOf(TaskSharedField.Title),
            TaskSeriesInvariants.divergedFields(members),
            "a series with two titles says two things about one job",
        )
    }

    @Test
    fun `two priorities are a divergence`() {
        val members = listOf(member("s1"), member("s2", priority = TaskPriority.High))

        assertEquals(listOf(TaskSharedField.Priority), TaskSeriesInvariants.divergedFields(members))
    }

    @Test
    fun `a formatting-only difference is a description divergence`() {
        val members =
            listOf(
                member("s1", description = "Pay the rent", descriptionHtml = "<p>Pay the <strong>rent</strong></p>"),
                member("s2", description = "Pay the rent", descriptionHtml = "<p>Pay the rent</p>"),
            )

        assertEquals(
            listOf(TaskSharedField.Description),
            TaskSeriesInvariants.divergedFields(members),
            "two renderings of the same words are still two descriptions",
        )
    }

    @Test
    fun `a plain-only difference is a description divergence`() {
        val members =
            listOf(
                member("s1", description = "Pay the rent", descriptionHtml = "<p>Pay the rent</p>"),
                member("s2", description = "Pay the rent now", descriptionHtml = "<p>Pay the rent</p>"),
            )

        assertEquals(listOf(TaskSharedField.Description), TaskSeriesInvariants.divergedFields(members))
    }

    @Test
    fun `the shared fields are the ones the policy names`() {
        // Every field of the policy is covered by the comparison — a field added
        // to the policy is compared without touching this file.
        val members = listOf(member("s1"), member("s2"))
        val compared = TaskSeriesInvariants.sharedFieldsOf(members.first()).keys

        assertEquals(TaskSharedField.entries.toSet(), compared)
    }

    // ─── The repair ────────────────────────────────────────────────────────

    @Test
    fun `aligning gives every member the shared fields of the source`() {
        val source = member("s1", title = "Pay the rent in full", priority = TaskPriority.High)
        val members = listOf(source, member("s2"), member("s3", title = "Pay the rent"))

        val aligned = TaskSeriesInvariants.alignedTo(members, source)

        assertTrue(
            aligned.all { it.title == "Pay the rent in full" && it.priority == TaskPriority.High },
            "after the repair every row says the same thing about the work",
        )
    }

    @Test
    fun `aligning keeps what belongs to the occurrence`() {
        val source = member("s1", title = "Pay the rent in full")
        val members = listOf(source, member("s2").copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 12)))

        val aligned = TaskSeriesInvariants.alignedTo(members, source)

        assertEquals(
            kotlinx.datetime.LocalDate(2026, 10, 12),
            aligned[1].dueDate,
            "the date belongs to the occurrence, not to the work",
        )
    }

    @Test
    fun `only the members that differ are realigned`() {
        val source = member("s1", title = "Changed")
        val members =
            listOf(
                source,
                member("s2", title = "Changed"),
                member("s3", title = "Something else"),
            )

        val toRealign = TaskSeriesInvariants.membersToRealign(members, source)

        assertEquals(
            listOf("s3"),
            toRealign.map { it.id.value },
            "a member that already agrees is not written again",
        )
    }

    @Test
    fun `aligning copies both the plain text and the html of the description`() {
        val source =
            member(
                "s1",
                description = "Pay the rent",
                descriptionHtml = "<p>Pay the <strong>rent</strong></p>",
            )
        val members = listOf(source, member("s2", description = "Old", descriptionHtml = "<p>Old</p>"))

        val aligned = TaskSeriesInvariants.alignedTo(members, source)

        assertEquals("Pay the rent", aligned[1].description)
        assertEquals("<p>Pay the <strong>rent</strong></p>", aligned[1].descriptionHtml)
    }

    @Test
    fun `realigning copies both the plain text and the html of the description`() {
        val source =
            member(
                "s1",
                description = "Pay the rent",
                descriptionHtml = "<p>Pay the <strong>rent</strong></p>",
            )
        val members = listOf(source, member("s2", description = "Old", descriptionHtml = "<p>Old</p>"))

        val toRealign = TaskSeriesInvariants.membersToRealign(members, source)

        assertEquals(1, toRealign.size)
        assertEquals("Pay the rent", toRealign.single().description)
        assertEquals("<p>Pay the <strong>rent</strong></p>", toRealign.single().descriptionHtml)
    }

    @Test
    fun `a member that already agrees keeps its description pair`() {
        val source =
            member(
                "s1",
                description = "Pay the rent",
                descriptionHtml = "<p>Pay the <strong>rent</strong></p>",
            )
        val same =
            member(
                "s2",
                description = "Pay the rent",
                descriptionHtml = "<p>Pay the <strong>rent</strong></p>",
            )

        assertEquals(emptyList(), TaskSeriesInvariants.membersToRealign(listOf(source, same), source))
    }

    @Test
    fun `the source is never among the members to realign`() {
        val source = member("s1", title = "Changed")
        val members = listOf(source, member("s2", title = "Something else"))

        val toRealign = TaskSeriesInvariants.membersToRealign(members, source)

        assertTrue(toRealign.none { it.id == source.id }, "the written row is the source, not a target")
    }

    // ─── One series, or two ────────────────────────────────────────────────

    @Test
    fun `rows with one series id are one series`() {
        val members = listOf(member("s1"), member("s2"))

        assertTrue(TaskSeriesShape.isOneSeries(members))
        assertEquals(seriesId, TaskSeriesShape.seriesIdOf(members))
    }

    @Test
    fun `rows with two series ids are not one series`() {
        val members = listOf(member("s1"), member("s2", series = TaskSeriesId("series-2")))

        assertTrue(
            !TaskSeriesShape.isOneSeries(members),
            "a batch with two ids is two series written at once",
        )
    }

    @Test
    fun `rows without a series id are not a series`() {
        val members = listOf(member("s1", series = null), member("s2", series = null))

        assertTrue(
            TaskSeriesShape.isOneSeries(members),
            "a batch of ordinary tasks is a batch, and the caller may write it",
        )
        assertEquals(null, TaskSeriesShape.seriesIdOf(members))
    }

    // ─── One series, or a batch of tasks that stand alone ─────────────────

    @Test
    fun `a batch of ordinary tasks stands alone`() {
        val members = listOf(member("s1", series = null), member("s2", series = null))

        assertTrue(
            TaskSeriesShape.isOneSeriesOrStandalone(members),
            "the draft of a single date is a batch without a series id, and it is written",
        )
    }

    @Test
    fun `a batch whose members disagree about the series is refused`() {
        val members = listOf(member("s1"), member("s2", series = null))

        assertTrue(
            !TaskSeriesShape.isOneSeriesOrStandalone(members),
            "one row carrying the id and one not is a series and a task in one write",
        )
    }

    @Test
    fun `a batch that stands alone keeps the title of each row`() {
        val members =
            listOf(
                member("s1", title = "Pay the rent", series = null),
                member("s2", title = "Call the plumber", series = null),
            )

        val aligned = TaskSeriesShape.alignedIfOneSeries(members)

        assertEquals(
            listOf("Pay the rent", "Call the plumber"),
            aligned.map { it.title },
            "aligning a batch of tasks that stand alone would give the second task the first one's title",
        )
    }

    @Test
    fun `a batch that is one series is aligned to its first member`() {
        val members =
            listOf(
                member("s1", title = "Pay the rent"),
                member("s2", title = "Pay the rent (old)"),
            )

        val aligned = TaskSeriesShape.alignedIfOneSeries(members)

        assertEquals(
            listOf("Pay the rent", "Pay the rent"),
            aligned.map { it.title },
            "a series that drifted apart is repaired before it is written",
        )
    }

    @Test
    fun `the same batch in two orders produces the same result`() {
        val a = member("s1", title = "Pay the rent")
        val b = member("s2", title = "Pay the rent (old)")

        val forward = TaskSeriesShape.alignedIfOneSeries(listOf(a, b))
        val reversed = TaskSeriesShape.alignedIfOneSeries(listOf(b, a))

        assertEquals(forward.map { it.title }, reversed.map { it.title })
    }

    // ─── The work source of a write ───────────────────────────────────────

    @Test
    fun `a write that changed a shared field takes the changed row as the source`() {
        // The changed row is NOT the newest row after the write: the row that
        // changed the work is the source, not the row that was touched last. A
        // rule that picked by recency would answer s2 here.
        val before =
            listOf(
                member("s1", title = "Old title").copy(updatedAt = fixedInstant - 2.hours),
                member("s2", title = "New title").copy(updatedAt = fixedInstant),
            )
        val after =
            listOf(
                before[0].copy(title = "Renamed", updatedAt = fixedInstant - 1.hours),
                before[1],
            )

        val source = TaskSeriesShape.workSourceOf(before = before, after = after)

        assertEquals(
            TaskId("s1"),
            source?.id,
            "the row that changed the work is the row the write realigns the series to",
        )
    }

    @Test
    fun `an occurrence-only write keeps the row that said the work before the write`() {
        // The edited row is the newest one after the write, but it changed no shared
        // field: an occurrence-only edit must not make its row the work.
        val before =
            listOf(
                member("s1", title = "Stale title").copy(updatedAt = fixedInstant - 1.hours),
                member("s2", title = "New title").copy(updatedAt = fixedInstant),
            )
        val after =
            listOf(
                before[0].copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 12), updatedAt = fixedInstant + 1.hours),
                before[1],
            )

        val source = TaskSeriesShape.workSourceOf(before = before, after = after)

        assertEquals(
            TaskId("s2"),
            source?.id,
            "the work did not change, so the row that said it before the write still says it",
        )
    }

    @Test
    fun `a write that changed nothing keeps the source the series had`() {
        // A baseline contract, not the evidence that the rule changed: when no
        // shared field moved, the source the series had is still the source.
        val before =
            listOf(
                member("s1", title = "Stale title").copy(updatedAt = fixedInstant - 1.hours),
                member("s2", title = "New title").copy(updatedAt = fixedInstant),
            )

        val source = TaskSeriesShape.workSourceOf(before = before, after = before)

        assertEquals(TaskId("s2"), source?.id, "nothing changed, so nothing decides")
    }

    @Test
    fun `several rows that changed the work are settled by the canonical order`() {
        // Two rows changed a shared field in the same write, and they say
        // different things about the work. The canonical order decides which of
        // them the series is realigned to: the latest `updatedAt`, and the
        // smallest id when two share it. The series ends up saying one thing.
        //
        // The third row was only touched in its occurrence, so it is the newest
        // row of the series without having said anything about the work: a rule
        // that picked by recency would answer s3 and realign the series to a
        // row that changed nothing.
        val before =
            listOf(
                member("s1", title = "Old title").copy(updatedAt = fixedInstant - 2.hours),
                member("s2", title = "Old title").copy(updatedAt = fixedInstant - 1.hours),
                member("s3", title = "Old title").copy(updatedAt = fixedInstant - 3.hours),
            )
        val after =
            listOf(
                before[0].copy(title = "Renamed", updatedAt = fixedInstant - 1.hours),
                before[1].copy(title = "Renamed too", updatedAt = fixedInstant),
                before[2].copy(updatedAt = fixedInstant + 1.hours),
            )

        val source = TaskSeriesShape.workSourceOf(before = before, after = after)

        assertEquals(
            TaskId("s2"),
            source?.id,
            "two rows that changed the work are settled by the canonical order",
        )
    }

    @Test
    fun `a series that stands alone has no source`() {
        // A task that belongs to no series is not a series: there is no row to
        // name, and the write aligns nothing. A rule that picked the newest row
        // of the batch would answer s1 here and give the batch one task's work.
        val standalone =
            listOf(
                member("s1", title = "Pay the rent", series = null),
                member("s2", title = "Call the plumber", series = null),
            )

        val source = TaskSeriesShape.workSourceOf(before = standalone, after = standalone)

        assertEquals(null, source, "a batch that stands alone has no source to name")
    }
}
