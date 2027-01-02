-- Regression test for the cursor-hold policy of #3760.
--
-- The policy: when a client is offered an event it cannot read, it holds the
-- cursor at the last event it applied instead of consuming the unreadable one.
-- The recovery rests on two facts the client cannot check on its own:
--
-- 1. The server does not filter by protocol version. The event is delivered to
--    every client, including the ones that cannot read it - otherwise the client
--    that *can* read it would never get it either. Refusing it is the client's
--    decision, not the server's.
--
-- 2. The refusal does not consume the event. A client that holds its cursor
--    reads the same event again from the same position, and the row stays in
--    'sync_events': nothing on the server deletes it, so a later upgraded client
--    finds it. Had the cursor advanced past it, the event would be gone for good
--    - the pull from the advanced position would not see it again, and the change
--    would never reach this account.
--
-- The page window is unaffected: 'nextLsn' still advances over the window, so an
-- unreadable event cannot pin the feed.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -f infra/supabase/tests/2026-12-18-sync-cursor-hold-replay-regression.sql
--
-- Everything runs in one transaction and is rolled back.

\set ON_ERROR_STOP on

begin;

-- Standalone runs can bootstrap their original schema. The CI gate has
-- already applied the complete migration chain with the Supabase CLI.
\if :{?migrated}
\else
\i infra/supabase/migrations/2026-10-07-sync_schema.sql
\i infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql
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
        raise exception 'cursor hold regression FAIL %: got %, expected %',
            p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values (
    '22222222-2222-2222-2222-222222222222', 'authenticated', 'authenticated',
    'cursor-hold-test@example.com', '',
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

-- The account's feed: an event the client applies, an event written by a newer
-- client (protocol version 2, above the version this build speaks), and one
-- more event behind it.
insert into sync_events (owner_id, profile_id, entity_type, entity_id, event_type, protocol_version, data, server_ts)
values
('22222222-2222-2222-2222-222222222222', 'prof-1', 'task', 't-1', 'updated', 1, '{"title":"A task"}'::jsonb, 1),
('22222222-2222-2222-2222-222222222222', 'prof-1', 'task', 't-2', 'updated', 2, '{"title":"A newer task"}'::jsonb, 2),
('22222222-2222-2222-2222-222222222222', 'prof-1', 'note', 'n-1', 'updated', 1, '{"body":"A note"}'::jsonb, 3);

do $$
declare
    v_owner uuid := '22222222-2222-2222-2222-222222222222';
    v_capabilities jsonb := '["note","profile","project","tag","tag_group","task","time_entry"]'::jsonb;
    v_page jsonb;
    v_events jsonb;
    v_max_lsn bigint;
    v_first_lsn bigint;
    v_unreadable_lsn bigint;
    v_cursor bigint;
    v_count bigint;
begin
    -- Read as the database owner first: 'authenticated' has no direct access
    -- to sync_events, only through the RPCs. The LSNs come from the sequence,
    -- so every assertion below is relative rather than an absolute number.
    select max(lsn) into v_max_lsn from sync_events where owner_id = v_owner;
    select min(lsn) into v_first_lsn from sync_events where owner_id = v_owner;
    select lsn into v_unreadable_lsn
    from sync_events where owner_id = v_owner and protocol_version = 2;

    -- From here on the session is the account itself, so the RPCs answer for it.
    -- Both spellings of the subject: 'request.jwt.claim.sub' is what auth.uid()
    -- reads in the older image, 'request.jwt.claims' is what it reads in the newer
    -- one. Setting both makes the file run against either.
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    -- The first page offers all three events, including the one this build
    -- cannot read: the server does not filter by protocol version.
    v_page := sync_events_since(0, 10, '', v_capabilities);
    perform pg_temp.assert_eq('the page has every event',
        jsonb_array_length(v_page -> 'events'), 3);
    perform pg_temp.assert_eq('the unreadable event names its version',
        (select (e ->> 'protocolVersion')::integer
         from jsonb_array_elements(v_page -> 'events') e
         where e ->> 'entityId' = 't-2'), 2);

    -- The window still advances, so an unreadable event cannot pin the feed.
    perform pg_temp.assert_eq('the window advances over the unreadable event',
        (v_page ->> 'nextLsn')::bigint, v_max_lsn);

    -- The client applies the first event, stops at the unreadable one, and
    -- holds its cursor at the last event it applied.
    perform pg_temp.assert_eq('the unreadable event comes after the applied one',
        v_unreadable_lsn > v_first_lsn, true);
    v_cursor := v_first_lsn;

    -- The next pull is offered the same event again from the same position:
    -- the refusal consumed nothing.
    v_page := sync_events_since(v_cursor, 10, '', v_capabilities);
    v_events := v_page -> 'events';
    perform pg_temp.assert_eq('the unreadable event is offered again',
        (select count(*) from jsonb_array_elements(v_events) e where e ->> 'entityId' = 't-2'), 1::bigint);
    perform pg_temp.assert_eq('the event behind it is still delivered too',
        jsonb_array_length(v_events), 2);

    -- And a later upgraded client, which speaks protocol version 2, finds the
    -- same event from the same position and can apply it.
    perform pg_temp.assert_eq('an upgraded client reads the same event',
        (select count(*) from jsonb_array_elements(v_events) e
         where e ->> 'entityId' = 't-2' and (e ->> 'protocolVersion')::integer = 2), 1::bigint);

    -- Nothing was deleted on the server: the row the client refused is still
    -- there. Had the cursor advanced past it, the event would never be
    -- delivered again - that is the loss the policy avoids.
    perform set_config('role', 'postgres', true);
    select count(*) into v_count from sync_events where owner_id = v_owner;
    perform pg_temp.assert_eq('no event was deleted', v_count, 3::bigint);

    select count(*) into v_count
    from sync_events
    where owner_id = v_owner and entity_id = 't-2' and lsn > v_unreadable_lsn;
    perform pg_temp.assert_eq('an advanced cursor would have lost the event',
        v_count, 0::bigint);
end;
$$;

rollback;
