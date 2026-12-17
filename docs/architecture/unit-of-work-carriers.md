# The unit-of-work carriers

> The audit behind issue #3558: which test carriers may bind the pass-through
> `FakeUnitOfWork`, which ones must bind the real `RoomUnitOfWork`, and how the
> next one is caught.

## What the fake is

`FakeUnitOfWork` runs the block and returns. It opens no transaction: it undoes
nothing, isolates nothing, and there is no WAL behind it. A repository that
dropped its `unitOfWork.write { ... }` wrapper would keep every carrier that
binds the fake green.

That limit is deliberate. The guarantee itself is carried once, by
`UnitOfWorkIsAtomicTest`, against a real database. The fake exists so that a
carrier can exercise a repository without a database at all - a use case test,
a ViewModel test, a wiring test. Its KDoc says so now, in the section "It is a
pass-through, not a transaction".

## The two kinds of carrier

The carriers split by what their **test names** promise:

- a carrier whose name claims a transactional guarantee - a rollback, an atomic
  write, two rows that land together - has to bind a unit of work that can
  deliver it. Such a carrier now binds `RoomUnitOfWork` over a real database;
- a carrier that only needs a block to run keeps the fake. Its guarantee is
  about the repository's own behaviour (a draft was discarded, a series was
  materialised), not about the transaction underneath.

The claim is read from the **name**, not from the prose around it. A comment
that explains that production writes two rows in one transaction is not a claim
the carrier makes: the assertions are what a reader relies on, and an assertion
that only needs both writes to have happened is satisfied by the fake. A name is
the promise the carrier makes to whoever reads the report of a failure - and a
promise of a rollback that the binding cannot deliver is the defect.

## The carriers that claimed a transaction

Two carriers carried a transactional claim while binding the pass-through:

| Carrier | The claim in its name | Now binds |
|---|---|---|
| `shared/src/jvmTest/.../application/profile/ProfileResetReachesTheWholeProfileTest.kt` | "a rollback of the transaction that owns the reset leaves the file and the row" | `RoomUnitOfWork(db)` |
| `shared/src/jvmTest/.../feature/tasks/data/TaskRepositorySyncPropagationTest.kt` | "the outgoing links and the entity are committed together" | `RoomUnitOfWork(db)` |

The profile carrier binds five repositories, and all five now bind the real
unit of work: the reset's guarantee is about the transaction that owns it, so a
repository inside that transaction that cannot roll back is a hole in the same
guarantee.

## The carriers that only need a block

The rest keep the fake. They are listed here so that the split is a fact about
the tree and not a memory, and so that a future carrier can find the company it
keeps.

### `:shared` - `commonTest`

| Carrier |
|---|
| `feature/ai/chat/ChatTranscriptPersistenceTest.kt` |
| `feature/journey/ScreenJourneyTest.kt` |
| `feature/projects/domain/usecase/CloseProjectUseCaseTest.kt` |
| `feature/tasks/TaskCreateDiscardGuardTest.kt` |
| `feature/tasks/TaskCreateDiscardProtocolTest.kt` |
| `feature/tasks/TaskCreateDraftBehaviorTest.kt` |
| `feature/tasks/TaskCreateTagScopeTest.kt` |
| `feature/tasks/domain/CompleteRecurringTaskUseCaseTest.kt` |
| `feature/tasks/domain/CreateTaskFromDraftUseCaseTest.kt` |
| `feature/tasks/domain/MaterializeRecurringSeriesUseCaseTest.kt` |
| `feature/tasks/domain/RepairRecurringSeriesUseCaseTest.kt` |
| `feature/tasks/domain/UpdateTaskSeriesUseCaseTest.kt` |
| `feature/tasks/presentation/viewmodel/slot/SlotTestFixtures.kt` |

### `:shared` - `jvmTest`

| Carrier |
|---|
| `core/backup/BackupAttachmentIntegrityTest.kt` |
| `core/backup/BackupChainTest.kt` |
| `core/backup/BackupRestoreIntoNewerProfileTest.kt` |
| `core/backup/BackupRestoreTimestampTest.kt` |
| `core/di/SeedTaskWriterIsBoundTest.kt` |
| `core/repository/AnonymousStampingContractTest.kt` |
| `core/sync/ProjectDocumentWriteTest.kt` |
| `feature/agenda/SavedAgendaViewsRepositoryImplTest.kt` |
| `feature/archive/TaskDaoArchiveRepositoryImplTest.kt` |
| `feature/backup/BackupRoundTripTest.kt` |
| `feature/backup/BackupViewModelCreateToTest.kt` |
| `feature/notes/KnowledgeArticleRepositoryTest.kt` |
| `feature/notes/NotesRepositoryLogbookAttachmentTest.kt` |
| `feature/notes/NotesRepositorySyncTest.kt` |
| `feature/profile/ProfileContentWipeTest.kt` |
| `feature/projects/ProjectCloseRepositoryTest.kt` |
| `feature/projects/ProjectDetailDraftFlushTest.kt` |
| `feature/projects/ProjectDetailViewModelTest.kt` |
| `feature/projects/ProjectInheritanceSyncTest.kt` |
| `feature/search/SearchSurfacesStateTheirModeTest.kt` |
| `feature/search/SearchUseCaseFtsTest.kt` |
| `feature/tags/TagGroupDeleteCascadeTest.kt` |
| `feature/tags/TagGroupReadIsolationTest.kt` |
| `feature/tags/TagsReadIsolationTest.kt` |
| `feature/tasks/BlockedCompletionWriteTest.kt` |
| `feature/tasks/CompletionRaceTest.kt` |
| `feature/tasks/TaskCreateDebounceTest.kt` |
| `feature/tasks/TaskCreateViewModelTest.kt` |
| `feature/tasks/TaskDependencyVerbFilterTest.kt` |
| `feature/tasks/TaskDocumentWriteTest.kt` |
| `feature/tasks/TaskRepositoryContractTest.kt` |
| `feature/tasks/TaskSeriesMembershipContractTest.kt` |
| `feature/tasks/TaskSeriesWorkSourceContractTest.kt` |
| `feature/tasks/TaskSeriesWritePathTest.kt` |
| `feature/tasks/TaskWorkflowStateAndRelationsTest.kt` |
| `feature/tasks/data/SeedTaskWriterFastTest.kt` |
| `feature/tasks/domain/usecase/CreateTaskAttributeCarryOverTest.kt` |

### `:desktopApp` - `jvmTest`

| Carrier | Why it stays |
|---|---|
| `test/helpers/TestPlatformModule.kt` | The binding of the module, not a carrier. See below. |
| `feature/projects/presentation/screen/ProjectDetailContentFlushTest.kt` | A flush of a draft, not a transaction. |

## The desktop module

`:desktopApp`'s test platform module binds the fake for every test that resolves
`UnitOfWork`, and it cannot bind the real one: its `AppDatabase` is
`FakeAppDatabase`, which extends the generated database but was never opened by
Room, so Room's own transaction machinery is not there to be used. The
carriers that need a real transaction - the two-instance harness - build their
own (`TwoInstanceHarness.kt`).

## The rule

`shared/src/jvmTest/.../arch/TransactionalCarrierBindsARealUnitOfWorkTest.kt`
reads the test names of every carrier in the `commonTest`, `jvmTest` and
`desktopApp:jvmTest` trees, and reports a carrier whose name claims a
transaction while the file constructs the pass-through.

The vocabulary is deliberately narrow: `atomic`, `rollback`, `rolled back`,
`transaction`, `committed together`, `commit together`. Every phrase is about
the transaction and not about a commit of something else - a draft that
committed, a coroutine that committed - because a carrier that only needs "a
commit happened" is not making a transactional claim, and reporting it would
train everyone to ignore the report.

The rule carries its own controls: it asserts that the scan finds carriers at
all (a rule that reads nothing is green for the wrong reason), and it walks a
synthetic source whose answer is known before it is asked for.

## Links

- Issue #3558, #3554 (the fixture inventory), #2686 (the fake sync server out of
  the shipped artefacts)
- ADR `docs/decisions/2026-12-14-the-delete-counts-the-queue-where-the-delete-happens.md`
- ADR `docs/decisions/2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary.md`
