package com.singularity.todo.core.database

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** One scenario: the rows to plant, and the values that must hold afterwards. */
private data class Scenario(
    val from: Int,
    val to: Int,
    val name: String,
    val seed: List<MigrationSeed>,
    val expect: List<MigrationExpect>,
)

private val SCENARIOS: List<Scenario> = listOf(
    Scenario(
        from = 31,
        to = 32,
        name = "task_id is backfilled into target_id",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO ai_proposal (id, user_id, source, status, target_kind, created_at, updated_at, " +
                    "server_version, sync_status) VALUES ('p1', 'u1', 'A', 'PENDING', 'TASK', 1, 1, 1, 'PENDING')",
            ),
            MigrationSeed.Sql(
                "UPDATE ai_proposal SET task_id = 't-1' WHERE id = 'p1'",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT target_id FROM ai_proposal WHERE id = 'p1'",
                equals = "t-1",
            ),
        ),
    ),
    Scenario(
        from = 31,
        to = 32,
        name = "a proposal that already has a target keeps it",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO ai_proposal (id, user_id, source, status, target_kind, target_id, created_at, " +
                    "updated_at, server_version, sync_status) VALUES ('p2', 'u1', 'A', 'PENDING', 'TASK', 'y-1', 1, " +
                    "1, 1, 'PENDING')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT target_id FROM ai_proposal WHERE id = 'p2'",
                equals = "y-1",
            ),
        ),
    ),
    Scenario(
        from = 31,
        to = 32,
        name = "a proposal with neither target is deleted",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO ai_proposal (id, user_id, source, status, target_kind, created_at, updated_at, " +
                    "server_version, sync_status) VALUES ('p3', 'u1', 'A', 'PENDING', 'TASK', 1, 1, 1, 'PENDING')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM ai_proposal WHERE id = 'p3'",
                equals = "0",
            ),
        ),
    ),
    Scenario(
        from = 31,
        to = 32,
        name = "the notes survive the rebuild",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, created_at, updated_at, server_version, " +
                    "sync_status) VALUES ('n1', 'u1', 'hello', 0, 1, 1, 1, 'PENDING')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT title FROM notes WHERE id = 'n1'",
                equals = "hello",
            ),
        ),
    ),
    Scenario(
        from = 37,
        to = 38,
        name = "a queued patch that cannot be attributed is dropped",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, entity_id, entity_type, payload, created_at, attempts) " +
                    "VALUES ('o1', 't1', 'TASK', '{}', 1000, 0)",
            ),
            MigrationSeed.Sql(
                "INSERT INTO sync_dead_letter (patch_id, entity_id, entity_type, payload, created_at, " +
                    "failed_at, attempts) VALUES ('d1', 't1', 'TASK', '{}', 1000, 1100, 3)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_outbox",
                equals = "0",
            ),
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_dead_letter",
                equals = "0",
            ),
        ),
    ),
    Scenario(
        from = 37,
        to = 38,
        name = "the owner's own rows are untouched by the step",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tasks",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT title FROM tasks WHERE id = 't1'",
                equals = "Pay the rent",
            ),
        ),
    ),
    Scenario(
        from = 38,
        to = 39,
        name = "a profile that predates the owner column keeps its row and has no owner",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO profiles (id, name, emoji, color_idx, is_default, created_at, updated_at) VALUES " +
                    "('pr1', 'Work', '💼', 0, 1, 1000, 1000)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM profiles WHERE id = 'pr1'",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT name FROM profiles WHERE id = 'pr1'",
                equals = "Work",
            ),
            MigrationExpect(
                sql = "SELECT user_id FROM profiles WHERE id = 'pr1'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 42,
        to = 43,
        name = "the full-text index is filled with the rows that were already on disk",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tasks_fts WHERE tasks_fts MATCH 'rent'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 42,
        to = 43,
        name = "a row that predates the index is still found by its title",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tasks_fts WHERE tasks_fts MATCH 'pay'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 42,
        to = 43,
        name = "the index over the notes is filled with the notes that were already on disk",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, word_count, char_count, created_at, " +
                    "updated_at, server_version, sync_status) VALUES ('n1', 'u1', 'A note about the kangaroo', 0, " +
                    "5, 27, 1000, 1000, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM notes_fts WHERE notes_fts MATCH 'kangaroo'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 42,
        to = 43,
        name = "the index over the projects is filled with the projects that were already on disk",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO projects (id, user_id, name, color, created_at, updated_at, is_default, " +
                    "is_deleted, sort_order, server_version, sync_status) VALUES ('p1', 'u1', 'Kitchen renovation', " +
                    "0, 1000, 1000, 0, 0, 0, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM projects_fts WHERE projects_fts MATCH 'renovation'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 42,
        to = 43,
        name = "the index over the tags is filled with the tags that were already on disk",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, " +
                    "server_version, sync_status) VALUES ('g1', 'u1', 'Errands', 0, 1000, 1000, 0, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tags_fts WHERE tags_fts MATCH 'errands'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 44,
        to = 45,
        name = "a note that links to a task points at it",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(),
            ),
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, outgoing_links, created_at, updated_at, " +
                    "server_version, sync_status) VALUES ('n1', 'u1', 'Note n1', 0, '[\"task://t1\"]', 1000, 1000, " +
                    "0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT task_id FROM notes WHERE id = 'n1'",
                equals = "t1",
            ),
        ),
    ),
    Scenario(
        from = 44,
        to = 45,
        name = "a note that already pointed at a task keeps that task",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(),
            ),
            MigrationSeed.LegacyTask(
                id = "t2",
                columns = mapOf(),
            ),
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, outgoing_links, task_id, created_at, " +
                    "updated_at, server_version, sync_status) VALUES ('n2', 'u1', 'Note n2', 0, '[\"task://t2\"]', " +
                    "'t1', 1000, 1000, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT task_id FROM notes WHERE id = 'n2'",
                equals = "t1",
            ),
        ),
    ),
    Scenario(
        from = 44,
        to = 45,
        name = "a link the grammar rejects is gone and a link it accepts stays",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t3",
                columns = mapOf(
                    "outgoing_links" to "[\"note://n1\",\"task://bad id\"]",
                ),
            ),
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, outgoing_links, created_at, updated_at, " +
                    "server_version, sync_status) VALUES ('n3', 'u1', 'Note n3', 0, '[\"task://not a valid " +
                    "id\",\"note://n1\"]', 1000, 1000, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT outgoing_links FROM notes WHERE id = 'n3'",
                equals = "[\"note://n1\"]",
            ),
            MigrationExpect(
                sql = "SELECT outgoing_links FROM tasks WHERE id = 't3'",
                equals = "[\"note://n1\"]",
            ),
        ),
    ),
    Scenario(
        from = 44,
        to = 45,
        name = "a note without links has no task",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO notes (id, user_id, title, is_folder, outgoing_links, created_at, updated_at, " +
                    "server_version, sync_status) VALUES ('n4', 'u1', 'Note n4', 0, '[]', 1000, 1000, 0, " +
                    "'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT task_id FROM notes WHERE id = 'n4'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 45,
        to = 46,
        name = "a task that predates the column belongs to no series yet",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT title FROM tasks WHERE id = 't1'",
                equals = "Pay the rent",
            ),
            MigrationExpect(
                sql = "SELECT series_id FROM tasks WHERE id = 't1'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 46,
        to = 47,
        name = "a task that predates the column starts open",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT title FROM tasks WHERE id = 't1'",
                equals = "Pay the rent",
            ),
            MigrationExpect(
                sql = "SELECT workflow_state FROM tasks WHERE id = 't1'",
                equals = "Open",
            ),
        ),
    ),
    Scenario(
        from = 47,
        to = 48,
        name = "a tag that differs only in case and padding is merged into the first one",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
            MigrationSeed.Sql(
                "INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, " +
                    "server_version, sync_status) VALUES ('g1', 'u1', 'Errands', 1, 1000, 1000, 0, 0, 'LOCAL_ONLY')",
            ),
            MigrationSeed.Sql(
                "INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, " +
                    "server_version, sync_status) VALUES ('g2', 'u1', '  errands  ', 2, 1000, 1000, 1, 0, " +
                    "'LOCAL_ONLY')",
            ),
            MigrationSeed.Sql(
                "INSERT INTO task_tags (task_id, tag_id) VALUES ('t1', 'g2')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tags",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT name_normalized FROM tags WHERE id = 'g1'",
                equals = "errands",
            ),
            MigrationExpect(
                sql = "SELECT tag_id FROM task_tags WHERE task_id = 't1'",
                equals = "g1",
            ),
        ),
    ),
    Scenario(
        from = 47,
        to = 48,
        name = "a tag of another owner is not merged into this one",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, " +
                    "server_version, sync_status) VALUES ('g1', 'u1', 'Errands', 1, 1000, 1000, 0, 0, 'LOCAL_ONLY')",
            ),
            MigrationSeed.Sql(
                "INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, " +
                    "server_version, sync_status) VALUES ('g2', 'u2', 'Errands', 2, 1000, 1000, 1, 0, 'LOCAL_ONLY')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tags",
                equals = "2",
            ),
        ),
    ),
    Scenario(
        from = 48,
        to = 49,
        name = "a queued patch gains an empty profile and stays queued",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, owner_id, entity_id, entity_type, payload, created_at, " +
                    "attempts, next_attempt_at) VALUES ('o1', 'u1', 't1', 'TASK', '{\"title\":\"Pay the rent\"}', " +
                    "1000, 0, 2000)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_outbox",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT profile_id FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "",
            ),
            MigrationExpect(
                sql = "SELECT payload FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "{\"title\":\"Pay the rent\"}",
            ),
            MigrationExpect(
                sql = "SELECT next_attempt_at FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "2000",
            ),
        ),
    ),
    Scenario(
        from = 49,
        to = 50,
        name = "a queued patch stays queued with the values it had",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, owner_id, profile_id, entity_id, entity_type, payload, " +
                    "created_at, attempts) VALUES ('o1', 'u1', 'p1', 't1', 'TASK', '{}', 1000, 0)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_outbox",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT owner_id FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "u1",
            ),
            MigrationExpect(
                sql = "SELECT payload FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "{}",
            ),
        ),
    ),
    Scenario(
        from = 49,
        to = 50,
        name = "the queue is drained through the index the step creates",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, owner_id, profile_id, entity_id, entity_type, payload, " +
                    "created_at, attempts) VALUES ('o1', 'u1', 'p1', 't1', 'TASK', '{}', 1000, 0)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = " +
                    "'index_sync_outbox_owner_id_profile_id_next_attempt_at_created_at'",
                equals = "1",
            ),
        ),
    ),
    Scenario(
        from = 51,
        to = 52,
        name = "a queued patch is not claimed and stays queued",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, owner_id, profile_id, entity_id, entity_type, payload, " +
                    "created_at, attempts) VALUES ('o1', 'u1', 'p1', 't1', 'TASK', '{}', 1000, 0)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_outbox",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT claim_token FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 52,
        to = 53,
        name = "the claim timestamp is gone and the queued patch is not",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO sync_outbox (patch_id, owner_id, profile_id, entity_id, entity_type, payload, " +
                    "created_at, attempts, claimed_at) VALUES ('o1', 'u1', 'p1', 't1', 'TASK', '{}', 1000, 0, 1234)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM pragma_table_info('sync_outbox') WHERE name = 'claimed_at'",
                equals = "0",
            ),
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_outbox",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT payload FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "{}",
            ),
            MigrationExpect(
                sql = "SELECT owner_id FROM sync_outbox WHERE patch_id = 'o1'",
                equals = "u1",
            ),
        ),
    ),
    Scenario(
        from = 53,
        to = 54,
        name = "a legacy description survives and gains no rich column",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t-legacy",
                columns = mapOf(
                    "description" to "<b>not bold</b> & 2 < 3",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT description FROM tasks WHERE id = 't-legacy'",
                equals = "<b>not bold</b> & 2 < 3",
            ),
            MigrationExpect(
                sql = "SELECT description_html FROM tasks WHERE id = 't-legacy'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 53,
        to = 54,
        name = "a task with no description gains a null rich column",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t-empty",
                columns = mapOf(),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT description_html FROM tasks WHERE id = 't-empty'",
                equals = "null",
            ),
        ),
    ),
    Scenario(
        from = 54,
        to = 55,
        name = "a task that predates the order keeps its rows and starts at zero",
        seed = listOf(
            MigrationSeed.LegacyTask(
                id = "t1",
                columns = mapOf(
                    "title" to "Pay the rent",
                ),
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM tasks",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT title FROM tasks WHERE id = 't1'",
                equals = "Pay the rent",
            ),
            MigrationExpect(
                sql = "SELECT sort_order FROM tasks WHERE id = 't1'",
                equals = "0",
            ),
        ),
    ),
    Scenario(
        from = 56,
        to = 57,
        name = "a shadow keeps its ancestor, its task and its calendar",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO google_event_shadow (user_id, event_id, task_id, calendar_id, etag, base_json, " +
                    "remote_updated_at, cancelled_at, last_synced_at) VALUES ('u1', 'e1', 't1', 'work', 'etag-1', " +
                    "'{\"title\":\"Old\"}', 111, NULL, 222)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM google_event_shadow",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT calendar_id FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "work",
            ),
            MigrationExpect(
                sql = "SELECT task_id FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "t1",
            ),
            MigrationExpect(
                sql = "SELECT etag FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "etag-1",
            ),
            MigrationExpect(
                sql = "SELECT base_json FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "{\"title\":\"Old\"}",
            ),
            MigrationExpect(
                sql = "SELECT remote_updated_at FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "111",
            ),
            MigrationExpect(
                sql = "SELECT last_synced_at FROM google_event_shadow WHERE event_id = 'e1'",
                equals = "222",
            ),
        ),
    ),
    Scenario(
        from = 56,
        to = 57,
        name = "a cancelled event keeps its tombstone",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO google_event_shadow (user_id, event_id, task_id, calendar_id, etag, base_json, " +
                    "remote_updated_at, cancelled_at, last_synced_at) VALUES ('u1', 'e2', 't2', 'personal', " +
                    "'etag-2', '{}', 333, 444, 555)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT cancelled_at FROM google_event_shadow WHERE event_id = 'e2'",
                equals = "444",
            ),
            MigrationExpect(
                sql = "SELECT calendar_id FROM google_event_shadow WHERE event_id = 'e2'",
                equals = "personal",
            ),
        ),
    ),
    Scenario(
        from = 56,
        to = 57,
        name = "an offered event keeps its title, its calendar and its task",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO calendar_import_event (user_id, event_id, calendar_id, title, description, " +
                    "location, starts_at, ends_at, all_day, recurrence_rule, etag, last_synced_at, imported_at, " +
                    "task_id, conflicted_field) VALUES ('u1', 'e3', 'work', 'Dentist', NULL, 'Clinic', 1000, 2000, " +
                    "0, NULL, 'etag-3', 10, 20, 't3', NULL)",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM calendar_import_event",
                equals = "1",
            ),
            MigrationExpect(
                sql = "SELECT title FROM calendar_import_event WHERE event_id = 'e3'",
                equals = "Dentist",
            ),
            MigrationExpect(
                sql = "SELECT calendar_id FROM calendar_import_event WHERE event_id = 'e3'",
                equals = "work",
            ),
            MigrationExpect(
                sql = "SELECT task_id FROM calendar_import_event WHERE event_id = 'e3'",
                equals = "t3",
            ),
            MigrationExpect(
                sql = "SELECT all_day FROM calendar_import_event WHERE event_id = 'e3'",
                equals = "0",
            ),
            MigrationExpect(
                sql = "SELECT starts_at FROM calendar_import_event WHERE event_id = 'e3'",
                equals = "1000",
            ),
        ),
    ),
    Scenario(
        from = 60,
        to = 61,
        name = "live profiles acquire distinct incarnations and retain their identity",
        seed = listOf(
            MigrationSeed.Sql(
                "INSERT INTO profiles (id,name,emoji,color_idx,is_default,created_at,updated_at,user_id) VALUES " +
                    "('p1','Work','',0,0,1,1,'owner'), ('p2','Home','',0,0,1,1,'owner')",
            ),
            MigrationSeed.Sql(
                "INSERT INTO sync_state " +
                    "(owner_id,profile_id,last_lsn,auto_sync_enabled,scheduled_interval_minutes,enabled_triggers) " +
                    "VALUES ('owner','p1',42,1,30,'')",
            ),
        ),
        expect = listOf(
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM profiles WHERE user_id = 'owner'",
                equals = "2",
            ),
            MigrationExpect(
                sql = "SELECT COUNT(DISTINCT token) FROM profile_incarnations WHERE profile_id IN ('p1','p2') AND " +
                    "length(token) = 32 AND legacy_cursor_allowed = 1",
                equals = "2",
            ),
            MigrationExpect(
                sql = "SELECT last_lsn FROM sync_state WHERE owner_id = 'owner' AND profile_id = 'p1'",
                equals = "42",
            ),
            MigrationExpect(
                sql = "SELECT COUNT(*) FROM sync_owner_incarnations",
                equals = "0",
            ),
        ),
    ),
)

/**
 * The semantics of the migrations, generated from the scenario files.
 *
 * GENERATED FILE — do not edit. The scenarios live in the YAML files under
 * `shared/src/jvmTest/resources/migrations`, and this file is what
 * `python3 scripts/check-room-schema-integrity.py --write` writes from them.
 * Edit the scenario, not this.
 *
 * The round-trip test proves the schema. This proves the meaning: a row planted
 * before the migration, and a value that must hold after it.
 *
 * The scenarios themselves are a file-level table, not a companion of the
 * class: the class is a test, and a table that grows with every migration has
 * no business being inside it.
 */
@Tag("slow")
@Tag("slow:migration")
class GeneratedMigrationScenarioTest {

    @ParameterizedTest(name = "v{0} to v{1} - {2}")
    @MethodSource("scenarios")
    fun `the migration keeps its promise`(
        from: Int,
        to: Int,
        name: String,
        seed: List<MigrationSeed>,
        expect: List<MigrationExpect>,
    ) = runTest {
        runMigrationScenario(from, to, name, seed, expect)
    }

    companion object {
        @JvmStatic
        fun scenarios(): List<Arguments> = SCENARIOS.map {
            Arguments.of(it.from, it.to, it.name, it.seed, it.expect)
        }
    }
}
