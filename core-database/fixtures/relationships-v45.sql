-- The rows a user of the relationship schema (v45) would have had.
--
-- One file, two tiers: the JVM fixture reads it from the repository, the
-- Android fixture reads the same file from the test APK's assets. A fixture
-- written twice is two answers to "what did the database hold", and only one
-- of them gets updated when the answer changes.
--
-- This is the second fixture, at the version that has what the oldest one
-- does not: the task dependencies, the profiles, the attachment metadata and
-- the note that points at a task. It crosses the step that rebuilds the
-- `tasks` table (Migration45To46), which is where a link to a task can be
-- lost — the table is dropped and recreated, and the note that points at a
-- task loses that point when the foreign key fires.
--
-- The format is one statement per line, each ending with a semicolon. Lines
-- that start with `--` are comments. The statements are plain INSERTs, so the
-- columns they name are exactly the columns the v45 export declares.
INSERT INTO tasks (id, title, priority, kind, someday, is_pinned, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t1', 'A kangaroo walks by', 'None', 'Task', 0, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, priority, kind, someday, is_pinned, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t2', 'Second task', 'None', 'Task', 0, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY');
INSERT INTO notes (id, user_id, title, body_markdown, is_folder, kind, is_pinned, sort_order, word_count, char_count, outgoing_links, task_id, created_at, updated_at, server_version, sync_status) VALUES ('n1', 'u1', 'About the kangaroo', 'A note', 0, 'Plain', 0, 0, 2, 15, '["task://t1"]', 't1', 1000, 1000, 0, 'LOCAL_ONLY');
INSERT INTO task_dependencies (task_id, depends_on_task_id, verb) VALUES ('t1', 't2', 'BLOCKS');
INSERT INTO profiles (id, name, emoji, color_idx, is_default, created_at, updated_at, user_id) VALUES ('pr1', 'Work', '💼', 0, 1, 1000, 1000, 'u1');
INSERT INTO sync_state (owner_id, profile_id, last_lsn, last_successful_sync_at, device_id, auto_sync_enabled, scheduled_interval_minutes, enabled_triggers) VALUES ('u1', 'pr1', 42, 1500, 'device-1', 1, 15, '["manual"]');
INSERT INTO attachments (id, task_id, user_id, type, title, file_size_bytes, sync_status, created_at, updated_at, server_version) VALUES ('a1', 't1', 'u1', 'IMAGE', 'Receipt', 1024, 'LOCAL_ONLY', 1000, 1000, 0);
INSERT INTO attachment_annotations (id, attachment_id, user_id, range_start, range_end, quote, note, sync_status, created_at, updated_at, server_version) VALUES ('an1', 'a1', 'u1', 0, 10, 'Receipt', '', 'LOCAL_ONLY', 1000, 1000, 0);
