-- Regression test for #3758: an old client's edit must not delete a field it
-- never knew.
--
-- The fact the client depends on and cannot check on its own:
--
--   The server's field allowlist is the *newest* client's contract, not the
--   calling client's. A field a newer client added is writable on the server,
--   so an UNSET that names it lands and deletes the value.
--
-- The old client's shadow holds the server's row, and the server's row can
-- carry a field the old client's model cannot represent. A symmetric diff reads
-- such a field as 'removed' and says so with an UNSET - so an edit of an
-- unrelated field deleted a field the user had never touched, on a device that
-- ran an older build. The client is the side that knows which fields it knows,
-- so the client is where the rule lives: a patch names only the fields this
-- client knows and is permitted to write.
--
-- The file proves both halves:
--
--   Part 1 - the patch an old client sends after the fix (it names the field it
--            edits and nothing else) leaves the unknown field alone.
--   Part 2 - the patch the old builder used to send (the same edit, plus the
--            UNSET the symmetric diff produced) does delete it. The hazard is
--            real, and the server is not where it is fixed.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -f infra/supabase/tests/2026-12-18-sync-unknown-field-preserved.sql
--
-- Everything runs in one transaction and is rolled back.

\set ON_ERROR_STOP on

begin;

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
        raise exception 'unknown field regression FAIL %: got %, expected %',
            p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values (
    '33333333-3333-3333-3333-333333333333', 'authenticated', 'authenticated',
    'unknown-field-test@example.com', '',
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

-- The server's allowlist is the newest client's contract: it knows a field the
-- old client's model has never heard of, and that field is writable there.
insert into sync_field_allowlist (entity_type, field, writable)
values ('task', 'futureField', true)
on conflict (entity_type, field) do update set writable = true;

-- The row as the newer client left it: a title, and a field the old client
-- cannot represent.
insert into sync_tasks (
    id, owner_id, profile_id, doc, field_versions, server_version, created_at, updated_at
)
values (
    'task-3758', '33333333-3333-3333-3333-333333333333', 'prof-1',
    '{"title":"Buy milk","futureField":"written by a newer client"}'::jsonb,
    '{"title":{"p":1,"c":0,"n":"newer-client"}}'::jsonb,
    1, 1, 1
);

do $$
declare
    v_owner  uuid := '33333333-3333-3333-3333-333333333333';
    v_doc    jsonb;
    v_result jsonb;
begin
    -- From here on the session is the account itself, so the RPCs answer for it.
    -- Both spellings of the subject: 'request.jwt.claim.sub' is what auth.uid()
    -- reads in the older image, 'request.jwt.claims' is what it reads in the newer
    -- one. Setting both makes the file run against either.
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    -- ─── Part 1: the patch the old client sends after the fix ────────────────
    --
    -- It edits a field it knows and says nothing about the one it does not.
    v_result := sync_batch_apply(
        jsonb_build_array(
            jsonb_build_object(
                'patchId', 'patch-3758-1',
                'entityId', 'task-3758',
                'entityType', 'task',
                'profileId', 'prof-1',
                'ops', jsonb_build_array(
                    jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Buy bread')
                ),
                'hlc', jsonb_build_object('p', 1000, 'c', 0, 'n', 'old-client')
            )
        )
    );

    perform pg_temp.assert_eq('the patch was applied', (v_result ->> 'applied')::int, 1);

    -- Read as the database owner: 'authenticated' has no direct access to the
    -- sync tables, only through the RPCs.
    perform set_config('role', 'postgres', true);
    select doc into v_doc from sync_tasks where id = 'task-3758';
    perform set_config('role', 'authenticated', true);
    perform pg_temp.assert_eq('the known field was written', v_doc ->> 'title', 'Buy bread');
    perform pg_temp.assert_eq(
        'the field the old client does not know survived',
        v_doc ->> 'futureField',
        'written by a newer client'
    );

    -- ─── Part 2: the patch the old builder used to send ─────────────────────
    --
    -- The same edit, plus the UNSET the symmetric diff produced for the field
    -- the old client's model cannot represent. The server takes it - its
    -- allowlist knows the field - and the value is gone. This is the hazard the
    -- client-side rule removes, and it is why the rule cannot live on the
    -- server: the server cannot tell an UNSET the client meant from one the
    -- client produced by accident.
    v_result := sync_batch_apply(
        jsonb_build_array(
            jsonb_build_object(
                'patchId', 'patch-3758-2',
                'entityId', 'task-3758',
                'entityType', 'task',
                'profileId', 'prof-1',
                'ops', jsonb_build_array(
                    jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Buy milk'),
                    jsonb_build_object('field', 'futureField', 'op', 'unset')
                ),
                'hlc', jsonb_build_object('p', 2000, 'c', 0, 'n', 'old-client')
            )
        )
    );

    perform pg_temp.assert_eq('the second patch was applied', (v_result ->> 'applied')::int, 1);

    perform set_config('role', 'postgres', true);
    select doc into v_doc from sync_tasks where id = 'task-3758';
    perform set_config('role', 'authenticated', true);
    perform pg_temp.assert_eq(
        'an unset for an unknown field does delete the value - which is why the client ' ||
        'must not send one',
        v_doc ->> 'futureField',
        null
    );
end;
$$;

rollback;
