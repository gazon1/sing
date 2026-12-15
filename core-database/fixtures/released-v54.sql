-- The rows a user of the last released schema (v54) would have had.
--
-- One file, two tiers: the JVM fixture reads it from the repository, the
-- Android fixture reads the same file from the test APK's assets. A fixture
-- written twice is two answers to "what did the database hold", and only one
-- of them gets updated when the answer changes.
--
-- This is the fixture of the *previous release* — v54 is the schema the
-- shipped v0.2.2 wrote, and the chain from there to the head is what a user
-- meets when they install a newer build over an existing installation. The
-- other two fixtures answer older questions: the oldest version the chain can
-- carry, and the version whose links the rebuild of the `tasks` table can lose.
--
-- The profile is a representative one: a task in a project that hangs under
-- another project, a subtask under that task, a finished task, a deferred
-- task, a tag on a task, a dependency between two tasks, a note that points at
-- both the task and the project, a note inside a note, a reminder, a checklist
-- row, a saved search, an agenda view with a definition of its own, a time
-- entry and an attachment whose row names the bytes of a file the app owns.
--
-- The profile is planted as an ordinary one: a fixture that claimed the default
-- profile would take the default away from the profile the app itself created.
--
-- The format is one statement per line, each ending with a semicolon. Lines
-- that start with `--` are comments. The statements are plain INSERTs, so the
-- columns they name are exactly the columns the v54 export declares.
INSERT INTO profiles (id, name, emoji, color_idx, is_default, created_at, updated_at, user_id) VALUES ('pr1', 'Work', '💼', 0, 0, 1000, 1000, 'u1');
INSERT INTO projects (id, user_id, name, color, icon, description, created_at, updated_at, is_default, is_deleted, sort_order, server_version, sync_status) VALUES ('p0', 'u1', 'House', 0, '🏠', 'Everything at home', 1000, 1000, 0, 0, 0, 0, 'LOCAL_ONLY');
INSERT INTO projects (id, user_id, name, color, icon, description, created_at, updated_at, is_default, is_deleted, sort_order, parent_id, server_version, sync_status) VALUES ('p1', 'u1', 'Kitchen', 1, '🍳', 'The room we rebuilt', 1000, 1000, 0, 0, 1, 'p0', 0, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, description, priority, kind, project_id, parent_task_id, due_date, due_time, start_date, start_time, end_date, accent_color, emoji, estimate_minutes, completed_at, someday, is_pinned, recurrence_rule, workflow_state, outgoing_links, ai_suppressed_tag_ids, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t1', 'Pay the rent', 'The rent of the kitchen', 'High', 'Task', 'p1', NULL, '2026-12-20', '18:00', '2026-12-18', NULL, NULL, 0, NULL, 30, NULL, 0, 1, NULL, 'Open', '[]', '[]', 1000, 1000, 'u1', 0, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, description, priority, kind, project_id, parent_task_id, due_date, due_time, start_date, start_time, end_date, accent_color, emoji, estimate_minutes, completed_at, someday, is_pinned, recurrence_rule, workflow_state, outgoing_links, ai_suppressed_tag_ids, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t2', 'Call the plumber', 'A subtask of the rent', 'Medium', 'Task', 'p1', 't1', '2026-12-19', NULL, NULL, NULL, NULL, 0, NULL, 10, NULL, 0, 0, NULL, 'InProgress', '[]', '[]', 1000, 1000, 'u1', 0, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, description, priority, kind, project_id, parent_task_id, due_date, due_time, start_date, start_time, end_date, accent_color, emoji, estimate_minutes, completed_at, someday, is_pinned, recurrence_rule, workflow_state, outgoing_links, ai_suppressed_tag_ids, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t3', 'Buy the tiles', 'Already done', 'Urgent', 'Task', 'p1', NULL, '2026-12-01', NULL, NULL, NULL, NULL, 0, NULL, NULL, 1500, 0, 0, NULL, 'Open', '[]', '[]', 1000, 1500, 'u1', 1, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, description, priority, kind, project_id, parent_task_id, due_date, due_time, start_date, start_time, end_date, accent_color, emoji, estimate_minutes, completed_at, someday, is_pinned, recurrence_rule, workflow_state, outgoing_links, ai_suppressed_tag_ids, created_at, updated_at, user_id, server_version, sync_status) VALUES ('t4', 'Someday idea', 'Deferred on purpose', 'None', 'Task', NULL, NULL, NULL, NULL, NULL, NULL, NULL, 0, NULL, NULL, NULL, 1, 0, NULL, 'Open', '[]', '[]', 1000, 1000, 'u1', 0, 'LOCAL_ONLY');
INSERT INTO tags (id, user_id, name, name_normalized, color, created_at, updated_at, sort_order, server_version, sync_status) VALUES ('g1', 'u1', 'Errands', 'errands', 2, 1000, 1000, 0, 0, 'LOCAL_ONLY');
INSERT INTO task_tags (task_id, tag_id) VALUES ('t1', 'g1');
INSERT INTO task_dependencies (task_id, depends_on_task_id, verb) VALUES ('t3', 't1', 'BLOCKS');
INSERT INTO notes (id, user_id, title, body_markdown, is_folder, kind, parent_note_id, is_pinned, sort_order, word_count, char_count, outgoing_links, task_id, project_id, created_at, updated_at, server_version, sync_status) VALUES ('n1', 'u1', 'Kitchen plan', 'A note about the kitchen', 0, 'Plain', NULL, 1, 0, 5, 21, '["task://t1"]', 't1', 'p1', 1000, 1000, 0, 'LOCAL_ONLY');
INSERT INTO notes (id, user_id, title, body_markdown, is_folder, kind, parent_note_id, is_pinned, sort_order, word_count, char_count, outgoing_links, task_id, project_id, created_at, updated_at, server_version, sync_status) VALUES ('n2', 'u1', 'Nested detail', 'A note inside a note', 0, 'Plain', 'n1', 0, 1, 5, 21, '[]', NULL, NULL, 1000, 1000, 0, 'LOCAL_ONLY');
INSERT INTO task_reminders (id, task_id, user_id, type, offset_minutes, fire_at, created_at, updated_at) VALUES ('r1', 't1', 'u1', 'gentle', 30, 1760000000000, 1000, 1000);
INSERT INTO checklist_items (id, task_id, title, is_completed, sort_order, created_at, updated_at, row_version) VALUES ('c1', 't1', 'Ask the landlord', 0, 0, 1000, 1000, 1);
INSERT INTO saved_searches (id, user_id, name, query_string, created_at, updated_at) VALUES ('s1', 'u1', 'Rent', 'rent', 1000, 1000);
INSERT INTO agenda_views (id, user_id, name, sections_json, created_at, updated_at) VALUES ('av1', 'u1', 'My day', '{"title":"My day","sections":[]}', 1000, 1000);
INSERT INTO time_entries (id, task_id, user_id, started_at, ended_at, kind, source, created_at, updated_at, server_version, sync_status) VALUES ('te1', 't1', 'u1', 1000, 1600, 'Work', 'Manual', 1000, 1000, 0, 'LOCAL_ONLY');
INSERT INTO attachments (id, task_id, user_id, type, url, title, local_path, remote_url, file_size_bytes, mime_type, checksum, sync_status, created_at, updated_at, server_version) VALUES ('a1', 't1', 'u1', 'File', NULL, 'receipt.pdf', NULL, NULL, 13, 'application/pdf', NULL, 'Pending', 1000, 1000, 0);
