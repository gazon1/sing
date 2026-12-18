-- The profile snapshot's boundary must be a commit watermark, not a number.
--
-- `boundaryLsn` tells the client which of the feed's events the snapshot already
-- carries: an event at or below the boundary is skipped, an event above it is
-- applied. The boundary was `max(lsn)` over the account's events, and that was
-- wrong in a way no client could detect.
--
-- `sync_events.lsn` comes from a sequence (`nextval('sync_events_lsn_seq')`). A
-- sequence gives values in call order and says nothing about commit order: a
-- transaction that took LSN 100 can still be running when a transaction that took
-- LSN 101 commits. So `max(lsn)` was not a statement about what had been
-- committed -- it was a statement about what had been *numbered*. The race:
--
--   1. Transaction A writes a profile, takes LSN 100, and has not committed.
--   2. Transaction B writes another document of the same account, takes LSN 101,
--      and commits.
--   3. The client calls `sync_profile_snapshot()`. It sees B's event, so the
--      boundary is 101. It cannot see A's row, because A has not committed.
--   4. A commits.
--   5. The client skips A's event -- 100 <= 101 -- and A's profile change is
--      gone. No feed will carry it again: the sender believes it succeeded.
--
-- The fix is to stop treating the LSN as a watermark and make it one. Every write
-- of an account and the snapshot of that account now take the same transaction
-- advisory lock, keyed by the account, before they touch anything:
--
--   - `sync_batch_apply` takes it before the first row is written and before any
--     event is numbered. It is held until the transaction ends, so an account's
--     events are numbered and committed in the same order.
--   - `sync_profile_snapshot()` takes it before it reads the boundary and the
--     profile rows.
--
-- With both under the same lock, the two orders are the only ones that can happen:
--
--   - The write took the lock first: the snapshot waits for it to commit, and then
--     sees both the event and the row it wrote, so the boundary covers the change
--     and the snapshot carries it.
--   - The snapshot took the lock first: the write cannot start, so it cannot be
--     numbered, so it cannot be below the boundary the snapshot is about to read.
--     The event arrives later, above the boundary, and the feed applies it.
--
-- The lock is transaction-scoped: it is released on commit, on rollback and on
-- error, and it is keyed by the account, so two accounts never wait for each other.
--
-- `sync_profile_snapshot()` is `volatile` for this reason: it waits, and a `stable`
-- function is allowed to be evaluated once per statement, which is not a promise
-- this function can keep.
--
-- `MAX(lsn)` is still the boundary -- it is the right number once the ordering is
-- real. What changed is that the ordering is now a fact about commits rather than
-- a fact about a sequence.
--
-- See ADR `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot`.
--
-- ## Why the name says `snapshot3`
--
-- Migrations are applied in filename order. This file replaces both
-- `sync_profile_snapshot()` (from `2026-12-18-sync-profile-snapshot2-boundary.sql`)
-- and `sync_batch_apply()` (from `2026-10-07-sync_schema.sql`), so it has to sort
-- after both of them; the `3` is what puts it after the `2`.
--
-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as installed:
--
--   01c27315f9ee9ee2f921f32d19f4bfae  sync_owner_lock_key(p_owner uuid)
--   e639e479dfb67b9e8b232c6a29c1e877  sync_batch_apply(p_patches jsonb)
--   a7e6358c465ddc3f5377bb7ef3140a32  sync_profile_snapshot()

-- The lock key: one bigint per account. The hash is stable across servers and
-- across restarts, so every writer of an account computes the same key without
-- storing anything.
create or replace function public.sync_owner_lock_key(p_owner uuid)
returns bigint
language sql
immutable
as $fn$
    select pg_catalog.hashtextextended(p_owner::text, 0);
$fn$;

revoke all on function public.sync_owner_lock_key(uuid) from public, anon, authenticated;

-- The entry point the client calls. The body is the one from
-- `2026-10-07-sync_schema.sql`, unchanged except for the owner lock below: this
-- file exists to add the lock, not to change what a patch means.
create or replace function public.sync_batch_apply(p_patches jsonb)
returns jsonb
language plpgsql
volatile
security definer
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
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if jsonb_typeof(coalesce(p_patches, '[]'::jsonb)) <> 'array' then
        raise exception 'patches must be a json array' using errcode = '22023';
    end if;

    -- The account's writes are serialized (ADR
    -- `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot`).
    -- The lock is taken before the first row is touched and before any event takes
    -- an LSN, and it is held until this transaction ends. That is what makes the
    -- LSN order of an account's events the order they commit in, and it is what
    -- lets `sync_profile_snapshot()` treat `max(lsn)` as a commit watermark: the
    -- snapshot holds the same lock, so it cannot read a boundary while a write of
    -- this account is still in flight.
    perform pg_catalog.pg_advisory_xact_lock(public.sync_owner_lock_key(v_owner));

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

        -- `v_touched > 0` rather than `= 1`: an update returns the row's new
        -- server_version, which is greater than 1 for every change after the first.
        -- Checking `= 1` silently skipped every update event after a row's creation.
        if v_touched > 0 then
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

-- The snapshot of the account's profile documents, and the position it was taken at.
create or replace function public.sync_profile_snapshot()
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_profiles jsonb;
    v_boundary_lsn bigint;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    -- The same lock `sync_batch_apply` takes. It is what makes the boundary below
    -- a commit watermark: while this transaction holds it, no write of this account
    -- is in flight, so every event at or below the boundary has committed and its
    -- row is visible below, and no event above it exists yet.
    perform pg_catalog.pg_advisory_xact_lock(public.sync_owner_lock_key(v_owner));

    -- The boundary is the account's newest event at the moment this snapshot is
    -- read. An event at or below it was committed before the rows below were read,
    -- so the snapshot already carries it; an event above it was committed after,
    -- so the snapshot does not and the client has to apply it.
    select coalesce(max(e.lsn), 0)
    into v_boundary_lsn
    from public.sync_events e
    where e.owner_id = v_owner;

    select coalesce(jsonb_agg(
        p.doc
        || jsonb_build_object('id', p.id, 'userId', p.owner_id)
        || case
               when p.deleted_at is not null and not (p.doc ? 'deletedAt') then
                   jsonb_build_object(
                       'deletedAt',
                       to_char(
                           to_timestamp(p.deleted_at / 1000.0) at time zone 'UTC',
                           'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'
                       )
                   )
               else '{}'::jsonb
           end
        order by p.id
    ), '[]'::jsonb)
    into v_profiles
    from public.sync_profiles p
    where p.owner_id = v_owner
      and p.profile_id = '';

    return jsonb_build_object('profiles', v_profiles, 'boundaryLsn', v_boundary_lsn);
end;
$fn$;

revoke all on function public.sync_profile_snapshot() from public, anon, authenticated;
grant execute on function public.sync_profile_snapshot() to authenticated;
grant execute on function public.sync_profile_snapshot() to service_role;

revoke all on function public.sync_batch_apply(jsonb) from public, anon, authenticated;
grant execute on function public.sync_batch_apply(jsonb) to authenticated;
grant execute on function public.sync_batch_apply(jsonb) to service_role;
