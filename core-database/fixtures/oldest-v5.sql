-- The rows a user of the oldest supported schema (v5) would have had.
--
-- One file, two tiers: the JVM fixture reads it from the repository, the
-- Android fixture reads the same file from the test APK's assets. A fixture
-- written twice is two answers to "what did the database hold", and only one
-- of them gets updated when the answer changes.
--
-- The format is one statement per line, each ending with a semicolon. Lines
-- that start with `--` are comments. The statements are plain INSERTs, so the
-- columns they name are exactly the columns the v5 export declares.
INSERT INTO projects (id, user_id, name, color, created_at, updated_at, is_default, is_deleted, sort_order, is_notebook, server_version, sync_status) VALUES ('p1', 'u1', 'Home', 3, 1000, 1000, 1, 0, 0, 0, 0, 'LOCAL_ONLY');
INSERT INTO tasks (id, title, description, priority, kind, project_id, due_date, completed_at, someday, archived_at, is_pinned, created_at, updated_at, user_id, server_version, sync_status, device_id, hlc) VALUES ('t1', 'Pay the rent', 'March rent', 'High', 'Task', 'p1', '2026-03-01', NULL, 0, NULL, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY', 'device-1', 'hlc-1');
INSERT INTO tasks (id, title, description, priority, kind, project_id, due_date, completed_at, someday, archived_at, is_pinned, created_at, updated_at, user_id, server_version, sync_status, device_id, hlc) VALUES ('t2', 'Buy milk', NULL, 'None', 'Task', NULL, NULL, NULL, 0, NULL, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY', 'device-1', 'hlc-2');
INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, server_version, sync_status) VALUES ('g1', 'u1', 'Errands', 1, 1000, 1000, 0, 0, 'LOCAL_ONLY');
INSERT INTO tags (id, user_id, name, color, created_at, updated_at, sort_order, server_version, sync_status) VALUES ('g2', 'u1', 'Bills', 2, 1000, 1000, 0, 0, 'LOCAL_ONLY');
INSERT INTO task_tags (task_id, tag_id) VALUES ('t1', 'g2');
INSERT INTO task_tags (task_id, tag_id) VALUES ('t2', 'g1');
INSERT INTO notes (id, user_id, title, body_markdown, body_html, is_folder, parent_note_id, created_at, updated_at, deleted_at, archived_at, server_version, sync_status) VALUES ('n1', 'u1', 'Rent note', 'March rent', NULL, 0, NULL, 1000, 1000, NULL, NULL, 0, 'LOCAL_ONLY');
INSERT INTO checklist_items (id, task_id, title, is_completed, sort_order, created_at, updated_at) VALUES ('c1', 't1', 'Pay the bank', 0, 0, 1000, 1000);
INSERT INTO task_reminders (id, task_id, user_id, type, offset_minutes, fire_at, recurring_pattern, created_at, updated_at) VALUES ('r1', 't1', 'u1', 'OFFSET', 30, 2000, NULL, 1000, 1000);
INSERT INTO attachments (id, task_id, user_id, type, url, title, local_path, remote_url, file_size_bytes, mime_type, checksum, sync_status, created_at, updated_at, deleted_at, server_version, hlc) VALUES ('a1', 't1', 'u1', 'IMAGE', NULL, 'Receipt', '/tmp/receipt.png', NULL, 1024, 'image/png', 'abc', 'LOCAL_ONLY', 1000, 1000, NULL, 0, 'hlc-a1');
INSERT INTO sync_outbox (patch_id, entity_id, entity_type, payload, created_at, attempts, last_error) VALUES ('o1', 't1', 'TASK', '{}', 1000, 0, NULL);
