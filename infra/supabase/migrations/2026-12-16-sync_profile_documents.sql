-- The profile as a document.
--
-- Until now the profile record was the one part of an account that did not
-- travel: the server kept a profile table of its own, and the client protocol had
-- no `DocType.Profile` to carry it. A profile deleted on one device was therefore
-- never learned about by the others — the deletion had nowhere to live, and a
-- server that only ever added profiles had nowhere to put it.
--
-- This migration gives the profile the same shape every other document has, so
-- the apply, read and feed machinery the other six types use carries it without a
-- second implementation:
--
--   - `doc` holds the document (the profile's fields, and the `deletedAt`
--     tombstone), and the per-field merge compares the fields inside it;
--   - `field_versions` holds the clock of every field, which is what orders them;
--   - `deleted_at` is the server's own column, filled from the document — the
--     same way `sync_apply_ops` fills it for every other type;
--   - `profile_id` is the scope the row lives in, and it is empty for a profile:
--     a profile belongs to the account, not to one of the account's profiles, so
--     every device of the account has to learn about it. `sync_events_since`
--     already hands an event whose `profile_id` is empty to every profile's feed.
--
-- Existing rows are converted before the legacy columns are dropped. The legacy
-- columns hold a profile as columns, while the document form is a JSON object
-- with the wire names (`colorIdx`, `isDefault`, `createdAt`, `updatedAt`), so a
-- migration that only altered the table would erase every existing profile. The
-- conversion is guarded by the presence of the old columns and only touches rows
-- whose document is still empty, so re-applying the migration does not overwrite
-- a document already written.
--
-- `created_at` and `updated_at` stay as the document table's own typed columns
-- (`sync_apply_ops` and `sync_insert_row` maintain them for every type); their
-- values are also copied into the document as `createdAt`/`updatedAt` before the
-- remaining legacy columns go.
--
-- See ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.

-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as captured:
--
--   85088ce7647b1a37027e761a9090c5c9  sync_table_for(p_type text)
--
-- The fingerprint is of the body the file installs, and the body is what the
-- server runs: a mismatch later means the function drifted, not that somebody
-- reformatted SQL. Re-derive with
-- `select md5(prosrc) from pg_proc where proname like 'sync\_%'`.

-- Add the document columns first: the data transfer below writes into them.
alter table sync_profiles
    add column if not exists profile_id text not null default '',
    add column if not exists doc jsonb not null default '{}'::jsonb,
    add column if not exists deleted_at bigint;

-- Move existing profile rows from the legacy columns into the document. The
-- timestamps are stored as ISO-8601 strings, the wire form the client's Instant
-- serializer uses; the old columns are epoch milliseconds. `field_versions` keys
-- are renamed alongside the fields so the per-field merge compares the right
-- clocks after the move. Only an empty doc is migrated: a document written by a
-- newer client, or by an earlier application of this migration, is kept as is.
do $migrate_profiles$
declare
    v_has_legacy_columns boolean;
begin
    select exists (
        select 1
        from information_schema.columns
        where table_schema = 'public'
          and table_name = 'sync_profiles'
          and column_name = 'color_idx'
    ) into v_has_legacy_columns;

    if v_has_legacy_columns then
        update public.sync_profiles p
        set doc = jsonb_build_object(
                'name', coalesce(p.name, ''),
                -- `emoji` was nullable in the legacy table. Preserve NULL as JSON
                -- null instead of inventing an empty emoji; the local entity uses
                -- an empty string only when rendering/storing a value it can hold.
                'emoji', p.emoji,
                'colorIdx', coalesce(p.color_idx, 0),
                'isDefault', coalesce(p.is_default, false),
                'createdAt',
                case
                    when p.created_at is null or p.created_at <= 0 then '1970-01-01T00:00:00Z'
                    else to_char(
                        to_timestamp(p.created_at / 1000.0) at time zone 'UTC',
                        'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'
                    )
                end,
                'updatedAt',
                case
                    when p.updated_at is null or p.updated_at <= 0 then '1970-01-01T00:00:00Z'
                    else to_char(
                        to_timestamp(p.updated_at / 1000.0) at time zone 'UTC',
                        'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'
                    )
                end
            ),
            field_versions =
                (coalesce(p.field_versions, '{}'::jsonb)
                    - 'color_idx' - 'is_default' - 'created_at' - 'updated_at')
                || jsonb_strip_nulls(
                    jsonb_build_object(
                        'name', p.field_versions -> 'name',
                        'emoji', p.field_versions -> 'emoji',
                        'colorIdx',
                        coalesce(p.field_versions -> 'color_idx', p.field_versions -> 'colorIdx'),
                        'isDefault',
                        coalesce(p.field_versions -> 'is_default', p.field_versions -> 'isDefault'),
                        'createdAt',
                        coalesce(p.field_versions -> 'created_at', p.field_versions -> 'createdAt'),
                        'updatedAt',
                        coalesce(p.field_versions -> 'updated_at', p.field_versions -> 'updatedAt')
                    )
                )
        where coalesce(p.doc, '{}'::jsonb) = '{}'::jsonb;
    end if;
end
$migrate_profiles$;

-- Only after the data has moved into `doc`/`field_versions` do the legacy
-- columns go. `name` is `not null` with no default, so it would refuse every
-- insert the new shape makes.
alter table sync_profiles
    drop column if exists name,
    drop column if exists emoji,
    drop column if exists color_idx,
    drop column if exists is_default;

-- The three access shapes the other document tables have: the live rows, the
-- owner's rows, and the per-field clocks. The old `sync_profiles_owner_idx` on
-- `(owner_id, updated_at)` stays — it is the owner's shape already.
create index if not exists sync_profiles_live_idx
    on sync_profiles (owner_id, profile_id) where deleted_at is null;
create index if not exists sync_profiles_owner_scope_idx
    on sync_profiles (owner_id, profile_id, updated_at);
create index if not exists sync_profiles_field_versions_idx
    on sync_profiles using gin (field_versions);

-- The type lookup the whole protocol goes through: the server reads a type by the
-- name the client sends it under, and a type it does not know is a type every
-- patch of is refused.
create or replace function public.sync_table_for(p_type text)
returns text
language plpgsql
immutable
as $fn$
begin
    return case p_type
        when 'task'        then 'sync_tasks'
        when 'note'        then 'sync_notes'
        when 'project'     then 'sync_projects'
        when 'tag'         then 'sync_tags'
        when 'tag_group'   then 'sync_tag_groups'
        when 'time_entry'  then 'sync_time_entries'
        when 'profile'     then 'sync_profiles'
        else null
    end;
end;
$fn$;

-- The fields the server may write for a profile.
--
-- The list is derived from the client's own model — the names the device puts on
-- the wire, minus the four the server owns — and this table is what the server
-- reads it against. A field absent from this table cannot be written by any
-- patch, whatever the client sends.
--
-- `deletedAt` is in the list, and that is the point of the migration: the
-- deletion of a profile travels as that field, written by the ordinary patch
-- machinery, and the server's `deleted_at` column is filled from the merged
-- document. A field the server refused to take would be a deletion that never
-- reaches the other devices.
--
-- `on conflict do nothing` so re-applying the file is safe.
insert into sync_field_allowlist (entity_type, field, writable) values
    ('profile', 'name', true),
    ('profile', 'emoji', true),
    ('profile', 'colorIdx', true),
    ('profile', 'isDefault', true),
    ('profile', 'createdAt', true),
    ('profile', 'updatedAt', true),
    ('profile', 'deletedAt', true)
on conflict (entity_type, field) do nothing;
