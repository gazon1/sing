-- SharedSyncServer parity (#2715). Run against the fully migrated database.
\set ON_ERROR_STOP on
begin;

insert into auth.users (id, email)
values ('27150000-0000-0000-0000-000000000001', 'fixture-parity-a@example.invalid'),
       ('27150000-0000-0000-0000-000000000002', 'fixture-parity-b@example.invalid');

create function pg_temp.patch(p_id text, p_entity text, p_profile text, p_clock integer,
                              p_ops jsonb, p_type text default 'task')
returns jsonb language sql as $$
    select jsonb_build_object(
        'patchId', p_id, 'entityType', p_type, 'entityId', p_entity, 'profileId', p_profile,
        'hlc', jsonb_build_object('p', p_clock, 'c', 0, 'n', 'fixture'),
        'ops', p_ops
    );
$$;

create function pg_temp.check_eq(p_case text, p_actual anyelement, p_expected anyelement)
returns void language plpgsql as $$
begin
    if p_actual is distinct from p_expected then
        raise exception '%: got %, expected %', p_case, p_actual, p_expected;
    end if;
end;
$$;

do $$
declare
    owner_a constant uuid := '27150000-0000-0000-0000-000000000001';
    owner_b constant uuid := '27150000-0000-0000-0000-000000000002';
    first_answer jsonb;
    answer jsonb;
    feed jsonb;
    row_a sync_tasks%rowtype;
    tombstone sync_notes%rowtype;
    reused jsonb := pg_temp.patch('parity-p1', 'parity-b', 'parity-other', 2000,
                                  '[{"field":"title","op":"set","value":"Second owner"}]');
begin
    perform set_config('request.jwt.claim.sub', owner_a::text, true);
    set local role authenticated;
    first_answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-p1', 'parity-a', 'parity-one', 1000,
                      '[{"field":"serverVersion","op":"set","value":7},
                        {"field":"title","op":"set","value":"Buy milk"}]')
    )) #> '{results,0}';
    perform pg_temp.check_eq('mixed patch succeeds', first_answer ->> 'ok', 'true');
    perform pg_temp.check_eq('create returns version one', first_answer ->> 'newVersion', '1');

    answer := sync_batch_apply(jsonb_build_array(reused)) #> '{results,0}';
    perform pg_temp.check_eq('same owner reusing patch ID gets the first result',
                             answer, first_answer || '{"cached":true}'::jsonb);

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-p2', 'parity-a', 'parity-one', 2000,
                      '[{"field":"description","op":"set","value":"First update"}]')
    )) #> '{results,0}';
    perform pg_temp.check_eq('first update returns stored version two', answer ->> 'newVersion', '2');

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-p3', 'parity-a', 'parity-one', 3000,
                      '[{"field":"title","op":"set","value":"Later update"}]')
    )) #> '{results,0}';
    perform pg_temp.check_eq('later update returns stored version three', answer ->> 'newVersion', '3');

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-flag-only', 'parity-flag-only', 'parity-one', 4000, '[]', 'note')
    )) #> '{results,0}';
    perform pg_temp.check_eq('empty operations are refused', answer ->> 'error', 'field_not_writable');

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-flag-only', 'parity-flag-only', 'parity-one', 4000,
                      '[]', 'note') || '{"isDelete":true}'::jsonb
    )) #> '{results,0}';
    perform pg_temp.check_eq('delete flag alone is refused', answer ->> 'error', 'field_not_writable');

    answer := sync_batch_apply(jsonb_build_array(
        pg_temp.patch('parity-delete', 'parity-missing', 'parity-one', 4000,
                      '[{"field":"deletedAt","op":"set","value":"1970-01-01T00:00:04Z"}]', 'note') || '{"isDelete":true}'::jsonb
    )) #> '{results,0}';
    perform pg_temp.check_eq('delete of absent row succeeds', answer ->> 'ok', 'true');
    perform pg_temp.check_eq('delete creates version one', answer ->> 'newVersion', '1');

    feed := sync_events_since(0, 50);
    perform pg_temp.check_eq('owner A sees three writes and one delete', jsonb_array_length(feed), 4);
    perform pg_temp.check_eq('feed shows the allowed field of the mixed patch',
                             feed #>> '{0,data,title}', 'Buy milk');
    perform pg_temp.check_eq('the revision is assigned by the server', feed #>> '{0,data,serverVersion}', '1');
    perform pg_temp.check_eq('first update carries its own revision', feed #>> '{1,data,serverVersion}', '2');
    perform pg_temp.check_eq('later update carries its own revision', feed #>> '{2,data,serverVersion}', '3');
    perform pg_temp.check_eq('missing row produces an update event carrying the tombstone', feed #>> '{3,eventType}', 'updated');
    perform pg_temp.check_eq('event carries the tombstone', feed #>> '{3,data,deletedAt}', '1970-01-01T00:00:04Z');
    perform pg_temp.check_eq('event carries the tombstone revision', feed #>> '{3,data,serverVersion}', '1');

    perform set_config('request.jwt.claim.sub', owner_b::text, true);
    perform pg_temp.check_eq('owner B cannot see owner A events', sync_events_since(0, 50), '[]'::jsonb);
    answer := sync_batch_apply(jsonb_build_array(reused)) #> '{results,0}';
    perform pg_temp.check_eq('same patch ID belongs to owner B independently', answer ->> 'cached', 'false');
    perform pg_temp.check_eq('owner B creates its own row', answer ->> 'newVersion', '1');
    feed := sync_events_since(0, 50);
    perform pg_temp.check_eq('owner B sees only its own event', jsonb_array_length(feed), 1);
    perform pg_temp.check_eq('owner B event has its own document', feed #>> '{0,data,title}', 'Second owner');

    reset role;
    select * into strict row_a from sync_tasks where id = 'parity-a';
    perform pg_temp.check_eq('stored document', row_a.doc,
                             '{"title":"Later update","description":"First update"}'::jsonb);
    perform pg_temp.check_eq('only writable fields have clocks', row_a.field_versions,
                             '{"title":{"p":3000,"c":0,"n":"fixture"},
                               "description":{"p":2000,"c":0,"n":"fixture"}}'::jsonb);
    perform pg_temp.check_eq('stored version', row_a.server_version, 3::bigint);

    select * into strict tombstone from sync_notes where id = 'parity-missing';
    perform pg_temp.check_eq('the bare delete flag did not create a row',
                             (select count(*) from sync_notes where id = 'parity-flag-only'), 0::bigint);
    perform pg_temp.check_eq('missing row persists a tombstone', tombstone.deleted_at, 4000::bigint);
    perform pg_temp.check_eq('create response matches the stored initial version', tombstone.server_version, 1::bigint);
    perform pg_temp.check_eq('stored tombstone clock', tombstone.field_versions,
                             '{"deletedAt":{"p":4000,"c":0,"n":"fixture"}}'::jsonb);
    perform pg_temp.check_eq('no row was written by the same-owner replay',
                             (select owner_id from sync_tasks where id = 'parity-b'), owner_b);
end;
$$;

rollback;
