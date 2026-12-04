package com.singularity.todo.feature.attachments.annotation

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotation
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationRepository
import com.singularity.todo.core.attachments.annotation.TextRange
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.ScreenWithOwners
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitText
import com.singularity.todo.test.helpers.buildDesktopAppKoin
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.jupiter.api.Tag
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The annotation form, from its four fields to the note it creates.
 *
 * The form bridges four fields into the ViewModel's draft, and the draft is what the
 * save writes. The save therefore has to see the fields as they stand — all four of
 * them, and the last character of each — and the screen asks for that by flushing the
 * fields before it submits.
 *
 * The observable is the write the repository received: its range carries two of the
 * fields (the offsets and the quote) and its note carries the third, so one recorded
 * create says whether the four fields reached the ViewModel before the save started.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class AttachmentAnnotationFlushTest {
    @Test
    fun all_four_fields_reach_the_view_model_before_the_save() =
        runIsolatedComposeTest {
            val repository = RecordingAnnotationRepository()
            val app =
                buildDesktopAppKoin(
                    overrides =
                        module {
                            single<AttachmentAnnotationRepository> { repository }
                        },
                )
            setContent {
                KoinIsolatedContext(app) {
                    ScreenWithOwners {
                        AttachmentAnnotationPanel(
                            attachmentId = ATTACHMENT,
                            documentText = DOCUMENT,
                        )
                    }
                }
            }
            waitForIdle()

            // The panel opens its sheet, and the sheet opens the form.
            clickText("Notes")
            awaitText("New annotation")
            clickText("New annotation")
            awaitTag(TestTags.Annotation.START_INPUT)

            typeIntoTag(TestTags.Annotation.START_INPUT, "0")
            typeIntoTag(TestTags.Annotation.END_INPUT, "5")
            typeIntoTag(TestTags.Annotation.QUOTE_INPUT, "Hello")
            typeIntoTag(TestTags.Annotation.NOTE_INPUT, "a note")
            clickText("Save")

            // The write is what the save did: it carries the offsets and the quote the
            // fields held, and the text of the note.
            waitUntil(
                timeoutMillis = 5_000,
                conditionDescription = "the note is written",
            ) { repository.created.isNotEmpty() }
            val create = repository.created.single()
            assertEquals(0, create.first.start, "the start offset did not reach the save")
            assertEquals(5, create.first.end, "the end offset did not reach the save")
            assertEquals("Hello", create.first.quote, "the quote did not reach the save")
            assertEquals("a note", create.second, "the note text did not reach the save")
        }

    private companion object {
        val ATTACHMENT: AttachmentId = AttachmentId.fromString("att_1")

        /** The text the note is anchored against. */
        const val DOCUMENT = "Hello world"
    }
}

/**
 * The repository the panel writes through, recording what a write was asked for.
 *
 * The shared fake records the *fact* of a write; this one records what the write was
 * asked for, because that is what this test is about: which values the ViewModel held
 * at the moment the save started.
 */
private class RecordingAnnotationRepository : AttachmentAnnotationRepository {
    private val rows = MutableStateFlow<List<AttachmentAnnotation>>(emptyList())

    /** Every create, as the range it was given and the note text. */
    val created = mutableListOf<Pair<TextRange, String>>()

    override fun watchForAttachment(attachmentId: AttachmentId): Flow<List<AttachmentAnnotation>> =
        rows.map { all -> all.filter { it.range.attachmentId == attachmentId } }

    override suspend fun create(
        range: TextRange,
        note: String,
    ): Result<AttachmentAnnotation> {
        created += range to note
        val annotation =
            AttachmentAnnotation(
                id = AttachmentAnnotationId.generate(),
                range = range,
                note = note,
                userId = UserId.fromString("user_1"),
                createdAt = Instant.fromEpochMilliseconds(0),
                updatedAt = Instant.fromEpochMilliseconds(0),
            )
        rows.value = rows.value + annotation
        return Result.success(annotation)
    }

    override suspend fun update(
        id: AttachmentAnnotationId,
        note: String,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun delete(id: AttachmentAnnotationId): Result<Unit> = Result.success(Unit)
}
