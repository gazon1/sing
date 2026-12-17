-- Capabilities-aware pull and the account's device registry.
--
-- A client's ability to apply a document type is a property of the client, not
-- of one global protocol version: an old build understands the six original
-- types and knows nothing about `profile`, while a new build understands all
-- seven. The server therefore filters `sync_events_since` by the capability set
-- the caller states, and lets an old caller state nothing by default.
--
-- The device registry records which installations of an account are alive, their
-- versions, platforms and capabilities, and when they were last seen. A device
-- without an installation id (an already-released old client) cannot be named
-- individually; its calls to the legacy pull shape leave an account-level
-- observation instead, which is kept separately and expires.
--
-- See ADR `2026-12-17-capabilities-device-registry-and-legacy-clients`.

-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as installed:
--
--   6e578397c10521d9d05fd29492e8e923  sync_legacy_capabilities()
--   8f5630733aa7dbd9c8bb9e230d13c01e  sync_current_capabilities()
--   d955ccaa212c0899edc4dd50a12d852f  sync_device_active_window()
--   f5d73e0d09fe12e8f3eaa5de41654760  sync_events_since(p_since_lsn bigint, p_limit integer, p_profile text, p_capabilities jsonb)
--   60abd1cdabc482a3539a2858d7a5a3e8  sync_register_device(p_device_id text, p_device_name text, p_platform text, p_app_version text, p_protocol_version integer, p_capabilities jsonb)
--   e4e89639ec9e529b00775a5fbbc0737d  sync_list_devices()
--   4327609ab90717ad38fef216b6928a29  sync_delete_device(p_device_id text)

-- ── Tables ────────────────────────────────────────────────────────────────────

create table if not exists public.sync_devices (
    owner_id uuid not null references auth.users(id) on delete cascade,
    device_id text not null,
    device_name text not null default '',
    platform text not null default 'unknown',
    app_version text not null default '',
    protocol_version integer not null default 1,
    capabilities jsonb not null default '[]'::jsonb,
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    primary key (owner_id, device_id)
);

comment on table public.sync_devices is
    'One row per account installation that registered itself through sync_register_device.';

create index if not exists sync_devices_owner_last_seen_idx
    on public.sync_devices (owner_id, last_seen_at desc);

-- An already-released client has no installation id to register with. Its calls
-- to the legacy pull shape are recorded as one aggregate observation per account;
-- it is not a device row and cannot be given a name or deleted as a device.
create table if not exists public.sync_legacy_clients (
    owner_id uuid primary key references auth.users(id) on delete cascade,
    first_seen_at timestamptz not null default now(),
    last_seen_at timestamptz not null default now()
);

comment on table public.sync_legacy_clients is
    'Aggregate last activity of old clients that called sync_events_since without capabilities.';

-- ── Row level security and privileges ────────────────────────────────────────

alter table public.sync_devices enable row level security;
drop policy if exists sync_devices_owner_policy on public.sync_devices;
create policy sync_devices_owner_policy on public.sync_devices
    for all to authenticated
    using      (owner_id = (select auth.uid()))
    with check (owner_id = (select auth.uid()));

alter table public.sync_legacy_clients enable row level security;
drop policy if exists sync_legacy_clients_owner_policy on public.sync_legacy_clients;
create policy sync_legacy_clients_owner_policy on public.sync_legacy_clients
    for all to authenticated
    using      (owner_id = (select auth.uid()))
    with check (owner_id = (select auth.uid()));

revoke all on public.sync_devices from anon, authenticated;
revoke all on public.sync_legacy_clients from anon, authenticated;
grant all on public.sync_devices to service_role;
grant all on public.sync_legacy_clients to service_role;

-- ── Capabilities and freshness, declared once ────────────────────────────────

-- The types that existed before `profile`. Kept in one function so every legacy
-- filter reads the same list; the Kotlin side has the equivalent declaration in
-- `SyncContract.LEGACY_CAPABILITIES`.
create or replace function public.sync_legacy_capabilities()
returns jsonb
language sql
immutable
as $fn$
    select '["note","project","tag","tag_group","task","time_entry"]'::jsonb;
$fn$;

-- Every document type the server currently knows. Kept in one function so the
-- device status comparison and the pull filter cannot disagree.
create or replace function public.sync_current_capabilities()
returns jsonb
language sql
immutable
as $fn$
    select '["note","profile","project","tag","tag_group","task","time_entry"]'::jsonb;
$fn$;

-- The freshness window for a device row or legacy observation. Matches
-- `SyncContract.DEVICE_ACTIVE_WINDOW_DAYS`; the server computes `active`, and
-- the UI trusts that flag rather than keeping a second timeout.
create or replace function public.sync_device_active_window()
returns interval
language sql
immutable
as $fn$
    select interval '30 days';
$fn$;

-- ── Pull path (replaces the old signature; no old overload may remain) ───────

-- Dropping the old signatures is deliberate: leaving a 3-argument overload with a
-- defaulted `p_profile` beside the new 4-argument function makes a two-argument
-- call ambiguous, and leaving a two-argument function lets old calls keep using
-- the unfiltered implementation. The new function has defaults for both trailing
-- parameters, so `sync_events_since(since, limit)` resolves to it.
drop function if exists public.sync_events_since(bigint, integer, text);
drop function if exists public.sync_events_since(bigint, integer);

create or replace function public.sync_events_since(
    p_since_lsn bigint,
    p_limit integer,
    p_profile text default '',
    p_capabilities jsonb default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_limit integer := least(greatest(coalesce(p_limit, 50), 1), 500);
    v_next_lsn bigint;
    v_has_more boolean;
    v_events jsonb;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    -- No capabilities means an already-released client. Record the account-level
    -- observation and answer in the old array shape, filtered to the types that
    -- client knows so an unknown event never reaches it.
    if p_capabilities is null then
        insert into public.sync_legacy_clients (owner_id, first_seen_at, last_seen_at)
        values (v_owner, now(), now())
        on conflict (owner_id) do update set last_seen_at = excluded.last_seen_at;

        return coalesce((
            select jsonb_agg(
                jsonb_build_object(
                    'serverLsn', e.lsn,
                    'ownerId', e.owner_id,
                    'profileId', e.profile_id,
                    'entityType', e.entity_type,
                    'entityId', e.entity_id,
                    'eventType', e.event_type,
                    'protocolVersion', e.protocol_version,
                    'data', e.data,
                    'hlc', e.hlc,
                    'serverTs', e.server_ts
                )
            )
            from (
                select * from public.sync_events
                where owner_id = v_owner and lsn > p_since_lsn
                  and (p_profile is null or p_profile = '' or profile_id = p_profile or profile_id = '')
                  and jsonb_exists(public.sync_legacy_capabilities(), entity_type)
                order by lsn
                limit v_limit
            ) e
        ), '[]'::jsonb);
    end if;

    if jsonb_typeof(p_capabilities) <> 'array' then
        raise exception 'capabilities must be a JSON array' using errcode = '22023';
    end if;

    -- The page window is the first `limit` events of the scope regardless of
    -- type. Filtering happens after the window, so unsupported events advance
    -- nextLsn instead of pinning the cursor, and hasMore tells the client whether
    -- another window exists even when this page's supported events are empty.
    select coalesce(max(w.lsn), p_since_lsn)
    into v_next_lsn
    from (
        select e.lsn
        from public.sync_events e
        where e.owner_id = v_owner and e.lsn > p_since_lsn
          and (p_profile is null or p_profile = '' or e.profile_id = p_profile or e.profile_id = '')
        order by e.lsn
        limit v_limit
    ) w;

    select exists (
        select 1
        from public.sync_events e
        where e.owner_id = v_owner and e.lsn > v_next_lsn
          and (p_profile is null or p_profile = '' or e.profile_id = p_profile or e.profile_id = '')
    ) into v_has_more;

    select coalesce(jsonb_agg(
        jsonb_build_object(
            'serverLsn', e.lsn,
            'ownerId', e.owner_id,
            'profileId', e.profile_id,
            'entityType', e.entity_type,
            'entityId', e.entity_id,
            'eventType', e.event_type,
            'protocolVersion', e.protocol_version,
            'data', e.data,
            'hlc', e.hlc,
            'serverTs', e.server_ts
        )
    ), '[]'::jsonb)
    into v_events
    from (
        select * from public.sync_events
        where owner_id = v_owner
          and lsn > p_since_lsn
          and lsn <= v_next_lsn
          and (p_profile is null or p_profile = '' or profile_id = p_profile or profile_id = '')
          and jsonb_exists(p_capabilities, entity_type)
        order by lsn
    ) e;

    return jsonb_build_object(
        'events', v_events,
        'nextLsn', v_next_lsn,
        'hasMore', v_has_more
    );
end;
$fn$;

-- ── Device registry RPCs ─────────────────────────────────────────────────────

-- Upsert on the unique key (owner_id, device_id). owner_id is derived from the
-- session, never supplied by the caller, and concurrent registrations of one
-- device collapse onto one row instead of duplicating. It never touches
-- sync_legacy_clients: another installation's handshake cannot erase the
-- account-level legacy observation.
create or replace function public.sync_register_device(
    p_device_id text,
    p_device_name text,
    p_platform text,
    p_app_version text,
    p_protocol_version integer,
    p_capabilities jsonb
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_input jsonb := coalesce(p_capabilities, public.sync_legacy_capabilities());
    v_caps jsonb;
    v_last_seen timestamptz;
    v_created_at timestamptz;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if p_device_id is null or btrim(p_device_id) = '' then
        raise exception 'device id is required' using errcode = '22023';
    end if;

    if jsonb_typeof(v_input) <> 'array' then
        raise exception 'capabilities must be a JSON array' using errcode = '22023';
    end if;

    select coalesce(jsonb_agg(elem.value order by elem.value), '[]'::jsonb)
    into v_caps
    from (
        select distinct value
        from jsonb_array_elements_text(v_input) as elem(value)
    ) elem;

    insert into public.sync_devices (
        owner_id,
        device_id,
        device_name,
        platform,
        app_version,
        protocol_version,
        capabilities,
        last_seen_at,
        created_at
    )
    values (
        v_owner,
        p_device_id,
        coalesce(p_device_name, ''),
        coalesce(nullif(btrim(p_platform), ''), 'unknown'),
        coalesce(p_app_version, ''),
        coalesce(p_protocol_version, 1),
        v_caps,
        now(),
        now()
    )
    on conflict (owner_id, device_id) do update set
        device_name = excluded.device_name,
        platform = excluded.platform,
        app_version = excluded.app_version,
        protocol_version = excluded.protocol_version,
        capabilities = excluded.capabilities,
        last_seen_at = excluded.last_seen_at
    returning last_seen_at, created_at into v_last_seen, v_created_at;

    return jsonb_build_object(
        'deviceId', p_device_id,
        'registered', true,
        'lastSeenAt', (extract(epoch from v_last_seen) * 1000)::bigint,
        'createdAt', (extract(epoch from v_created_at) * 1000)::bigint
    );
end;
$fn$;

-- The account's devices and the active legacy fallback. Compatibility is computed
-- against the server's current capability set, and activity against the central
-- freshness window; the UI receives both flags rather than re-deriving either.
create or replace function public.sync_list_devices()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_current jsonb := public.sync_current_capabilities();
    v_window interval := public.sync_device_active_window();
    v_devices jsonb;
    v_legacy jsonb;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    select coalesce(jsonb_agg(
        jsonb_build_object(
            'deviceId', d.device_id,
            'deviceName', d.device_name,
            'platform', d.platform,
            'appVersion', d.app_version,
            'protocolVersion', d.protocol_version,
            'capabilities', d.capabilities,
            'missingCapabilities', coalesce(m.missing, '[]'::jsonb),
            'needsUpdate', jsonb_array_length(coalesce(m.missing, '[]'::jsonb)) > 0,
            'active', d.last_seen_at >= now() - v_window,
            'lastSeenAt', (extract(epoch from d.last_seen_at) * 1000)::bigint,
            'createdAt', (extract(epoch from d.created_at) * 1000)::bigint
        ) order by d.last_seen_at desc
    ), '[]'::jsonb)
    into v_devices
    from public.sync_devices d
    cross join lateral (
        select jsonb_agg(elem.value order by elem.value) as missing
        from jsonb_array_elements_text(v_current) as elem(value)
        where not jsonb_exists(d.capabilities, elem.value)
    ) m
    where d.owner_id = v_owner;

    select jsonb_build_object(
        'lastSeenAt', (extract(epoch from l.last_seen_at) * 1000)::bigint,
        'active', true
    )
    into v_legacy
    from public.sync_legacy_clients l
    where l.owner_id = v_owner
      and l.last_seen_at >= now() - v_window
    limit 1;

    return jsonb_build_object(
        'devices', v_devices,
        'legacyObservation', v_legacy
    );
end;
$fn$;

-- Removes only the caller's own device entry. Documents, tasks, sync history,
-- local app data, sign-in state and authorization sessions are untouched: this
-- is registry bookkeeping, not sign-out and not session revocation.
create or replace function public.sync_delete_device(p_device_id text)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $fn$
declare
    v_owner uuid := auth.uid();
    v_count integer;
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

    if p_device_id is null or btrim(p_device_id) = '' then
        raise exception 'device id is required' using errcode = '22023';
    end if;

    delete from public.sync_devices
    where owner_id = v_owner and device_id = p_device_id;
    get diagnostics v_count = row_count;

    return jsonb_build_object(
        'deviceId', p_device_id,
        'deleted', v_count > 0
    );
end;
$fn$;

-- ── Function privileges ──────────────────────────────────────────────────────

revoke all on function public.sync_legacy_capabilities() from public, anon, authenticated;
revoke all on function public.sync_current_capabilities() from public, anon, authenticated;
revoke all on function public.sync_device_active_window() from public, anon, authenticated;

revoke all on function public.sync_batch_apply(jsonb) from public, anon, authenticated;
revoke all on function public.sync_health() from public, anon, authenticated;
revoke all on function public.sync_transfer_ownership(uuid) from public, anon, authenticated;

revoke all on function public.sync_events_since(bigint, integer, text, jsonb)
    from public, anon, authenticated;
revoke all on function public.sync_register_device(text, text, text, text, integer, jsonb)
    from public, anon, authenticated;
revoke all on function public.sync_list_devices() from public, anon, authenticated;
revoke all on function public.sync_delete_device(text) from public, anon, authenticated;

grant execute on function public.sync_batch_apply(jsonb) to authenticated;
grant execute on function public.sync_health() to authenticated;
grant execute on function public.sync_transfer_ownership(uuid) to authenticated;
grant execute on function public.sync_events_since(bigint, integer, text, jsonb) to authenticated;
grant execute on function public.sync_register_device(text, text, text, text, integer, jsonb) to authenticated;
grant execute on function public.sync_list_devices() to authenticated;
grant execute on function public.sync_delete_device(text) to authenticated;

grant execute on function public.sync_batch_apply(jsonb) to service_role;
grant execute on function public.sync_health() to service_role;
grant execute on function public.sync_transfer_ownership(uuid) to service_role;
grant execute on function public.sync_events_since(bigint, integer, text, jsonb) to service_role;
grant execute on function public.sync_register_device(text, text, text, text, integer, jsonb) to service_role;
grant execute on function public.sync_list_devices() to service_role;
grant execute on function public.sync_delete_device(text) to service_role;
grant execute on function public.sync_legacy_capabilities() to service_role;
grant execute on function public.sync_current_capabilities() to service_role;
grant execute on function public.sync_device_active_window() to service_role;
