-- The server's protocol compatibility gate (#3759).
--
-- The server used to copy the incoming patch's `protocolVersion` into the event it
-- emitted and never read it: a client speaking a protocol the server did not
-- understand was merged, its operations applied and its rows written. This test
-- proves the gate that replaced it:
--
--   * a supported version (v1) applies, and the event carries the server's own
--     protocol version;
--   * an unsupported version applies nothing at all -- no document, no field
--     version, no event, no applied-patch row;
--   * a mixed batch is refused as a whole, so the supported patch in it is not
--     applied either;
--   * a repeated patch id is answered from the idempotency table and changes
--     nothing;
--   * a repeated patch id stays answered from that table after the policy moved
--     on, because the change it describes already happened;
--   * a legacy patch that says nothing about its version is still accepted.
--   * an explicitly malformed version is refused instead of being read as the
--     oldest accepted version.
--
-- Everything runs in one transaction and is rolled back.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -f infra/supabase/tests/2026-12-18-sync-protocol-compatibility.sql

\set ON_ERROR_STOP on

begin;

-- Standalone runs can bootstrap their original schema. The CI gate has
-- already applied the complete migration chain with the Supabase CLI.
\if :{?migrated}
\else
\i infra/supabase/migrations/2026-10-07-sync_schema.sql
\i infra/supabase/migrations/2026-10-26-sync-workflow-state.sql
\i infra/supabase/migrations/2026-11-15-sync-task-description-html.sql
\i infra/supabase/migrations/2026-11-22-sync-note-project-attachment.sql
\i infra/supabase/migrations/2026-11-22-sync-task-sort-order.sql
\i infra/supabase/migrations/2026-12-16-sync_profile_documents.sql
\i infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot.sql
\i infra/supabase/migrations/2026-12-18-sync-protocol-compatibility.sql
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
        raise exception 'protocol compatibility FAIL %: got %, expected %',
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
    'protocol-compatibility-test@example.com', '',
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

-- The caller is whoever the session says it is. The server reads the owner from
-- the session and never from the payload, so the whole test runs under one id.
set local request.jwt.claim.sub = '22222222-2222-2222-2222-222222222222';

-- ── A supported patch applies ────────────────────────────────────────────────

do $$
declare
    v_response jsonb;
begin
    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-1',
        'entityId', 'task-1',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', 1,
        'hlc', jsonb_build_object('p', 1000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Hello'))
    ))) into v_response;

    perform pg_temp.assert_eq('the supported patch is applied', v_response -> 'results' -> 0 ->> 'ok', 'true');
    perform pg_temp.assert_eq('the batch is not rejected', v_response ->> 'rejected', null);

    perform pg_temp.assert_eq(
        'the document is written',
        (select doc ->> 'title' from sync_tasks where id = 'task-1'),
        'Hello'
    );
    perform pg_temp.assert_eq(
        'the field version is written',
        (select field_versions -> 'title' ->> 'p' from sync_tasks where id = 'task-1'),
        '1000'
    );
    perform pg_temp.assert_eq(
        'the event carries the server protocol version',
        (select protocol_version from sync_events where entity_id = 'task-1'),
        1
    );
    perform pg_temp.assert_eq(
        'the applied patch is remembered',
        (select count(*) from sync_applied_patches where patch_id = 'patch-1')::int,
        1
    );
end
$$;

-- ── An unsupported patch mutates nothing ─────────────────────────────────────

do $$
declare
    v_response jsonb;
    v_events   int;
begin
    select count(*) into v_events from sync_events;

    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-2',
        'entityId', 'task-2',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', 2,
        'hlc', jsonb_build_object('p', 2000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Too new'))
    ))) into v_response;

    perform pg_temp.assert_eq('the batch is rejected', v_response ->> 'rejected', 'true');
    perform pg_temp.assert_eq('the refusal is machine-readable', v_response ->> 'error', 'unsupported_protocol_version');
    perform pg_temp.assert_eq('the refusal names the version', v_response ->> 'protocolVersion', '2');
    perform pg_temp.assert_eq('the refusal names the oldest accepted version', v_response ->> 'minProtocolVersion', '1');
    perform pg_temp.assert_eq('the refusal names the newest accepted version', v_response ->> 'maxProtocolVersion', '1');
    perform pg_temp.assert_eq('the refusal says an update is required', v_response ->> 'updateRequired', 'true');
    perform pg_temp.assert_eq('the refusal applies nothing', v_response ->> 'applied', '0');
    perform pg_temp.assert_eq('the refusal creates nothing', v_response ->> 'created', '0');
    perform pg_temp.assert_eq('the refusal carries no results', jsonb_array_length(v_response -> 'results'), 0);

    perform pg_temp.assert_eq('no document was written', (select count(*) from sync_tasks where id = 'task-2')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written', (select count(*) from sync_applied_patches where patch_id = 'patch-2')::int, 0);
    perform pg_temp.assert_eq('no event was written', (select count(*) from sync_events)::int, v_events);
end
$$;

-- ── A mixed batch is refused as a whole ──────────────────────────────────────

do $$
declare
    v_response jsonb;
    v_events   int;
begin
    select count(*) into v_events from sync_events;

    select public.sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'patch-3',
            'entityId', 'task-3',
            'entityType', 'task',
            'profileId', '',
            'protocolVersion', 1,
            'hlc', jsonb_build_object('p', 3000, 'c', 0, 'n', 'node-a'),
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Supported'))
        ),
        jsonb_build_object(
            'patchId', 'patch-4',
            'entityId', 'task-4',
            'entityType', 'task',
            'profileId', '',
            'protocolVersion', 2,
            'hlc', jsonb_build_object('p', 4000, 'c', 0, 'n', 'node-a'),
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Incompatible'))
        )
    )) into v_response;

    perform pg_temp.assert_eq('the mixed batch is rejected', v_response ->> 'rejected', 'true');
    perform pg_temp.assert_eq('the supported patch in it is not applied', (select count(*) from sync_tasks where id = 'task-3')::int, 0);
    perform pg_temp.assert_eq('the incompatible patch in it is not applied', (select count(*) from sync_tasks where id = 'task-4')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written for the supported patch', (select count(*) from sync_applied_patches where patch_id = 'patch-3')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written for the incompatible patch', (select count(*) from sync_applied_patches where patch_id = 'patch-4')::int, 0);
    perform pg_temp.assert_eq('no event was written', (select count(*) from sync_events)::int, v_events);
end
$$;

-- ── A repeated patch id changes nothing ──────────────────────────────────────

do $$
declare
    v_response jsonb;
    v_events   int;
    v_version  bigint;
begin
    select count(*) into v_events from sync_events;
    select server_version into v_version from sync_tasks where id = 'task-1';

    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-1',
        'entityId', 'task-1',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', 1,
        'hlc', jsonb_build_object('p', 1000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Hello again'))
    ))) into v_response;

    perform pg_temp.assert_eq('the repeated patch is answered from the cache', v_response -> 'results' -> 0 ->> 'cached', 'true');
    perform pg_temp.assert_eq('the repeated patch is not applied again', v_response -> 'results' -> 0 ->> 'ok', 'true');
    perform pg_temp.assert_eq('the document keeps its value', (select doc ->> 'title' from sync_tasks where id = 'task-1'), 'Hello');
    perform pg_temp.assert_eq('the row keeps its version', (select server_version from sync_tasks where id = 'task-1'), v_version);
    perform pg_temp.assert_eq('no event was written', (select count(*) from sync_events)::int, v_events);
end
$$;

-- ── A legacy patch that says nothing about its version is still accepted ─────

do $$
declare
    v_response jsonb;
begin
    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-5',
        'entityId', 'task-5',
        'entityType', 'task',
        'profileId', '',
        'hlc', jsonb_build_object('p', 5000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Legacy'))
    ))) into v_response;

    perform pg_temp.assert_eq('the legacy patch is applied', v_response -> 'results' -> 0 ->> 'ok', 'true');
    perform pg_temp.assert_eq('the legacy document is written', (select doc ->> 'title' from sync_tasks where id = 'task-5'), 'Legacy');
end
$$;

-- ── A malformed version is not a legacy version ─────────────────────────────
--
-- The gate used to collapse two different states into one. A patch that said
-- nothing about its version was a legacy patch, and a patch that said something
-- the server could not read was read as the same legacy patch: the version fell
-- back to the oldest accepted one. So "abc", -1, 1.5, null, true and {} all
-- passed the gate as if they were old clients, and a client that cannot state
-- its version could still write.
--
-- A legacy client is a client this server understands; a malformed version is a
-- request this server cannot read. Only the first may pass, and the second is
-- refused with the same machine-readable refusal, so no new error code is
-- needed on either transport.

do $$
declare
    v_case     jsonb;
    v_values   jsonb := jsonb_build_array(
        jsonb_build_object('label', 'a zero version', 'value', 0),
        jsonb_build_object('label', 'a negative version', 'value', -1),
        jsonb_build_object('label', 'a fractional version', 'value', 1.5),
        jsonb_build_object('label', 'a quoted version', 'value', 'abc'),
        jsonb_build_object('label', 'a quoted number', 'value', '1'),
        jsonb_build_object('label', 'a null version', 'value', null),
        jsonb_build_object('label', 'a boolean version', 'value', true),
        jsonb_build_object('label', 'an object version', 'value', jsonb_build_object('v', 1)),
        jsonb_build_object('label', 'an array version', 'value', jsonb_build_array(1)),
        jsonb_build_object('label', 'a version beyond the integer range', 'value', 99999999999999)
    );
    v_response jsonb;
    v_patch_id text;
    v_entity   text;
    v_events   int;
begin
    for v_case in select elem from jsonb_array_elements(v_values) as t(elem) loop
        v_patch_id := 'malformed-' || (v_case ->> 'label');
        v_entity   := 'task-' || (v_case ->> 'label');

        select count(*) into v_events from sync_events;

        select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
            'patchId', v_patch_id,
            'entityId', v_entity,
            'entityType', 'task',
            'profileId', '',
            'protocolVersion', v_case -> 'value',
            'hlc', jsonb_build_object('p', 7000, 'c', 0, 'n', 'node-a'),
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Malformed'))
        ))) into v_response;

        perform pg_temp.assert_eq(
            'the malformed version is refused: ' || (v_case ->> 'label'),
            v_response ->> 'rejected', 'true');
        perform pg_temp.assert_eq(
            'the refusal names the reason: ' || (v_case ->> 'label'),
            v_response ->> 'error', 'unsupported_protocol_version');
        perform pg_temp.assert_eq(
            'the refusal says an update is required: ' || (v_case ->> 'label'),
            v_response ->> 'updateRequired', 'true');
        perform pg_temp.assert_eq(
            'the refusal names the oldest accepted version: ' || (v_case ->> 'label'),
            v_response ->> 'minProtocolVersion', '1');
        perform pg_temp.assert_eq(
            'the refusal names the newest accepted version: ' || (v_case ->> 'label'),
            v_response ->> 'maxProtocolVersion', '1');
        perform pg_temp.assert_eq(
            'the refusal applies nothing: ' || (v_case ->> 'label'),
            v_response ->> 'applied', '0');
        perform pg_temp.assert_eq(
            'the refusal creates nothing: ' || (v_case ->> 'label'),
            v_response ->> 'created', '0');
        perform pg_temp.assert_eq(
            'the refusal carries no results: ' || (v_case ->> 'label'),
            jsonb_array_length(v_response -> 'results'), 0);
        perform pg_temp.assert_eq(
            'no document was written: ' || (v_case ->> 'label'),
            (select count(*) from sync_tasks where id = v_entity)::int, 0);
        perform pg_temp.assert_eq(
            'no applied-patch row was written: ' || (v_case ->> 'label'),
            (select count(*) from sync_applied_patches where patch_id = v_patch_id)::int, 0);
        perform pg_temp.assert_eq(
            'no event was written: ' || (v_case ->> 'label'),
            (select count(*) from sync_events)::int, v_events);
    end loop;
end
$$;

-- ── A readable version is named in the refusal ──────────────────────────────
--
-- The refusal says which version the batch spoke. A version the server can
-- read is a number, so the refusal names it -- including one below the accepted
-- range. A version the server cannot read has no number to name, and the
-- refusal leaves it out rather than inventing one.

do $$
declare
    v_response jsonb;
begin
    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'malformed-readable',
        'entityId', 'task-malformed-readable',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', -1,
        'hlc', jsonb_build_object('p', 7100, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Too old'))
    ))) into v_response;

    perform pg_temp.assert_eq('the readable version is refused', v_response ->> 'rejected', 'true');
    perform pg_temp.assert_eq('the refusal names the version the batch spoke', v_response ->> 'protocolVersion', '-1');
    perform pg_temp.assert_eq('nothing is written for it', (select count(*) from sync_tasks where id = 'task-malformed-readable')::int, 0);
end
$$;

-- ── A mixed batch with a malformed version is refused as a whole ────────────
--
-- The gate runs over the whole batch, so one patch the server cannot read
-- refuses the supported patch next to it as well. A cycle cannot be
-- half-applied, whatever the reason the batch was refused.

do $$
declare
    v_response jsonb;
    v_events   int;
begin
    select count(*) into v_events from sync_events;

    select public.sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'mixed-good',
            'entityId', 'task-mixed-good',
            'entityType', 'task',
            'profileId', '',
            'protocolVersion', 1,
            'hlc', jsonb_build_object('p', 7200, 'c', 0, 'n', 'node-a'),
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Supported'))
        ),
        jsonb_build_object(
            'patchId', 'mixed-bad',
            'entityId', 'task-mixed-bad',
            'entityType', 'task',
            'profileId', '',
            'protocolVersion', 'abc',
            'hlc', jsonb_build_object('p', 7300, 'c', 0, 'n', 'node-a'),
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Malformed'))
        )
    )) into v_response;

    perform pg_temp.assert_eq('the mixed batch is rejected', v_response ->> 'rejected', 'true');
    perform pg_temp.assert_eq('the supported patch in it is not applied', (select count(*) from sync_tasks where id = 'task-mixed-good')::int, 0);
    perform pg_temp.assert_eq('the malformed patch in it is not applied', (select count(*) from sync_tasks where id = 'task-mixed-bad')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written for the supported patch', (select count(*) from sync_applied_patches where patch_id = 'mixed-good')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written for the malformed patch', (select count(*) from sync_applied_patches where patch_id = 'mixed-bad')::int, 0);
    perform pg_temp.assert_eq('no event was written', (select count(*) from sync_events)::int, v_events);
end
$$;

-- ── The idempotent replay across a policy change ──────────────────────────────
--
-- The server moves on: it accepts v2 and no longer accepts v1. The patch that was
-- already applied is answered from the idempotency table and changes nothing -- the
-- change it describes already happened, and refusing it would only strand the
-- client that made it. A patch that was never applied is refused.

create or replace function public.sync_protocol_policy()
returns jsonb
language sql
immutable
as $fn$
    select jsonb_build_object(
        'minProtocolVersion', 2,
        'maxProtocolVersion', 2,
        'currentProtocolVersion', 2
    );
$fn$;

do $$
declare
    v_response jsonb;
    v_events   int;
begin
    select count(*) into v_events from sync_events;

    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-1',
        'entityId', 'task-1',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', 1,
        'hlc', jsonb_build_object('p', 1000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Hello again'))
    ))) into v_response;

    perform pg_temp.assert_eq('the replay is answered from the cache', v_response -> 'results' -> 0 ->> 'cached', 'true');
    perform pg_temp.assert_eq('the replay is not a rejection', v_response ->> 'rejected', null);
    perform pg_temp.assert_eq('the replay changed nothing', (select count(*) from sync_events)::int, v_events);

    select public.sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'patch-6',
        'entityId', 'task-6',
        'entityType', 'task',
        'profileId', '',
        'protocolVersion', 1,
        'hlc', jsonb_build_object('p', 6000, 'c', 0, 'n', 'node-a'),
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Too old'))
    ))) into v_response;

    perform pg_temp.assert_eq('the new patch of an old version is rejected', v_response ->> 'rejected', 'true');
    perform pg_temp.assert_eq('the refusal names the new range', v_response ->> 'minProtocolVersion', '2');
    perform pg_temp.assert_eq('the refusal names the new range', v_response ->> 'maxProtocolVersion', '2');
    perform pg_temp.assert_eq('no document was written', (select count(*) from sync_tasks where id = 'task-6')::int, 0);
    perform pg_temp.assert_eq('no applied-patch row was written', (select count(*) from sync_applied_patches where patch_id = 'patch-6')::int, 0);
    perform pg_temp.assert_eq('no event was written', (select count(*) from sync_events)::int, v_events);
end
$$;

rollback;
