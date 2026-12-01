@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteDao
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The note's text and its outgoing links, written as one thing.
 *
 * They were two writes: the content, then the links. A failure of the second left the
 * first committed, so a *failed* write had stored something after all — and the note
 * editor's writer may only treat a failed write as "nothing was stored": it rolls the
 * seal of its closing write back on a failure, because the editor stays open and the
 * autosave of the text the user still sees has to be allowed to run. A write that
 * queued behind that closing write could then put an older text over the text the
 * failed write had committed (#2724).
 *
 * These tests are against real SQLite and the real transaction: the rollback is the
 * thing under test, and a fake unit of work cannot show it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("slow")
@Tag("slow:data")
class NotesRepositoryAtomicContentWriteTest {
    private val user = UserId("u1")

    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()
    private lateinit var db: AppDatabase
    private lateinit var dao: LinksFailingNoteDao
    private lateinit var repo: NotesRepositoryImpl

    @BeforeTest
    fun setUp() =
        runTest {
            db = fixture.database()
            val currentUser =
                FakeProfileAwareCurrentUser(
                    FakeAuthRepository(Session.Anonymous(user)),
                    scope = backgroundScope,
                )
            dao = LinksFailingNoteDao(db.noteDao())
            repo =
                NotesRepositoryImpl(
                    noteDao = dao,
                    textIndex = db.textIndex(currentUser),
                    clock = Clock.System,
                    currentUser = currentUser,
                    syncRepository = FakeSyncRepository(this),
                    unitOfWork = RoomUnitOfWork(db),
                )
            repo.createWithContent(
                id = NoteId("n1"),
                title = "Note",
                bodyMarkdown = "",
                bodyHtml = "<p>old</p>",
            )
        }

    @Test
    fun `a failed links write leaves the content unwritten`() =
        runTest {
            val result =
                repo.updateContentAndLinks(
                    id = NoteId("n1"),
                    title = "Note",
                    bodyMarkdown = "",
                    bodyHtml = "<p>new</p>",
                    outgoingLinks = listOf("note://n2"),
                )

            assertTrue(result.isFailure, "the links write fails, so the write fails")
            val stored = db.noteDao().getByIdForUser("n1", user.value)
            assertEquals(
                "<p>old</p>",
                stored?.bodyHtml,
                "the failed write stored nothing: the transaction rolled the content back",
            )
            assertEquals(
                "[]",
                stored?.outgoingLinks,
                "the links did not land either",
            )
        }

    @Test
    fun `the text and its links land together`() =
        runTest {
            dao.failLinks = false
            val result =
                repo.updateContentAndLinks(
                    id = NoteId("n1"),
                    title = "Note",
                    bodyMarkdown = "",
                    bodyHtml = "<p>new</p>",
                    outgoingLinks = listOf("note://n2"),
                )

            assertTrue(result.isSuccess, "the write failed: ${result.exceptionOrNull()}")
            val stored = db.noteDao().getByIdForUser("n1", user.value)
            assertEquals("<p>new</p>", stored?.bodyHtml, "the text landed")
            assertEquals("[\"note://n2\"]", stored?.outgoingLinks, "the links landed")
        }

    @Test
    fun `a created note carries its links from the start`() =
        runTest {
            val result =
                repo.createWithContentAndLinks(
                    id = NoteId("n2"),
                    title = "Created",
                    bodyMarkdown = "",
                    bodyHtml = "<p>created</p>",
                    outgoingLinks = listOf("note://n1"),
                )

            assertTrue(result.isSuccess, "the write failed: ${result.exceptionOrNull()}")
            val stored = db.noteDao().getByIdForUser("n2", user.value)
            assertEquals("<p>created</p>", stored?.bodyHtml, "the text landed")
            assertEquals("[\"note://n1\"]", stored?.outgoingLinks, "the links landed with it")
        }
}

/**
 * A notes DAO whose outgoing-links write can be made to fail.
 *
 * The failure is the point: the content write that precedes it inside the same
 * transaction has to be rolled back with it.
 */
private class LinksFailingNoteDao(private val delegate: NoteDao) : NoteDao by delegate {
    /** Whether the outgoing-links write fails. */
    var failLinks: Boolean = true

    override suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int =
        if (failLinks) {
            throw IllegalStateException("the links cannot be written")
        } else {
            delegate.setOutgoingLinksForUser(id, linksJson, updatedAt, userId)
        }
}
