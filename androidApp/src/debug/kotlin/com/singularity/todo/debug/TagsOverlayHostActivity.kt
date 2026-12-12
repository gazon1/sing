package com.singularity.todo.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsScreen
import com.singularity.todo.feature.tags.TagsViewModel
import com.singularity.todo.feature.tags.domain.usecase.CreateTagUseCase
import com.singularity.todo.feature.tags.domain.usecase.UpdateTagUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
import kotlin.time.Instant

class TagsOverlayHostActivity : ComponentActivity() {
    /**
     * The ViewModel of this Activity instance.
     *
     * Built in [onCreate] and not inside `setContent`: the content lambda runs
     * again on every recomposition, and a ViewModel built there would be a new
     * one every time — each with its own scope, each observing the repository.
     * The screen under test would then prove nothing about one instance of the
     * screen.
     *
     * A recreation really does build a new ViewModel: the Activity is new, and
     * so is its ViewModel. What has to survive the recreation is the *overlay*
     * — the rename dialog and its field — and that is the screen's own saved
     * state, restored through the codec and the Bundle.
     */
    private lateinit var viewModel: TagsViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = makeTagsViewModel(TagsOverlayHostActivity.repo)
        setContent {
            TagsScreen(viewModel)
        }
    }

    private fun makeTagsViewModel(repo: FakeTagsRepository): TagsViewModel =
        TagsViewModel(
            tagRepo = repo,
            createTag = CreateTagUseCase(repo, FakeClock()),
            updateTag = UpdateTagUseCase(repo, FakeClock()),
            currentUser = FakeProfileAwareCurrentUser(),
        )

    companion object {
        private val repo =
            FakeTagsRepository().apply {
                seed(seedTag(id = "tg-1", name = "home"), seedTag(id = "tg-2", name = "work"))
            }

        private fun seedTag(
            id: String,
            name: String,
        ): Tag =
            Tag(
                id = TagId.fromString(id),
                name = name,
                color = 0xFFE91E63.toInt(),
                createdAt = Instant.fromEpochMilliseconds(0),
                updatedAt = Instant.fromEpochMilliseconds(0),
                userId = UserId("test-user"),
            )
    }
}
