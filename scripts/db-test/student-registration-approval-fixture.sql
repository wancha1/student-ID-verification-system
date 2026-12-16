-- Synthetic-only prerequisites for the student registration approval integration test.
-- Run after scripts/db-test/bootstrap.sql and the LTC school seed.
CREATE TABLE auth.users (id uuid PRIMARY KEY);
-- staff_memberships is created by the earlier migration chain in this job.
ALTER TABLE public.students
  ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now(),
  ADD COLUMN IF NOT EXISTS updated_at_ms bigint NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS first_name text NOT NULL DEFAULT '',
  ADD COLUMN IF NOT EXISTS last_name text NOT NULL DEFAULT '',
  ADD COLUMN IF NOT EXISTS photo_path text,
  ADD COLUMN IF NOT EXISTS access_status text NOT NULL DEFAULT 'RESTRICTED_FEES',
  ADD COLUMN IF NOT EXISTS fee_status text NOT NULL DEFAULT 'OUTSTANDING',
  ADD COLUMN IF NOT EXISTS class_name text,
  ADD COLUMN IF NOT EXISTS stream text,
  ADD COLUMN IF NOT EXISTS is_day_scholar boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS day_scholar_type text,
  ADD COLUMN IF NOT EXISTS transport_route text,
  ADD COLUMN IF NOT EXISTS gender text,
  ADD COLUMN IF NOT EXISTS avatar_color_seed bigint,
  ADD COLUMN IF NOT EXISTS homeroom_teacher text,
  ADD COLUMN IF NOT EXISTS academic_year text,
  ADD COLUMN IF NOT EXISTS qr_token text;

ALTER TABLE public.student_private
  ADD COLUMN IF NOT EXISTS guardian_phone text,
  ADD COLUMN IF NOT EXISTS emergency_contact text,
  ADD COLUMN IF NOT EXISTS notes text,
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
ALTER TABLE public.cards ENABLE ROW LEVEL SECURITY;
GRANT SELECT, INSERT, UPDATE ON public.cards TO authenticated;
CREATE POLICY "active staff can read own school cards"
  ON public.cards FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, NULL::text[]));
CREATE POLICY "admins can create cards"
  ON public.cards FOR INSERT TO authenticated
  WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));
CREATE POLICY "admins can update cards without restoring revoked cards"
  ON public.cards FOR UPDATE TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]))
  WITH CHECK (
    private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
    AND status <> 'ACTIVE'
  );
INSERT INTO auth.users(id) VALUES
 ('00000000-0000-4000-8000-000000000001'),
 ('00000000-0000-4000-8000-000000000002');
-- The bootstrap fixture already provides the synthetic Admin membership.
-- Add only the Head Teacher identity required by this registration test.
INSERT INTO public.staff_memberships(school_id,user_id,full_name,role,is_active) VALUES
 ('ltc_school_01','00000000-0000-4000-8000-000000000001','Synthetic Head Teacher','HEAD_TEACHER',true);


-- The production finance helper is stubbed false in this isolated fixture so
-- the registration trigger must use only its narrow default-status exception.
CREATE OR REPLACE FUNCTION private.has_finance_access(p_school_id text)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = ''
AS $function$
  SELECT false;
$function$;
