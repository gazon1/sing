package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.search.domain.port.SearchTextIndex
import com.singularity.todo.feature.search.query.ProjectLookup
import com.singularity.todo.feature.search.query.ProjectLookupResult
import com.singularity.todo.feature.search.query.TagLookup
import com.singularity.todo.feature.search.query.TagLookupResult
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import com.singularity.todo.test.fakes.FakeSearchTextIndex
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TEST_TZ
import com.singularity.todo.test.fakes.TestUsers
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * The app's own toolbox, resolved from the app's own graph.
 *
 * ## What this is
 *
 * The tools the application hands to the in-app agent are a Koin definition:
 * `single<List<AppTool>>` in the AI tools module. This resolves that definition
 * from the production modules, so the tools a test drives are the very instances the
 * app builds -- the same classes, the same wiring, the same factories.
 *
 * A test that builds its own tool and only compares names proves something weaker:
 * that *a* tool of that name behaves well, not that *the wired* tool does. If the
 * wiring ever answered to the same name with a different implementation, the name
 * comparison would stay green.
 *
 * ## What is replaced
 *
 * Only what belongs to the *user* and to the *model*: the repositories the tools read
 * and write, the identity they stamp their changes with, the clock, and the model the
 * tools ask for a plan. The tool list, the tool factories and the catalogue are the
 * production wiring -- and the host the ADR storage reads points at a directory of its
 * own, so a test that drives an ADR tool writes nothing into the checkout.
 *
 * ## Why there is no platform module
 *
 * The toolbox is built from the production modules alone, with the platform's own
 * services answered by fakes. That is what lets the very same toolbox be built on the
 * JVM and on the Android host: the ADK adapter is shared, and so is this proof.
 */
internal class ProductionToolbox(
    /** Every tool the app wires, in the app's own order. */
    val tools: List<AppTool>,
    private val app: KoinApplication,
) : AutoCloseable {
    /**
     * The wired tool of that name.
     *
     * Fails when the app wires no such tool: a tool that the tests drive and the app
     * does not wire would leave the promise unchecked.
     */
    fun tool(name: String): AppTool =
        tools.singleOrNull { it.name == name }
            ?: error("the app wires no tool called '$name'; the wired tools are ${tools.map { it.name }}")

    override fun close() {
        app.close()
    }
}

/**
 * Resolves the app's toolbox from the app's own graph.
 *
 * @param overrides the bindings the test replaces -- the repositories, the clock, the
 *   current user, the model ports. The production modules are the rest.
 */
internal fun productionToolbox(vararg overrides: Module): ProductionToolbox {
    val app =
        koinApplication {
            allowOverride(true)
            modules(
                listOf(coreLoggingModule()) +
                    domainModule(ProfileId.fromString("ai-agent")) +
                    listOf(toolboxInfrastructure()) +
                    overrides.toList(),
            )
        }
    return try {
        ProductionToolbox(tools = app.koin.get(), app = app)
    } catch (failure: Throwable) {
        app.close()
        throw failure
    }
}

/**
 * What the tools read from the world, answered by fakes.
 *
 * The production modules bind these to the platform's database, to the platform's
 * files and to the real model. A test that drives the tools has to answer them from
 * somewhere else, or the test would need a device, a network and a checkout.
 */
private fun toolboxInfrastructure(): Module =
    module {
        // The rows the tools read and write.
        single<TaskRepository> { FakeTaskRepository() }
        single<NotesRepository> { FakeNotesRepository() }
        single<ProjectsRepository> { FakeProjectsRepository() }
        single<TagsRepository> { FakeTagsRepository() }
        single<ProposalRepository> { FakeProposalRepository(FakeClock()) }
        single<ProfileAwareCurrentUser> { FakeProfileAwareCurrentUser(TestUsers.DEFAULT) }
        single<Clock> { FakeClock() }

        // The checklist the task tools read, and the timezone they read it in.
        single<ChecklistRepository> { FakeChecklistRepository() }
        single<TimeZoneProvider> { TEST_TZ }

        // Where the process thinks it runs. Not a checkout: the ADR storage looks for
        // one, and a test that wrote into the repository would be a test that changes
        // the project it runs in.
        single<HostEnvironmentPort> { ToolboxHost() }

        // The index the search tool reads -- over the same fake rows the tools read.
        single<SearchTextIndex> {
            FakeSearchTextIndex(
                get<TaskRepository>() as FakeTaskRepository,
                get<NotesRepository>() as FakeNotesRepository,
                get<ProjectsRepository>() as FakeProjectsRepository,
                get<TagsRepository>() as FakeTagsRepository,
            )
        }

        // The lookups the search query resolver asks for a name. No name resolves:
        // the queries the tests drive are not about tags and projects.
        single<TagLookup> {
            object : TagLookup {
                override suspend fun findByName(
                    userId: String,
                    name: String,
                ): TagLookupResult? = null
            }
        }
        single<ProjectLookup> {
            object : ProjectLookup {
                override suspend fun findByName(
                    userId: String,
                    name: String,
                ): ProjectLookupResult? = null
            }
        }

        // The model the tools ask for a plan. A script, so no test needs a network.
        single<CompletionPort> { ScriptedCompletionPort() }
        single<ModelResolver> { ScriptedModelResolver() }
    }

/** A host that is nowhere: no checkout, no home, nothing to write into. */
private class ToolboxHost : HostEnvironmentPort {
    override fun workingDirectory(): String = "/singularity-todo-toolbox"

    override fun homeDirectory(): String = "/singularity-todo-toolbox"

    override fun applicationDataDirectory(): String = "/singularity-todo-toolbox/.singularity-todo"
}

/** The model the compound tool asks for a plan. */
internal class ScriptedCompletionPort(private val answer: String = "{}") : CompletionPort {
    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
    ): ChatMessage.Assistant = ChatMessage.Assistant(text = answer)
}

/** The model the compound tool resolves. */
internal class ScriptedModelResolver : ModelResolver {
    override suspend fun resolve(): ModelId = ModelId(provider = "scripted", model = "scripted")
}

/** The app's own toolbox, built for this world, closed when the test is over. */
internal suspend fun withProductionToolbox(
    world: AdkBoundaryWorld,
    block: suspend (ProductionToolbox) -> Unit,
) {
    productionToolbox(world.overrides()).use { toolbox -> block(toolbox) }
}
