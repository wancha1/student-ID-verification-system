-- V1 Gate audit: direction records observed movement, not institutional authorization.
-- Existing rows remain NULL because historical direction cannot be inferred.
alter table public.gate_logs
  add column if not exists gate_direction text
  check (gate_direction is null or gate_direction in ('ENTRY', 'EXIT'));

comment on column public.gate_logs.gate_direction is
  'Observed scan direction (ENTRY/EXIT); does not represent institutional movement permission.';

-- Keep the append-only RPC contract and idempotency while accepting the new field.
create or replace function public.scholink_insert_gate_log_once(p_row jsonb)
returns boolean
language plpgsql
security invoker
set search_path = ''
as $$
declare
  inserted_rows integer;
begin
  insert into public.gate_logs (
    school_id, id, student_id, student_number, student_name, card_id,
    card_identifier, qr_payload, decision, gate_direction, gate_location,
    timestamp_ms, fee_status, card_status, is_day_scholar, is_approved,
    reason, is_offline_decision, data_sync_timestamp_at_scan, guard_name,
    device_identifier
  )
  select
    x.school_id, x.id, x.student_id, x.student_number, x.student_name,
    x.card_id, x.card_identifier, x.qr_payload, x.decision, x.gate_direction,
    x.gate_location, x.timestamp_ms, x.fee_status, x.card_status,
    x.is_day_scholar, x.is_approved, x.reason,
    coalesce(x.is_offline_decision, false), x.data_sync_timestamp_at_scan,
    x.guard_name, x.device_identifier
  from jsonb_to_record(p_row) as x(
    school_id text, id text, student_id text, student_number text,
    student_name text, card_id text, card_identifier text, qr_payload text,
    decision text, gate_direction text, gate_location text, timestamp_ms bigint,
    fee_status text, card_status text, is_day_scholar boolean,
    is_approved boolean, reason text, is_offline_decision boolean,
    data_sync_timestamp_at_scan bigint, guard_name text, device_identifier text
  )
  on conflict do nothing;

  get diagnostics inserted_rows = row_count;
  return inserted_rows = 1;
end;
$$;

revoke all on function public.scholink_insert_gate_log_once(jsonb) from public, anon;
grant execute on function public.scholink_insert_gate_log_once(jsonb) to authenticated;

-- Include the new direction in privacy-safe school audit snapshots.
create or replace function private.audit_safe_snapshot(
  p_table_name text,
  p_row jsonb
)
returns jsonb
language sql
immutable
set search_path = ''
as $fn$
  select case p_table_name
    when 'students' then jsonb_strip_nulls(jsonb_build_object(
      'access_status', p_row->'access_status',
      'fee_status', p_row->'fee_status',
      'grade_class', p_row->'grade_class',
      'is_day_scholar', p_row->'is_day_scholar',
      'is_active', p_row->'is_active',
      'is_deleted', p_row->'is_deleted'
    ))
    when 'cards' then jsonb_strip_nulls(jsonb_build_object(
      'status', p_row->'status',
      'valid_from', p_row->'valid_from',
      'valid_until', p_row->'valid_until',
      'is_deleted', p_row->'is_deleted'
    ))
    when 'staff_memberships' then jsonb_strip_nulls(jsonb_build_object(
      'user_id', p_row->'user_id',
      'role', p_row->'role',
      'is_active', p_row->'is_active',
      'has_finance_access', p_row->'has_finance_access'
    ))
    when 'student_finances' then jsonb_strip_nulls(jsonb_build_object(
      'fee_status', p_row->'fee_status'
    ))
    when 'gate_logs' then jsonb_strip_nulls(jsonb_build_object(
      'direction', p_row->'direction',
      'gate_direction', p_row->'gate_direction',
      'decision', p_row->'decision',
      'is_approved', p_row->'is_approved'
    ))
    when 'meals' then jsonb_strip_nulls(jsonb_build_object(
      'meal_type', p_row->'meal_type',
      'meal_date', p_row->'meal_date',
      'status', p_row->'status'
    ))
    when 'attendance_records' then jsonb_strip_nulls(jsonb_build_object(
      'lesson_date', p_row->'lesson_date',
      'session_name', p_row->'session_name',
      'is_present', p_row->'is_present',
      'is_correction', p_row->'is_correction'
    ))
    when 'exam_exceptions' then jsonb_strip_nulls(jsonb_build_object(
      'exam_code', p_row->'exam_code',
      'is_approved', p_row->'is_approved'
    ))
    when 'trusted_issuers' then jsonb_strip_nulls(jsonb_build_object(
      'key_id', p_row->'key_id',
      'is_revoked', p_row->'is_revoked'
    ))
    else '{}'::jsonb
  end;
$fn$;

revoke all on function private.audit_safe_snapshot(text, jsonb) from public, anon, authenticated;
