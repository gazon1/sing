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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val repo = TagsOverlayHostActivity.repo
            val viewModel = makeTagsViewModel(repo)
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
