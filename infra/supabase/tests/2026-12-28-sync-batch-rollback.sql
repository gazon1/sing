-- #3856: an exception after previous patch effects rolls back the whole RPC.
\set ON_ERROR_STOP on
begin;

insert into auth.users (id, email)
values ('38560000-0000-0000-0000-000000000001', 'batch-rollback@example.invalid');

create function pg_temp.task_patch(p_patch text, p_entity text, p_title text, p_clock int)
returns jsonb language sql as $$
    select jsonb_build_object(
        'patchId', p_patch, 'entityType', 'task', 'entityId', p_entity, 'profileId', 'atomic',
        'ops', jsonb_build_array(jsonb_build_object('field', 'title', 'op', 'set', 'value', p_title)),
        'hlc', jsonb_build_object('p', p_clock, 'c', 0, 'n', 'atomic')
    );
$$;

create function pg_temp.fail_on_third_event()
returns trigger language plpgsql as $$
begin
    if new.entity_id <> 'atomic-trigger' then
        return new;
    end if;
    if not exists (select from sync_tasks where id = 'atomic-existing' and doc ->> 'title' = 'Changed')
       or not exists (select from sync_tasks where id = 'atomic-created')
       or (select count(*) from sync_events where entity_id in ('atomic-existing', 'atomic-created')) <> 3
       or (select count(*) from sync_applied_patches where patch_id in ('atomic-update', 'atomic-create')) <> 2
    then
        raise exception 'fault reached before earlier patches produced all their effects';
    end if;
    raise exception using errcode = 'P3856', message = 'injected third-patch event failure';
end;
$$;

create trigger fail_on_third_event before insert on sync_events
for each row execute function pg_temp.fail_on_third_event();

do $$
declare
    before_row sync_tasks%rowtype;
    after_row sync_tasks%rowtype;
begin
    perform set_config('request.jwt.claim.sub', '38560000-0000-0000-0000-000000000001', true);
    perform set_config('request.jwt.claims', '{"sub":"38560000-0000-0000-0000-000000000001"}', true);
    set local role authenticated;
    perform sync_batch_apply(jsonb_build_array(
        pg_temp.task_patch('atomic-seed', 'atomic-existing', 'Original', 1000)
    ));
    reset role;
    select * into strict before_row from sync_tasks where id = 'atomic-existing';

    begin
        set local role authenticated;
        perform sync_batch_apply(jsonb_build_array(
            pg_temp.task_patch('atomic-update', 'atomic-existing', 'Changed', 2000),
            pg_temp.task_patch('atomic-create', 'atomic-created', 'Created', 2000),
            pg_temp.task_patch('atomic-fail', 'atomic-trigger', 'Failed', 2000)
        ));
        raise exception 'expected an injected transaction failure';
    exception when sqlstate 'P3856' then
        if sqlerrm <> 'injected third-patch event failure' then
            raise;
        end if;
    end;

    select * into strict after_row from sync_tasks where id = 'atomic-existing';
    if after_row is distinct from before_row then
        raise exception 'failed RPC changed the original document, field versions or metadata';
    end if;
    if exists (select from sync_tasks where id in ('atomic-created', 'atomic-trigger'))
       or (select count(*) from sync_events where entity_id in ('atomic-existing', 'atomic-created', 'atomic-trigger')) <> 1
       or exists (select from sync_applied_patches where patch_id in ('atomic-update', 'atomic-create', 'atomic-fail'))
    then
        raise exception 'failed RPC left a document, event or ledger row';
    end if;
end;
$$;

rollback;
