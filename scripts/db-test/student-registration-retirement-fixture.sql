-- Synthetic-only legacy rows used to verify retirement of registration approval.
-- Run after the old approval migrations and before the V1 retirement migration.
\set ON_ERROR_STOP on
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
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
SELECT public.scholink_decide_student_registration('ltc_school_01','legacy-rejected','REJECT','Synthetic legacy rejection');
