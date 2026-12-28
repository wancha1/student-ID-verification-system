-- Add Ugandan primary-school classes without rewriting the already-applied V1 catalogue migration.
-- Existing secondary class and stream rules remain unchanged.

alter table public.school_classes
  drop constraint if exists school_classes_academic_level_check,
  drop constraint if exists school_classes_name_check,
  drop constraint if exists school_classes_check;

alter table public.school_classes
  add constraint school_classes_academic_level_check
    check (academic_level in ('PRIMARY','O_LEVEL','A_LEVEL')),
  add constraint school_classes_name_check
    check (
      (academic_level = 'PRIMARY' and name in ('P1','P2','P3','P4','P5','P6','P7'))
      or (name in ('S1','S2','S3','S4') and academic_level = 'O_LEVEL')
      or (name in ('S5','S6') and academic_level = 'A_LEVEL')
    );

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

  if target_level = 'PRIMARY' then
    -- Primary schools may use locally meaningful stream labels (A-D, Red, Blue, etc.).
    if btrim(new.name) = '' or length(btrim(new.name)) > 32 then
      raise exception 'Primary stream names must contain 1 to 32 characters';
    end if;
  elsif target_level = 'O_LEVEL' and new.name not in ('A','B','C','D') then
    raise exception 'O-Level classes support only streams A, B, C and D';
  elsif target_level = 'A_LEVEL' and new.name not in ('Science 1','Science 2','Arts') then
    raise exception 'A-Level classes support only Science 1, Science 2 and Arts';
  elsif target_level not in ('PRIMARY','O_LEVEL','A_LEVEL') then
    raise exception 'Unsupported academic level';
  end if;

  return new;
end;
$$;

-- Seed P1-P7 for every school that exists when this migration is applied.
insert into public.school_classes (school_id, name, academic_level)
select s.id, grade.name, 'PRIMARY'
from public.schools s
cross join (values ('P1'),('P2'),('P3'),('P4'),('P5'),('P6'),('P7')) as grade(name)
on conflict (school_id, name) do nothing;

-- Provide a conventional starting set; primary schools can add their own stream labels.
insert into public.school_streams (school_id, class_id, name)
select c.school_id, c.id, stream.name
from public.school_classes c
cross join (values ('A'),('B'),('C'),('D')) as stream(name)
where c.academic_level = 'PRIMARY'
on conflict (school_id, class_id, name) do nothing;

comment on column public.school_classes.academic_level is
  'PRIMARY, O_LEVEL or A_LEVEL. Class IDs are permanent and school-scoped.';
