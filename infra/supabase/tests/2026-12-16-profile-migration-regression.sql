-- Regression test for 2026-12-16-sync_profile_documents.sql.
--
-- A legacy sync_profiles row is written through the pre-migration column shape,
-- then the migration is applied. The test proves the row survives in `doc` with
-- the wire field names, the old clocks are renamed in `field_versions` rather
-- than lost, `server_version` and the typed timestamps stay intact, and applying
-- the migration a second time does not overwrite a document that is already
-- populated. Everything runs in one transaction and is rolled back.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -f infra/supabase/tests/2026-12-16-profile-migration-regression.sql

\set ON_ERROR_STOP on

begin;

\i infra/supabase/migrations/2026-10-07-sync_schema.sql
\i infra/supabase/migrations/2026-10-26-sync-workflow-state.sql
\i infra/supabase/migrations/2026-11-15-sync-task-description-html.sql
\i infra/supabase/migrations/2026-11-22-sync-note-project-attachment.sql
\i infra/supabase/migrations/2026-11-22-sync-task-sort-order.sql

create or replace function pg_temp.assert_eq(
    p_label    text,
    p_actual   anyelement,
    p_expected anyelement
) returns void
language plpgsql
as $$
begin
    if p_actual is distinct from p_expected then
        raise exception 'profile migration regression FAIL %: got %, expected %',
            p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

insert into auth.users (
    id, aud, role, email, encrypted_password, email_confirmed_at,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values (
    '11111111-1111-1111-1111-111111111111', 'authenticated', 'authenticated',
    'profile-migration-test@example.com', '', now(),
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

-- Rows in the legacy shape: one fully populated, one with null/empty/zero values.
insert into sync_profiles (
    id, owner_id, name, emoji, color_idx, is_default,
    created_at, updated_at, field_versions, server_version
) values
(
    'legacy-profile-1',
    '11111111-1111-1111-1111-111111111111',
    'Work',
    '💼',
    3,
    false,
    1760000000000,
    1760000000500,
    '{"name":{"p":100,"c":0,"n":"old"},"color_idx":{"p":200,"c":0,"n":"old"},"is_default":{"p":300,"c":0,"n":"old"},"created_at":{"p":400,"c":0,"n":"old"},"updated_at":{"p":500,"c":0,"n":"old"}}'::jsonb,
    7
),
(
    'legacy-profile-2',
    '11111111-1111-1111-1111-111111111111',
    '',
    null,
    0,
    true,
    0,
    0,
    '{}'::jsonb,
    0
);

\i infra/supabase/migrations/2026-12-16-sync_profile_documents.sql

do $$
declare
    v_doc jsonb;
    v_fv jsonb;
begin
    select doc, field_versions into v_doc, v_fv
    from sync_profiles where id = 'legacy-profile-1';

    perform pg_temp.assert_eq('name copied', v_doc ->> 'name', 'Work');
    perform pg_temp.assert_eq('emoji copied', v_doc ->> 'emoji', '💼');
    perform pg_temp.assert_eq('colorIdx copied', (v_doc ->> 'colorIdx')::int, 3);
    perform pg_temp.assert_eq('isDefault copied', (v_doc ->> 'isDefault')::boolean, false);
    perform pg_temp.assert_eq(
        'createdAt copied as wire ISO',
        v_doc ->> 'createdAt',
        to_char(to_timestamp(1760000000000 / 1000.0) at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
    );
    perform pg_temp.assert_eq(
        'updatedAt copied as wire ISO',
        v_doc ->> 'updatedAt',
        to_char(to_timestamp(1760000000500 / 1000.0) at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
    );

    perform pg_temp.assert_eq('field_versions name preserved', (v_fv -> 'name' ->> 'p')::bigint, 100::bigint);
    perform pg_temp.assert_eq('color_idx clock renamed', (v_fv -> 'colorIdx' ->> 'p')::bigint, 200::bigint);
    perform pg_temp.assert_eq('is_default clock renamed', (v_fv -> 'isDefault' ->> 'p')::bigint, 300::bigint);
    perform pg_temp.assert_eq('created_at clock renamed', (v_fv -> 'createdAt' ->> 'p')::bigint, 400::bigint);
    perform pg_temp.assert_eq('updated_at clock renamed', (v_fv -> 'updatedAt' ->> 'p')::bigint, 500::bigint);
    perform pg_temp.assert_eq('snake_case color clock removed', v_fv ? 'color_idx', false);
    perform pg_temp.assert_eq('snake_case created clock removed', v_fv ? 'created_at', false);

    perform pg_temp.assert_eq(
        'server_version preserved',
        (select server_version from sync_profiles where id = 'legacy-profile-1'),
        7::bigint
    );
    perform pg_temp.assert_eq(
        'typed created_at column preserved',
        (select created_at from sync_profiles where id = 'legacy-profile-1'),
        1760000000000::bigint
    );
    perform pg_temp.assert_eq(
        'typed updated_at column preserved',
        (select updated_at from sync_profiles where id = 'legacy-profile-1'),
        1760000000500::bigint
    );

    select doc into v_doc from sync_profiles where id = 'legacy-profile-2';
    perform pg_temp.assert_eq('null emoji stays JSON null', jsonb_typeof(v_doc -> 'emoji'), 'null');
    perform pg_temp.assert_eq('null emoji is not turned into an empty string', v_doc ->> 'emoji', null);
    perform pg_temp.assert_eq('empty name stays empty', v_doc ->> 'name', '');
    perform pg_temp.assert_eq('zero colorIdx stays zero', (v_doc ->> 'colorIdx')::int, 0);
    perform pg_temp.assert_eq('default flag copied', (v_doc ->> 'isDefault')::boolean, true);
    perform pg_temp.assert_eq('epoch zero timestamp becomes epoch ISO', v_doc ->> 'createdAt', '1970-01-01T00:00:00Z');

    perform pg_temp.assert_eq(
        'legacy name column dropped',
        (select count(*) from information_schema.columns
          where table_schema = 'public' and table_name = 'sync_profiles' and column_name = 'name')::int,
        0
    );
    perform pg_temp.assert_eq(
        'legacy color_idx column dropped',
        (select count(*) from information_schema.columns
          where table_schema = 'public' and table_name = 'sync_profiles' and column_name = 'color_idx')::int,
        0
    );
    perform pg_temp.assert_eq(
        'typed created_at column kept',
        (select count(*) from information_schema.columns
          where table_schema = 'public' and table_name = 'sync_profiles' and column_name = 'created_at')::int,
        1
    );
    perform pg_temp.assert_eq(
        'typed updated_at column kept',
        (select count(*) from information_schema.columns
          where table_schema = 'public' and table_name = 'sync_profiles' and column_name = 'updated_at')::int,
        1
    );
end
$$;

-- A document that already carries content must not be overwritten on a re-apply.
update sync_profiles
set doc = doc || '{"migratedByTest":true}'::jsonb
where id = 'legacy-profile-1';

-- A tombstone written after the migration stays intact on a re-apply too.
update sync_profiles
set doc = doc || '{"deletedAt":"2026-01-01T00:00:00Z"}'::jsonb,
    deleted_at = 1767225600000
where id = 'legacy-profile-2';

\i infra/supabase/migrations/2026-12-16-sync_profile_documents.sql

do $$
declare
    v_doc jsonb;
    v_deleted_at bigint;
begin
    select doc into v_doc from sync_profiles where id = 'legacy-profile-1';
    perform pg_temp.assert_eq('re-apply keeps the existing document', v_doc ->> 'migratedByTest', 'true');
    perform pg_temp.assert_eq('re-apply keeps the converted name', v_doc ->> 'name', 'Work');

    select doc, deleted_at into v_doc, v_deleted_at
    from sync_profiles where id = 'legacy-profile-2';
    perform pg_temp.assert_eq('re-apply keeps the tombstone field', v_doc ->> 'deletedAt', '2026-01-01T00:00:00Z');
    perform pg_temp.assert_eq('re-apply keeps the tombstone column', v_deleted_at, 1767225600000::bigint);
end
$$;

rollback;
