-- Regression test for the profile snapshot's boundary.
--
-- Three facts the client depends on and cannot check on its own:
--
-- 1. The profile snapshot states the position it was taken at. 'boundaryLsn' is
--    the account's newest event at the moment the snapshot is read, so the client
--    can tell which of the feed's events the snapshot already carries and skip
--    them. Without the boundary the client applies an older profile document on
--    top of the snapshot's newer one, and the cursor makes that permanent.
--
-- 2. The boundary is a commit watermark, not a number. 'sync_events.lsn' comes
--    from a sequence, and a sequence numbers calls and not commits, so 'max(lsn)'
--    is only a statement about what has been committed if the writes of an
--    account are serialized with the reads of that account's snapshot. Part 2 of
--    this file checks that they are, with connections of its own: the defect is a
--    race between transactions, and a race cannot be written with two statements
--    in one transaction.
--
-- 3. The capability filter loses nothing on the server. A client that cannot
--    read a type does not receive its events and its cursor moves past them, but
--    the rows stay in 'sync_events': a client that later understands the type
--    reads the same events from the same position. The page window advances over
--    the filtered rows so an unsupported type cannot pin the cursor.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -f infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql
--
-- The migrations are applied first and committed: the scenarios of part 2 need
-- connections of their own, and a connection cannot see a schema that is still
-- being created in another transaction. Part 1 runs in a transaction and is
-- rolled back; part 2 commits, because that is the only way its connections can
-- see its rows, and it deletes the accounts it used at the end.
--
-- The connection string of those connections is a variable, because the local
-- stack decides it. The default is the Supabase image's shape:
--
--   psql ... -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres'

\set ON_ERROR_STOP on

-- Standalone runs can bootstrap their original schema. The CI gate has
-- already applied the complete migration chain with the Supabase CLI.
\if :{?migrated}
\else
\i infra/supabase/migrations/2026-10-07-sync_schema.sql
\i infra/supabase/migrations/2026-12-16-sync_profile_documents.sql
\i infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot2-boundary.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot3-owner-lock.sql
-- The rest of the chain, so that this file leaves the database the way the
-- server's migrations leave it. The file above re-creates `sync_batch_apply`,
-- and the migrations that follow it re-create the function again: the
-- compatibility migration drops the owner lock, and the tombstone migration
-- restores it and adds the refusal. A file that stopped at the owner lock
-- would leave a database whose push path is older than the repository's.
\i infra/supabase/migrations/2026-12-18-sync-protocol-compatibility.sql
\i infra/supabase/migrations/2026-12-21-profile-tombstone-refusal.sql
\i infra/supabase/migrations/2026-12-21-sync-protocol-policy-acl.sql
\endif

create or replace function pg_temp.assert_eq(
    p_label    text,
    p_actual   anyelement,
    p_expected anyelement
) returns void
language plpgsql
as $$
begin
    if p_actual is distinct from p_expected then
        raise exception 'snapshot boundary regression FAIL %: got %, expected %',
            p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

-- ═══ 1. What the snapshot says ═══

begin;

insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values (
    '44444444-4444-4444-4444-444444444444', 'authenticated', 'authenticated',
    'snapshot-boundary-test@example.com', '',
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

-- The account's feed: a profile event, a task event, and a second profile event
-- that is the newest thing the account has written.
insert into sync_events (owner_id, profile_id, entity_type, entity_id, event_type, protocol_version, data, server_ts)
values
('44444444-4444-4444-4444-444444444444', '', 'profile', 'p-live', 'updated', 1, '{"name":"Work"}'::jsonb, 1),
('44444444-4444-4444-4444-444444444444', 'prof-1', 'task', 't-1', 'updated', 1, '{"title":"A task"}'::jsonb, 2),
('44444444-4444-4444-4444-444444444444', '', 'profile', 'p-gone', 'deleted', 1, '{}'::jsonb, 3);

-- The account's profile rows: one live, one tombstoned.
insert into sync_profiles (id, owner_id, profile_id, doc, deleted_at, updated_at, server_version)
values
('p-live', '44444444-4444-4444-4444-444444444444', '', '{"name":"Work"}'::jsonb, null, 1, 1),
('p-gone', '44444444-4444-4444-4444-444444444444', '', '{"name":"Gone"}'::jsonb, 1760000000000, 1, 1);

do $$
declare
    v_owner uuid := '44444444-4444-4444-4444-444444444444';
    v_snapshot jsonb;
    v_profile jsonb;
    v_max_lsn bigint;
    v_legacy jsonb;
    v_current jsonb;
    v_legacy_lsn bigint;
    v_current_lsn bigint;
begin
    -- The table is read as the owner of the database: 'authenticated' has no
    -- direct access to sync_events, only through the RPCs.
    select max(lsn) into v_max_lsn from sync_events where owner_id = v_owner;

    -- From here on the session is the account itself, so the RPCs answer for it.
    -- Both spellings of the subject: 'request.jwt.claim.sub' is what auth.uid()
    -- reads in the older image, 'request.jwt.claims' is what it reads in the newer
    -- one. Setting both makes the file run against either.
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    -- The snapshot states the account's newest event, and carries both the live
    -- profile and the tombstone.
    v_snapshot := sync_profile_snapshot();
    perform pg_temp.assert_eq('boundary is the newest event', v_snapshot ->> 'boundaryLsn', v_max_lsn::text);
    perform pg_temp.assert_eq('two profile rows', jsonb_array_length(v_snapshot -> 'profiles'), 2);

    select p into v_profile from jsonb_array_elements(v_snapshot -> 'profiles') p where p ->> 'id' = 'p-live';
    perform pg_temp.assert_eq('live profile name', v_profile ->> 'name', 'Work');

    select p into v_profile from jsonb_array_elements(v_snapshot -> 'profiles') p where p ->> 'id' = 'p-gone';
    perform pg_temp.assert_eq('tombstone is present', (v_profile ->> 'deletedAt') is not null, true);

    -- The capability filter: a legacy client does not receive the profile events,
    -- and its page window moves past them so the type cannot pin the cursor.
    v_legacy := sync_events_since(0, 10, '', '["note","project","tag","tag_group","task","time_entry"]'::jsonb);
    perform pg_temp.assert_eq('legacy window advances', (v_legacy ->> 'nextLsn')::bigint, v_max_lsn);
    perform pg_temp.assert_eq('legacy page has no profile event',
        jsonb_array_length(v_legacy -> 'events'), 1);

    -- Nothing is lost on the server: the same events are there for a client that
    -- does understand the type, read from the same position.
    v_current := sync_events_since(0, 10, '',
        '["note","profile","project","tag","tag_group","task","time_entry"]'::jsonb);
    perform pg_temp.assert_eq('current page has every event',
        jsonb_array_length(v_current -> 'events'), 3);

    select (e ->> 'serverLsn')::bigint into v_legacy_lsn
    from jsonb_array_elements(v_legacy -> 'events') e;
    select (e ->> 'serverLsn')::bigint into v_current_lsn
    from jsonb_array_elements(v_current -> 'events') e
    where e ->> 'entityType' = 'profile'
    order by (e ->> 'serverLsn')::bigint desc
    limit 1;

    perform pg_temp.assert_eq('the filtered profile event is the newest one', v_current_lsn, v_max_lsn);
    perform pg_temp.assert_eq('the legacy page holds an older event', v_legacy_lsn < v_current_lsn, true);

    -- The rows themselves are still in the table: the filter is a read, not a delete.
    -- Read back as the database owner, since the account has no direct access.
    perform set_config('role', 'postgres', true);
    perform pg_temp.assert_eq('no event was deleted',
        (select count(*) from sync_events where owner_id = v_owner), 3::bigint);
end;
$$;

rollback;

-- ═══════════════════════════════════════════════════════════════════════════
-- 2. The boundary is a commit watermark, not a number
-- ═══════════════════════════════════════════════════════════════════════════
--
-- The section above checks what the snapshot says. This one checks that what it
-- says is true, and the difference between the two is the whole defect: a
-- boundary is only worth anything if every event at or below it really is carried
-- by the snapshot.
--
-- 'sync_events.lsn' comes from a sequence, and a sequence numbers calls, not
-- commits: a transaction that took LSN 100 can still be running when a
-- transaction that took LSN 101 commits. A snapshot that read 'max(lsn)' in that
-- window would put A's event below the boundary, while A's row was not in the
-- snapshot because A had not committed. The client would skip A's event, and
-- A's change would be gone for good: the sender believes it succeeded, so
-- nothing sends it again.
--
-- The scenarios below use connections of their own. The defect is a race
-- between transactions, and a race cannot be written with two statements in one
-- transaction: in one transaction the second statement sees the first one's
-- writes, and the window the defect lives in does not exist.

-- The connection string of those connections. It is a variable because the local
-- stack decides it: the Supabase image keeps its socket in /var/run/postgresql
-- and its superuser in 'supabase_admin'. The default is that image's shape; a
-- stack with another one passes its own:
--
--   psql ... -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres'
\if :{?dblink_connstr}
\else
\set dblink_connstr 'host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres'
\endif

select not exists (select from pg_extension where extname = 'dblink') as install_dblink \gset
\if :install_dblink
create extension dblink;
\endif

-- Opens one of the connections and tells it who it is. 'auth.uid()' reads the
-- subject out of the session's settings, so a connection has to be told which
-- account it speaks for -- the same thing the API gateway does with the token.
create or replace function pg_temp.open_session(
    p_conn    text,
    p_owner   uuid,
    p_connstr text
) returns void
language plpgsql
as $$
declare
    v_stmt text;
begin
    -- The connection is named after the session, so that the scenarios below can
    -- find it in 'pg_stat_activity' and read what the server thinks of it. A
    -- connection string that is a URL gets the name as a query parameter; one
    -- that is a keyword list gets it as a keyword.
    perform dblink_connect(p_conn, case
        when p_connstr like 'postgres%://%' then
            rtrim(p_connstr, '?')
                || case when p_connstr like '%?%' then '&' else '?' end
                || 'application_name=' || p_conn
        else p_connstr || ' application_name=' || p_conn
    end);
    v_stmt := format(
        'select set_config(%L, %L, false), set_config(%L, %L, false)',
        'request.jwt.claim.sub', p_owner::text,
        'request.jwt.claims', json_build_object('sub', p_owner::text)::text
    );
    perform * from dblink(p_conn, v_stmt) as t(a text, b text);
end;
$$;

-- Runs a statement on one of the connections and reads the jsonb it answers
-- with. 'dblink_exec' refuses a statement that returns rows, and both of the
-- server's entry points answer with one.
create or replace function pg_temp.run_jsonb(
    p_conn text,
    p_stmt text
) returns jsonb
language plpgsql
as $$
declare
    v_value jsonb;
begin
    select value into v_value
    from dblink(p_conn, p_stmt) as t(value jsonb);
    return v_value;
end;
$$;

-- Waits for a connection to answer, and says whether it did. The window is
-- generous on purpose: the point is not to measure how fast a query is, but to
-- let an implementation that does not wait answer, so that the difference
-- between waiting and not waiting is observed rather than assumed.
create or replace function pg_temp.wait_idle(
    p_conn    text,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        if dblink_is_busy(p_conn) = 0 then
            return true;
        end if;
        perform pg_sleep(0.02);
    end loop;
    return dblink_is_busy(p_conn) = 0;
end;
$$;

-- Whether the server says that the session named p_conn is waiting for a lock.
--
-- This is the server's own answer, not an inference from a delay: the session is
-- running, it is blocked in the lock manager, and 'pg_locks' holds an advisory
-- lock for it that is not granted. The window is the time the answer may take
-- to appear -- the query has to reach the other backend first -- and the answer
-- is read as soon as it is there, so a slow machine makes this wait longer, not
-- the assertion weaker.
--
-- The answer is about the whole window: the session is watched until the server
-- shows it waiting or the window is over, and the answer is 'true' if the server
-- showed it waiting at any moment of it. A session that answered in the meantime
-- is not waiting, and neither is one that never started -- the scenarios below
-- check that separately.
create or replace function pg_temp.waiting_on_lock(
    p_conn    text,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
    v_waiting  boolean;
begin
    loop
        -- Discard the activity snapshot before checking another session again.
        perform pg_stat_clear_snapshot();
        select exists (
            select 1
            from pg_stat_activity a
            where a.application_name = p_conn
              and a.pid <> pg_backend_pid()
              and a.state = 'active'
              and a.wait_event_type = 'Lock'
              and exists (
                  select 1
                  from pg_locks l
                  where l.locktype = 'advisory'
                    and not l.granted
                    and l.pid = a.pid
              )
        ) into v_waiting;
        if v_waiting then
            return true;
        end if;
        if clock_timestamp() >= v_deadline then
            return false;
        end if;
        perform pg_sleep(0.05);
    end loop;
end;
$$;

-- Whether the session named p_conn is there at all. A session that never
-- started cannot be waiting for a lock, so a check of the waiting state is only
-- meaningful after this one has answered 'true'.
create or replace function pg_temp.session_running(
    p_conn    text,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        perform pg_stat_clear_snapshot();
        if exists (
            select 1
            from pg_stat_activity a
            where a.application_name = p_conn
              and a.pid <> pg_backend_pid()
        ) then
            return true;
        end if;
        perform pg_sleep(0.05);
    end loop;
    perform pg_stat_clear_snapshot();
    return exists (
        select 1
        from pg_stat_activity a
        where a.application_name = p_conn
          and a.pid <> pg_backend_pid()
    );
end;
$$;

-- Whether an advisory lock of this account is held at all -- granted or waiting.
-- The key of the lock is the one the server itself computes, so this is the
-- account's own lock and not a number that happens to be near it.
create or replace function pg_temp.owner_lock_held(
    p_owner uuid
) returns boolean
language plpgsql
as $$
declare
    v_key bigint := public.sync_owner_lock_key(p_owner);
begin
    return exists (
        select 1
        from pg_locks l
        where l.locktype = 'advisory'
          and l.classid = ((v_key >> 32) & 4294967295)::oid
          and l.objid = (v_key & 4294967295)::oid
    );
end;
$$;

-- Waits until the account's lock is gone. The lock is released when the
-- transaction that holds it ends, and the answer of a statement reaches the
-- client a moment before that transaction has finished, so a single look is a
-- race and a window is not.
create or replace function pg_temp.wait_lock_released(
    p_owner   uuid,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        if not pg_temp.owner_lock_held(p_owner) then
            return true;
        end if;
        perform pg_sleep(0.05);
    end loop;
    return not pg_temp.owner_lock_held(p_owner);
end;
$$;

-- Closes every connection this file opened. A test that leaves connections
-- behind holds locks and rows open for whatever runs next.
create or replace function pg_temp.close_sessions()
returns void
language plpgsql
as $$
declare
    v_conn text;
begin
    for v_conn in select unnest(dblink_get_connections()) loop
        perform dblink_disconnect(v_conn);
    end loop;
end;
$$;

-- The two accounts the scenarios use. They are deleted at the end of the file.
--
-- They are deleted at the *start* too: a run that failed on an assertion never
-- reached the end, and its rows would be read by this run as if they were its
-- own -- an event of a previous run has an LSN of its own, and the assertions
-- below are about the order of this run's events.
delete from sync_tasks
where owner_id in ('22222222-2222-2222-2222-222222222222',
                   '33333333-3333-3333-3333-333333333333');

delete from auth.users
where id in ('22222222-2222-2222-2222-222222222222',
            '33333333-3333-3333-3333-333333333333');

-- The connections of the scenarios go with them: a connection left behind
-- holds a session and, if a transaction is still open on it, a lock.
select pg_temp.close_sessions();

insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values
('22222222-2222-2222-2222-222222222222', 'authenticated', 'authenticated',
 'owner-lock-test@example.com', '',
 '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
 now(), now(), '00000000-0000-0000-0000-000000000000'),
('33333333-3333-3333-3333-333333333333', 'authenticated', 'authenticated',
 'owner-lock-other@example.com', '',
 '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
 now(), now(), '00000000-0000-0000-0000-000000000000')
on conflict (id) do nothing;

-- The patch the scenarios push, as the statement the server answers. The clock is
-- taken when the patch is built, so a run of this file never meets its own
-- previous run: a patch whose clock is not newer than the one already stored is
-- lost, and a lost patch writes nothing.
create or replace function pg_temp.patch(
    p_patch_id text,
    p_type     text,
    p_entity   text,
    p_profile  text,
    p_ops      jsonb
) returns text
language plpgsql
as $$
declare
    v_clock bigint := (extract(epoch from clock_timestamp()) * 1000)::bigint;
begin
    return format(
        'select sync_batch_apply(%L::jsonb)',
        jsonb_build_array(jsonb_build_object(
            'patchId', p_patch_id,
            'entityType', p_type,
            'entityId', p_entity,
            'profileId', p_profile,
            'ops', p_ops,
            'hlc', jsonb_build_object('p', v_clock, 'c', 0, 'n', 'a')
        ))::text
    );
end;
$$;

-- ═══ 2.1 The snapshot waits for the write it races with ═══
--
-- 'wa' writes the profile and keeps its transaction open: the write is in
-- flight and uncommitted. 'ws' asks for the snapshot while it is, and 'wb' asks
-- for a second write of the same account while it is.
select pg_temp.open_session('wa', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_exec('wa', 'begin');
select pg_temp.run_jsonb('wa', pg_temp.patch('owner-lock-p1', 'profile', 'prof-owner-lock', '', '[{"field":"name","op":"set","value":"In flight"}]'::jsonb));

select pg_temp.open_session('ws', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_send_query('ws', 'select sync_profile_snapshot()');

select pg_temp.open_session('wb', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_send_query('wb', pg_temp.patch('owner-lock-t1', 'task', 'task-owner-lock', 'prof-1', '[{"field":"title","op":"set","value":"A task"}]'::jsonb));

-- Neither the snapshot nor the second write may answer while the first write is
-- in flight. The snapshot would name a boundary that covers an event whose row
-- it cannot see, and the second write would take an LSN above a boundary that
-- has not been read yet.
select pg_temp.assert_eq('the snapshot waits for the write in flight',
    pg_temp.wait_idle('ws', 3), false);
select pg_temp.assert_eq('a second write of the same account waits',
    pg_temp.wait_idle('wb', 3), false);

-- The two sessions wait on the account's lock, and not on something else: the
-- server says so, and the lock of the account is the one that is held.
select pg_temp.assert_eq('the snapshot waits on the account lock',
    pg_temp.waiting_on_lock('ws', 5), true);
select pg_temp.assert_eq('the second write waits on the account lock',
    pg_temp.waiting_on_lock('wb', 5), true);
select pg_temp.assert_eq('the account lock is held while the write is in flight',
    pg_temp.owner_lock_held('22222222-2222-2222-2222-222222222222'), true);

-- The write in flight commits. Now the snapshot can answer, and what it says
-- has to include the write it was racing with -- that write is at or below the
-- boundary, so the boundary says the snapshot carries it.
select dblink_exec('wa', 'commit');
select pg_temp.assert_eq('the snapshot answers once the write commits',
    pg_temp.wait_idle('ws', 30), true);
select pg_temp.assert_eq('the second write answers once the write commits',
    pg_temp.wait_idle('wb', 30), true);

-- The lock is released when the transaction that held it ends, so it cannot
-- outlive the write and block the account afterwards.
select pg_temp.assert_eq('the account lock is released when the transactions end',
    pg_temp.wait_lock_released('22222222-2222-2222-2222-222222222222', 10), true);

do $$
declare
    v_owner     uuid := '22222222-2222-2222-2222-222222222222';
    v_snapshot  jsonb;
    v_profile   jsonb;
    v_lsn_write bigint;
    v_missing   bigint;
begin
    select value into v_snapshot from dblink_get_result('ws') as t(value jsonb);
    -- The result has to be drained before the connection can be used again:
    -- 'dblink_get_result' answers with the rows of the query and leaves the
    -- connection waiting for the rest of them.
    perform count(*) from dblink_get_result('ws') as t(value jsonb);

    -- The snapshot carries the write it was racing with.
    select p into v_profile
    from jsonb_array_elements(v_snapshot -> 'profiles') p
    where p ->> 'id' = 'prof-owner-lock';
    perform pg_temp.assert_eq('the snapshot carries the write it raced with',
        v_profile ->> 'name', 'In flight');

    -- And the boundary covers it: an event at or below the boundary is one the
    -- snapshot carries, so the boundary may not sit below the event it just read.
    select e.lsn into v_lsn_write
    from public.sync_events e
    where e.owner_id = v_owner and e.entity_id = 'prof-owner-lock';
    perform pg_temp.assert_eq('the boundary covers the write it raced with',
        (v_snapshot ->> 'boundaryLsn')::bigint >= v_lsn_write, true);
end;
$$;

-- The second write has answered by now, and it took the LSN above the first
-- write's: the account's events are numbered and committed in the same order.
do $$
declare
    v_owner uuid := '22222222-2222-2222-2222-222222222222';
    v_first bigint;
    v_second bigint;
begin
    select e.lsn into v_first
    from public.sync_events e
    where e.owner_id = v_owner and e.entity_id = 'prof-owner-lock';
    select e.lsn into v_second
    from public.sync_events e
    where e.owner_id = v_owner and e.entity_id = 'task-owner-lock';
    perform pg_temp.assert_eq('the write that waited has the higher LSN',
        v_second > v_first, true);
end;
$$;

-- ═══ 2.2 Every event the boundary covers is really in the snapshot ═══
--
-- This is the invariant the defect breaks, stated over the whole account: an
-- event at or below the boundary is an event the snapshot carries. If it were
-- not, the client would skip it and the change would be lost.
do $$
declare
    v_owner    uuid := '22222222-2222-2222-2222-222222222222';
    v_snapshot jsonb;
    v_missing  bigint;
begin
    select value into v_snapshot
    from dblink('ws', 'select sync_profile_snapshot()') as t(value jsonb);

    perform pg_temp.assert_eq('the boundary is the account''s newest event',
        (v_snapshot ->> 'boundaryLsn')::bigint,
        (select max(e.lsn) from public.sync_events e where e.owner_id = v_owner));

    select count(*) into v_missing
    from public.sync_events e
    where e.owner_id = v_owner
      and e.entity_type = 'profile'
      and e.lsn <= (v_snapshot ->> 'boundaryLsn')::bigint
      and not exists (
          select 1
          from jsonb_array_elements(v_snapshot -> 'profiles') p
          where p ->> 'id' = e.entity_id
            and p ->> 'name' = e.data ->> 'name'
      );
    perform pg_temp.assert_eq('every profile event the boundary covers is in the snapshot',
        v_missing, 0::bigint);
end;
$$;

-- ═══ 2.3 A write waits for the snapshot that holds the lock ═══
--
-- The snapshot holds the account's lock until its own transaction ends, so a
-- write that arrives while that transaction is open waits for it.
select pg_temp.open_session('ws2', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_exec('ws2', 'begin');
select pg_temp.run_jsonb('ws2', 'select sync_profile_snapshot()');

select pg_temp.open_session('ww', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_send_query('ww', pg_temp.patch('owner-lock-t2', 'task', 'task-owner-lock-2', 'prof-1', '[{"field":"title","op":"set","value":"Another task"}]'::jsonb));

select pg_temp.assert_eq('a write waits for the snapshot that holds the lock',
    pg_temp.wait_idle('ww', 3), false);
select pg_temp.assert_eq('the write waits on the account lock',
    pg_temp.waiting_on_lock('ww', 5), true);

-- The snapshot's transaction ends, and the write goes through.
select dblink_exec('ws2', 'commit');
select pg_temp.assert_eq('the write goes through when the snapshot transaction ends',
    pg_temp.wait_idle('ww', 30), true);

-- ═══ 2.4 One account's lock is one account's business ═══
--
-- The lock is keyed by the account, so an account's write must not wait for
-- another account's write.
select pg_temp.open_session('oa', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select dblink_exec('oa', 'begin');
select pg_temp.run_jsonb('oa', pg_temp.patch('owner-lock-p3', 'profile', 'prof-owner-lock-2', '', '[{"field":"name","op":"set","value":"Held"}]'::jsonb));

select pg_temp.open_session('ob', '33333333-3333-3333-3333-333333333333', :'dblink_connstr');
select dblink_send_query('ob', pg_temp.patch('owner-lock-o1', 'task', 'task-other-owner', 'prof-1', '[{"field":"title","op":"set","value":"Another account"}]'::jsonb));

-- The other account's write is running and it is not waiting for a lock: the
-- lock of one account is not the lock of another.
select pg_temp.assert_eq('the other account has a session of its own',
    pg_temp.session_running('ob', 5), true);
select pg_temp.assert_eq('another account does not wait on a lock',
    pg_temp.waiting_on_lock('ob', 1), false);
select pg_temp.assert_eq('another account is not blocked',
    pg_temp.wait_idle('ob', 30), true);
select dblink_exec('oa', 'commit');

-- Nothing of this account's lock is left behind.
select pg_temp.assert_eq('the account lock is released when the transaction ends',
    pg_temp.wait_lock_released('22222222-2222-2222-2222-222222222222', 10), true);

-- ═══ 2.5 A tombstone travels in the snapshot ═══
--
-- The deletion of a profile is a field of the profile's document, so the
-- snapshot has to carry it: a client that takes the snapshot has to learn that
-- the profile is gone.
select pg_temp.open_session('wt', '22222222-2222-2222-2222-222222222222', :'dblink_connstr');
select pg_temp.run_jsonb('wt', pg_temp.patch('owner-lock-p2', 'profile', 'prof-owner-lock-gone', '', '[{"field":"name","op":"set","value":"Gone"},{"field":"deletedAt","op":"set","value":"2026-12-18T00:00:00.000Z"}]'::jsonb));

do $$
declare
    v_snapshot jsonb;
    v_profile  jsonb;
begin
    select value into v_snapshot
    from dblink('wt', 'select sync_profile_snapshot()') as t(value jsonb);

    select p into v_profile
    from jsonb_array_elements(v_snapshot -> 'profiles') p
    where p ->> 'id' = 'prof-owner-lock-gone';
    perform pg_temp.assert_eq('the tombstone is in the snapshot',
        (v_profile ->> 'deletedAt') is not null, true);
end;
$$;

-- ═══ 2.6 Reading the snapshot twice says the same thing ═══
--
-- The boundary is a fact about a read, not a moving target: two reads in a row
-- of an account nobody writes to are the same read.
do $$
declare
    v_first  jsonb;
    v_second jsonb;
begin
    select value into v_first
    from dblink('ws', 'select sync_profile_snapshot()') as t(value jsonb);
    select value into v_second
    from dblink('ws', 'select sync_profile_snapshot()') as t(value jsonb);
    perform pg_temp.assert_eq('two reads of an unchanged account agree',
        v_first = v_second, true);
end;
$$;

-- ═══ 2.7 The capability filter still loses nothing ═══
--
-- The filter is a read, not a delete, and the lock does not change that: the
-- events of the account are all still there for a client that understands the
-- type.
do $$
declare
    v_owner uuid := '22222222-2222-2222-2222-222222222222';
    v_events int;
    v_page   jsonb;
begin
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    v_page := sync_events_since(0, 100, '',
        '["note","profile","project","tag","tag_group","task","time_entry"]'::jsonb);
    perform set_config('role', 'postgres', true);

    select count(*) into v_events
    from public.sync_events e
    where e.owner_id = v_owner;

    perform pg_temp.assert_eq('the page carries every event of the account',
        jsonb_array_length(v_page -> 'events'), v_events);
end;
$$;

-- The accounts the scenarios used. Their rows go with them: the events and the
-- documents are there for the account, and 'auth.users' owns them.
-- Only the tables with a foreign key on 'auth.users' go with the account. The
-- task table has no such key, so its rows are removed here.
select pg_temp.close_sessions();

delete from sync_tasks
where owner_id in ('22222222-2222-2222-2222-222222222222',
                   '33333333-3333-3333-3333-333333333333');

delete from auth.users
where id in ('22222222-2222-2222-2222-222222222222',
            '33333333-3333-3333-3333-333333333333');

\if :install_dblink
drop extension dblink;
\endif
