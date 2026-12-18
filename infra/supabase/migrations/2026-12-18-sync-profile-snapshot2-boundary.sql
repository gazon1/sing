-- The profile snapshot states the position it was taken at.
--
-- A snapshot is the account's *current* profile documents; the feed is a stream of
-- documents as they were when their events were committed. The two overlap, and
-- the client has to be able to tell which of the feed's events the snapshot
-- already carries: applying an older profile document on top of the snapshot's
-- newer one is a regression, and the cursor the pull then advances makes it
-- permanent.
--
-- The boundary is the account's newest event at the moment the snapshot is read.
-- An event at or below it was committed before the snapshot was read, so the
-- snapshot carries it and the client skips that event; an event above it was
-- committed after, so the snapshot does not carry it and the client applies it.
--
-- The boundary is a fact about the read, not a filter: the snapshot still carries
-- every profile row, live or tombstoned, whatever its LSN.
--
-- See ADR `2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read`.
--
-- ## Why the name says `snapshot2`
--
-- Migrations are applied in filename order, and this file replaces the function
-- that `2026-12-18-sync-profile-snapshot.sql` created. A name that sorted *before*
-- it would be applied first and then overwritten by it, and the boundary would be
-- gone — the client would fall back to "nothing is superseded" and the ordering
-- bug would return. The `2` is what puts this file after the one it replaces.

-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as installed:
--
--   864b813b145e158c8b9f4a8db92a58c9  sync_profile_snapshot()

create or replace function public.sync_profile_snapshot()
returns jsonb
language plpgsql
stable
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
