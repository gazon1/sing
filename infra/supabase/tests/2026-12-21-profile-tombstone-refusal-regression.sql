-- Regression test: the server refuses to resurrect a deleted profile.
--
-- Four things the client depends on and cannot check on its own:
--
-- 1. A patch that targets a deleted profile is refused, and the refusal names
--    the profile (`profile_deleted`). The refusal is per patch: a patch for a
--    dead namespace does not hold up the patches for the namespaces that are
--    alive.
-- 2. A patch that only deletes is still let through. The rows of a deleted
--    profile are cleaned up by their own deletions, and refusing those would
--    leave the server holding content under a namespace nobody can reach.
--    A patch that carries nothing, or that carries a deletion with no value, is
--    not a cleanup: it is refused like any other write into a dead namespace.
-- 3. The account's writes are serialized. `sync_batch_apply` takes the same
--    owner advisory lock that `sync_profile_snapshot` takes, and it holds it
--    until the transaction ends. Without it the snapshot's `boundaryLsn` stops
--    being a commit watermark, and a concurrent delete of a profile and a write
--    into its namespace are no longer ordered against each other.
--
--    The lock is proved with connections of its own. The defect is a race
--    between transactions, and a race cannot be written with two statements in
--    one transaction: in one transaction the second statement sees the first
--    one's writes, and the window the defect lives in does not exist. The
--    waiting is read out of the server's own lock manager (`pg_locks` and
--    `pg_stat_activity`), not inferred from a delay.
-- 4. The protocol policy is not a public entry point. `sync_protocol_policy()`
--    is revoked from `public`, `anon` and `authenticated`, and `service_role`
--    may run it -- while `sync_batch_apply`, which reads it as a definer, still
--    works for an authenticated account.
--
-- Run from the repository root against the local Supabase database:
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 \
--     -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=postgres password=postgres' \
--     -f infra/supabase/tests/2026-12-21-profile-tombstone-refusal-regression.sql
--
-- The migrations are applied first and committed: the scenarios of part 3 need
-- connections of their own, and a connection cannot see a schema that is still
-- being created in another transaction. Part 1 and part 2 run in one
-- transaction and are rolled back; part 3 commits, because that is the only
-- way its connections can see its rows, and it deletes the accounts it used at
-- the end.
--
-- The connection string of those connections is a variable, because the local
-- stack decides it:
--
--   psql ... -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres'

\set ON_ERROR_STOP on

-- The whole chain of the sync migrations, in the order the server applies them.
--
-- `2026-12-18-sync-protocol-compatibility.sql` is in this list on purpose: it
-- re-created `sync_batch_apply` without the owner advisory lock, so a file
-- that stops before it cannot see the lock at all -- the lock has to be proved
-- against the chain as it stands, not against the chain as it was.
-- Standalone runs can bootstrap their original schema. The CI gate has
-- already applied the complete migration chain with the Supabase CLI.
\if :{?migrated}
\else
\i infra/supabase/migrations/2026-10-07-sync_schema.sql
\i infra/supabase/migrations/2026-12-16-sync_profile_documents.sql
\i infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot2-boundary.sql
\i infra/supabase/migrations/2026-12-18-sync-profile-snapshot3-owner-lock.sql
\i infra/supabase/migrations/2026-12-18-sync-protocol-compatibility.sql
\i infra/supabase/migrations/2026-12-21-profile-tombstone-refusal.sql
\i infra/supabase/migrations/2026-12-21-sync-protocol-policy-acl.sql
\endif

create or replace function pg_temp.assert_eq(
    p_label    text,
    p_actual   anyelement,
    p_expected anyelement
) returns void
language plpgsql
as $$
begin
    if p_actual is distinct from p_expected then
        raise exception 'profile tombstone regression FAIL %: got %, expected %',
            p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

-- ═══ 1. The refusal ═══
--
-- The scenarios run as the account itself: the owner comes from the session,
-- and a caller that is not the account cannot write anything at all.
--
-- The account is created before the transaction below, because the scenarios
-- of part 1 are rolled back and the rows of the account must outlive them:
-- the rows the server writes carry a foreign key to it.
insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values (
    '55555555-5555-5555-5555-555555555555', 'authenticated', 'authenticated',
    'tombstone-refusal-test@example.com', '',
    '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
    now(), now(), '00000000-0000-0000-0000-000000000000'
)
on conflict (id) do nothing;

begin;

do $$
declare
    v_owner   uuid := '55555555-5555-5555-5555-555555555555';
    v_r       jsonb;
    v_profile jsonb;
    v_doc     jsonb;
begin
    -- Both spellings of the subject: 'request.jwt.claim.sub' is what
    -- auth.uid() reads in the older image, 'request.jwt.claims' is what it
    -- reads in the newer one. Setting both makes the file run against either.
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    -- ── The profile exists, and is then deleted ──────────────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-create', 'entityType', 'profile', 'entityId', 'tr-dead',
            'profileId', '',
            'ops', jsonb_build_array(jsonb_build_object('field', 'name', 'op', 'set', 'value', 'Doomed')),
            'hlc', jsonb_build_object('p', 4001, 'c', 0, 'n', 'a')
        )
    ));
    perform pg_temp.assert_eq('the profile is created', (v_r ->> 'created')::int, 1);
    perform pg_temp.assert_eq('the creation is not a failure', (v_r ->> 'failed')::int, 0);

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-delete', 'entityType', 'profile', 'entityId', 'tr-dead',
            'profileId', '',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', '2026-12-21T00:00:00Z')
            ),
            'hlc', jsonb_build_object('p', 4002, 'c', 0, 'n', 'a')
        )
    ));
    perform pg_temp.assert_eq('the tombstone is applied', (v_r ->> 'applied')::int, 1);

    -- ── A stale write into the dead namespace is refused ─────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-stale', 'entityType', 'note', 'entityId', 'tr-stale-note',
            'profileId', 'tr-dead',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Stale')),
            'hlc', jsonb_build_object('p', 4003, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('the stale write is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');
    perform pg_temp.assert_eq('the refusal is a conflict',
        (v_r #> '{results,0,conflict}')::boolean, true);
    perform pg_temp.assert_eq('the refusal is not a cached answer',
        (v_r #> '{results,0,cached}')::boolean, false);
    perform pg_temp.assert_eq('nothing was applied', (v_r ->> 'applied')::int, 0);
    perform pg_temp.assert_eq('nothing was created', (v_r ->> 'created')::int, 0);

    -- ── A stale rename of the profile itself is refused ───────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-rename', 'entityType', 'profile', 'entityId', 'tr-dead',
            'profileId', '',
            'ops', jsonb_build_array(jsonb_build_object('field', 'name', 'op', 'set', 'value', 'Back')),
            'hlc', jsonb_build_object('p', 4004, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('the stale rename is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the rename refusal names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── A patch for a live profile is untouched by the check ──────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-live', 'entityType', 'note', 'entityId', 'tr-live-note',
            'profileId', 'tr-alive',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Live')),
            'hlc', jsonb_build_object('p', 4005, 'c', 0, 'n', 'a')
        )
    ));
    perform pg_temp.assert_eq('the live profile is not refused', (v_r ->> 'failed')::int, 0);
    perform pg_temp.assert_eq('the live patch is applied', (v_r ->> 'created')::int, 1);

    -- ── A batch of both: the dead one is refused, the live one lands ──────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-mixed-dead', 'entityType', 'note', 'entityId', 'tr-mixed-dead-note',
            'profileId', 'tr-dead',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Stale')),
            'hlc', jsonb_build_object('p', 4006, 'c', 0, 'n', 'b')
        ),
        jsonb_build_object(
            'patchId', 'tr-mixed-live', 'entityType', 'note', 'entityId', 'tr-mixed-live-note',
            'profileId', 'tr-alive',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Live')),
            'hlc', jsonb_build_object('p', 4007, 'c', 0, 'n', 'a')
        )
    ));
    perform pg_temp.assert_eq('one patch of the batch is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refused patch names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');
    perform pg_temp.assert_eq('the live patch of the batch lands', (v_r ->> 'created')::int, 1);
    perform pg_temp.assert_eq('the live patch of the batch is not a failure',
        (v_r #> '{results,1,ok}')::boolean, true);

    -- ── The refusal is not an answer that is remembered ───────────────────
    --
    -- A refused patch is not applied, so it is not in the ledger: the next
    -- delivery of it is refused again, and the server does not pretend that it
    -- has already answered.

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-stale', 'entityType', 'note', 'entityId', 'tr-stale-note',
            'profileId', 'tr-dead',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Stale')),
            'hlc', jsonb_build_object('p', 4008, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('the repeated refusal is refused again', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the repeated refusal names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');
    perform pg_temp.assert_eq('the repeated refusal is not a cached answer',
        (v_r #> '{results,0,cached}')::boolean, false);

    -- ── An applied patch is remembered ────────────────────────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tr-live', 'entityType', 'note', 'entityId', 'tr-live-note',
            'profileId', 'tr-alive',
            'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Live')),
            'hlc', jsonb_build_object('p', 4005, 'c', 0, 'n', 'a')
        )
    ));
    perform pg_temp.assert_eq('the applied patch is not applied twice', (v_r ->> 'created')::int, 0);
    perform pg_temp.assert_eq('the applied patch is not applied twice (applied)',
        (v_r ->> 'applied')::int, 0);
    perform pg_temp.assert_eq('the applied patch is answered from the ledger',
        (v_r #> '{results,0,cached}')::boolean, true);

    -- ── The table state, not only the counters ────────────────────────────
    --
    -- The counters are what the answer says; the tables are what the server
    -- holds. A refusal that counted but wrote would be a defect the counters
    -- hide.

    perform set_config('role', 'postgres', true);

    perform pg_temp.assert_eq('the stale write wrote no row',
        (select count(*) from sync_notes where id = 'tr-stale-note'), 0::bigint);
    perform pg_temp.assert_eq('the mixed batch wrote no row for the dead profile',
        (select count(*) from sync_notes where id = 'tr-mixed-dead-note'), 0::bigint);
    perform pg_temp.assert_eq('the live write wrote its row',
        (select count(*) from sync_notes where id = 'tr-live-note'), 1::bigint);
    perform pg_temp.assert_eq('the mixed batch wrote the live row',
        (select count(*) from sync_notes where id = 'tr-mixed-live-note'), 1::bigint);

    -- The tombstone of the profile is still the profile's own row, and the
    -- stale rename did not put a name back into it.
    select p.doc into v_doc
    from sync_profiles p
    where p.owner_id = v_owner and p.id = 'tr-dead' and p.profile_id = '';
    perform pg_temp.assert_eq('the profile keeps its name', v_doc ->> 'name', 'Doomed');
    perform pg_temp.assert_eq('the profile keeps its tombstone',
        (select p.deleted_at is not null from sync_profiles p
         where p.owner_id = v_owner and p.id = 'tr-dead' and p.profile_id = ''), true);

    -- The ledger holds the patches that were applied, and not the ones that
    -- were refused.
    perform pg_temp.assert_eq('the ledger holds the applied patch',
        (select count(*) from sync_applied_patches
         where owner_id = v_owner and patch_id = 'tr-live'), 1::bigint);
    perform pg_temp.assert_eq('the ledger holds no refused patch',
        (select count(*) from sync_applied_patches
         where owner_id = v_owner and patch_id = 'tr-stale'), 0::bigint);
end;
$$;

rollback;

-- ═══ 2. What counts as a cleanup ═══
--
-- The rows of a deleted profile are cleaned up by their own deletions, and
-- refusing those would leave the server holding content under a namespace
-- nobody can reach. So a cleanup patch is let through.
--
-- A patch is a cleanup only when every one of its operations is a real
-- deletion: the field is `deletedAt` and the operation carries a value. An
-- operation with no value does not delete anything -- it writes an empty
-- tombstone over the one the server holds, and a row whose document says "not
-- deleted" is a row the account can see alive again. An empty set of
-- operations deletes nothing either.

begin;

do $$
declare
    v_owner uuid := '55555555-5555-5555-5555-555555555555';
    v_r     jsonb;
    v_doc   jsonb;
begin
    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    -- The profile, alive and then deleted.
    perform sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-create', 'entityType', 'profile', 'entityId', 'tc-dead',
            'profileId', '',
            'ops', jsonb_build_array(jsonb_build_object('field', 'name', 'op', 'set', 'value', 'Doomed')),
            'hlc', jsonb_build_object('p', 4101, 'c', 0, 'n', 'a')
        )
    ));
    perform sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-delete', 'entityType', 'profile', 'entityId', 'tc-dead',
            'profileId', '',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', '2026-12-21T00:00:00Z')
            ),
            'hlc', jsonb_build_object('p', 4102, 'c', 0, 'n', 'a')
        )
    ));

    -- ── The cleanup itself is let through ─────────────────────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-clean', 'entityType', 'note', 'entityId', 'tc-clean-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', '2026-12-21T00:00:00Z')
            ),
            'hlc', jsonb_build_object('p', 4103, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('the cleanup is allowed', (v_r ->> 'failed')::int, 0);
    perform pg_temp.assert_eq('the cleanup is not a refusal',
        coalesce(v_r #>> '{results,0,error}', 'none'), 'none');

    -- ── An empty set of operations is not a cleanup ───────────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-empty', 'entityType', 'note', 'entityId', 'tc-empty-note',
            'profileId', 'tc-dead',
            'ops', '[]'::jsonb,
            'hlc', jsonb_build_object('p', 4104, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('a patch that changes nothing is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of an empty patch names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── A deletion with no value is not a cleanup ──────────────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-null', 'entityType', 'note', 'entityId', 'tc-null-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'unset', 'value', null)
            ),
            'hlc', jsonb_build_object('p', 4105, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('a deletion with no value is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of a valueless deletion names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── A deletion whose value is not a date is not a deletion ─────────────
    --
    -- The value of the operation is what the server turns into the row's typed
    -- `deleted_at`, and `sync_to_millis` returns NULL for a value it cannot
    -- read: an empty string, and a string that is not a date at all. Such an
    -- operation deletes nothing -- the row it creates has no tombstone, and the
    -- namespace of a deleted profile comes back as a namespace with a live row
    -- in it. That is the resurrection the refusal exists to prevent, and the
    -- operation that brings it back looks like a cleanup to a check that only
    -- asks whether the field is `deletedAt` and the value is there.
    --
    -- So the value has to be a date the server can read. Both shapes are
    -- refused, and neither of them leaves a row behind.

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-empty-date', 'entityType', 'note', 'entityId', 'tc-empty-date-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', '')
            ),
            'hlc', jsonb_build_object('p', 4205, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('a deletion with an empty value is refused',
        (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of an empty value names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');
    perform pg_temp.assert_eq('the refusal of an empty value is a conflict',
        (v_r #> '{results,0,conflict}')::boolean, true);
    perform pg_temp.assert_eq('the refusal of an empty value is not ok',
        (v_r #> '{results,0,ok}')::boolean, false);

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-bad-date', 'entityType', 'note', 'entityId', 'tc-bad-date-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', 'not-a-timestamp')
            ),
            'hlc', jsonb_build_object('p', 4206, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('a deletion that is not a date is refused',
        (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of an unreadable date names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');
    perform pg_temp.assert_eq('the refusal of an unreadable date is a conflict',
        (v_r #> '{results,0,conflict}')::boolean, true);

    -- The refused patches are not remembered as applied, so a delivery of them
    -- again is refused again -- and neither of them wrote a row.
    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-bad-date', 'entityType', 'note', 'entityId', 'tc-bad-date-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', 'not-a-timestamp')
            ),
            'hlc', jsonb_build_object('p', 4207, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('the repeated refusal is refused again',
        (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the repeated refusal is not a cached answer',
        (v_r #> '{results,0,cached}')::boolean, false);

    -- ── A deletion together with an ordinary change is not a cleanup ───────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-mixed', 'entityType', 'note', 'entityId', 'tc-mixed-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(
                jsonb_build_object('field', 'deletedAt', 'op', 'set', 'value', '2026-12-21T00:00:00Z'),
                jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Stale')
            ),
            'hlc', jsonb_build_object('p', 4106, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('a deletion with an ordinary change is refused',
        (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of a mixed patch names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── An operation that names no field is not a cleanup ──────────────────

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-nofield', 'entityType', 'note', 'entityId', 'tc-nofield-note',
            'profileId', 'tc-dead',
            'ops', jsonb_build_array(jsonb_build_object('op', 'set', 'value', 'Stale')),
            'hlc', jsonb_build_object('p', 4107, 'c', 0, 'n', 'b')
        )
    ));
    perform pg_temp.assert_eq('an operation that names no field is refused',
        (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of a fieldless operation names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── A legacy patch: its operations are made of its document ────────────
    --
    -- A legacy patch says nothing about its version and carries no clock, so
    -- the server reads its operations out of the document it carries. The
    -- cleanup is recognized there as well.

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-legacy-clean', 'entityType', 'note', 'entityId', 'tc-legacy-clean-note',
            'profileId', 'tc-dead',
            'doc', jsonb_build_object('deletedAt', '2026-12-21T00:00:00Z')
        )
    ));
    perform pg_temp.assert_eq('a legacy cleanup is allowed', (v_r ->> 'failed')::int, 0);
    perform pg_temp.assert_eq('a legacy cleanup is applied', (v_r ->> 'created')::int, 1);

    v_r := sync_batch_apply(jsonb_build_array(
        jsonb_build_object(
            'patchId', 'tc-legacy-write', 'entityType', 'note', 'entityId', 'tc-legacy-write-note',
            'profileId', 'tc-dead',
            'doc', jsonb_build_object('title', 'Stale')
        )
    ));
    perform pg_temp.assert_eq('a legacy write is refused', (v_r ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal of a legacy write names the profile',
        v_r #>> '{results,0,error}', 'profile_deleted');

    -- ── The table state ───────────────────────────────────────────────────

    perform set_config('role', 'postgres', true);

    perform pg_temp.assert_eq('the cleanup wrote its row',
        (select count(*) from sync_notes where id = 'tc-clean-note'), 1::bigint);
    perform pg_temp.assert_eq('the cleanup row is a tombstone',
        (select n.deleted_at is not null from sync_notes n where n.id = 'tc-clean-note'), true);

    -- Nothing of the refused patches reached the table.
    perform pg_temp.assert_eq('the empty patch wrote no row',
        (select count(*) from sync_notes where id = 'tc-empty-note'), 0::bigint);
    perform pg_temp.assert_eq('the valueless deletion wrote no row',
        (select count(*) from sync_notes where id = 'tc-null-note'), 0::bigint);
    perform pg_temp.assert_eq('the mixed patch wrote no row',
        (select count(*) from sync_notes where id = 'tc-mixed-note'), 0::bigint);
    perform pg_temp.assert_eq('the fieldless operation wrote no row',
        (select count(*) from sync_notes where id = 'tc-nofield-note'), 0::bigint);
    perform pg_temp.assert_eq('the legacy write wrote no row',
        (select count(*) from sync_notes where id = 'tc-legacy-write-note'), 0::bigint);
    perform pg_temp.assert_eq('the deletion with an empty value wrote no row',
        (select count(*) from sync_notes where id = 'tc-empty-date-note'), 0::bigint);
    perform pg_temp.assert_eq('the deletion that is not a date wrote no row',
        (select count(*) from sync_notes where id = 'tc-bad-date-note'), 0::bigint);

    -- And the ledger holds none of them: a refused patch is not an applied
    -- one, so it is not remembered as one.
    perform pg_temp.assert_eq('the ledger holds the refused invalid cleanups nowhere',
        (select count(*) from sync_applied_patches
         where owner_id = v_owner and patch_id in ('tc-empty-date', 'tc-bad-date')), 0::bigint);

    -- And the tombstone of the profile is untouched: a refused patch does not
    -- put a name or a value into the dead namespace.
    select p.doc into v_doc
    from sync_profiles p
    where p.owner_id = v_owner and p.id = 'tc-dead' and p.profile_id = '';
    perform pg_temp.assert_eq('the profile keeps its name', v_doc ->> 'name', 'Doomed');
    perform pg_temp.assert_eq('the profile keeps its tombstone',
        (select p.deleted_at is not null from sync_profiles p
         where p.owner_id = v_owner and p.id = 'tc-dead' and p.profile_id = ''), true);
end;
$$;

rollback;

-- ═══ 2b. The snapshot tells the truth about the tombstone ═══
--
-- The tombstone of a profile is the server's own column: `sync_profiles.deleted_at`.
-- The snapshot used to complete the document's own `deletedAt` from that column
-- only when the document carried no such key -- so a document that carried one
-- could hide the tombstone: an empty string, or a value that is not a date at
-- all, and the snapshot handed the profile to the client as one that is not
-- deleted. The client reads a document without a tombstone as a live profile and
-- writes it back, and the namespace of a deleted profile comes back.
--
-- The typed column is the server's own record of the deletion, so it is the one
-- the snapshot answers from -- whatever the document says about the same field.
--
-- The state below is written by postgres rather than by a patch, on purpose: the
-- question is what the snapshot does with a document that disagrees with the
-- server's own tombstone, and a patch cannot produce that state -- a patch that
-- sets `deletedAt` fills the typed column from the very same value.

begin;

do $$
declare
    v_owner uuid := '55555555-5555-5555-5555-555555555555';
    v_r     jsonb;
    v_doc   jsonb;
    v_at    bigint := 1795219200000;  -- 2026-11-21T00:00:00Z
begin
    perform set_config('role', 'postgres', true);

    insert into sync_profiles (id, owner_id, profile_id, doc, deleted_at, server_version)
    values
        -- The document says nothing about the deletion.
        ('ts-no-key', v_owner, '', jsonb_build_object('name', 'Doomed'), v_at, 1),
        -- The document says an empty tombstone.
        ('ts-empty', v_owner, '', jsonb_build_object('name', 'Doomed', 'deletedAt', ''), v_at, 1),
        -- The document says something that is not a date.
        ('ts-bogus', v_owner, '', jsonb_build_object('name', 'Doomed', 'deletedAt', 'not-a-timestamp'), v_at, 1),
        -- The document says a date, but not the one the server holds.
        ('ts-other', v_owner, '', jsonb_build_object('name', 'Doomed', 'deletedAt', '2020-01-01T00:00:00Z'), v_at, 1),
        -- A live profile: the snapshot's behaviour for it does not change.
        ('ts-live', v_owner, '', jsonb_build_object('name', 'Alive'), null, 1);

    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', v_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', v_owner::text)::text, true);

    v_r := sync_profile_snapshot();

    -- The checks below read the instant out of the answer, and
    -- `sync_to_millis` is not an entry point -- so they are read as the
    -- privileged role, after the snapshot itself was taken as the account.
    perform set_config('role', 'postgres', true);

    -- ── A document that says nothing is completed from the column ─────────

    select p into v_doc from jsonb_array_elements(v_r -> 'profiles') p where p ->> 'id' = 'ts-no-key';
    perform pg_temp.assert_eq('the snapshot carries the tombstone of a document that does not',
        coalesce(v_doc ? 'deletedAt', false), true);
    perform pg_temp.assert_eq('the tombstone is the one the server holds',
        public.sync_to_millis(v_doc, 'deletedAt'), v_at);

    -- ── A document that hides the tombstone does not hide it ───────────────

    select p into v_doc from jsonb_array_elements(v_r -> 'profiles') p where p ->> 'id' = 'ts-empty';
    perform pg_temp.assert_eq('an empty tombstone in the document does not hide the server''s',
        coalesce(v_doc ? 'deletedAt', false), true);
    perform pg_temp.assert_eq('the server''s tombstone is what an empty document gets',
        public.sync_to_millis(v_doc, 'deletedAt'), v_at);

    select p into v_doc from jsonb_array_elements(v_r -> 'profiles') p where p ->> 'id' = 'ts-bogus';
    perform pg_temp.assert_eq('an unreadable tombstone in the document does not hide the server''s',
        coalesce(v_doc ? 'deletedAt', false), true);
    perform pg_temp.assert_eq('the server''s tombstone is what an unreadable document gets',
        public.sync_to_millis(v_doc, 'deletedAt'), v_at);

    -- ── The server's tombstone wins over the document's own date ───────────

    select p into v_doc from jsonb_array_elements(v_r -> 'profiles') p where p ->> 'id' = 'ts-other';
    perform pg_temp.assert_eq('the document''s own date does not override the server''s',
        public.sync_to_millis(v_doc, 'deletedAt'), v_at);

    -- ── A live profile is unchanged ────────────────────────────────────────

    select p into v_doc from jsonb_array_elements(v_r -> 'profiles') p where p ->> 'id' = 'ts-live';
    perform pg_temp.assert_eq('a live profile carries no tombstone',
        coalesce(v_doc ? 'deletedAt', false), false);
    perform pg_temp.assert_eq('a live profile keeps its name', v_doc ->> 'name', 'Alive');

    -- ── The snapshot is still the account's own ────────────────────────────

    perform set_config('role', 'authenticated', true);
    perform set_config('request.jwt.claim.sub', '88888888-8888-8888-8888-888888888888', true);
    perform set_config('request.jwt.claims',
        json_build_object('sub', '88888888-8888-8888-8888-888888888888')::text, true);
    v_r := sync_profile_snapshot();
    perform pg_temp.assert_eq('another account sees none of them',
        jsonb_array_length(v_r -> 'profiles'), 0);
end;
$$;

rollback;

-- ═══ 3. The account's writes are serialized ═══
--
-- The lock is what makes the snapshot's boundary a commit watermark, and what
-- orders a deletion of a profile against a write into its namespace. The
-- scenarios below use connections of their own: the defect is a race between
-- transactions, and a race cannot be written with two statements in one
-- transaction.

-- The connection string of those connections. It is a variable because the
-- local stack decides it:
--
--   psql ... -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=postgres password=postgres'
\if :{?dblink_connstr}
\else
\set dblink_connstr 'host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres'
\endif

select not exists (select from pg_extension where extname = 'dblink') as install_dblink \gset
\if :install_dblink
create extension dblink;
\endif

-- Opens one of the connections and tells it who it is. 'auth.uid()' reads the
-- subject out of the session's settings, so a connection has to be told which
-- account it speaks for -- the same thing the API gateway does with the token.
create or replace function pg_temp.open_session(
    p_conn    text,
    p_owner   uuid,
    p_connstr text
) returns void
language plpgsql
as $$
declare
    v_stmt text;
begin
    -- The connection is named after the session, so that the scenarios below can
    -- find it in 'pg_stat_activity' and read what the server thinks of it. A
    -- connection string that is a URL gets the name as a query parameter; one
    -- that is a keyword list gets it as a keyword.
    perform dblink_connect(p_conn, case
        when p_connstr like 'postgres%://%' then
            rtrim(p_connstr, '?')
                || case when p_connstr like '%?%' then '&' else '?' end
                || 'application_name=' || p_conn
        else p_connstr || ' application_name=' || p_conn
    end);
    v_stmt := format(
        'select set_config(%L, %L, false), set_config(%L, %L, false)',
        'request.jwt.claim.sub', p_owner::text,
        'request.jwt.claims', json_build_object('sub', p_owner::text)::text
    );
    perform * from dblink(p_conn, v_stmt) as t(a text, b text);
end;
$$;

-- Runs a statement on one of the connections and reads the jsonb it answers
-- with. 'dblink_exec' refuses a statement that returns rows, and both of the
-- server's entry points answer with one.
create or replace function pg_temp.run_jsonb(
    p_conn text,
    p_stmt text
) returns jsonb
language plpgsql
as $$
declare
    v_value jsonb;
begin
    select value into v_value
    from dblink(p_conn, p_stmt) as t(value jsonb);
    return v_value;
end;
$$;

-- Waits for a connection to answer, and says whether it did. The window is
-- generous on purpose: the point is not to measure how fast a query is, but to
-- let an implementation that does not wait answer, so that the difference
-- between waiting and not waiting is observed rather than assumed.
create or replace function pg_temp.wait_idle(
    p_conn    text,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        if dblink_is_busy(p_conn) = 0 then
            return true;
        end if;
        perform pg_sleep(0.02);
    end loop;
    return dblink_is_busy(p_conn) = 0;
end;
$$;

-- Whether the server says that the session named p_conn is waiting for a lock.
--
-- This is the server's own answer, not an inference from a delay: the session
-- is running, it is blocked in the lock manager, and 'pg_locks' holds a
-- request for the expected lock type that has not been granted. The window is the time the answer
-- may take to appear -- the query has to reach the other backend first -- and
-- the answer is read as soon as it is there, so a slow machine makes this wait
-- longer, not the assertion weaker.
create or replace function pg_temp.waiting_on_lock(
    p_conn    text,
    p_seconds numeric,
    p_lock_type text default 'advisory'
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
    v_waiting  boolean;
begin
    loop
        -- Discard the activity snapshot before checking another session again.
        perform pg_stat_clear_snapshot();
        select exists (
            select 1
            from pg_stat_activity a
            where a.application_name = p_conn
              and a.pid <> pg_backend_pid()
              and a.state = 'active'
              and a.wait_event_type = 'Lock'
              and exists (
                  select 1
                  from pg_locks l
                  where l.locktype = p_lock_type
                    and not l.granted
                    and l.pid = a.pid
              )
        ) into v_waiting;
        if v_waiting then
            return true;
        end if;
        if clock_timestamp() >= v_deadline then
            return false;
        end if;
        perform pg_sleep(0.05);
    end loop;
end;
$$;

-- Whether the session named p_conn is there at all. A session that never
-- started cannot be waiting for a lock, so a check of the waiting state is only
-- meaningful after this one has answered 'true'.
create or replace function pg_temp.session_running(
    p_conn    text,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        perform pg_stat_clear_snapshot();
        if exists (
            select 1
            from pg_stat_activity a
            where a.application_name = p_conn
              and a.pid <> pg_backend_pid()
        ) then
            return true;
        end if;
        perform pg_sleep(0.05);
    end loop;
    perform pg_stat_clear_snapshot();
    return exists (
        select 1
        from pg_stat_activity a
        where a.application_name = p_conn
          and a.pid <> pg_backend_pid()
    );
end;
$$;

-- Whether an advisory lock of this account is held at all -- granted or waiting.
-- The key of the lock is the one the server itself computes, so this is the
-- account's own lock and not a number that happens to be near it.
create or replace function pg_temp.owner_lock_held(
    p_owner uuid
) returns boolean
language plpgsql
as $$
declare
    v_key bigint := public.sync_owner_lock_key(p_owner);
begin
    return exists (
        select 1
        from pg_locks l
        where l.locktype = 'advisory'
          and l.classid = ((v_key >> 32) & 4294967295)::oid
          and l.objid = (v_key & 4294967295)::oid
    );
end;
$$;

-- Waits until the account's lock is gone. The lock is released when the
-- transaction that holds it ends, and the answer of a statement reaches the
-- client a moment before that transaction has finished, so a single look is a
-- race and a window is not.
create or replace function pg_temp.wait_lock_released(
    p_owner   uuid,
    p_seconds numeric
) returns boolean
language plpgsql
as $$
declare
    v_deadline timestamptz := clock_timestamp() + make_interval(secs => p_seconds);
begin
    while clock_timestamp() < v_deadline loop
        if not pg_temp.owner_lock_held(p_owner) then
            return true;
        end if;
        perform pg_sleep(0.05);
    end loop;
    return not pg_temp.owner_lock_held(p_owner);
end;
$$;

-- Closes every connection this file opened. A test that leaves connections
-- behind holds locks and rows open for whatever runs next.
create or replace function pg_temp.close_sessions()
returns void
language plpgsql
as $$
declare
    v_conn text;
begin
    for v_conn in select unnest(dblink_get_connections()) loop
        perform dblink_disconnect(v_conn);
    end loop;
end;
$$;

-- The patch the scenarios push, as the statement the server answers. The clock
-- is taken when the patch is built, so a run of this file never meets its own
-- previous run: a patch whose clock is not newer than the one already stored is
-- lost, and a lost patch writes nothing.
create or replace function pg_temp.patch_document(
    p_patch_id text,
    p_type     text,
    p_entity   text,
    p_profile  text,
    p_ops      jsonb,
    p_clock    bigint default (extract(epoch from clock_timestamp()) * 1000)::bigint
) returns jsonb language sql as $$
    select jsonb_build_object(
        'patchId', p_patch_id,
        'entityType', p_type,
        'entityId', p_entity,
        'profileId', p_profile,
        'ops', p_ops,
        'hlc', jsonb_build_object('p', p_clock, 'c', 0, 'n', 'a')
    );
$$;

create or replace function pg_temp.push_batch(variadic p_patches jsonb[])
returns text language sql as $$
    select format('select sync_batch_apply(%L::jsonb)', to_jsonb(p_patches)::text);
$$;

create or replace function pg_temp.patch(
    p_patch_id text,
    p_type     text,
    p_entity   text,
    p_profile  text,
    p_ops      jsonb,
    p_clock    bigint default (extract(epoch from clock_timestamp()) * 1000)::bigint
) returns text language sql as $$
    select pg_temp.push_batch(pg_temp.patch_document(p_patch_id, p_type, p_entity, p_profile, p_ops, p_clock));
$$;

-- The two accounts the scenarios use. They are deleted at the end of the file.
--
-- They are deleted at the *start* too: a run that failed on an assertion never
-- reached the end, and its rows would be read by this run as if they were its
-- own.
delete from sync_notes
where owner_id in ('66666666-6666-6666-6666-666666666666',
                   '77777777-7777-7777-7777-777777777777');

delete from sync_tasks
where owner_id in ('66666666-6666-6666-6666-666666666666',
                   '77777777-7777-7777-7777-777777777777');

delete from auth.users
where id in ('66666666-6666-6666-6666-666666666666',
            '77777777-7777-7777-7777-777777777777');

-- The connections of the scenarios go with them: a connection left behind
-- holds a session and, if a transaction is still open on it, a lock.
select pg_temp.close_sessions();

insert into auth.users (
    id, aud, role, email, encrypted_password,
    raw_app_meta_data, raw_user_meta_data, created_at, updated_at, instance_id
)
values
('66666666-6666-6666-6666-666666666666', 'authenticated', 'authenticated',
 'tombstone-lock-test@example.com', '',
 '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
 now(), now(), '00000000-0000-0000-0000-000000000000'),
('77777777-7777-7777-7777-777777777777', 'authenticated', 'authenticated',
 'tombstone-lock-other@example.com', '',
 '{"provider":"email","providers":["email"]}'::jsonb, '{}'::jsonb,
 now(), now(), '00000000-0000-0000-0000-000000000000')
on conflict (id) do nothing;

-- ═══ 3.1 A write of the same account waits for the write in flight ═══
--
-- 'wa' writes and keeps its transaction open: the write is in flight and
-- uncommitted. 'wb' writes again, in another connection, and it has to wait:
-- the account's writes are serialized.
select pg_temp.open_session('wa', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('wa', 'begin');
select pg_temp.run_jsonb('wa', pg_temp.patch('tr-lock-p1', 'profile', 'prof-tr-lock', '', '[{"field":"name","op":"set","value":"In flight"}]'::jsonb));

select pg_temp.open_session('wb', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_send_query('wb', pg_temp.patch('tr-lock-t1', 'task', 'task-tr-lock', 'prof-tr-lock', '[{"field":"title","op":"set","value":"A task"}]'::jsonb));

-- The second write may not answer while the first one is in flight.
select pg_temp.assert_eq('a second write of the same account waits',
    pg_temp.wait_idle('wb', 3), false);

-- And it waits on the account's lock, and not on something else: the server
-- says so, and the lock of the account is the one that is held.
select pg_temp.assert_eq('the second write waits on the account lock',
    pg_temp.waiting_on_lock('wb', 5), true);
select pg_temp.assert_eq('the account lock is held while the write is in flight',
    pg_temp.owner_lock_held('66666666-6666-6666-6666-666666666666'), true);

-- The write in flight commits. Now the second write can go through.
select dblink_exec('wa', 'commit');
select pg_temp.assert_eq('the second write answers once the write commits',
    pg_temp.wait_idle('wb', 30), true);

-- The lock is released when the transaction that held it ends, so it cannot
-- outlive the write and block the account afterwards.
select pg_temp.assert_eq('the account lock is released when the transactions end',
    pg_temp.wait_lock_released('66666666-6666-6666-6666-666666666666', 10), true);

-- ═══ 3.2 The snapshot and the write share the lock ═══
--
-- The snapshot reads the account's boundary, and the write writes the account's
-- events. They are serialized with each other, or the boundary is a number and
-- not a watermark: a transaction that took an LSN can still be running when a
-- transaction that took the next LSN commits, and the snapshot would then name
-- a boundary that covers an event whose row it cannot see.
select pg_temp.open_session('ws', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('ws', 'begin');
select pg_temp.run_jsonb('ws', 'select sync_profile_snapshot()');

select pg_temp.open_session('ww', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_send_query('ww', pg_temp.patch('tr-lock-t2', 'task', 'task-tr-lock-2', 'prof-tr-lock', '[{"field":"title","op":"set","value":"Another task"}]'::jsonb));

select pg_temp.assert_eq('a write waits for the snapshot that holds the lock',
    pg_temp.wait_idle('ww', 3), false);
select pg_temp.assert_eq('the write waits on the account lock',
    pg_temp.waiting_on_lock('ww', 5), true);

select dblink_exec('ws', 'commit');
select pg_temp.assert_eq('the write goes through when the snapshot transaction ends',
    pg_temp.wait_idle('ww', 30), true);

-- ═══ 3.3 One account's lock is one account's business ═══
--
-- The lock is keyed by the account, so an account's write must not wait for
-- another account's write.
select pg_temp.open_session('oa', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('oa', 'begin');
select pg_temp.run_jsonb('oa', pg_temp.patch('tr-lock-p2', 'profile', 'prof-tr-lock-2', '', '[{"field":"name","op":"set","value":"Held"}]'::jsonb));

select pg_temp.open_session('ob', '77777777-7777-7777-7777-777777777777', :'dblink_connstr');
select dblink_send_query('ob', pg_temp.patch('tr-lock-o1', 'task', 'task-tr-lock-other', 'prof-tr-lock', '[{"field":"title","op":"set","value":"Another account"}]'::jsonb));

select pg_temp.assert_eq('the other account has a session of its own',
    pg_temp.session_running('ob', 5), true);
select pg_temp.assert_eq('another account does not wait on a lock',
    pg_temp.waiting_on_lock('ob', 1), false);
select pg_temp.assert_eq('another account is not blocked',
    pg_temp.wait_idle('ob', 30), true);
select dblink_exec('oa', 'commit');

-- ═══ 3.4 A deletion and a write into the same namespace are ordered ═══
--
-- The refusal reads the tombstone, and the tombstone is written by another
-- write of the same account. Without the account's lock the two are not
-- ordered against each other: a write that started before the deletion can
-- land after it and fill a namespace that is gone.
select pg_temp.open_session('wd', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('wd', 'begin');
select pg_temp.run_jsonb('wd', pg_temp.patch('tr-lock-delete', 'profile', 'prof-tr-lock-3', '', '[{"field":"name","op":"set","value":"Gone"},{"field":"deletedAt","op":"set","value":"2026-12-21T00:00:00.000Z"}]'::jsonb));

select pg_temp.open_session('wx', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_send_query('wx', pg_temp.patch('tr-lock-stale', 'task', 'task-tr-lock-stale', 'prof-tr-lock-3', '[{"field":"title","op":"set","value":"Stale"}]'::jsonb));

select pg_temp.assert_eq('the write into the namespace waits for the deletion',
    pg_temp.wait_idle('wx', 3), false);
select pg_temp.assert_eq('the write into the namespace waits on the account lock',
    pg_temp.waiting_on_lock('wx', 5), true);

-- The deletion commits. The write that was racing with it now reads the
-- tombstone it has just written, and is refused.
select dblink_exec('wd', 'commit');
select pg_temp.assert_eq('the write answers once the deletion commits',
    pg_temp.wait_idle('wx', 30), true);

do $$
declare
    v_answer jsonb;
begin
    select value into v_answer from dblink_get_result('wx') as t(value jsonb);
    perform count(*) from dblink_get_result('wx') as t(value jsonb);

    perform pg_temp.assert_eq('the write into the deleted namespace is refused',
        (v_answer ->> 'failed')::int, 1);
    perform pg_temp.assert_eq('the refusal names the profile',
        v_answer #>> '{results,0,error}', 'profile_deleted');
end;
$$;

-- ═══ 3.5 Overlapping batches serialize before reading the patch ledger ═══
-- Distinct rows ensure a document row lock cannot hide a race on the patch keys.
-- The replay orders the keys in reverse and presents a different payload for each.
select pg_temp.open_session('dup_first', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select pg_temp.open_session('dup_replay', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('dup_first', 'set role authenticated');
select dblink_exec('dup_replay', 'set role authenticated');
select dblink_exec('dup_first', 'begin');
create temp table duplicate_original as
select pg_temp.run_jsonb('dup_first', pg_temp.push_batch(
    pg_temp.patch_document('duplicate-a', 'task', 'duplicate-original-a', 'prof-tr-dup',
        '[{"field":"title","op":"set","value":"Original A"}]'),
    pg_temp.patch_document('duplicate-b', 'task', 'duplicate-original-b', 'prof-tr-dup',
        '[{"field":"title","op":"set","value":"Original B"}]')
)) -> 'results' as answers;
select pg_temp.assert_eq('the first batch applies both patches',
    (select answers #>> '{0,ok}' = 'true' and answers #>> '{1,ok}' = 'true' from duplicate_original), true);

select pg_temp.assert_eq('the replay was dispatched',
    dblink_send_query('dup_replay', pg_temp.push_batch(
        pg_temp.patch_document('duplicate-b', 'task', 'duplicate-alternate-b', 'prof-tr-dup-other',
            '[{"field":"title","op":"set","value":"Alternate B"}]'),
        pg_temp.patch_document('duplicate-a', 'task', 'duplicate-alternate-a', 'prof-tr-dup-other',
            '[{"field":"title","op":"set","value":"Alternate A"}]')
    )), 1);
select pg_temp.assert_eq('the replay waits on the owner lock before reading the ledger',
    pg_temp.waiting_on_lock('dup_replay', 5), true);
select dblink_exec('dup_first', 'commit');
select pg_temp.assert_eq('the replay answers once the original commits',
    pg_temp.wait_idle('dup_replay', 30), true);

do $$
declare
    replay jsonb;
    original jsonb;
begin
    select result -> 'results' into strict replay
    from dblink_get_result('dup_replay') as t(result jsonb);
    select answers into strict original from duplicate_original;
    perform pg_temp.assert_eq('the replay returns the original cached results in request order',
        replay, jsonb_build_array(
            (original -> 1) || '{"cached":true}'::jsonb,
            (original -> 0) || '{"cached":true}'::jsonb
        ));
    perform pg_temp.assert_eq('the alternate payloads never create rows',
        (select count(*) from sync_tasks where id in ('duplicate-alternate-a', 'duplicate-alternate-b')), 0::bigint);
    perform pg_temp.assert_eq('only the original writes produce events',
        (select count(*) from sync_events where entity_id in
            ('duplicate-original-a', 'duplicate-original-b', 'duplicate-alternate-a', 'duplicate-alternate-b')),
        2::bigint);
    perform pg_temp.assert_eq('both original rows keep their values',
        (select array_agg(doc ->> 'title' order by id)
         from sync_tasks where id in ('duplicate-original-a', 'duplicate-original-b')),
        array['Original A', 'Original B']);
    perform pg_temp.assert_eq('one canonical ledger entry per key',
        (select count(*) from sync_applied_patches
         where owner_id = '66666666-6666-6666-6666-666666666666' and patch_id in ('duplicate-a', 'duplicate-b')), 2::bigint);
end;
$$;

-- ═══ 3.6 A global entity ID collision across owners fails closed ═══
select pg_temp.open_session('collision_a', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select pg_temp.open_session('collision_b', '77777777-7777-7777-7777-777777777777', :'dblink_connstr');
select dblink_exec('collision_a', 'set role authenticated');
select dblink_exec('collision_b', 'set role authenticated');
select dblink_exec('collision_a', 'begin');
select pg_temp.assert_eq('owner A creates the colliding row',
    pg_temp.run_jsonb('collision_a',
        pg_temp.patch('collision-first', 'task', 'collision-id', 'collision-profile',
            '[{"field":"title","op":"set","value":"Private"}]', 1000)) #>> '{results,0,ok}', 'true');
select dblink_send_query('collision_b',
    pg_temp.patch('collision-second', 'task', 'collision-id', 'collision-profile',
        '[{"field":"title","op":"set","value":"Attempted replacement"}]', 9000));
select pg_temp.assert_eq('the other owner reaches the unique index and waits for the row',
    pg_temp.waiting_on_lock('collision_b', 5, 'transactionid'), true);
select dblink_exec('collision_a', 'commit');
select pg_temp.assert_eq('the collision is resolved once the row is committed',
    pg_temp.wait_idle('collision_b', 30), true);

do $$
declare
    collision jsonb;
begin
    select body #> '{results,0}' into strict collision
    from dblink_get_result('collision_b') as t(body jsonb);
    perform count(*) from dblink_get_result('collision_b') as t(body jsonb);
    perform pg_temp.assert_eq('collision only returns the refusal and caller patch identity', collision,
        '{"patchId":"collision-second","ok":false,"cached":false,"conflict":false,"error":"row_unavailable"}'::jsonb);
    perform pg_temp.assert_eq('owner B cannot see the collision row event',
        pg_temp.run_jsonb('collision_b', 'select sync_events_since(0, 50, ''collision-profile'')'), '[]'::jsonb);
    perform pg_temp.assert_eq('the original owner is retained',
        (select owner_id::text from sync_tasks where id = 'collision-id'), '66666666-6666-6666-6666-666666666666');
    perform pg_temp.assert_eq('the original document is retained',
        (select doc from sync_tasks where id = 'collision-id'), '{"title":"Private"}'::jsonb);
    perform pg_temp.assert_eq('the original field clock is retained',
        (select field_versions from sync_tasks where id = 'collision-id'),
        '{"title":{"p":1000,"c":0,"n":"a"}}'::jsonb);
end;
$$;

-- ═══ 3.7 An older HLC arriving during a newer write preserves both winners ═══
select pg_temp.open_session('clock_high', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select pg_temp.open_session('clock_low', '66666666-6666-6666-6666-666666666666', :'dblink_connstr');
select dblink_exec('clock_high', 'set role authenticated');
select dblink_exec('clock_low', 'set role authenticated');
select dblink_exec('clock_high', 'begin');
select pg_temp.run_jsonb('clock_high', pg_temp.patch('hlc-high', 'task', 'hlc-id', 'hlc-profile',
    '[{"field":"title","op":"set","value":"High clock"}]', 9000));
select dblink_send_query('clock_low', pg_temp.patch('hlc-low', 'task', 'hlc-id', 'hlc-profile',
    '[{"field":"title","op":"set","value":"Low clock"},{"field":"description","op":"set","value":"Independent field"}]', 1000));
select pg_temp.assert_eq('the older patch waits for the newer patch transaction',
    pg_temp.waiting_on_lock('clock_low', 5), true);
select dblink_exec('clock_high', 'commit');
select pg_temp.assert_eq('the older patch finishes after the newer one commits',
    pg_temp.wait_idle('clock_low', 30), true);

do $$
declare
    low_result jsonb;
begin
    select body #> '{results,0}' into strict low_result
    from dblink_get_result('clock_low') as t(body jsonb);
    perform pg_temp.assert_eq('older patch can still write an untouched field', low_result ->> 'ok', 'true');
    perform pg_temp.assert_eq('independent fields follow their own clocks',
        (select doc from sync_tasks where id = 'hlc-id'),
        '{"title":"High clock","description":"Independent field"}'::jsonb);
    perform pg_temp.assert_eq('the merged document preserves both field clocks',
        (select field_versions from sync_tasks where id = 'hlc-id'),
        '{"title":{"p":9000,"c":0,"n":"a"},"description":{"p":1000,"c":0,"n":"a"}}'::jsonb);
end;
$$;

-- ═══ 4. The policy is not a public entry point ═══
--
-- The privileges are read out of the catalog: what the roles may really run,
-- not what the migration says.
do $$
begin
    perform pg_temp.assert_eq('anon may not read the policy',
        has_function_privilege('anon', 'public.sync_protocol_policy()', 'EXECUTE'), false);
    perform pg_temp.assert_eq('authenticated may not read the policy',
        has_function_privilege('authenticated', 'public.sync_protocol_policy()', 'EXECUTE'), false);
    perform pg_temp.assert_eq('service_role may read the policy',
        has_function_privilege('service_role', 'public.sync_protocol_policy()', 'EXECUTE'), true);
    perform pg_temp.assert_eq('the policy is not executable by PUBLIC',
        has_function_privilege('public', 'public.sync_protocol_policy()', 'EXECUTE'), false);

    -- The entry points are still entry points.
    perform pg_temp.assert_eq('authenticated may push',
        has_function_privilege('authenticated', 'public.sync_batch_apply(jsonb)', 'EXECUTE'), true);
    perform pg_temp.assert_eq('anon may not push',
        has_function_privilege('anon', 'public.sync_batch_apply(jsonb)', 'EXECUTE'), false);
end;
$$;

-- ═══ 5. The accounts the scenarios used ═══
--
-- Their rows go with them: the events and the documents are there for the
-- account, and 'auth.users' owns them.
select pg_temp.close_sessions();

delete from sync_notes
where owner_id in ('66666666-6666-6666-6666-666666666666',
                   '77777777-7777-7777-7777-777777777777');

delete from sync_tasks
where owner_id in ('66666666-6666-6666-6666-666666666666',
                   '77777777-7777-7777-7777-777777777777');

delete from sync_notes
where owner_id = '55555555-5555-5555-5555-555555555555';

delete from sync_profiles
where owner_id = '55555555-5555-5555-5555-555555555555';

delete from auth.users
where id in ('55555555-5555-5555-5555-555555555555',
            '66666666-6666-6666-6666-666666666666',
            '77777777-7777-7777-7777-777777777777');

\if :install_dblink
drop extension dblink;
\endif
