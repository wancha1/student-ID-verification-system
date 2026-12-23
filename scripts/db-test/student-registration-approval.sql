-- V1 student registration: no cross-role approval or pending state.
\set ON_ERROR_STOP on
RESET ROLE;

DO $fee_default$
DECLARE v_default text;
BEGIN
  SELECT column_default INTO v_default
  FROM information_schema.columns
  WHERE table_schema='public' AND table_name='students' AND column_name='fee_status';
  IF v_default IS NULL OR v_default NOT ILIKE '%OUTSTANDING%' THEN
    RAISE EXCEPTION 'New student fee_status default must remain OUTSTANDING; found %', v_default;
  END IF;
END
$fee_default$;

DO $legacy_rows$
BEGIN
  IF EXISTS (
    SELECT 1 FROM public.students
    WHERE id IN ('legacy-pending','legacy-rejected')
      AND registration_status <> 'APPROVED'
  ) THEN
    RAISE EXCEPTION 'Retirement migration did not activate legacy pending/rejected registrations';
  END IF;
  IF to_regprocedure('public.scholink_decide_student_registration(text,text,text,text)') IS NOT NULL THEN
    RAISE EXCEPTION 'Retired student registration decision RPC is still exposed';
  END IF;
END
$legacy_rows$;

-- Head Teacher can register directly, including the protected private profile.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','v1-headteacher','student_number','SYN-V1-HT',
    'name','Synthetic V1 Head Teacher','first_name','Synthetic','last_name','Head Teacher',
    'grade_class','Senior 1-A','photo_path','ltc_school_01/v1-headteacher/photo.jpg',
    'updated_at_ms',123,'is_deleted',false
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','v1-headteacher',
    'guardian_name','Synthetic Guardian','guardian_phone','0700000000',
    'emergency_contact','0700000001','notes','Synthetic V1 private profile',
    'updated_at_ms',123
  )
);
DO $headteacher$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE id='v1-headteacher') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Head Teacher registration was not immediately active';
  END IF;
  IF (SELECT fee_status FROM public.students WHERE id='v1-headteacher') <> 'OUTSTANDING' THEN
    RAISE EXCEPTION 'Head Teacher registration did not preserve the OUTSTANDING fee default';
  END IF;
  IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='v1-headteacher') <> 'Synthetic Guardian' THEN
    RAISE EXCEPTION 'Head Teacher private profile was not saved';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_events WHERE student_id='v1-headteacher' AND event_type='APPROVED') <> 1 THEN
    RAISE EXCEPTION 'Direct Head Teacher registration audit event is missing';
  END IF;
END
$headteacher$;

-- Head Teacher can edit their own registered student without an approval state.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','v1-headteacher','student_number','SYN-V1-HT',
    'name','Synthetic V1 Head Teacher Edited','first_name','Synthetic','last_name','Head Teacher',
    'grade_class','Senior 2-B','photo_path','ltc_school_01/v1-headteacher/photo.jpg',
    'updated_at_ms',124,'is_deleted',false
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','v1-headteacher',
    'guardian_name','Synthetic Guardian Updated','updated_at_ms',124
  )
);
DO $edit$
BEGIN
  IF (SELECT name FROM public.students WHERE id='v1-headteacher') <> 'Synthetic V1 Head Teacher Edited' THEN
    RAISE EXCEPTION 'Head Teacher could not edit their own registered student';
  END IF;
  IF (SELECT registration_status FROM public.students WHERE id='v1-headteacher') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Head Teacher edit changed registration state';
  END IF;
END
$edit$;

-- Admin can register directly. A client-supplied legacy PENDING value is overridden.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted,registration_status)
VALUES ('v1-admin','ltc_school_01','SYN-V1-ADMIN','Synthetic V1 Admin','Senior 1-A',false,'PENDING');
DO $admin$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE id='v1-admin') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Admin registration was not immediately active';
  END IF;
END
$admin$;

-- Preserve the shared synthetic student used by downstream meal-sync and
-- rejection-receipt integration tests in this CI database job.
INSERT INTO public.students(
  id,school_id,student_number,name,first_name,last_name,grade_class,updated_at_ms,is_deleted
) VALUES (
  'reg-card-approved','ltc_school_01','SYN-REG-CARD-001',
  'Synthetic Meal Test Student','Synthetic','Meal','Senior 1-A',125,false
);

-- The retired state cannot be restored by an ordinary update.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
UPDATE public.students SET registration_status='REJECTED' WHERE id='v1-headteacher';
DO $immutable$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE id='v1-headteacher') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Legacy rejected state was restored after retirement';
  END IF;
END
$immutable$;

-- Active-card, meal, and gate event records are no longer blocked by a
-- student-registration approval predicate.
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','v1-card','v1-headteacher','ACTIVE');
INSERT INTO public.meals(school_id,id,student_id,student_number,student_name,grade_class,meal_type,meal_date,status,serving_station,timestamp_ms)
VALUES ('ltc_school_01','v1-meal','v1-headteacher','SYN-V1-HT','Synthetic V1 Head Teacher','Senior 2-B','LUNCH','2026-12-21','SERVED','TEST',1);
INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
VALUES ('ltc_school_01','v1-gate','v1-headteacher','SYN-V1-HT','Synthetic V1 Head Teacher','ALLOW','TEST',1);

DO $operational$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM public.cards WHERE id='v1-card' AND status='ACTIVE') THEN
    RAISE EXCEPTION 'Active card creation was still blocked by registration status';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM public.meals WHERE id='v1-meal') THEN
    RAISE EXCEPTION 'Meal record was still blocked by registration status';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM public.gate_logs WHERE id='v1-gate') THEN
    RAISE EXCEPTION 'Gate event was still blocked by registration status';
  END IF;
END
$operational$;

-- Photo policies retain creator/school checks while removing only the PENDING gate.
DO $photo_policies$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_policies
    WHERE schemaname='storage' AND tablename='objects'
      AND policyname='head teachers upload own registered student photos'
      AND with_check ILIKE '%APPROVED%'
  ) THEN
    RAISE EXCEPTION 'Head Teacher direct-registration photo INSERT policy is missing';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_policies
    WHERE schemaname='storage' AND tablename='objects'
      AND policyname='head teachers update own registered student photos'
      AND with_check ILIKE '%APPROVED%'
  ) THEN
    RAISE EXCEPTION 'Head Teacher direct-registration photo UPDATE policy is missing';
  END IF;
END
$photo_policies$;

SELECT 'V1 direct student registration tests passed; approval workflow retired.' AS result;
