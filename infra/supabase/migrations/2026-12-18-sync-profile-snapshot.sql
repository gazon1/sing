-- Recovery snapshot for account-scoped profile documents.
--
-- A legacy client receives only the six pre-profile document types. Its cursor
-- can advance past a profile event because a later legacy event was returned,
-- so after that device updates to a capabilities-aware build the profile create
-- or tombstone that happened in between is below its stored cursor and will
-- never arrive in the feed. The feed cannot replay it selectively without an
-- acknowledgement protocol; instead the updated client asks once for the
-- account's current profile documents (tombstones included) and applies them
-- idempotently through the normal profile pull handler.
--
-- The snapshot is owner-derived (`auth.uid()`), includes tombstones, and returns
-- the same document shape the feed carries: the stored `doc` plus the row
-- identity and owner. A `deleted_at` column without a matching `deletedAt` key
-- is completed from the column so an old-style tombstone is still delivered.

-- ## Fingerprint
--
-- md5 of `pg_proc.prosrc` for each function in this file, as captured:
--
--   d434dd1022eb6695c061d21f80056f9e  sync_profile_snapshot()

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
begin
    if v_owner is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;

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

    return jsonb_build_object('profiles', v_profiles);
end;
$fn$;

revoke all on function public.sync_profile_snapshot() from public, anon, authenticated;
grant execute on function public.sync_profile_snapshot() to authenticated;
grant execute on function public.sync_profile_snapshot() to service_role;
