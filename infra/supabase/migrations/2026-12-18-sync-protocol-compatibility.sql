-- The server's protocol compatibility policy (#3759).
--
-- ## What was wrong
--
-- `sync_batch_apply` copied the incoming patch's `protocolVersion` into the event it
-- emitted and never looked at it. A client speaking a protocol this server does not
-- understand was therefore merged: its operations were applied, its clocks were
-- compared against the stored ones, and its rows were written. The version was
-- recorded, not enforced -- so the one field that says whether the two ends agree
-- was the one field nobody read.
--
-- The device registry recorded a protocol version too, and it is not the gate either:
-- it is compatibility information for the settings screen, and a device may not have
-- registered at all.
--
-- ## What this file decides
--
-- 1. `sync_protocol_policy()` is the single statement of what the server accepts
--    (`minProtocolVersion`..`maxProtocolVersion`) and what it emits
--    (`currentProtocolVersion`).
-- 2. `sync_batch_apply` checks the WHOLE batch before applying any of it. A batch
--    holding one incompatible patch is refused as a whole: the supported patches in it
--    are not applied either, so a client cannot end up with half of a cycle applied.
-- 3. The refusal is machine-readable: `rejected`, `error`, `protocolVersion`,
--    `minProtocolVersion`, `maxProtocolVersion` and `updateRequired`. A client can tell
--    "your protocol is too old, update the app" from "the server is busy", and it does
--    not have to parse prose to do it.
-- 4. The events the server emits carry the server's own protocol version, not the
--    version the patch claimed. An event says which protocol the server spoke when it
--    wrote it.
-- 5. A patch that was already applied is answered from the idempotency table and
--    mutates nothing, so its version does not gate the batch. A client retrying an
--    old patch after the policy moved on gets its original answer instead of an error
--    about a change that already happened.
-- 6. The version a patch speaks has THREE states, not two. A patch that says
--    nothing about its version is a legacy patch and gets the oldest accepted
--    version. A patch that says a whole number is checked against the accepted
--    range. A patch that says something the server cannot read -- "abc", -1,
--    1.5, null, true, {} -- is neither: it is a request the server cannot
--    understand, and it is refused. The gate used to read that third state as the
--    first one, so a client that could not state its version wrote anyway.
--
-- ## The event schema version
--
-- There is one version, not two. `sync_events.protocol_version` is the protocol
-- version of the event, it is the version the server emits, and it is what a client
-- compares against its own current version before applying an event. The separate
-- `EVENT_SCHEMA_VERSION` constant that named a second, unused version is gone from
-- the client: two constants for one number is a second answer to a question that has
-- one.
--
-- ## Why the gate is not in the device registry
--
-- The registry is a UI surface: it lists the account's installations and says which
-- of them look out of date. Making it the authorisation gate would mean a device
-- that never registered could push anything, and that a registry row could be stale
-- in the direction that matters. The gate belongs where the data is written.
--
-- See ADR `2026-12-18-the-server-enforces-the-protocol-version.md`.
--
-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as installed:
--
--   63fbe16c6e53c12f6839700c3d18cb7d  sync_protocol_policy()
--   2a8e5e78703017c79b0ab66cc496a4ce  sync_batch_apply(p_patches jsonb)
--
-- The fingerprint of `sync_batch_apply` above is the fingerprint of the body
-- *this* file writes. A later migration --
-- `2026-12-21-profile-tombstone-refusal.sql` -- re-creates the function with the
-- tombstone check and the owner lock, so the body the server runs today is that
-- file's, and its fingerprint is that file's.

-- ── The policy ────────────────────────────────────────────────────────────────

-- The protocol versions this server accepts, and the one it emits.
--
-- One function, so that the acceptance gate and the event writer cannot disagree
-- about what "the current protocol" is: they read the same answer.
--
--   minProtocolVersion    the oldest incoming version the server still understands
--   maxProtocolVersion    the newest incoming version the server still understands
--   currentProtocolVersion the version the server writes into the events it emits
--
-- ## What is and is not a version bump
--
-- A version here means a BREAKING change to the meaning of the protocol: a field
-- that changes what it says, an operation that changes what it does, a rule that
-- changes who may write what. Adding a document type is not that -- the
-- capabilities set says which types a client understands, and it grows without a
-- version bump, so that an old client keeps working against a new server.
--
-- The range is closed at both ends: a version below the minimum is a client this
-- server cannot read, and a version above the maximum is a client that may be
-- speaking a protocol this server does not know. Both are refused before any
-- operation is applied.
create or replace function public.sync_protocol_policy()
returns jsonb
language sql
immutable
as $fn$
    select jsonb_build_object(
        'minProtocolVersion', 1,
        'maxProtocolVersion', 1,
        'currentProtocolVersion', 1
    );
$fn$;

-- ── The push path, with the gate ─────────────────────────────────────────────────────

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
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if jsonb_typeof(coalesce(p_patches, '[]'::jsonb)) <> 'array' then
        raise exception 'patches must be a json array' using errcode = '22023';
    end if;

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
