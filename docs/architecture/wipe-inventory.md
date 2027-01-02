# The profile reset — the inventory of the tables it does not reach

## What a profile reset is

A profile reset empties the active profile's content so that the next thing
that opens the app starts from nothing. The app reaches it through the debug
deep link `todo-debug://seed?reset=content`, and the E2E suite reaches it
between flows: a flow that types a title into a field leaves a task behind, and
the next flow — the one that asserts the list is empty — would otherwise fail on
the previous flow's row.

The reset is not "delete everything". It is "delete everything this profile
owns, and nothing else". Those are two different claims, and the second one is
the one that is easy to break.

## Why a list of exceptions is dangerous

A list of exceptions is dangerous for one reason: nobody notices when it goes
stale.

A table added to the schema is not a row in a document. It is a row in a
database. So the moment the schema grows and the reset does not, the document
that says "the reset reaches the whole profile" is still true — in the
prose — while the code has quietly stopped reaching it. The next flow finds a
leftover row, the failure looks like a flaky test rather than like a gap in a
list, and the gap gets worked around in the test instead of closed in the
reset.

A wrong entry is worse than a missing one. A table the reset does not own
being wiped destroys state the E2E run depends on — the sync cursor, the
profile itself — and the damage is invisible until much later. So the rule
below is deliberate: **a table that cannot be justified from the code is left
alone and said so, not guessed at.**

## The rule this inventory follows

A table is **profile content** when its rows belong to the active profile *and*
a user would expect a profile that has just been reset to have none of them.

Three consequences worth stating, because they decide most of the table below:

- **A table that no profile owns is not wiped by a profile-scoped reset.** The
  scope of the reset is the profile-scoped user id. A table with no owner
  column has no rows that id can match.
- **The reset deletes the profile's rows, not the live rows.** Archived,
  trashed and soft-deleted rows go too. They are the rows a previous run left,
  and a sweep built on the query that lists "the tasks" does not reach them.
- **The sync engine's own bookkeeping is not content.** It is the engine's
  record of the outside world and of its own progress, and two of those tables
  make the reset worse rather than better when they are cleared.

## How this inventory was made

From the `@Entity` annotations in `shared/src/commonMain`, read one table at a
time, and for each one asked: whose rows are these, and would a profile that
has just been reset have them?

The verdicts are not a judgement call left to the reader: they are stated
twice, once here and once in `ProfileWipePlan`
(`shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileWipePlan.kt`),
and `scripts/ci/check-profile-reset-inventory.py` fails when the two, the Room schema
and this document disagree. The gate is the point of the exercise — an
exception list that nothing checks is an exception list that rots.

The index tables are a third kind of entry, and they are checked from a fourth
source: the gate reads the link between an index and the table it mirrors out
of the Room annotations, so the claim in the table below is checked against the
schema rather than believed.

## The inventory

Forty-one tables. Twenty-four are wiped, thirteen are left alone, four are
emptied by consequence, and none is unresolved.

### 1. Wiped — profile content the reset reaches

| Table | Verdict | Why it is profile content | How the reset reaches it |
|---|---|---|---|
| `tasks` | wiped | The task is the profile's content proper. | `TaskRepository.deleteAllForUser(userId)` |
| `task_tags` | wiped | The link between a task and a tag; it hangs off a task and goes with it. | `TaskRepository.deleteAllForUser(userId)` |
| `task_dependencies` | wiped | The link between a task and what it depends on. | `TaskRepository.deleteAllForUser(userId)` |
| `checklist_items` | wiped | A checklist item belongs to a task and is a row the next flow reads through the task. | `TaskRepository.deleteAllForUser(userId)` |
| `notes` | wiped | A note is the profile's content proper. | `NotesRepository.deleteAllForUser(userId)` |
| `projects` | wiped | A project is the profile's content proper. | `ProjectsRepository.deleteAllForUser(userId)` |
| `project_tag_groups` | wiped | The link between a project and the tag groups it inherits; it hangs off a project. | `ProjectsRepository.deleteAllForUser(userId)` |
| `agenda_views` | wiped | A saved agenda view is something the user made. | `SavedAgendaViewsRepository.deleteAllForUser(userId)` |
| `tags` | wiped | A tag is something the user made, and it is its own row — it survives a wipe that only follows tasks. | `TagsRepository.deleteAllForUser(userId)` |
| `tag_groups` | wiped | A tag group is something the user made, and it is its own row. | `TagGroupRepository.deleteAllForUser(userId)` |
| `task_reminders` | wiped | A reminder outlives the task it belongs to — the row is not removed when the task is. | `ReminderDao.deleteAllForUser(userId)` |
| `project_reminders` | wiped | A project reminder outlives the project it belongs to. | `ProjectReminderDao.deleteAllForUser(userId)` |
| `time_entries` | wiped | A time entry is a record the user made against a task, and it is its own row. | `TimeEntryDao.deleteAllForUser(userId)` |
| `saved_searches` | wiped | A saved search is something the user made, and it is a standalone row — it does not hang off a task. | `SavedSearchDao.deleteAllForUser(userId)` |
| `attachments` | wiped | An attachment belongs to a task and is shown on it. | `AttachmentDao.deleteAllForUser(userId)` |
| `attachment_annotations` | wiped | An annotation belongs to an attachment; a task-less attachment still carries them. | `AttachmentAnnotationDao.deleteAllForUser(userId)` |
| `ai_proposal` | wiped | A pending AI proposal from a previous run shows up in the next run's proposal list. | `ProposalDao.deleteAllForUser(userId)` |
| `ai_proposal_item` | wiped | The items of a proposal. They carry no owner of their own — ownership lives on the parent proposal — so they are reached through it. | `ProposalItemDao.deleteAllForUser(userId)` |
| `calendar_import_event` | wiped | An event offered for import; a leftover one is offered again to the next flow. | `CalendarImportEventDao.deleteAllForUser(userId)` |
| `calendar_sync_task_map` | wiped | The mapping from a task to the calendar event it owns. The task is gone; the mapping must go with it, or the next sync believes it still manages a task that no longer exists. | `CalendarSyncTaskMapDao.clearAll(userId)` |
| `chat_conversations` | wiped | A built-in AI chat conversation is profile content: its transcript belongs to the profile that created it and must not leak across profiles or survive a profile reset. | `ChatConversationDao.deleteAllForUser(userId)` |
| `chat_messages` | wiped | The ordered transcript messages of a built-in chat conversation. They carry a foreign key to the conversation and are wiped before the conversation row. | `ChatMessageDao.deleteAllForUser(userId)` |
| `google_event_shadow` | wiped | The record of the calendar event this profile manages, kept so the planner can tell a change from a deletion. With the task gone, a leftover shadow makes the planner believe the event is still managed and keep it alive. | `GoogleEventShadowDao.deleteAllForUser(userId)` |
| `recaps` | wiped | A recap is the profile's own record of what it did in a closed period. A profile that has just been reset has done nothing, and a leftover recap would show the next flow a summary of work the profile no longer has. | `RecapDao.deleteAllForUser(userId)` |

### 2. Not profile content — the tables the reset leaves alone

| Table | Verdict | Why a profile reset must not touch it |
|---|---|---|
| `profiles` | not profile content | It is the profile row itself. A reset empties a profile's content; it does not delete the profile, and the row carries the identity the rest of the profile's rows are scoped by. |
| `llm_usage` | not profile content | The usage log is an accounting record of what the AI cost — an append-only ledger of calls, tokens and micros. It is not something the user made and does not want deleted; it is the thing that makes the cost of the feature visible. |
| `remote_configs` | not profile content | The account's server configuration (the Supabase URL and the anonymous key). It is configuration, not content, and it is not scoped to a profile. |
| `remote_config_cache` | not profile content | A cache of the configuration above. A cache is rebuilt on demand; deleting it costs a fetch and buys nothing. |
| `attachment_cleanup` | not profile content | It is the device-local cleanup outbox for attachment paths whose rows were just deleted. A reset must not wipe it. |
| `profile_cleanup_obligation` | not profile content | It is the journal of the work a profile wipe owes outside the database — the drafts of a deleted profile, which are still in the settings store until the work is done. A reset must not wipe it: wiping the journal would drop the promise that the drafts are still owed. The rows are removed one by one, when the work they describe has been paid. |
| `sync_state` | not profile content | The sync engine's own bookkeeping: the last log sequence number it applied, and whether the first seed is done. Clearing it makes the next pull re-download everything the reset just removed — the reset would undo itself. |
| `sync_shadow` | not profile content | The sync engine's record of what the server is known to hold, keyed by (owner, profile). It is the base the planner diffs against, not content. |
| `sync_outbox` | not profile content | The queue of patches waiting to go to the server. The reset's own repository deletes enqueue there — that is how the server learns the tasks are gone — so clearing the queue after the wipe would discard the patches that make the wipe stick. |
| `sync_dead_letter` | not profile content | The shelf of patches that could not be delivered. Its own documentation says a change the user made must not be destroyed because the system could not deliver it. |
| `profile_incarnations` | not profile content | The local lifetime of a profile row, preserved by a content reset and removed with the profile. |
| `sync_owner_incarnations` | not profile content | The local lifetime of an account’s sync history, rotated only with an account erase. |
| `calendar_sync_state` | not profile content | The calendar provider's incremental cursor — the sync token, and when the provider was last read. It is the engine's bookkeeping about the outside world; clearing it costs a full re-listing of the provider's calendar and buys no isolation. |

### 3. Emptied by consequence — the index tables the reset does not delete

An index is a read model over the table it indexes: every row it returns is a row
of `tasks`, `notes`, `projects` or `tags`. The tables below hold no rows of their
own, and nothing in the application writes to them — Room keeps them in step by
installing triggers on the content table (`room_fts_content_sync_tasks_fts_BEFORE_DELETE`
and its siblings), so the delete that empties `tasks` empties `tasks_fts` with it.

They are profile content all the same: a profile that has just been reset should
not have its words in the index, and a search would find them there.

| Table | Verdict | Why it is profile content | The table whose delete empties it |
|---|---|---|---|
| `tasks_fts` | emptied by consequence | The full-text index of the tasks. A task the reset deleted must not still be findable by its words. | `tasks` |
| `notes_fts` | emptied by consequence | The full-text index of the notes. | `notes` |
| `projects_fts` | emptied by consequence | The full-text index of the projects. | `projects` |
| `tags_fts` | emptied by consequence | The full-text index of the tags. | `tags` |

The link is not a claim: the gate reads it from the Room annotations
(`@Fts4(contentEntity = …)`) and fails when the table named here is not the one
the schema says the index mirrors, or when the mirrored table is not one the
reset deletes. The behaviour — that the index really is empty afterwards — is
measured, not read: `ProfileResetReachesTheWholeProfileTest` counts the rows of
each index table before and after the reset, against real SQLite.

### 4. Unresolved

None. Every table in the schema has a verdict, and every verdict is justified
from the entity definitions and the code that reads and writes it.

A verdict of "unresolved" would be honest where the code does not say what a
table is for. It would also mean the table stays in the database across a reset,
which is a leak — so it is a verdict of last resort, and the gate treats it as
"not wiped" rather than as an excuse.

## Which tables the reset reached before this change

Before it grew, the reset reached five things through four repository calls:
tasks, notes, projects and saved agenda views (and the drafts, which are not in
the database at all). Those four calls also took the rows hanging off them —
the task's tag references, its dependencies and its checklist items, the
project's tag-group links — so eight of the thirty-eight tables were reached,
thirty were not.

Of those thirty, thirteen were profile content a flow can leave behind
without creating a task, and the reset now reaches them: `tags`, `tag_groups`,
`task_reminders`, `project_reminders`, `time_entries`, `saved_searches`,
`attachments`, `attachment_annotations`, `ai_proposal`, `ai_proposal_item`,
`calendar_import_event`, `calendar_sync_task_map` and `google_event_shadow`.
Later additions to the schema (`chat_conversations`, `chat_messages`) are also
profile content and are reached by the same wipe.

The other eleven are the tables a profile reset must not touch, and they are the
second section of this inventory: `profiles`, `llm_usage`, `remote_configs`,
`remote_config_cache`, `attachment_cleanup`, `profile_cleanup_obligation`,
`sync_state`, `sync_shadow`, `sync_outbox`, `sync_dead_letter` and
`calendar_sync_state`. They were not reached before this
change either, and they are not reached now — for the reasons given there.
The two incarnation tables introduced later also survive a content reset.
A profile deletion has a broader transaction that removes the profile row
and its scoped sync history. See the
[profile lifetime ADR](../decisions/2026-12-18-profile-erase-ends-sync-history.md).

The four index tables of the third section came later, with the full-text
search: they are the fourth kind of table, the ones the reset empties without
deleting, because the table they mirror is deleted.

## What the gate checks, and what it does not

`scripts/ci/check-profile-reset-inventory.py` reads three things — the `@Entity`
annotations, the wipe's own list (`ProfileWipePlan`) and this document — and
fails when:

- a table exists in the schema that this document does not name, or names with
  no verdict;
- this document names a table the schema no longer has;
- the code wipes a table this document calls "not profile content", or this
  document calls "wiped" a table the code does not reach;
- a table the code claims to wipe has no profile-scoped `DELETE FROM` in the
  sources, or the delete the plan names is not a call the reset actually makes;
- an index is not accounted for — one this document does not name, one that does
  not mirror the table the list says it mirrors, one whose mirrored table the
  reset does not delete, or one the list deletes directly.

It does **not** check that the deletes do what they claim — that is the JVM
test's job (`ProfileResetReachesTheWholeProfileTest`), which seeds one row in
every table and says what is left afterwards. A gate that read the code and a
test that ran the code are two different kinds of evidence, and neither
substitutes for the other.

## Where the reset lives

| Piece | Where |
|---|---|
| The port | `core/wipe/ContentResetter.kt` |
| The implementation | `application/profile/ProfileContentResetCoordinator.kt` |
| The list of tables | `application/profile/ProfileWipePlan.kt` |
| The entry point | `androidApp/src/debug/kotlin/com/singularity/todo/debug/DebugSeedActivity.kt` — `reset=content` |

## The other reset target

`reset=` names *what* is deleted, and there are two names. `content` is the one
this inventory is about: the rows of the active profile. `backupKey` is the
device key the archives are sealed under — a secret in the platform keystore,
not a row in the database, so no table in the inventory can name it and the
content reset does not reach it.

They are separate targets because their lifetimes differ. The rows belong to
the profile, and a reset empties them between two flows. The device key is
asked for **once per device** — the password wraps it, and from then on the
device seals its own archives — so a flow that has to drive the password dialog
again needs it forgotten first, and nothing else does.

`reset=backupKey` is that switch: the counterpart of `reset=content` for the
one secret the content reset cannot reach. The archives the device already
wrote cannot be opened afterwards — the key was their only copy.
