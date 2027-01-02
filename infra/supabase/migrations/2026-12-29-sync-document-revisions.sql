-- #4133: a push acknowledgement and the event it published name the same row revision.
--
-- ## Fingerprint
-- md5 of `pg_proc.prosrc` for the function installed by this migration:
--
--   a95a0cc4bc2e40c370e75ad6a2168ddc  sync_read_row(p_type text, p_profile text, p_entity text)
--
do $migration$
declare
    v_type text;
    v_table text;
    v_protocol integer := (public.sync_protocol_policy() ->> 'currentProtocolVersion')::integer;
begin
    -- Every push reads this ledger before any document write. Drain existing
    -- writes and keep new ones behind the revision defaults and the new events.
    lock table public.sync_applied_patches in access exclusive mode;

    foreach v_type in array array['profile', 'task', 'note', 'project', 'tag', 'tag_group', 'time_entry'] loop
        v_table := public.sync_table_for(v_type);
        execute format('alter table public.%I alter column server_version set default 1', v_table);
        -- Old creates returned 1 even when the stored counter was zero. Every
        -- other old accepted revision is already in the row counter's range.
        execute format('update public.%I set server_version = 1 where server_version = 0', v_table);

        -- An old event lacks its own revision. Leave it intact and append a
        -- fresh snapshot so a client past the old feed can refresh its shadow.
        -- A deleted profile gets its own snapshot, without replaying its content.
        -- Locally the migration chain can be replayed. A snapshot already
        -- published at this revision is still the same snapshot.
        execute format($snapshot$
            insert into public.sync_events (owner_id, profile_id, entity_type, entity_id, event_type,
                                            protocol_version, data, hlc, server_ts)
            select r.owner_id, r.profile_id, $1, r.id, 'updated', $2,
                   r.doc || jsonb_build_object('serverVersion', r.server_version)
                   || case when $1 = 'profile' and r.deleted_at is not null then
                       jsonb_build_object('deletedAt', to_char(
                           to_timestamp(r.deleted_at / 1000.0) at time zone 'UTC',
                           'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'
                       )) else '{}'::jsonb end,
                   null, (extract(epoch from now()) * 1000)::bigint
            from public.%I r
            where not exists (
                select from public.sync_profiles p
                where r.profile_id <> '' and p.owner_id = r.owner_id and p.profile_id = ''
                  and p.id = r.profile_id and p.deleted_at is not null
            ) and not exists (
                select from public.sync_events e
                where e.owner_id = r.owner_id and e.profile_id = r.profile_id
                  and e.entity_type = $1 and e.entity_id = r.id
                  and e.data -> 'serverVersion' = to_jsonb(r.server_version)
            )
        $snapshot$, v_table) using v_type, v_protocol;
    end loop;

    -- sync_batch_apply captures this payload under the owner lock and inside
    -- the same transaction as the patch result and the idempotency ledger.
    -- The read RPCs send the stored payload unchanged on both wires.
    create or replace function public.sync_read_row(p_type text, p_profile text, p_entity text)
    returns jsonb
    language plpgsql
    stable
    security definer
    set search_path = public, pg_temp
    as $read_row$
    declare
        v_owner uuid := auth.uid();
        v_doc jsonb;
    begin
        if v_owner is null then
            return null;
        end if;

        execute format(
            'select doc || jsonb_build_object(''serverVersion'', server_version) from public.%I '
            'where id = $1 and owner_id = $2 and profile_id = $3',
            public.sync_table_for(p_type)
        ) into v_doc using p_entity, v_owner, p_profile;
        return v_doc;
    end;
    $read_row$;
end;
$migration$;
