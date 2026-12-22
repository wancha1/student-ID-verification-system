-- Scholink V1: normalized school classes and streams.
-- Additive only: legacy grade_class/class_name/stream fields remain untouched.
-- Existing student rows are linked where their legacy values can be mapped safely.

create table public.school_classes (
  id uuid primary key default gen_random_uuid(),
  school_id text not null references public.schools(id) on delete restrict,
  name text not null,
  academic_level text not null check (academic_level in ('O_LEVEL','A_LEVEL')),
  is_active boolean not null default true,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (school_id, id),
  unique (school_id, name),
  check (
    (name in ('S1','S2','S3','S4') and academic_level = 'O_LEVEL')
    or (name in ('S5','S6') and academic_level = 'A_LEVEL')
  )
);

create table public.school_streams (
  id uuid primary key default gen_random_uuid(),
  school_id text not null,
  class_id uuid not null,
  name text not null,
  is_active boolean not null default true,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (school_id, id),
  unique (school_id, class_id, id),
  unique (school_id, class_id, name),
  foreign key (school_id, class_id)
    references public.school_classes(school_id, id) on delete restrict
);

create index school_classes_school_active_idx
  on public.school_classes(school_id, is_active, name);
create index school_streams_class_active_idx
  on public.school_streams(school_id, class_id, is_active, name);

-- The allowed names enforce the maximum stream count by academic level.
create or replace function private.validate_school_stream_definition()
returns trigger
language plpgsql
set search_path = ''
as $$
declare
  target_level text;
begin
  select c.academic_level into target_level
  from public.school_classes c
  where c.school_id = new.school_id and c.id = new.class_id;

  if target_level is null then
    raise exception 'The selected class does not exist for this school';
  end if;

  if target_level = 'O_LEVEL' and new.name not in ('A','B','C','D') then
    raise exception 'O-Level classes support only streams A, B, C and D';
  end if;

  if target_level = 'A_LEVEL' and new.name not in ('Science 1','Science 2','Arts') then
    raise exception 'A-Level classes support only Science 1, Science 2 and Arts';
  end if;

  return new;
end;
$$;

revoke all on function private.validate_school_stream_definition() from public, anon, authenticated;
create trigger school_streams_validate_definition
before insert or update of school_id, class_id, name
on public.school_streams
for each row execute function private.validate_school_stream_definition();

-- Seed the standard S1-S6 structure for every existing school.
insert into public.school_classes (school_id, name, academic_level)
select s.id, grade.name,
       case when grade.name in ('S1','S2','S3','S4') then 'O_LEVEL' else 'A_LEVEL' end
from public.schools s
cross join (values ('S1'),('S2'),('S3'),('S4'),('S5'),('S6')) as grade(name)
on conflict (school_id, name) do nothing;

insert into public.school_streams (school_id, class_id, name)
select c.school_id, c.id, stream.name
from public.school_classes c
cross join lateral (
  select unnest(array['A','B','C','D']::text[]) as name
  where c.academic_level = 'O_LEVEL'
  union all
  select unnest(array['Science 1','Science 2','Arts']::text[])
  where c.academic_level = 'A_LEVEL'
) stream
on conflict (school_id, class_id, name) do nothing;

-- Add normalized references while preserving legacy text fields for older app builds.
alter table public.students
  add column class_id uuid,
  add column stream_id uuid;

-- Link class by the existing grade_class first, then class_name as a fallback.
update public.students st
set class_id = c.id
from public.school_classes c
where st.school_id = c.school_id
  and upper(trim(coalesce(nullif(st.class_name, ''), substring(st.grade_class from '^(S[1-6])'), nullif(st.grade_class, ''), ''))) = c.name
  and st.class_id is null;

update public.students st
set stream_id = ss.id
from public.school_streams ss
where st.school_id = ss.school_id
  and st.class_id = ss.class_id
  and lower(trim(coalesce(nullif(st.stream, ''), substring(st.grade_class from '^S[1-6]-(.+)'), ''))) = lower(ss.name)
  and st.stream_id is null;

alter table public.students
  add constraint students_class_reference_fk
    foreign key (school_id, class_id)
    references public.school_classes(school_id, id) on delete restrict,
  add constraint students_stream_reference_fk
    foreign key (school_id, class_id, stream_id)
    references public.school_streams(school_id, class_id, id) on delete restrict,
  add constraint students_class_stream_pair_check
    check (stream_id is null or class_id is not null);

create index students_school_class_stream_idx
  on public.students(school_id, class_id, stream_id)
  where is_deleted = false;

alter table public.school_classes enable row level security;
alter table public.school_streams enable row level security;

create policy "active staff can read school classes"
on public.school_classes for select to authenticated
using (private.is_active_staff(school_id, null));

create policy "admins can create school classes"
on public.school_classes for insert to authenticated
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "admins can update school classes"
on public.school_classes for update to authenticated
using (private.is_active_staff(school_id, array['ADMIN']))
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "active staff can read school streams"
on public.school_streams for select to authenticated
using (private.is_active_staff(school_id, null));

create policy "admins can create school streams"
on public.school_streams for insert to authenticated
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "admins can update school streams"
on public.school_streams for update to authenticated
using (private.is_active_staff(school_id, array['ADMIN']))
with check (private.is_active_staff(school_id, array['ADMIN']));

revoke all on public.school_classes, public.school_streams from anon, public;
grant select, insert, update on public.school_classes, public.school_streams to authenticated;

comment on table public.school_classes is
  'School-scoped normalized class catalogue. IDs are permanent UUIDs.';
comment on table public.school_streams is
  'School-scoped streams belonging to exactly one class. Stream names are constrained by academic level.';
comment on column public.students.class_id is
  'Normalized permanent reference to school_classes.id; legacy text class fields remain during migration.';
comment on column public.students.stream_id is
  'Normalized permanent reference to school_streams.id; must belong to the referenced class.';
), ''))) = lower(ss.name)
  and st.stream_id is null;

alter table public.students
  add constraint students_class_reference_fk
    foreign key (school_id, class_id)
    references public.school_classes(school_id, id) on delete restrict,
  add constraint students_stream_reference_fk
    foreign key (school_id, class_id, stream_id)
    references public.school_streams(school_id, class_id, id) on delete restrict,
  add constraint students_class_stream_pair_check
    check (stream_id is null or class_id is not null);

create index students_school_class_stream_idx
  on public.students(school_id, class_id, stream_id)
  where is_deleted = false;

alter table public.school_classes enable row level security;
alter table public.school_streams enable row level security;

create policy "active staff can read school classes"
on public.school_classes for select to authenticated
using (private.is_active_staff(school_id, null));

create policy "admins can create school classes"
on public.school_classes for insert to authenticated
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "admins can update school classes"
on public.school_classes for update to authenticated
using (private.is_active_staff(school_id, array['ADMIN']))
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "active staff can read school streams"
on public.school_streams for select to authenticated
using (private.is_active_staff(school_id, null));

create policy "admins can create school streams"
on public.school_streams for insert to authenticated
with check (private.is_active_staff(school_id, array['ADMIN']));

create policy "admins can update school streams"
on public.school_streams for update to authenticated
using (private.is_active_staff(school_id, array['ADMIN']))
with check (private.is_active_staff(school_id, array['ADMIN']));

revoke all on public.school_classes, public.school_streams from anon, public;
grant select, insert, update on public.school_classes, public.school_streams to authenticated;

comment on table public.school_classes is
  'School-scoped normalized class catalogue. IDs are permanent UUIDs.';
comment on table public.school_streams is
  'School-scoped streams belonging to exactly one class. Stream names are constrained by academic level.';
comment on column public.students.class_id is
  'Normalized permanent reference to school_classes.id; legacy text class fields remain during migration.';
comment on column public.students.stream_id is
  'Normalized permanent reference to school_streams.id; must belong to the referenced class.';
