package com.singularity.todo.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.coroutines.loggingBackgroundFailureHandler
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
     * The scope the ViewModel owns.
     *
     * Created with the ViewModel and not before it: the scope belongs to the
     * ViewModel's life, and a scope an Activity that built no ViewModel would
     * leave behind is a scope nobody owns.
     *
     * The ViewModel cancels this scope's job when it is cleared, so the scope is
     * released exactly when the Activity's ViewModel store is — and the test can
     * see it happen.
     *
     * The scope comes from the repo's own composition point: a dispatcher is not
     * chosen here, because choosing one is the port's job.
     */
    internal val vmScope: AutoCloseableCoroutineScope by lazy {
        AutoCloseableCoroutineScope(createBackgroundScope(loggingBackgroundFailureHandler()).coroutineContext)
    }

    /**
     * The ViewModel of this Activity's life.
     *
     * Owned by the Activity's ViewModel store, not built by hand. The store is
     * retained across a configuration change, so a recreation keeps **one**
     * ViewModel — one observer of the repository — and the store is cleared when
     * the Activity really finishes, which is when the ViewModel's scope is
     * released.
     *
     * A ViewModel built by hand in `onCreate` had neither property: every
     * recreation built a second one, and the first one kept observing the
     * repository with nobody to release it. What has to survive the recreation
     * is the *overlay* — the rename dialog and its field — and that is the
     * screen's own saved state, restored through the codec and the Bundle.
     */
    internal val viewModel: TagsViewModel by lazy {
        ViewModelProvider(this, viewModelFactory)[TagsViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TagsScreen(viewModel)
        }
    }

    /**
     * The factory the ViewModel store asks for the ViewModel.
     *
     * The ViewModel needs its collaborators, so the store's own no-argument
     * factory cannot build it; this one hands it the fakes the host owns.
     */
    private val viewModelFactory: ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(
                modelClass: Class<T>,
                extras: CreationExtras,
            ): T {
                require(modelClass.isAssignableFrom(TagsViewModel::class.java)) {
                    "this host owns the tags ViewModel only"
                }
                val repo = TagsOverlayHostActivity.repo
                return TagsViewModel(
                    tagRepo = repo,
                    createTag = CreateTagUseCase(repo, FakeClock()),
                    updateTag = UpdateTagUseCase(repo, FakeClock()),
                    currentUser = FakeProfileAwareCurrentUser(),
                    scope = vmScope,
                ) as T
            }
        }

    companion object {
        /**
         * The repository the host observes.
         *
         * Visible to the instrumentation test: how many times the tag list was
         * observed is how many ViewModels were built, and the recreation must
         * not add to that count.
         */
        internal val repo =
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
