-- V1 Gate audit: movement direction is an audit attribute, not an authorization.
-- Existing rows remain NULL because their historical direction cannot be inferred.
alter table public.gate_logs
  add column if not exists gate_direction text
  check (gate_direction is null or gate_direction in ('ENTRY', 'EXIT'));

comment on column public.gate_logs.gate_direction is
  'Observed scan direction (ENTRY/EXIT); does not represent institutional movement permission.';
