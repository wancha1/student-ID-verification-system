-- Synthetic-only legacy rows used to verify retirement of registration approval.
-- Run after the old approval migrations and before the V1 retirement migration.
\set ON_ERROR_STOP on

-- This isolated PostgreSQL integration job uses synthetic JWT claims instead
-- of real Supabase Auth tokens. Keep the helper test-only and role-bound.
CREATE OR REPLACE FUNCTION private.is_active_staff(p_school_id text, p_roles text[])
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = ''
AS $function$
  SELECT COALESCE(current_setting('test.staff_authorized', true) = 'true', false)
     AND (
       NULLIF(current_setting('test.staff_school_id', true), '') IS NULL
       OR p_school_id = current_setting('test.staff_school_id', true)
     )
     AND (p_roles IS NULL OR COALESCE(current_setting('test.staff_role', true) = ANY(p_roles), false))
$function$;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES
 ('legacy-pending','ltc_school_01','SYN-LEGACY-PENDING','Synthetic Legacy Pending','Senior 1-A',false),
 ('legacy-rejected','ltc_school_01','SYN-LEGACY-REJECTED','Synthetic Legacy Rejected','Senior 1-A',false);

DO $fixture$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE id='legacy-pending') <> 'PENDING' THEN
    RAISE EXCEPTION 'Legacy Head Teacher fixture did not enter PENDING state';
  END IF;
END
$fixture$;

SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT public.scholink_decide_student_registration('ltc_school_01','legacy-rejected','REJECT','Synthetic legacy rejection');
