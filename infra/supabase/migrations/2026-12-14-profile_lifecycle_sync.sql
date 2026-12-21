-- Account-wide profile lifecycle, separate from the per-profile document feed.
--
-- `sync_profiles` is the authoritative current-state record. It carries the profile
-- metadata, an optional deletion timestamp and the sequence position of its latest
-- lifecycle change. A tombstone stays in place forever in this version.
--
-- Fingerprint of `pg_proc.prosrc` at capture time:
--   39073f8582d7cbdd7cb9c33db38924a7  profile_lifecycle_delete(p_operation_id text, p_profile_id text)
--   d6cb5180e1248fbdd90149f1c7d8e8cd  profile_lifecycle_since(p_since_lsn bigint, p_limit integer)
--   e6a8e46d905b2b6a32325dfd14a6163b  profile_lifecycle_upsert(p_operation_id text, p_profile jsonb)
--   3daaf7f908a8b60fe2ea8fb2b31a04e2  sync_account_lock(p_owner uuid)
--   3a2ea7ac366ae992d0d3739e3bad90a8  sync_batch_apply(p_patches jsonb)
--   632e3311038b468eb06d44dfb0d23283  sync_profile_lock(p_owner uuid, p_profile text)
begin;

create sequence if not exists sync_profile_lifecycle_lsn_seq;

-- The old table was keyed by a globally unique profile id, which cannot represent two
-- accounts that both own the literal `default` profile. Rebuild it without losing rows.
--
-- The rebuild is guarded, so the file can be applied twice: the local-stack recipe
-- applies every migration in a loop, and a second run must not fail on a table that
-- is already in the new shape.
do $$
begin
    if exists (
        select 1 from information_schema.columns
        where table_schema = 'public'
          and table_name = 'sync_profiles'
          and column_name = 'profile_lifecycle_lsn'
    ) then
        raise notice 'sync_profiles already carries the lifecycle columns; skipping the rebuild';
        return;
    end if;

    alter table sync_profiles rename to sync_profiles_before_lifecycle;

    create table sync_profiles (
        id text not null,
        owner_id uuid not null references auth.users(id) on delete cascade,
        name text not null,
        emoji text,
        color_idx integer not null default 0,
        is_default boolean not null default false,
        created_at bigint not null default 0,
        updated_at bigint not null default 0,
        field_versions jsonb not null default '{}'::jsonb,
        server_version bigint not null default 0,
        deleted_at bigint,
        profile_lifecycle_lsn bigint not null default nextval('sync_profile_lifecycle_lsn_seq'::regclass),
        last_operation_id text,
        primary key (owner_id, id)
    );

    insert into sync_profiles (
        id, owner_id, name, emoji, color_idx, is_default, created_at, updated_at,
        field_versions, server_version
    )
    select
        id, owner_id, name, emoji, color_idx, is_default, created_at, updated_at,
        field_versions, server_version
    from sync_profiles_before_lifecycle
    order by owner_id, updated_at, id;

    drop table sync_profiles_before_lifecycle;
end
$$;

create unique index if not exists sync_profiles_lifecycle_idx
    on sync_profiles (owner_id, profile_lifecycle_lsn);
create index if not exists sync_profiles_owner_idx
    on sync_profiles (owner_id, updated_at);

alter table sync_profiles enable row level security;
drop policy if exists sync_profiles_owner_policy on sync_profiles;
create policy sync_profiles_owner_policy on sync_profiles
    for all to authenticated
    using      (owner_id = (select auth.uid()))
    with check (owner_id = (select auth.uid()));

revoke all on sync_profiles from anon, authenticated;
grant all on sync_profiles to service_role;
grant usage, select on sequence sync_profile_lifecycle_lsn_seq to service_role;

-- Minimal operation ledger for profile lifecycle upserts.
--
-- `sync_profiles.last_operation_id` only remembers the *latest* operation applied to
-- a profile, so a retry of an older operation (after a newer one landed) cannot be
-- recognised as stale by that column alone. This table records every processed
-- operation id together with the result it produced, keyed by (owner, operation),
-- so a repeat is reported stale against the current row instead of overwriting it.
-- The unique key also serialises concurrent processing of one operation id.
create table if not exists profile_lifecycle_operations (
    owner_id uuid not null references auth.users(id) on delete cascade,
    operation_id text not null,
    result jsonb not null,
    created_at timestamptz not null default now(),
    primary key (owner_id, operation_id)
);

alter table profile_lifecycle_operations enable row level security;
revoke all on profile_lifecycle_operations from anon, authenticated;
grant all on profile_lifecycle_operations to service_role;

-- Lifecycle mutations and document batch apply take the same transaction-scoped lock.
-- This helper is intentionally not executable by clients.
create or replace function public.sync_profile_lock(p_owner uuid, p_profile text)
returns void
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
begin
    if p_owner is null or p_profile is null or btrim(p_profile) = '' then
        raise exception 'profile is missing' using errcode = '22023';
    end if;
    perform pg_advisory_xact_lock(hashtextextended(p_owner::text || ':' || p_profile, 0));
end;
$fn$;

-- Account-level serialization for profile lifecycle mutations.
--
-- Lifecycle LSNs must follow transaction commit order within an account, not the
-- order in which the PostgreSQL sequence happens to hand out values. Holding an
-- account-scoped transaction advisory lock until the mutation transaction ends
-- makes the next lifecycle mutation wait for that commit, so its LSN is larger.
-- Document operations keep using only the profile lock and are not blocked by
-- this account lock.
create or replace function public.sync_account_lock(p_owner uuid)
returns void
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
begin
    if p_owner is null then
        raise exception 'owner is missing' using errcode = '22023';
    end if;
    perform pg_advisory_xact_lock(hashtextextended(p_owner::text, 0));
end;
$fn$;

create or replace function public.profile_lifecycle_upsert(p_operation_id text, p_profile jsonb)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_id text := nullif(btrim(p_profile ->> 'id'), '');
    v_name text := nullif(btrim(p_profile ->> 'name'), '');
    v_existing sync_profiles%rowtype;
    v_updated bigint;
    v_lsn bigint;
    v_deleted bigint;
    v_exists boolean;
    v_replayed boolean;
    v_result jsonb;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;
    if p_operation_id is null or btrim(p_operation_id) = '' then
        raise exception 'operation id is missing' using errcode = '22023';
    end if;
    if v_id is null or v_name is null then
        raise exception 'profile id and name are required' using errcode = '22023';
    end if;

    perform sync_account_lock(v_owner);
    perform sync_profile_lock(v_owner, v_id);
    select * into v_existing from sync_profiles where owner_id = v_owner and id = v_id;
    v_exists := found;

    if v_exists and v_existing.deleted_at is not null then
        raise exception 'profile_deleted' using errcode = 'P0001';
    end if;

    -- Operation ledger: a repeat of an operation that was already processed never
    -- overwrites a newer state. `last_operation_id` remembers only the *latest*
    -- operation applied to this profile, so a repeat of an older one (after a newer
    -- one landed) cannot be recognised by that column alone. The ledger remembers
    -- every processed operation id, so the repeat is reported stale against the
    -- current row instead of applying it.
    select exists (
        select 1
        from profile_lifecycle_operations
        where owner_id = v_owner and operation_id = p_operation_id
    ) into v_replayed;

    if v_exists and v_replayed and v_existing.last_operation_id is distinct from p_operation_id then
        return jsonb_build_object(
            'profileId', v_existing.id,
            'name', v_existing.name,
            'emoji', v_existing.emoji,
            'colorIdx', v_existing.color_idx,
            'isDefault', v_existing.is_default,
            'createdAt', v_existing.created_at,
            'updatedAt', v_existing.updated_at,
            'deletedAt', v_existing.deleted_at,
            'lifecycleLsn', v_existing.profile_lifecycle_lsn,
            'cached', false,
            'stale', true
        );
    end if;

    if v_exists and v_existing.last_operation_id = p_operation_id then
        return jsonb_build_object(
            'profileId', v_existing.id,
            'name', v_existing.name,
            'emoji', v_existing.emoji,
            'colorIdx', v_existing.color_idx,
            'isDefault', v_existing.is_default,
            'createdAt', v_existing.created_at,
            'updatedAt', v_existing.updated_at,
            'deletedAt', v_existing.deleted_at,
            'lifecycleLsn', v_existing.profile_lifecycle_lsn,
            'cached', true
        );
    end if;

    v_updated := coalesce((p_profile ->> 'updatedAt')::bigint, 0);
    if v_exists and v_updated < v_existing.updated_at then
        return jsonb_build_object(
            'profileId', v_existing.id,
            'name', v_existing.name,
            'emoji', v_existing.emoji,
            'colorIdx', v_existing.color_idx,
            'isDefault', v_existing.is_default,
            'createdAt', v_existing.created_at,
            'updatedAt', v_existing.updated_at,
            'deletedAt', v_existing.deleted_at,
            'lifecycleLsn', v_existing.profile_lifecycle_lsn,
            'cached', false,
            'stale', true
        );
    end if;

    if v_exists then
        update sync_profiles set
            name = v_name,
            emoji = nullif(p_profile ->> 'emoji', ''),
            color_idx = coalesce((p_profile ->> 'colorIdx')::int, 0),
            is_default = coalesce((p_profile ->> 'isDefault')::boolean, false),
            updated_at = greatest(updated_at, v_updated),
            profile_lifecycle_lsn = nextval('sync_profile_lifecycle_lsn_seq'::regclass),
            last_operation_id = p_operation_id
        where owner_id = v_owner and id = v_id
        returning profile_lifecycle_lsn into v_lsn;
    else
        insert into sync_profiles (
            id, owner_id, name, emoji, color_idx, is_default, created_at, updated_at,
            profile_lifecycle_lsn, last_operation_id
        ) values (
            v_id, v_owner, v_name, nullif(p_profile ->> 'emoji', ''),
            coalesce((p_profile ->> 'colorIdx')::int, 0),
            coalesce((p_profile ->> 'isDefault')::boolean, false),
            coalesce((p_profile ->> 'createdAt')::bigint, 0),
            v_updated, nextval('sync_profile_lifecycle_lsn_seq'::regclass), p_operation_id
        ) returning profile_lifecycle_lsn into v_lsn;
    end if;

    select deleted_at into v_deleted from sync_profiles where owner_id = v_owner and id = v_id;
    v_result := jsonb_build_object(
        'profileId', v_id,
        'name', v_name,
        'emoji', nullif(p_profile ->> 'emoji', ''),
        'colorIdx', coalesce((p_profile ->> 'colorIdx')::int, 0),
        'isDefault', coalesce((p_profile ->> 'isDefault')::boolean, false),
        'createdAt', coalesce((p_profile ->> 'createdAt')::bigint, 0),
        'updatedAt', v_updated,
        'deletedAt', v_deleted,
        'lifecycleLsn', v_lsn,
        'cached', false
    );

    -- The ledger remembers what the operation produced, so a repeat of this operation
    -- is recognised even after a newer operation has landed on the profile.
    insert into profile_lifecycle_operations (owner_id, operation_id, result)
    values (v_owner, p_operation_id, v_result)
    on conflict (owner_id, operation_id) do nothing;

    return v_result;
end;
$fn$;

create or replace function public.profile_lifecycle_delete(p_operation_id text, p_profile_id text)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_id text := nullif(btrim(p_profile_id), '');
    v_existing sync_profiles%rowtype;
    v_deleted bigint;
    v_lsn bigint;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;
    if p_operation_id is null or btrim(p_operation_id) = '' then
        raise exception 'operation id is missing' using errcode = '22023';
    end if;
    if v_id is null then
        raise exception 'profile id is missing' using errcode = '22023';
    end if;

    perform sync_account_lock(v_owner);
    perform sync_profile_lock(v_owner, v_id);
    select * into v_existing from sync_profiles where owner_id = v_owner and id = v_id;

    if found and v_existing.deleted_at is not null then
        return jsonb_build_object(
            'profileId', v_existing.id,
            'deletedAt', v_existing.deleted_at,
            'lifecycleLsn', v_existing.profile_lifecycle_lsn,
            'cached', v_existing.last_operation_id = p_operation_id,
            'alreadyDeleted', true
        );
    end if;

    v_deleted := (extract(epoch from now()) * 1000)::bigint;
    if found then
        update sync_profiles set
            deleted_at = v_deleted,
            updated_at = greatest(updated_at, v_deleted),
            profile_lifecycle_lsn = nextval('sync_profile_lifecycle_lsn_seq'::regclass),
            last_operation_id = p_operation_id
        where owner_id = v_owner and id = v_id
        returning profile_lifecycle_lsn into v_lsn;
    else
        insert into sync_profiles (
            id, owner_id, name, emoji, color_idx, is_default, created_at, updated_at,
            deleted_at, profile_lifecycle_lsn, last_operation_id
        ) values (
            v_id, v_owner, '', null, 0, false, 0, v_deleted,
            v_deleted, nextval('sync_profile_lifecycle_lsn_seq'::regclass), p_operation_id
        ) returning profile_lifecycle_lsn into v_lsn;
    end if;

    delete from sync_tasks       where owner_id = v_owner and profile_id = v_id;
    delete from sync_notes       where owner_id = v_owner and profile_id = v_id;
    delete from sync_projects    where owner_id = v_owner and profile_id = v_id;
    delete from sync_tags        where owner_id = v_owner and profile_id = v_id;
    delete from sync_tag_groups  where owner_id = v_owner and profile_id = v_id;
    delete from sync_time_entries where owner_id = v_owner and profile_id = v_id;
    delete from sync_events      where owner_id = v_owner and profile_id = v_id;

    return jsonb_build_object(
        'profileId', v_id,
        'deletedAt', v_deleted,
        'lifecycleLsn', v_lsn,
        'cached', false,
        'alreadyDeleted', false
    );
end;
$fn$;

create or replace function public.profile_lifecycle_since(p_since_lsn bigint, p_limit integer)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    return coalesce((
        select jsonb_agg(
            jsonb_build_object(
                'profileId', p.id,
                'name', p.name,
                'emoji', p.emoji,
                'colorIdx', p.color_idx,
                'isDefault', p.is_default,
                'createdAt', p.created_at,
                'updatedAt', p.updated_at,
                'deletedAt', p.deleted_at,
                'lifecycleLsn', p.profile_lifecycle_lsn
            ) order by p.profile_lifecycle_lsn
        )
        from (
            select * from sync_profiles
            where owner_id = v_owner and profile_lifecycle_lsn > coalesce(p_since_lsn, 0)
            order by profile_lifecycle_lsn
            limit least(greatest(coalesce(p_limit, 50), 1), 500)
        ) p
    ), '[]'::jsonb);
end;
$fn$;

-- The batch entry point is re-created only to add the tombstone check. Its existing
-- merge, idempotency and event semantics are otherwise unchanged.
create or replace function public.sync_batch_apply(p_patches jsonb)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner    uuid := auth.uid();
    p          jsonb;
    v_seen     jsonb;
    v_type     text;
    v_entity   text;
    v_profile  text;
    v_ops      jsonb;
    v_doc      jsonb;
    v_hlc      jsonb;
    v_legacy   boolean;
    v_touched  int;
    v_writable int;
    v_lost     boolean;
    v_created  int := 0;
    v_applied  int := 0;
    v_lost_cnt int := 0;
    v_failed   int := 0;
    v_results  jsonb := '[]'::jsonb;
    v_merged   jsonb;
    v_deleted  bigint;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if jsonb_typeof(coalesce(p_patches, '[]'::jsonb)) <> 'array' then
        raise exception 'patches must be a json array' using errcode = '22023';
    end if;

    for p in select * from jsonb_array_elements(p_patches) loop
        select ap.result into v_seen
        from sync_applied_patches ap
        where ap.owner_id = v_owner and ap.patch_id = p ->> 'patchId';

        if v_seen is not null then
            v_results := v_results || jsonb_build_array(v_seen || jsonb_build_object('cached', true));
            continue;
        end if;

        v_type    := p ->> 'entityType';
        v_entity  := p ->> 'entityId';
        v_profile := p ->> 'profileId';
        v_ops     := coalesce(p -> 'ops', '[]'::jsonb);
        v_doc     := coalesce(p -> 'doc', '{}'::jsonb);

        if v_type is null or v_entity is null or v_profile is null then
            raise exception 'patch % is missing entityType, entityId or profileId',
                p ->> 'patchId' using errcode = '22023';
        end if;

        if sync_table_for(v_type) is null then
            raise exception 'unknown entity type %', v_type using errcode = '22023';
        end if;

        perform sync_profile_lock(v_owner, v_profile);
        select deleted_at into v_deleted
        from sync_profiles
        where owner_id = v_owner and id = v_profile;

        if v_deleted is not null then
            v_failed := v_failed + 1;
            v_results := v_results || jsonb_build_array(
                jsonb_build_object('patchId', p ->> 'patchId', 'ok', false, 'cached', false,
                                   'conflict', true, 'permanent', true, 'error', 'profile_deleted')
            );
            continue;
        end if;

        if p ->> 'hlc' is null then
            v_legacy := true;
            v_hlc    := jsonb_build_object(
                'p', coalesce(sync_to_millis(p, 'timestampMs'), 0), 'c', 0, 'n', 'legacy'
            );
            select coalesce(
                jsonb_agg(jsonb_build_object('field', k, 'op', 'set', 'value', v_doc -> k)),
                '[]'::jsonb
            ) into v_ops
            from jsonb_object_keys(v_doc) as k;
        else
            v_legacy := false;
            v_hlc    := coalesce(
                p -> 'hlc',
                jsonb_build_object(
                    'p', coalesce(sync_to_millis(p, 'timestampMs'), 0), 'c', 0, 'n', 'unknown'
                )
            );
        end if;

        v_writable := sync_writable_op_count(v_type, v_ops);
        if v_writable = 0 then
            v_failed := v_failed + 1;
            v_results := v_results || jsonb_build_array(
                jsonb_build_object('patchId', p ->> 'patchId', 'ok', false, 'cached', false,
                                   'conflict', false, 'error', 'field_not_writable')
            );
            continue;
        end if;

        v_touched := sync_apply_ops(v_type, v_profile, v_entity, v_ops, v_hlc);
        v_lost    := false;

        if v_touched = 0 then
            select coalesce(jsonb_object_agg(op ->> 'field', op -> 'value'), '{}'::jsonb)
            into v_merged
            from jsonb_array_elements(v_ops) op
            where exists (
                select 1 from sync_field_allowlist a
                where a.entity_type = v_type and a.field = op ->> 'field' and a.writable
            );

            if sync_row_exists(v_type, v_profile, v_entity) then
                v_lost     := true;
                v_lost_cnt := v_lost_cnt + 1;
            elsif sync_insert_row(v_type, v_profile, v_entity, v_merged, v_hlc) = 1 then
                v_created := v_created + 1;
                v_touched := 1;
            else
                v_failed := v_failed + 1;
                v_results := v_results || jsonb_build_array(
                    jsonb_build_object('patchId', p ->> 'patchId', 'ok', false, 'cached', false,
                                       'conflict', false, 'error', 'row_unavailable')
                );
                continue;
            end if;
        else
            v_applied := v_applied + 1;
        end if;

        v_results := v_results || jsonb_build_array(
            jsonb_build_object('patchId', p ->> 'patchId', 'ok', true, 'cached', false,
                               'lost', v_lost, 'legacy', v_legacy, 'newVersion', v_touched)
        );

        insert into sync_applied_patches (owner_id, patch_id, entity_id, entity_type, applied_at, result)
        values (
            v_owner, p ->> 'patchId', v_entity, v_type,
            (extract(epoch from now()) * 1000)::bigint,
            jsonb_build_object('patchId', p ->> 'patchId', 'ok', true, 'cached', false,
                               'lost', v_lost, 'legacy', v_legacy, 'newVersion', v_touched)
        )
        on conflict do nothing;

        if v_touched = 1 then
            insert into sync_events (owner_id, profile_id, entity_type, entity_id, event_type,
                                     protocol_version, data, hlc, server_ts)
            values (
                v_owner, v_profile, v_type, v_entity,
                coalesce(p ->> 'eventType', 'updated'),
                coalesce((p ->> 'protocolVersion')::int, 1),
                coalesce(public.sync_read_row(v_type, v_profile, v_entity), '{}'::jsonb),
                p ->> 'hlc',
                (extract(epoch from now()) * 1000)::bigint
            );
        end if;
    end loop;

    return jsonb_build_object(
        'results', v_results,
        'applied', v_applied,
        'created', v_created,
        'lost',    v_lost_cnt,
        'failed',  v_failed
    );
end;
$fn$;

revoke all on function public.sync_profile_lock(uuid, text) from public, anon, authenticated;
revoke all on function public.sync_account_lock(uuid) from public, anon, authenticated;
revoke all on function public.profile_lifecycle_upsert(text, jsonb) from public, anon, authenticated;
revoke all on function public.profile_lifecycle_delete(text, text) from public, anon, authenticated;
revoke all on function public.profile_lifecycle_since(bigint, integer) from public, anon, authenticated;

grant execute on function public.profile_lifecycle_upsert(text, jsonb) to authenticated;
grant execute on function public.profile_lifecycle_delete(text, text) to authenticated;
grant execute on function public.profile_lifecycle_since(bigint, integer) to authenticated;

grant execute on function public.sync_profile_lock(uuid, text) to service_role;
grant execute on function public.sync_account_lock(uuid) to service_role;
grant execute on function public.profile_lifecycle_upsert(text, jsonb) to service_role;
grant execute on function public.profile_lifecycle_delete(text, text) to service_role;
grant execute on function public.profile_lifecycle_since(bigint, integer) to service_role;

commit;
