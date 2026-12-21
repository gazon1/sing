-- The server refuses to resurrect a deleted profile.
--
-- ## What was wrong
--
-- A profile's deletion travels as a document: the tombstone is the `deletedAt`
-- field of the profile's own row, in the account scope, so a device working in
-- another profile still learns that the profile is gone (ADR
-- `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`).
--
-- But the tombstone was only ever *recorded*. Nothing stopped the server from
-- accepting a write that targets a profile it has already deleted: a device that
-- was offline when the profile was deleted still held the profile, still pushed
-- its rows, and the server merged them. The profile's own document kept its
-- tombstone, so the profile did not come back as a live row -- but the namespace
-- did come back as a namespace with content in it, and a stale backup restored
-- the same way. That is the resurrection the epic names (#3543): a deleted profile
-- id that a stale client or an old backup can fill again.
--
-- ## What this file decides
--
-- 1. `sync_batch_apply` reads the tombstone before it applies anything. A patch
--    that targets a deleted profile is refused with `profile_deleted` -- and the
--    refusal names the profile, so the client can tell it apart from a transient
--    failure.
-- 2. The check is per patch, not per batch: one patch for a dead namespace does
--    not hold up the patches for the namespaces that are alive.
-- 3. A patch that only deletes is still let through. The rows of a deleted
--    profile are cleaned up by their own deletions, and refusing those would
--    leave the server holding content under a namespace nobody can reach.
-- 4. The account's writes are serialized again. `sync_batch_apply` takes the
--    owner advisory lock that `2026-12-18-sync-profile-snapshot3-owner-lock.sql`
--    gave it, and that `2026-12-18-sync-protocol-compatibility.sql` dropped when
--    it re-created the function. Without it the snapshot's `boundaryLsn` stops
--    being a commit watermark, and a concurrent delete of a profile and a write
--    into its namespace are no longer ordered against each other. See the
--    "The lock" section below.
--
-- ## The lock
--
-- `sync_owner_lock_key()` is one bigint per account, and both the snapshot and
-- the writes of that account take the same transaction advisory lock. That is
-- what makes `max(lsn)` a commit watermark rather than a statement about what a
-- sequence has numbered: while the lock is held, no write of the account is in
-- flight, so every event at or below the boundary has committed and its row is
-- visible to the snapshot.
--
-- The lock belongs before the tombstone read and before the idempotency read,
-- because both of those are answers about the account's state, and an answer
-- taken while another transaction of the same account is still writing is not
-- an answer about the account. It is taken after the authentication and the
-- format checks, which are about the request rather than about the account.
--
-- See ADR `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot`.
--
-- ## Where the tombstone lives
--
-- A profile is a document in the account scope, so the profile's own row is
-- `(owner_id, id = the profile id, profile_id = '')` in `sync_profiles`, and its
-- `deleted_at` is the server's tombstone. The check reads that row: for a patch
-- for the profile itself it is the patch's entity, for a patch for a row under
-- the profile it is the patch's scope.
--
-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as installed:
--
--   5cb362030c42d1ab5d2eb76d141cdcbe  sync_batch_apply(p_patches jsonb)
--
-- The fingerprint is of the body the file installs, and the body is what the
-- server runs: a mismatch later means the function drifted, not that somebody
-- reformatted SQL. Re-derive with
-- `select md5(prosrc) from pg_proc where proname = 'sync_batch_apply'`.
--
-- The body is the one `2026-12-18-sync-protocol-compatibility.sql` installed,
-- with the tombstone check added and the owner lock restored. It is re-created
-- here rather than patched in place because the server has no other way to
-- change a function body: a migration that says what it means is the whole of
-- the change.
--
-- The lock is restored rather than introduced here: it belongs to the account's
-- writes, and the function that took it was re-created without it when the
-- compatibility gate was added. A server that runs the migrations in order
-- holds the lock again from this file onwards.
--
-- See ADR `2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md`.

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
    v_policy   jsonb;
    v_min      int;
    v_max      int;
    v_current  int;
    v_version  int;
    v_ver_type text;
    v_ver_text text;
    v_ver_num  numeric;
    v_target   text;
    v_deleted  bigint;
    v_cleans   boolean;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if jsonb_typeof(coalesce(p_patches, '[]'::jsonb)) <> 'array' then
        raise exception 'patches must be a json array' using errcode = '22023';
    end if;

    -- The account's writes are serialized (ADR
    -- `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot`).
    --
    -- The lock is taken here, before anything is read about the account: the
    -- tombstone below, the idempotency ledger, the first write and the first
    -- event. `sync_profile_snapshot()` takes the same lock, so while this
    -- transaction holds it no write of this account is in flight and no snapshot
    -- of this account is being read -- which is what makes the snapshot's
    -- `boundaryLsn` a commit watermark rather than a statement about what a
    -- sequence has numbered.
    --
    -- It is released when this transaction ends, whether it commits, rolls back
    -- or fails, and it is keyed by the account, so two accounts never wait for
    -- each other.
    perform pg_catalog.pg_advisory_xact_lock(public.sync_owner_lock_key(v_owner));

    -- The compatibility policy (#3759). One place says which protocol versions the
    -- server accepts and which it emits; this function reads it rather than
    -- repeating a number.
    v_policy := public.sync_protocol_policy();
    v_min    := (v_policy ->> 'minProtocolVersion')::int;
    v_max    := (v_policy ->> 'maxProtocolVersion')::int;
    v_current:= (v_policy ->> 'currentProtocolVersion')::int;

    -- The gate runs over the WHOLE batch before anything is applied, so an
    -- incompatible batch cannot half-apply: either every patch in it is
    -- applied, or none of it is.
    --
    -- A patch that was already applied is answered from the idempotency table and
    -- mutates nothing, so its version does not gate the batch: a client that
    -- retries an old patch after the policy moved on gets its original answer
    -- back instead of being told it is too old for a change that already
    -- happened. The rule is in the ADR and the regression test.
    for p in select * from jsonb_array_elements(p_patches) loop
        if exists (
            select 1 from sync_applied_patches ap
            where ap.owner_id = v_owner and ap.patch_id = p ->> 'patchId'
        ) then
            continue;
        end if;

        -- The version the patch spoke, and whether it said one at all.
        --
        -- Three states, not two:
        --
        --   * the patch says NOTHING about its version -- a legacy patch, and it
        --     gets the oldest version the server accepts;
        --   * the patch says a whole number -- a version, checked against the
        --     accepted range;
        --   * the patch says something the server cannot read -- NOT a legacy
        --     patch. This state used to fall into the first one, so "abc", -1,
        --     1.5, null, true and {} were all read as the oldest accepted
        --     version, and a client that could not state its version wrote
        --     anyway. A legacy client is a client this server understands; a
        --     version it cannot read is a request it cannot understand.
        --
        -- `v_version` stays null when the version is not a number the server can
        -- read. The refusal then names no version, because there is none to
        -- name -- inventing one would say something false about the batch.
        v_version := null;

        if not (p ? 'protocolVersion') then
            v_version := v_min;
        else
            v_ver_type := jsonb_typeof(p -> 'protocolVersion');
            v_ver_text := p ->> 'protocolVersion';

            -- A version is a JSON number that is a whole number. A quoted "1" is
            -- a string and not a version, "abc" is not a number at all, 1.5 is
            -- not a whole version, and null is the absence of a value -- which is
            -- the legacy state, and it was handled above.
            --
            -- The number is read as `numeric` before it is read as an integer: an
            -- integer cast of a value outside its range raises, and a client must
            -- not be able to make the server fail by sending a large number.
            if v_ver_type = 'number'
               and v_ver_text ~ '^-?[0-9]+(\.0+)?$'
               and length(v_ver_text) <= 19
            then
                v_ver_num := v_ver_text::numeric;
                if v_ver_num = trunc(v_ver_num)
                   and v_ver_num >= -2147483648
                   and v_ver_num <= 2147483647
                then
                    v_version := v_ver_num::int;
                end if;
            end if;
        end if;

        if v_version is null or v_version < v_min or v_version > v_max then
            return jsonb_build_object(
                'results', '[]'::jsonb,
                'rejected', true,
                'error', 'unsupported_protocol_version',
                'protocolVersion', v_version,
                'minProtocolVersion', v_min,
                'maxProtocolVersion', v_max,
                'updateRequired', true,
                'applied', 0,
                'created', 0,
                'lost', 0,
                'failed', jsonb_array_length(p_patches)
            );
        end if;
    end loop;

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

        -- The tombstone of a profile is the server's own row state, and it is
        -- final: the profile id is never given back. A patch that targets a
        -- deleted profile therefore cannot be delivered, and it is refused instead
        -- of applied.
        --
        -- Where the tombstone lives: a profile is a document in the account scope,
        -- so the profile's own row is (owner_id, id = the profile id,
        -- profile_id = ''). Its `deleted_at` is what says the profile is gone.
        --
        -- Two kinds of patch are read against it:
        --
        --   * a patch for the profile itself -- a rename by a device that has not
        --     learned about the deletion, or a repeated delete. The profile's own row
        --     is the tombstone, so this is the check that stops a stale device from
        --     writing a deleted profile back into existence;
        --   * a patch for a row that lives under the profile -- the tasks, notes and
        --     the rest of the namespace. The scope's profile is the tombstone, so
        --     this is the check that stops an offline device from filling a deleted
        --     profile's namespace again.
        --
        -- A patch that only deletes is still let through. The rows of a deleted
        -- profile are cleaned up by their own deletions, and refusing those would
        -- leave the server holding content under a namespace nobody can reach.
        v_target := case when v_type = 'profile' then v_entity else v_profile end;

        -- A patch is a cleanup only when every one of its operations is a real
        -- deletion: the field is `deletedAt` and the operation carries a value.
        --
        -- The value matters. The server writes the operation's value into the
        -- row's document and turns it into the row's `deleted_at`, so an
        -- operation that carries no value does not delete anything -- it writes
        -- an empty tombstone over the one the server holds, and a row whose
        -- document says "not deleted" is a row the account can see alive again.
        -- Such an operation is not a deletion, and a patch that carries it is
        -- refused like any other write into a dead namespace.
        --
        -- An empty set of operations is not a cleanup either: it deletes nothing,
        -- and letting it past the check would answer a patch that changes
        -- nothing as if the profile were alive.
        v_cleans := jsonb_array_length(v_ops) > 0
            and not exists (
                select 1
                from jsonb_array_elements(v_ops) op
                where op ->> 'field' is distinct from 'deletedAt'
                   or jsonb_typeof(coalesce(op -> 'value', 'null'::jsonb)) = 'null'
            );

        if v_target is not null and v_target <> '' then
            select deleted_at into v_deleted
            from sync_profiles
            where owner_id = v_owner and id = v_target and profile_id = '';

            if v_deleted is not null and not v_cleans then
                v_failed := v_failed + 1;
                v_results := v_results || jsonb_build_array(
                    jsonb_build_object('patchId', p ->> 'patchId', 'ok', false, 'cached', false,
                                       'conflict', true, 'error', 'profile_deleted')
                );
                continue;
            end if;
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
                v_current,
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
