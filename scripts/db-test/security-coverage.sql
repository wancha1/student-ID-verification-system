-- Additional Scholink RLS regression coverage.
-- Runs only in the disposable PostgreSQL CI fixture, after canonical audit migrations.
-- Synthetic identities/data only; this file must never be pointed at a live database.

\set ON_ERROR_STOP on

-- Extend the shared synthetic membership fixture with the finance capability.
-- bootstrap.sql already creates staff_memberships for audit actor attribution.
ALTER TABLE public.staff_memberships
  ADD COLUMN IF NOT EXISTS has_finance_access boolean NOT NULL DEFAULT false;

CREATE OR REPLACE FUNCTION private.is_active_staff(p_school_id text, p_roles text[])
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = ''
AS $fn$
  SELECT CASE
    WHEN current_setting('test.use_membership_auth', true) = 'true' THEN EXISTS (
      SELECT 1
      FROM public.staff_memberships m
      WHERE m.school_id = p_school_id
        AND m.user_id = auth.uid()
        AND m.is_active = true
        AND (p_roles IS NULL OR m.role = ANY(p_roles))
    )
    ELSE current_setting('test.staff_authorized', true) = 'true'
      AND p_school_id = COALESCE(
        NULLIF(current_setting('test.staff_school_id', true), ''),
        'school-test'
      )
      AND (
        p_roles IS NULL
        OR current_setting('test.staff_role', true) = ANY(p_roles)
      )
  END
$fn$;

-- Finance schema/policies mirror the explicit active-Admin capability contract.
ALTER TABLE public.students
  ADD CONSTRAINT students_school_id_id_security_test_unique UNIQUE (school_id, id);
INSERT INTO public.students (id, school_id, student_number)
VALUES
  ('finance-student-local', 'school-test', 'FIN-LOCAL'),
  ('finance-student-foreign', 'school-other', 'FIN-FOREIGN');

CREATE TABLE public.student_finances (
  school_id text NOT NULL,
  student_id text NOT NULL,
  outstanding_amount numeric(12,2) NOT NULL DEFAULT 0 CHECK (outstanding_amount >= 0),
  fee_status text NOT NULL DEFAULT 'CLEARED'
    CHECK (fee_status IN ('CLEARED','OUTSTANDING')),
  updated_at_ms bigint NOT NULL,
  PRIMARY KEY (school_id, student_id),
  FOREIGN KEY (school_id, student_id)
    REFERENCES public.students (school_id, id) ON DELETE CASCADE
);
ALTER TABLE public.student_finances ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.student_finances FROM PUBLIC, anon, authenticated;
GRANT SELECT, INSERT, UPDATE ON public.student_finances TO authenticated;

CREATE OR REPLACE FUNCTION private.has_finance_access(p_school_id text)
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = ''
AS $fn$
  SELECT EXISTS (
    SELECT 1
    FROM public.staff_memberships m
    WHERE m.school_id = p_school_id
      AND m.user_id = auth.uid()
      AND m.role = 'ADMIN'
      AND m.is_active = true
      AND m.has_finance_access = true
  )
$fn$;
REVOKE ALL ON FUNCTION private.has_finance_access(text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION private.has_finance_access(text) TO authenticated;

CREATE POLICY finance_test_select
  ON public.student_finances FOR SELECT TO authenticated
  USING (private.has_finance_access(school_id));
CREATE POLICY finance_test_insert
  ON public.student_finances FOR INSERT TO authenticated
  WITH CHECK (private.has_finance_access(school_id));
CREATE POLICY finance_test_update
  ON public.student_finances FOR UPDATE TO authenticated
  USING (private.has_finance_access(school_id))
  WITH CHECK (private.has_finance_access(school_id));

INSERT INTO public.staff_memberships
  (school_id, user_id, full_name, role, is_active, has_finance_access)
VALUES
  ('school-test', '00000000-0000-0000-0000-000000000701', 'Finance Admin', 'ADMIN', true, true),
  ('school-test', '00000000-0000-0000-0000-000000000702', 'Limited Admin', 'ADMIN', true, false),
  ('school-test', '00000000-0000-0000-0000-000000000703', 'Gate Officer', 'GATE_OFFICER', true, false),
  ('school-test', '00000000-0000-0000-0000-000000000704', 'Teacher', 'TEACHER', true, false),
  ('school-test', '00000000-0000-0000-0000-000000000705', 'Head Teacher', 'HEAD_TEACHER', true, false),
  ('school-test', '00000000-0000-0000-0000-000000000706', 'Meal Staff', 'MEAL_STAFF', true, false);

INSERT INTO public.student_finances
  (school_id, student_id, outstanding_amount, fee_status, updated_at_ms)
VALUES
  ('school-test', 'finance-student-local', 125000, 'OUTSTANDING', 1700000000000),
  ('school-other', 'finance-student-foreign', 99000, 'OUTSTANDING', 1700000000001);

-- Finance: only the active finance-enabled Admin may read balances, and only
-- within the school for which that capability is granted.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SET ROLE authenticated;
DO $finance_admin$
BEGIN
  IF (SELECT count(*) FROM public.student_finances WHERE school_id = 'school-test') <> 1 THEN
    RAISE EXCEPTION 'Finance-enabled Admin must read the own-school balance';
  END IF;
  IF (SELECT count(*) FROM public.student_finances WHERE school_id = 'school-other') <> 0 THEN
    RAISE EXCEPTION 'Finance-enabled Admin must not read another school balance';
  END IF;
END
$finance_admin$;
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000702', false);
SET ROLE authenticated;
DO $finance_admin_without_capability$
BEGIN
  IF (SELECT count(*) FROM public.student_finances WHERE school_id = 'school-test') <> 0 THEN
    RAISE EXCEPTION 'Admin without finance capability read monetary balances';
  END IF;
END
$finance_admin_without_capability$;
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000703', false);
SET ROLE authenticated;
DO $finance_gate$
BEGIN
  IF (SELECT count(*) FROM public.student_finances) <> 0 THEN
    RAISE EXCEPTION 'Gate Officer read monetary balances';
  END IF;
END
$finance_gate$;
RESET ROLE;

-- Cross-school audit isolation: seed foreign-school events as the fixture owner,
-- then prove an authorized local role cannot read them through either audit table.
INSERT INTO public.attendance_record_events
  (school_id, record_id, event_type, actor_user_id, new_record)
VALUES
  ('school-other', 'foreign-attendance-sentinel', 'RECORDED',
   '00000000-0000-0000-0000-000000000704', '{"synthetic":true}');
INSERT INTO public.exam_exception_events
  (school_id, record_id, event_type, actor_user_id, new_record)
VALUES
  ('school-other', 'foreign-exam-sentinel', 'REQUESTED',
   '00000000-0000-0000-0000-000000000704', '{"synthetic":true}');

SELECT set_config('test.use_membership_auth', 'true', false);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SET ROLE authenticated;
DO $cross_school_admin$
BEGIN
  IF (SELECT count(*) FROM public.attendance_record_events
      WHERE school_id = 'school-other') <> 0 THEN
    RAISE EXCEPTION 'Admin read another school attendance audit events';
  END IF;
  IF (SELECT count(*) FROM public.exam_exception_events
      WHERE school_id = 'school-other') <> 0 THEN
    RAISE EXCEPTION 'Admin read another school exam audit events';
  END IF;
END
$cross_school_admin$;
RESET ROLE;

-- Exercise the cross-school denial for each role and preserve the intended
-- within-school audit visibility matrix.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000705', false);
SET ROLE authenticated;
DO $cross_school_head_teacher$
BEGIN
  IF (SELECT count(*) FROM public.attendance_record_events WHERE school_id = 'school-other') <> 0
     OR (SELECT count(*) FROM public.exam_exception_events WHERE school_id = 'school-other') <> 0 THEN
    RAISE EXCEPTION 'Head Teacher read foreign-school audit events';
  END IF;
  IF (SELECT count(*) FROM public.attendance_record_events WHERE school_id = 'school-test') = 0
     OR (SELECT count(*) FROM public.exam_exception_events WHERE school_id = 'school-test') = 0 THEN
    RAISE EXCEPTION 'Head Teacher lost permitted own-school audit visibility';
  END IF;
END
$cross_school_head_teacher$;
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000704', false);
SET ROLE authenticated;
DO $cross_school_teacher$
BEGIN
  IF (SELECT count(*) FROM public.attendance_record_events WHERE school_id = 'school-other') <> 0
     OR (SELECT count(*) FROM public.exam_exception_events WHERE school_id = 'school-other') <> 0 THEN
    RAISE EXCEPTION 'Teacher read foreign-school audit events';
  END IF;
  IF (SELECT count(*) FROM public.attendance_record_events WHERE school_id = 'school-test') = 0
     OR (SELECT count(*) FROM public.exam_exception_events WHERE school_id = 'school-test') <> 0 THEN
    RAISE EXCEPTION 'Teacher audit visibility does not match the attendance-only contract';
  END IF;
END
$cross_school_teacher$;
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000703', false);
SET ROLE authenticated;
DO $cross_school_gate$
BEGIN
  IF (SELECT count(*) FROM public.attendance_record_events) <> 0
     OR (SELECT count(*) FROM public.exam_exception_events) <> 0 THEN
    RAISE EXCEPTION 'Gate Officer read academic audit events';
  END IF;
END
$cross_school_gate$;
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SET ROLE authenticated;
DO $cross_school_meal$
BEGIN
  IF (SELECT count(*) FROM public.attendance_record_events) <> 0
     OR (SELECT count(*) FROM public.exam_exception_events) <> 0 THEN
    RAISE EXCEPTION 'Meal Staff read academic audit events';
  END IF;
END
$cross_school_meal$;
RESET ROLE;

-- Actor attribution survives membership revocation. A revoked staff identity
-- cannot create another attendance event, while its earlier audit record remains.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000704', false);
SET ROLE authenticated;
UPDATE public.attendance_records
SET notes = 'Actor attribution regression probe',
    updated_at_ms = updated_at_ms + 1
WHERE school_id = 'school-test' AND id = 'attendance-1';
RESET ROLE;

DO $actor_before_revocation$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.attendance_record_events
    WHERE school_id = 'school-test'
      AND record_id = 'attendance-1'
      AND actor_user_id = '00000000-0000-0000-0000-000000000704'
      AND new_record->>'notes' = 'Actor attribution regression probe'
  ) THEN
    RAISE EXCEPTION 'Attendance audit event did not preserve the authenticated actor';
  END IF;
END
$actor_before_revocation$;

UPDATE public.staff_memberships
SET is_active = false
WHERE school_id = 'school-test'
  AND user_id = '00000000-0000-0000-0000-000000000704';

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000704', false);
SET ROLE authenticated;
DO $actor_after_revocation$
DECLARE affected integer;
BEGIN
  UPDATE public.attendance_records
  SET notes = 'This update must be denied',
      updated_at_ms = updated_at_ms + 1
  WHERE school_id = 'school-test' AND id = 'attendance-1';
  GET DIAGNOSTICS affected = ROW_COUNT;
  IF affected <> 0 THEN
    RAISE EXCEPTION 'Inactive staff membership changed an attendance record';
  END IF;
END
$actor_after_revocation$;
RESET ROLE;

DO $actor_immutable$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.attendance_record_events
    WHERE school_id = 'school-test'
      AND record_id = 'attendance-1'
      AND actor_user_id = '00000000-0000-0000-0000-000000000704'
      AND new_record->>'notes' = 'Actor attribution regression probe'
  ) THEN
    RAISE EXCEPTION 'Deactivating membership erased or changed prior actor attribution';
  END IF;
END
$actor_immutable$;


-- Multi-school tenant regression: a second synthetic school and a distinct
-- Admin must see only their own tenant across core operational tables.
-- This runs only in the disposable PostgreSQL CI database.
INSERT INTO auth.users(id)
VALUES ('00000000-0000-0000-0000-000000000707')
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.staff_memberships
  (school_id,user_id,full_name,email,role,is_active,has_finance_access)
VALUES
  ('school-other','00000000-0000-0000-0000-000000000707',
   'Synthetic Other-School Admin','other-school-admin@example.invalid','ADMIN',true,false);

INSERT INTO public.students (id,school_id,student_number,name,grade_class,fee_status,is_deleted)
VALUES ('student-other-tenant','school-other','SYN-OTHER-001','Synthetic Other Tenant Student','Senior 1-A','CLEARED',false);

INSERT INTO public.student_private (school_id,student_id,guardian_name)
VALUES ('school-other','student-other-tenant','Synthetic Other Guardian');

INSERT INTO public.trusted_issuers
  (school_id,key_id,public_key_base64,label,enrolled_at_ms,is_revoked)
VALUES ('school-other','other-tenant-key','c3ludGhldGlj','Synthetic Other Tenant Key',1700000000002,false);

INSERT INTO public.gate_logs
  (school_id,id,student_number,student_name,decision,gate_location,timestamp_ms)
VALUES
  ('school-test','multi-school-local-gate','SYN-LOCAL-001','Synthetic Local Student','ALLOW','CI',10),
  ('school-other','multi-school-other-gate','SYN-OTHER-001','Synthetic Other Student','ALLOW','CI',11);

INSERT INTO public.meals
  (school_id,id,student_id,student_number,student_name,grade_class,meal_type,meal_date,status,serving_station,timestamp_ms)
VALUES
  ('school-test','multi-school-local-meal','student-test-1','SYN-001','Canonical Synthetic Student','Senior 1-A','LUNCH','2026-12-01','SERVED','CI',10),
  ('school-other','multi-school-other-meal','student-other-tenant','SYN-OTHER-001','Synthetic Other Tenant Student','Senior 1-A','LUNCH','2026-12-01','SERVED','CI',11);

INSERT INTO public.attendance_records
  (school_id,id,student_id,student_number,student_name,grade_class,subject,session_name,lesson_date,timestamp_ms,teacher_name,is_present,updated_at_ms)
VALUES
  ('school-test','multi-school-local-attendance','student-test-1','SYN-001','Canonical Synthetic Student','Senior 1-A','Math','Morning','2026-12-01',10,'Synthetic Teacher',true,10),
  ('school-other','multi-school-other-attendance','student-other-tenant','SYN-OTHER-001','Synthetic Other Tenant Student','Senior 1-A','Math','Morning','2026-12-01',11,'Synthetic Teacher',true,11);

INSERT INTO public.exam_exceptions
  (school_id,id,student_id,student_number,student_name,exam_code,requested_by_bursar,recommendation_reason,requested_at_ms,updated_at_ms)
VALUES
  ('school-test','multi-school-local-exam','student-test-1','SYN-001','Canonical Synthetic Student','SYN-LOCAL-EXAM','Synthetic Bursar','Synthetic local test',10,10),
  ('school-other','multi-school-other-exam','student-other-tenant','SYN-OTHER-001','Synthetic Other Tenant Student','SYN-OTHER-EXAM','Synthetic Bursar','Synthetic other-school test',11,11);

-- School-test Admin must not read any School-other records, while retaining
-- visibility of its own sentinels.
SELECT set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000701',false);
SET ROLE authenticated;
DO $school_test_admin_isolation$
BEGIN
  IF (SELECT count(*) FROM public.students WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.student_private WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.trusted_issuers WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.gate_logs WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.meals WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.attendance_records WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.exam_exceptions WHERE school_id='school-other') <> 0
     OR (SELECT count(*) FROM public.student_finances WHERE school_id='school-other') <> 0 THEN
    RAISE EXCEPTION 'School-test Admin read records belonging to school-other';
  END IF;
  IF (SELECT count(*) FROM public.students WHERE school_id='school-test' AND id='student-test-1') <> 1
     OR (SELECT count(*) FROM public.student_private WHERE school_id='school-test' AND student_id='student-test-1') <> 1
     OR (SELECT count(*) FROM public.trusted_issuers WHERE school_id='school-test' AND key_id='baseline-key') <> 1 THEN
    RAISE EXCEPTION 'School-test Admin lost access to permitted own-school records';
  END IF;
END
$school_test_admin_isolation$;
RESET ROLE;

-- School-other Admin must see its own records and must not see School-test data.
SELECT set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000707',false);
SET ROLE authenticated;
DO $school_other_admin_isolation$
BEGIN
  IF (SELECT count(*) FROM public.students WHERE school_id='school-other' AND id='student-other-tenant') <> 1
     OR (SELECT count(*) FROM public.student_private WHERE school_id='school-other' AND student_id='student-other-tenant') <> 1
     OR (SELECT count(*) FROM public.trusted_issuers WHERE school_id='school-other' AND key_id='other-tenant-key') <> 1
     OR (SELECT count(*) FROM public.gate_logs WHERE school_id='school-other' AND id='multi-school-other-gate') <> 1
     OR (SELECT count(*) FROM public.meals WHERE school_id='school-other' AND id='multi-school-other-meal') <> 1
     OR (SELECT count(*) FROM public.attendance_records WHERE school_id='school-other' AND id='multi-school-other-attendance') <> 1
     OR (SELECT count(*) FROM public.exam_exceptions WHERE school_id='school-other' AND id='multi-school-other-exam') <> 1 THEN
    RAISE EXCEPTION 'School-other Admin could not read its own tenant records';
  END IF;
  IF (SELECT count(*) FROM public.students WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.student_private WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.trusted_issuers WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.gate_logs WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.meals WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.attendance_records WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.exam_exceptions WHERE school_id='school-test') <> 0
     OR (SELECT count(*) FROM public.student_finances WHERE school_id='school-test') <> 0 THEN
    RAISE EXCEPTION 'School-other Admin read records belonging to school-test';
  END IF;
END
$school_other_admin_isolation$;
RESET ROLE;

SELECT 'PASS: finance read isolation, multi-school operational isolation, cross-school audit isolation, and membership actor attribution' AS result;
