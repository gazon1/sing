-- Real PostgreSQL integration test for account-wide profile lifecycle sync.
--
-- Prerequisites:
--   1. A real local PostgreSQL/Supabase database with `auth.users` and `auth.uid()`.
--   2. Roles `anon`, `authenticated`, and `service_role`.
--   3. The sync migrations through 2026-11-22 applied.
--   4. A legacy row inserted into the old `sync_profiles` before applying
--      2026-12-14-profile_lifecycle_sync.sql:
--
--        insert into sync_profiles
--          (id, owner_id, name, emoji, color_idx, is_default, created_at, updated_at)
--        values
--          ('legacy-default', '11111111-1111-1111-1111-111111111111',
--           'Legacy', '🏠', 0, true, 1, 2);
--
--   5. 2026-12-14-profile_lifecycle_sync.sql applied after that row exists.
--   6. Two users in `auth.users`: 1111… and 2222…, as used by the older sync test.
--
-- Run as a SUPERUSER role with ON_ERROR_STOP. The concurrent race uses dblink, and
-- dblink refuses to open a second connection without a password unless the session
-- it runs in is a superuser. In the Supabase image that role is `supabase_admin`
-- (the `postgres` role is not a superuser there):
--
--   docker exec -e PGPASSWORD=postgres -i <db> \
--     psql -U supabase_admin -h 127.0.0.1 -d postgres -v ON_ERROR_STOP=1 \
--     < infra/supabase/tests/profile-lifecycle-server-integration-test.sql
--
-- The file mutates the sync tables, so point it at a disposable local database.
--
-- A run that reaches the last line prints "profile lifecycle server integration: PASS".

create extension if not exists dblink;

create or replace function pg_temp.assume_account(p_owner uuid)
returns void
language plpgsql
as $$
begin
    -- Supabase's `auth.uid()` reads `request.jwt.claim.sub` in older images and
    -- `request.jwt.claims` in newer ones. Set both, so the file runs on either.
    perform set_config('request.jwt.claim.sub', p_owner::text, true);
    perform set_config('request.jwt.claims', json_build_object('sub', p_owner)::text, true);
end;
$$;

create or replace function pg_temp.pl_check(
    p_scenario text,
    p_label text,
    p_actual anyelement,
    p_expected anyelement
) returns void
language plpgsql
as $$
begin
    if p_actual is distinct from p_expected then
        raise exception 'PL FAIL % %: got %, expected %',
            p_scenario, p_label, coalesce(p_actual::text, '<null>'), coalesce(p_expected::text, '<null>');
    end if;
end;
$$;

do $$
declare
    v_legacy sync_profiles%rowtype;
begin
    select * into v_legacy
    from sync_profiles
    where owner_id = '11111111-1111-1111-1111-111111111111' and id = 'legacy-default';
    perform pg_temp.pl_check('backfill', 'legacy id', v_legacy.id, 'legacy-default');
    perform pg_temp.pl_check('backfill', 'deletedAt', v_legacy.deleted_at, null::bigint);
    perform pg_temp.pl_check('backfill', 'has lifecycle position', v_legacy.profile_lifecycle_lsn > 0, true);
end
$$;

truncate sync_tasks, sync_notes, sync_projects, sync_tags, sync_tag_groups,
         sync_time_entries, sync_events, sync_applied_patches, sync_profiles
    cascade;
delete from auth.users where id in (
    '11111111-1111-1111-1111-111111111111',
    '22222222-2222-2222-2222-222222222222'
);
insert into auth.users (id) values
    ('11111111-1111-1111-1111-111111111111'),
    ('22222222-2222-2222-2222-222222222222');
alter sequence sync_events_lsn_seq restart with 1;
alter sequence sync_profile_lifecycle_lsn_seq restart with 1;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
    v_created jsonb;
    v_updated jsonb;
    v_changes jsonb;
    v_deleted jsonb;
    v_repeated jsonb;
    v_repeated_upsert jsonb;
    v_other jsonb;
    v_lsn bigint;
    v_new_lsn bigint;
    v_refused boolean := false;
begin
    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);

    v_created := profile_lifecycle_upsert(
        'op-create',
        jsonb_build_object(
            'id', 'profile-p', 'name', 'Work', 'emoji', '💼', 'colorIdx', 1,
            'isDefault', false, 'createdAt', 1000, 'updatedAt', 2000));
    perform pg_temp.pl_check('create', 'profile id', v_created ->> 'profileId', 'profile-p');
    v_lsn := (v_created ->> 'lifecycleLsn')::bigint;
    perform pg_temp.pl_check('create', 'has lifecycle position', v_lsn > 0, true);

    v_repeated_upsert := profile_lifecycle_upsert(
        'op-create',
        jsonb_build_object(
            'id', 'profile-p', 'name', 'Work', 'emoji', '💼', 'colorIdx', 1,
            'isDefault', false, 'createdAt', 1000, 'updatedAt', 2000));
    perform pg_temp.pl_check('repeat upsert', 'same lifecycle position', (v_repeated_upsert ->> 'lifecycleLsn')::bigint, v_lsn);
    perform pg_temp.pl_check('repeat upsert', 'cached', (v_repeated_upsert ->> 'cached')::boolean, true);

    v_updated := profile_lifecycle_upsert(
        'op-update',
        jsonb_build_object(
            'id', 'profile-p', 'name', 'Deep Work', 'emoji', '💼', 'colorIdx', 2,
            'isDefault', false, 'createdAt', 1000, 'updatedAt', 3000));
    perform pg_temp.pl_check('update', 'name', v_updated ->> 'name', 'Deep Work');
    perform pg_temp.pl_check('update', 'lifecycle advances', (v_updated ->> 'lifecycleLsn')::bigint > v_lsn, true);

    v_changes := profile_lifecycle_since(0, 100);
    perform pg_temp.pl_check(
        'feed', 'contains the account profile',
        exists (select 1 from jsonb_array_elements(v_changes) e where e ->> 'profileId' = 'profile-p'),
        true);

    v_deleted := profile_lifecycle_delete('op-delete', 'profile-p');
    v_lsn := (v_deleted ->> 'lifecycleLsn')::bigint;
    v_repeated := profile_lifecycle_delete('op-delete', 'profile-p');
    perform pg_temp.pl_check('idempotent delete', 'same lifecycle position', (v_repeated ->> 'lifecycleLsn')::bigint, v_lsn);
    perform pg_temp.pl_check('idempotent delete', 'cached', (v_repeated ->> 'cached')::boolean, true);
    v_repeated := profile_lifecycle_delete('op-delete-again', 'profile-p');
    perform pg_temp.pl_check('idempotent delete', 'already deleted stable', (v_repeated ->> 'lifecycleLsn')::bigint, v_lsn);
    perform pg_temp.pl_check('idempotent delete', 'alreadyDeleted', (v_repeated ->> 'alreadyDeleted')::boolean, true);

    v_other := profile_lifecycle_upsert(
        'op-same-name-new-id',
        jsonb_build_object(
            'id', 'profile-p-2', 'name', 'Deep Work', 'emoji', '💼', 'colorIdx', 2,
            'isDefault', false, 'createdAt', 4000, 'updatedAt', 4000));
    perform pg_temp.pl_check('same name', 'new id accepted', v_other ->> 'profileId', 'profile-p-2');

    begin
        perform profile_lifecycle_upsert(
            'op-resurrect',
            jsonb_build_object(
                'id', 'profile-p', 'name', 'Resurrected', 'colorIdx', 0,
                'isDefault', false, 'createdAt', 5000, 'updatedAt', 5000));
    exception
        when others then
            if sqlerrm = 'profile_deleted' then
                v_refused := true;
            else
                raise;
            end if;
    end;
    perform pg_temp.pl_check('tombstone', 'refused', v_refused, true);
end
$$;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
    v_first jsonb;
    v_second jsonb;
    v_replayed jsonb;
    v_row jsonb;
begin
    -- The ledger remembers every processed operation, so the suite has to start
    -- this scenario without the operation ids of a previous run.
    perform set_config('role', 'postgres', true);
    delete from profile_lifecycle_operations
    where owner_id = v_owner and operation_id in ('op-ledger-first', 'op-ledger-second');

    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);

    v_first := profile_lifecycle_upsert(
        'op-ledger-first',
        jsonb_build_object(
            'id', 'profile-ledger', 'name', 'First', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 8000, 'updatedAt', 8000));
    perform pg_temp.pl_check('ledger', 'the first operation is applied', (v_first ->> 'stale')::boolean, null);

    v_second := profile_lifecycle_upsert(
        'op-ledger-second',
        jsonb_build_object(
            'id', 'profile-ledger', 'name', 'Second', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 8000, 'updatedAt', 9000));
    perform pg_temp.pl_check('ledger', 'the second operation is applied', v_second ->> 'name', 'Second');

    -- The first operation comes back carrying a NEWER updatedAt than the row has.
    -- Compared by timestamp alone it would overwrite the newer state; the ledger
    -- knows it was already processed, so the answer is stale against the row.
    v_replayed := profile_lifecycle_upsert(
        'op-ledger-first',
        jsonb_build_object(
            'id', 'profile-ledger', 'name', 'First', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 8000, 'updatedAt', 10000));
    perform pg_temp.pl_check('ledger', 'the replay is stale', (v_replayed ->> 'stale')::boolean, true);
    perform pg_temp.pl_check('ledger', 'the replay answers with the current row', v_replayed ->> 'name', 'Second');

    perform set_config('role', 'postgres', true);
    select jsonb_build_object('name', name, 'operation', last_operation_id)
    into v_row
    from sync_profiles
    where owner_id = v_owner and id = 'profile-ledger';
    perform pg_temp.pl_check('ledger', 'the row was not overwritten', v_row ->> 'name', 'Second');
    perform pg_temp.pl_check('ledger', 'the row keeps the newer operation', v_row ->> 'operation', 'op-ledger-second');
    perform pg_temp.pl_check(
        'ledger', 'both operations are remembered',
        (select count(*) from profile_lifecycle_operations
         where owner_id = v_owner and operation_id in ('op-ledger-first', 'op-ledger-second'))::int,
        2);
end
$$;

do $$
declare
    v_owner_a constant uuid := '11111111-1111-1111-1111-111111111111';
    v_owner_b constant uuid := '22222222-2222-2222-2222-222222222222';
    v_push jsonb;
    v_changes jsonb;
    v_deleted jsonb;
begin
    perform pg_temp.assume_account(v_owner_a);
    perform set_config('role', 'authenticated', true);
    perform profile_lifecycle_upsert(
        'op-cleanup-create',
        jsonb_build_object(
            'id', 'cleanup-profile', 'name', 'Cleanup', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 6000, 'updatedAt', 6000));
    v_push := sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'cleanup-task-patch', 'entityType', 'task', 'entityId', 'cleanup-task',
        'profileId', 'cleanup-profile',
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Delete me')),
        'hlc', jsonb_build_object('p', 7000, 'c', 0, 'n', 'cleanup'))));
    perform pg_temp.pl_check('cleanup', 'task created', v_push ->> 'created', '1');

    v_deleted := profile_lifecycle_delete('op-cleanup-delete', 'cleanup-profile');
    perform pg_temp.pl_check('cleanup', 'delete committed', v_deleted ->> 'profileId', 'cleanup-profile');
    perform set_config('role', 'postgres', true);
    perform pg_temp.pl_check('cleanup', 'document row absent', (select count(*) from sync_tasks where id = 'cleanup-task'), 0::bigint);
    perform pg_temp.pl_check('cleanup', 'document event absent', (select count(*) from sync_events where profile_id = 'cleanup-profile'), 0::bigint);
    perform pg_temp.pl_check(
        'cleanup', 'tombstone remains',
        (select deleted_at is not null from sync_profiles where owner_id = v_owner_a and id = 'cleanup-profile'),
        true);

    perform set_config('role', 'authenticated', true);
    perform profile_lifecycle_upsert(
        'op-isolation-create',
        jsonb_build_object(
            'id', 'isolated-profile', 'name', 'Isolated', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 6500, 'updatedAt', 6500));

    perform pg_temp.assume_account(v_owner_b);
    perform set_config('role', 'authenticated', true);
    v_changes := profile_lifecycle_since(0, 100);
    perform pg_temp.pl_check(
        'isolation', 'account B cannot see account A profile',
        exists (select 1 from jsonb_array_elements(v_changes) e where e ->> 'profileId' = 'isolated-profile'),
        false);
    perform profile_lifecycle_delete('op-b-delete-same-id', 'isolated-profile');
    perform set_config('role', 'postgres', true);
    perform pg_temp.pl_check(
        'isolation', 'account A profile remains live on the server',
        (select deleted_at is null from sync_profiles where owner_id = v_owner_a and id = 'isolated-profile'),
        true);
end
$$;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
begin
    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);

    perform pg_temp.pl_check(
        'acl', 'authenticated cannot read sync_profiles directly',
        has_table_privilege('authenticated', 'sync_profiles', 'SELECT'),
        false);
    perform pg_temp.pl_check(
        'acl', 'authenticated can call lifecycle upsert',
        has_function_privilege('authenticated', 'profile_lifecycle_upsert(text,jsonb)', 'EXECUTE'),
        true);
    perform pg_temp.pl_check(
        'acl', 'authenticated can call lifecycle delete',
        has_function_privilege('authenticated', 'profile_lifecycle_delete(text,text)', 'EXECUTE'),
        true);
    perform pg_temp.pl_check(
        'acl', 'authenticated can call lifecycle feed',
        has_function_privilege('authenticated', 'profile_lifecycle_since(bigint,integer)', 'EXECUTE'),
        true);
    perform pg_temp.pl_check(
        'acl', 'lock helper is not callable',
        has_function_privilege('authenticated', 'sync_profile_lock(uuid,text)', 'EXECUTE'),
        false);
end
$$;

create or replace function pg_temp.fail_task_delete() returns trigger
language plpgsql
as $$
begin
    if old.id = 'atomic-task' then
        raise exception 'forced cleanup failure';
    end if;
    return old;
end;
$$;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
begin
    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);
    perform profile_lifecycle_upsert(
        'op-atomic-create',
        jsonb_build_object(
            'id', 'atomic-profile', 'name', 'Atomic', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 8000, 'updatedAt', 8000));
    perform sync_batch_apply(jsonb_build_array(jsonb_build_object(
        'patchId', 'atomic-task-patch', 'entityType', 'task', 'entityId', 'atomic-task',
        'profileId', 'atomic-profile',
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', 'Keep me')),
        'hlc', jsonb_build_object('p', 9000, 'c', 0, 'n', 'atomic'))));
    perform set_config('role', 'postgres', true);
    create trigger fail_atomic_task_delete before delete on sync_tasks
        for each row execute function pg_temp.fail_task_delete();
end
$$;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
    v_failed boolean := false;
begin
    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);
    begin
        perform profile_lifecycle_delete('op-atomic-delete', 'atomic-profile');
    exception
        when others then
            if sqlerrm = 'forced cleanup failure' then
                v_failed := true;
            else
                raise;
            end if;
    end;
    perform pg_temp.pl_check('atomic', 'cleanup failed', v_failed, true);
end
$$;

drop trigger fail_atomic_task_delete on sync_tasks;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
begin
    perform pg_temp.pl_check(
        'atomic', 'no tombstone survived the rollback',
        (select count(*) from sync_profiles where owner_id = v_owner and id = 'atomic-profile' and deleted_at is not null),
        0::bigint);
    perform pg_temp.pl_check(
        'atomic', 'document row survived the rollback',
        (select count(*) from sync_tasks where id = 'atomic-task'),
        1::bigint);
    perform pg_temp.assume_account(v_owner);
    perform set_config('role', 'authenticated', true);
    perform profile_lifecycle_upsert(
        'op-atomic-update',
        jsonb_build_object(
            'id', 'atomic-profile', 'name', 'Still usable', 'colorIdx', 0,
            'isDefault', false, 'createdAt', 8000, 'updatedAt', 10000));
    perform set_config('role', 'postgres', true);
    perform pg_temp.pl_check(
        'atomic', 'profile remains usable',
        (select name from sync_profiles where owner_id = v_owner and id = 'atomic-profile'),
        'Still usable');
end
$$;

-- Concurrent delete-versus-push, using two real database sessions.
insert into sync_profiles (id, owner_id, name, color_idx, is_default, created_at, updated_at)
values
    ('race-push-first', '11111111-1111-1111-1111-111111111111', 'Race push first', 0, false, 11000, 11000),
    ('race-delete-first', '11111111-1111-1111-1111-111111111111', 'Race delete first', 0, false, 13000, 13000);

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
    v_claims constant text := json_build_object('sub', v_owner)::text;
    v_result jsonb;
begin
    perform dblink_connect('pl_a', 'dbname=postgres user=postgres host=127.0.0.1');
    perform dblink_connect('pl_b', 'dbname=postgres user=postgres host=127.0.0.1');
    begin
        perform dblink_exec('pl_a', 'begin');
        perform dblink_exec('pl_a', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('pl_a', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('pl_a', 'set role authenticated');
        perform * from dblink(
            'pl_a',
            $q$select sync_batch_apply('[{"patchId":"race-push-first-task","entityType":"task","entityId":"race-push-first-task","profileId":"race-push-first","ops":[{"field":"title","op":"set","value":"First"}],"hlc":{"p":12000,"c":0,"n":"race"}}]'::jsonb)::text$q$
        ) as t(result text);

        perform dblink_exec('pl_b', 'begin');
        perform dblink_exec('pl_b', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('pl_b', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('pl_b', 'set role authenticated');
        perform dblink_send_query(
            'pl_b',
            $q$select profile_lifecycle_delete('op-race-push-first-delete', 'race-push-first')::text$q$);
        perform dblink_exec('pl_a', 'commit');
        select result::jsonb into v_result from dblink_get_result('pl_b') as t(result text);
        perform * from dblink_get_result('pl_b') as t(result text);
        perform dblink_exec('pl_b', 'commit');
        perform pg_temp.pl_check('race push first', 'delete committed', v_result ->> 'profileId', 'race-push-first');
        perform pg_temp.pl_check(
            'race push first', 'no document survives',
            (select count(*) from sync_tasks where profile_id = 'race-push-first'),
            0::bigint);

        perform dblink_exec('pl_a', 'begin');
        perform dblink_exec('pl_a', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('pl_a', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('pl_a', 'set role authenticated');
        perform * from dblink(
            'pl_a',
            $q$select profile_lifecycle_delete('op-race-delete-first-delete', 'race-delete-first')::text$q$
        ) as t(result text);

        perform dblink_exec('pl_b', 'begin');
        perform dblink_exec('pl_b', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('pl_b', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('pl_b', 'set role authenticated');
        perform dblink_send_query(
            'pl_b',
            $q$select sync_batch_apply('[{"patchId":"race-delete-first-task","entityType":"task","entityId":"race-delete-first-task","profileId":"race-delete-first","ops":[{"field":"title","op":"set","value":"Too late"}],"hlc":{"p":14000,"c":0,"n":"race"}}]'::jsonb)::text$q$);
        perform dblink_exec('pl_a', 'commit');
        select result::jsonb into v_result from dblink_get_result('pl_b') as t(result text);
        perform * from dblink_get_result('pl_b') as t(result text);
        perform dblink_exec('pl_b', 'commit');
        perform pg_temp.pl_check('race delete first', 'push refused', v_result #>> '{results,0,error}', 'profile_deleted');
        perform pg_temp.pl_check(
            'race delete first', 'no document is created',
            (select count(*) from sync_tasks where profile_id = 'race-delete-first'),
            0::bigint);
    exception
        when others then
            perform dblink_disconnect('pl_a');
            perform dblink_disconnect('pl_b');
            raise;
    end;
    perform dblink_disconnect('pl_a');
    perform dblink_disconnect('pl_b');
end
$$;

do $$
declare
    v_owner constant uuid := '11111111-1111-1111-1111-111111111111';
    v_claims constant text := json_build_object('sub', v_owner)::text;
    v_result jsonb;
    v_a_lsn bigint;
    v_b_lsn bigint;
begin
    perform dblink_connect('ac_a', 'dbname=postgres user=postgres host=127.0.0.1');
    perform dblink_connect('ac_b', 'dbname=postgres user=postgres host=127.0.0.1');
    begin
        perform dblink_exec('ac_a', 'begin');
        perform dblink_exec('ac_a', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('ac_a', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('ac_a', 'set role authenticated');
        perform * from dblink(
            'ac_a',
            $q$select pg_advisory_xact_lock(hashtextextended('11111111-1111-1111-1111-111111111111', 0));$q$
        ) as t(result text);
        perform * from dblink(
            'ac_a',
            $q$select profile_lifecycle_upsert('op-account-lock-a', jsonb_build_object('id','profile-account-lock-a','name','A','colorIdx',0,'isDefault',false,'createdAt',1,'updatedAt',1))::text$q$
        ) as t(result text);

        perform dblink_exec('ac_b', 'begin');
        perform dblink_exec('ac_b', format('set request.jwt.claim.sub = %L', v_owner::text));
        perform dblink_exec('ac_b', format('set request.jwt.claims = %L', v_claims));
        perform dblink_exec('ac_b', 'set role authenticated');
        perform dblink_send_query(
            'ac_b',
            $q$select profile_lifecycle_upsert('op-account-lock-b', jsonb_build_object('id','profile-account-lock-b','name','B','colorIdx',0,'isDefault',false,'createdAt',2,'updatedAt',2))::text$q$
        );

        perform dblink_exec('ac_a', 'commit');
        select result::jsonb into v_result from dblink_get_result('ac_b') as t(result text);
        perform * from dblink_get_result('ac_b') as t(result text);
        perform dblink_exec('ac_b', 'commit');
        select profile_lifecycle_lsn into v_a_lsn
        from sync_profiles
        where owner_id = v_owner and id = 'profile-account-lock-a';
        select profile_lifecycle_lsn into v_b_lsn
        from sync_profiles
        where owner_id = v_owner and id = 'profile-account-lock-b';
        perform pg_temp.pl_check('account lock', 'first profile exists', v_a_lsn is not null, true);
        perform pg_temp.pl_check('account lock', 'second profile exists', v_b_lsn is not null, true);
        perform pg_temp.pl_check('account lock', 'first lsn before second', v_a_lsn < v_b_lsn, true);
    exception
        when others then
            perform dblink_disconnect('ac_a');
            perform dblink_disconnect('ac_b');
            raise;
    end;
    perform dblink_disconnect('ac_a');
    perform dblink_disconnect('ac_b');
end
$$;

select 'profile lifecycle server integration: PASS' as result;
