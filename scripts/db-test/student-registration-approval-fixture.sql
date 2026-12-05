-- Synthetic-only prerequisites for the student registration approval integration test.
-- Run after scripts/db-test/bootstrap.sql and the LTC school seed.
CREATE TABLE auth.users (id uuid PRIMARY KEY);
-- staff_memberships is created by the earlier migration chain in this job.
ALTER TABLE public.students
  ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now(),
  ADD COLUMN IF NOT EXISTS updated_at_ms bigint NOT NULL DEFAULT 0;
CREATE UNIQUE INDEX IF NOT EXISTS students_school_id_id_registration_test_uidx
  ON public.students (school_id, id);
GRANT INSERT ON public.students TO authenticated;
GRANT UPDATE ON public.students TO authenticated;
CREATE TABLE public.cards (
  school_id text NOT NULL,
  id text NOT NULL,
  student_id text NOT NULL,
  status text NOT NULL,
  PRIMARY KEY (school_id, id)
);
GRANT INSERT, UPDATE ON public.cards TO authenticated;
INSERT INTO auth.users(id) VALUES
 ('00000000-0000-4000-8000-000000000001'),
 ('00000000-0000-4000-8000-000000000002');
INSERT INTO public.staff_memberships(school_id,user_id,role,is_active) VALUES
 ('ltc_school_01','00000000-0000-4000-8000-000000000001','HEAD_TEACHER',true),
 ('ltc_school_01','00000000-0000-4000-8000-000000000002','ADMIN',true);
