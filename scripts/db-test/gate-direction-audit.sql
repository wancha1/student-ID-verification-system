-- PostgreSQL regression test for V1 Gate direction persistence and append-only retry semantics.
-- Runs inside a transaction and leaves no synthetic rows behind.
begin;

do $$
declare
  v_inserted boolean;
  v_direction text;
  v_audit_direction text;
begin
  v_inserted := public.scholink_insert_gate_log_once(
    jsonb_build_object(
      'school_id', 'ltc_school_01',
      'id', 'gate-direction-audit-test',
      'student_number', 'SYNTH-GATE-DIRECTION-TEST',
      'student_name', 'Synthetic Gate Direction Test',
      'decision', 'IDENTITY_VERIFIED',
      'gate_direction', 'ENTRY',
      'gate_location', 'CI Synthetic Gate',
      'timestamp_ms', 1798070400000,
      'is_approved', false,
      'reason', 'Synthetic regression test; no movement permission decision',
      'is_offline_decision', false,
      'data_sync_timestamp_at_scan', 1798070400000,
      'guard_name', 'CI Gate Officer',
      'device_identifier', 'CI-GATE-01'
    )
  );

  if not v_inserted then
    raise exception 'Expected first Gate event insert to succeed';
  end if;

  select gate_direction into v_direction
  from public.gate_logs
  where school_id = 'ltc_school_01'
    and id = 'gate-direction-audit-test';

  if v_direction is distinct from 'ENTRY' then
    raise exception 'Gate direction was not persisted; expected ENTRY, got %', v_direction;
  end if;

  select after_state->>'gate_direction' into v_audit_direction
  from public.audit_events
  where school_id = 'ltc_school_01'
    and entity_type = 'gate_logs'
    and entity_id = 'gate-direction-audit-test'
  order by occurred_at desc
  limit 1;

  if v_audit_direction is distinct from 'ENTRY' then
    raise exception 'Privacy-safe audit snapshot omitted direction; got %', v_audit_direction;
  end if;

  v_inserted := public.scholink_insert_gate_log_once(
    jsonb_build_object(
      'school_id', 'ltc_school_01',
      'id', 'gate-direction-audit-test',
      'student_number', 'SYNTH-GATE-DIRECTION-TEST',
      'student_name', 'Synthetic Gate Direction Test',
      'decision', 'IDENTITY_VERIFIED',
      'gate_direction', 'EXIT',
      'gate_location', 'CI Synthetic Gate',
      'timestamp_ms', 1798070400001,
      'is_approved', false,
      'reason', 'Retry must not overwrite original audit event',
      'is_offline_decision', false,
      'data_sync_timestamp_at_scan', 1798070400001,
      'guard_name', 'CI Gate Officer',
      'device_identifier', 'CI-GATE-01'
    )
  );

  if v_inserted then
    raise exception 'Duplicate Gate event retry must not insert a second event';
  end if;

  select gate_direction into v_direction
  from public.gate_logs
  where school_id = 'ltc_school_01'
    and id = 'gate-direction-audit-test';

  if v_direction is distinct from 'ENTRY' then
    raise exception 'Duplicate retry overwrote original Gate direction; got %', v_direction;
  end if;
end;
$$;

rollback;
