-- Start from the migration chain immediately before document revisions.
\set ON_ERROR_STOP on
begin;

insert into auth.users (id, email) values
    ('41330000-0000-0000-0000-000000000001', 'revision-upgrade@example.invalid'),
    ('41330000-0000-0000-0000-000000000002', 'revision-stranger@example.invalid');

create function pg_temp.patch(
    patch_id text, kind text, entity text, profile text, field text, value text, clock integer
) returns jsonb language sql as $$
    select jsonb_build_object('patchId', patch_id, 'entityType', kind, 'entityId', entity, 'profileId', profile,
        'ops', jsonb_build_array(jsonb_build_object('field', field, 'op', 'set', 'value', value)),
        'hlc', jsonb_build_object('p', clock, 'c', 0, 'n', 'revision-upgrade'));
$$;

create function pg_temp.assert_revision(condition boolean, explanation text) returns void language plpgsql as $$
begin
    if condition is distinct from true then
        raise exception '%', explanation;
    end if;
end;
$$;

select set_config('request.jwt.claim.sub', '41330000-0000-0000-0000-000000000001', true);
set local role authenticated;
select sync_batch_apply(jsonb_build_array(
    pg_temp.patch('create', 'task', 'updated-task', 'default', 'title', 'first', 1000),
    pg_temp.patch('edit', 'task', 'updated-task', 'default', 'title', 'current', 2000),
    pg_temp.patch('only-create', 'task', 'created-task', 'default', 'title', 'just created', 2000),
    pg_temp.patch('lose', 'task', 'updated-task', 'default', 'title', 'lost write', 1000),
    pg_temp.patch('create-profile', 'profile', 'closed-profile', '', 'name', 'old profile', 1000),
    pg_temp.patch('child', 'task', 'closed-task', 'closed-profile', 'title', 'closed content', 1000),
    pg_temp.patch('erase-profile', 'profile', 'closed-profile', '', 'deletedAt', '1970-01-01T00:00:03Z', 3000)
));
reset role;

create temporary table old_events on commit drop as select * from public.sync_events;
create temporary table old_answers on commit drop as select * from public.sync_applied_patches;
select pg_temp.assert_revision(
    (select server_version = 0 from public.sync_tasks where id = 'created-task')
    and (select result ->> 'newVersion' = '1' from old_answers where patch_id = 'only-create')
    and (select result ->> 'newVersion' = '0' and result ->> 'lost' = 'true' from old_answers where patch_id = 'lose')
    and not exists (select from old_events where data ? 'serverVersion'),
    'the previous server must have created a zero counter, positive acknowledgements and versionless history'
);

\i infra/supabase/migrations/2026-12-29-sync-document-revisions.sql

select pg_temp.assert_revision(
    not exists (select * from old_events except select * from public.sync_events)
    and not exists (select * from old_answers except select * from public.sync_applied_patches),
    'migration must preserve historical events and idempotency answers verbatim'
);
select pg_temp.assert_revision(
    (select server_version = 1 and doc ->> 'title' = 'just created' from public.sync_tasks where id = 'created-task')
    and (select field_versions #>> '{title,p}' = '2000' from public.sync_tasks where id = 'updated-task'),
    'migration must make old creates comparable and leave the HLC and document intact'
);

do $$
declare
    boundary bigint := (select max(lsn) from old_events);
    old_create jsonb := (select result from old_answers where patch_id = 'only-create');
    old_loss jsonb := (select result from old_answers where patch_id = 'lose');
    feed jsonb;
    answer jsonb;
begin
    set local role authenticated;
    feed := sync_events_since(boundary, 50, '', '["task", "profile"]') -> 'events';
    perform pg_temp.assert_revision(jsonb_array_length(feed) = 3, 'resuming at the old boundary must see three snapshots');
    perform pg_temp.assert_revision(
        exists (select from jsonb_array_elements(feed) e where e ->> 'entityId' = 'updated-task'
            and e #>> '{data,title}' = 'current' and e #>> '{data,serverVersion}' = '1')
        and exists (select from jsonb_array_elements(feed) e where e ->> 'entityId' = 'created-task'
            and e #>> '{data,title}' = 'just created' and e #>> '{data,serverVersion}' = '1')
        and exists (select from jsonb_array_elements(feed) e where e ->> 'entityId' = 'closed-profile'
            and e #>> '{data,deletedAt}' = '1970-01-01T00:00:03.000Z' and e #>> '{data,serverVersion}' = '1'),
        'the migration must publish current snapshots including the profile tombstone and exclude its child'
    );

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('after-upgrade', 'task', 'created-task', 'default', 'title', 'after migration', 4000)
    )) #> '{results,0}';
    perform pg_temp.assert_revision(answer ->> 'newVersion' = '2', 'the first post-migration update must advance the revision');
    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('only-create', 'task', 'created-task', 'default', 'title', 'no write', 5000),
        pg_temp.patch('lose', 'task', 'updated-task', 'default', 'title', 'still no write', 5000)
    )) -> 'results';
    perform pg_temp.assert_revision(
        answer -> 0 = old_create || '{"cached":true}'::jsonb and answer -> 1 = old_loss || '{"cached":true}'::jsonb,
        'a retry of an old acceptance or lost write must keep its original revision and outcome'
    );

    feed := sync_events_since(boundary, 50, '', '["task", "profile"]') -> 'events';
    perform pg_temp.assert_revision(
        jsonb_array_length(feed) = 4
        and exists (select from jsonb_array_elements(feed) e where e ->> 'entityId' = 'created-task'
            and e #>> '{data,title}' = 'just created' and e #>> '{data,serverVersion}' = '1')
        and exists (select from jsonb_array_elements(feed) e where e ->> 'entityId' = 'created-task'
            and e #>> '{data,title}' = 'after migration' and e #>> '{data,serverVersion}' = '2'),
        'replaying after another write must return the immutable migration snapshot and the new write'
    );
    perform set_config('request.jwt.claim.sub', '41330000-0000-0000-0000-000000000002', true);
    perform pg_temp.assert_revision(
        (sync_events_since(boundary, 50, '', '["task", "profile"]') -> 'events') = '[]'::jsonb,
        'the upgrade events must remain owner scoped'
    );
end;
$$;

reset role;
create temporary table before_reapply on commit drop as select * from public.sync_events;
\i infra/supabase/migrations/2026-12-29-sync-document-revisions.sql
select pg_temp.assert_revision(
    (select count(*) from public.sync_events) = (select count(*) from before_reapply)
    and not exists (select * from before_reapply except select * from public.sync_events),
    'reapplying the migration must not duplicate or rewrite published snapshots'
);

rollback;
