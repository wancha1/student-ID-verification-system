-- V1 direct student registration security tests. Synthetic fixtures only.
\set ON_ERROR_STOP on
RESET ROLE;

DO $retired_rpc$
BEGIN
  IF to_regprocedure('public.scholink_decide_student_registration(text,text,text,text)') IS NOT NULL THEN
    RAISE EXCEPTION 'Retired student-registration approval RPC is still exposed';
  END IF;
END
$retired_rpc$;

SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('request.jwt.claims','{"sub":"00000000-0000-4000-8000-000000000001"}',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SET ROLE authenticated;

DO $head_teacher_registration$
DECLARE
  v_class_id uuid;
  v_stream_id uuid;
  v_result text;
BEGIN
  SELECT id INTO v_class_id
  FROM public.school_classes WHERE school_id='ltc_school_01' AND name='S1';
  SELECT id INTO v_stream_id
  FROM public.school_streams
  WHERE school_id='ltc_school_01' AND class_id=v_class_id AND name='A';
  IF v_class_id IS NULL OR v_stream_id IS NULL THEN
    RAISE EXCEPTION 'Synthetic S1/A class catalogue entry is missing';
  END IF;

  v_result := public.scholink_submit_head_teacher_registration(
    'ltc_school_01',
    jsonb_build_object(
      'school_id','ltc_school_01','id','reg-direct-ht','student_number','SYN-DIRECT-HT',
      'name','Synthetic Direct Registration','first_name','Synthetic','last_name','Direct',
      'grade_class','S1-A','class_id',v_class_id,'stream_id',v_stream_id,
      'updated_at_ms',123,'is_deleted',false
    ),
    jsonb_build_object(
      'school_id','ltc_school_01','student_id','reg-direct-ht',
      'guardian_name','Synthetic Guardian','guardian_phone','0700000000',
      'emergency_contact','0700000001','notes','Synthetic direct profile','updated_at_ms',123
    )
  );
  IF v_result <> 'APPROVED' THEN
    RAISE EXCEPTION 'Head Teacher direct registration returned %, expected APPROVED', v_result;
  END IF;
  IF (SELECT registration_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Head Teacher registration was not immediately approved';
  END IF;
  IF (SELECT fee_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht') <> 'OUTSTANDING' THEN
    RAISE EXCEPTION 'Head Teacher direct registration did not retain the normal OUTSTANDING fee default';
  END IF;
  IF (SELECT created_by_role FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht') <> 'HEAD_TEACHER' THEN
    RAISE EXCEPTION 'Head Teacher creator attribution was not recorded';
  END IF;
  IF (SELECT class_id FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht') <> v_class_id
     OR (SELECT stream_id FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht') <> v_stream_id THEN
    RAISE EXCEPTION 'Head Teacher registration did not preserve permanent class/stream IDs';
  END IF;
  IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='reg-direct-ht') <> 'Synthetic Guardian' THEN
    RAISE EXCEPTION 'Head Teacher private profile was not saved atomically';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_events
      WHERE school_id='ltc_school_01' AND student_id='reg-direct-ht' AND event_type='APPROVED') <> 1 THEN
    RAISE EXCEPTION 'Direct registration did not create exactly one APPROVED audit event';
  END IF;
END
$head_teacher_registration$;

-- A Head Teacher may retry/update only their own registration; the record stays active.
DO $head_teacher_retry$
DECLARE
  v_class_id uuid;
  v_stream_id uuid;
  v_result text;
BEGIN
  SELECT class_id, stream_id INTO v_class_id, v_stream_id
  FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-ht';
  v_result := public.scholink_submit_head_teacher_registration(
    'ltc_school_01',
    jsonb_build_object(
      'school_id','ltc_school_01','id','reg-direct-ht','student_number','SYN-DIRECT-HT',
      'name','Synthetic Direct Registration Updated','first_name','Synthetic','last_name','Direct',
      'grade_class','S1-A','class_id',v_class_id,'stream_id',v_stream_id,
      'updated_at_ms',124,'is_deleted',false
    ),
    jsonb_build_object(
      'school_id','ltc_school_01','student_id','reg-direct-ht',
      'guardian_name','Updated Synthetic Guardian','updated_at_ms',124
    )
  );
  IF v_result <> 'APPROVED' THEN RAISE EXCEPTION 'Head Teacher retry returned %', v_result; END IF;
  IF (SELECT name FROM public.students WHERE id='reg-direct-ht') <> 'Synthetic Direct Registration Updated' THEN
    RAISE EXCEPTION 'Head Teacher retry did not update the owned roster row';
  END IF;
END
$head_teacher_retry$;

-- Head Teachers cannot write arbitrary private profiles or directly change student rows.
DO $head_teacher_write_boundary$
BEGIN
  BEGIN
    INSERT INTO public.student_private(school_id,student_id,guardian_name)
    VALUES ('ltc_school_01','direct-private-forbidden','Forbidden Guardian');
    RAISE EXCEPTION 'Head Teacher directly inserted a private profile';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  BEGIN
    INSERT INTO public.students(id,school_id,student_number,name,grade_class,class_id,stream_id)
    SELECT 'direct-student-forbidden','ltc_school_01','SYN-DIRECT-FORBIDDEN',
           'Forbidden Student','S1-A',c.id,ss.id
    FROM public.school_classes c
    JOIN public.school_streams ss
      ON ss.school_id=c.school_id AND ss.class_id=c.id AND ss.name='A'
    WHERE c.school_id='ltc_school_01' AND c.name='S1';
    RAISE EXCEPTION 'Head Teacher directly inserted a student row';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END
$head_teacher_write_boundary$;

-- Head Teacher photo writes are limited to their own registered student path.
INSERT INTO storage.objects(bucket_id,name)
VALUES ('student-photos','ltc_school_01/reg-direct-ht/photo.jpg');
DO $photo_boundary$
BEGIN
  BEGIN
    INSERT INTO storage.objects(bucket_id,name)
    VALUES ('student-photos','ltc_school_01/not-owned/photo.jpg');
    RAISE EXCEPTION 'Head Teacher uploaded a photo for a student they do not own';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END
$photo_boundary$;

-- Admin direct registration is immediate; client attempts to restore a
-- PENDING/REJECTED state are overwritten by the database trigger.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('request.jwt.claims','{"sub":"00000000-0000-4000-8000-000000000002"}',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SELECT set_config('test.staff_role','ADMIN',false);
RESET ROLE;
SET ROLE authenticated;
INSERT INTO public.students(
  id,school_id,student_number,name,grade_class,class_id,stream_id,registration_status,is_deleted
)
SELECT
  'reg-direct-admin','ltc_school_01','SYN-DIRECT-ADMIN','Synthetic Admin Student','S1-A',
  c.id,ss.id,'REJECTED',false
FROM public.school_classes c
JOIN public.school_streams ss ON ss.school_id=c.school_id AND ss.class_id=c.id AND ss.name='A'
WHERE c.school_id='ltc_school_01' AND c.name='S1';

UPDATE public.students SET registration_status='PENDING'
WHERE school_id='ltc_school_01' AND id='reg-direct-admin';

DO $admin_registration$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE id='reg-direct-admin') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Admin registration or edit did not enforce immediate APPROVED status';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_events
      WHERE student_id='reg-direct-admin' AND event_type='APPROVED') <> 1 THEN
    RAISE EXCEPTION 'Admin direct registration audit event missing';
  END IF;
END
$admin_registration$;

-- Head Teacher cannot overwrite a student created by Admin.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('request.jwt.claims','{"sub":"00000000-0000-4000-8000-000000000001"}',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $ownership_boundary$
DECLARE
  v_class_id uuid;
  v_stream_id uuid;
BEGIN
  SELECT class_id, stream_id INTO v_class_id, v_stream_id
  FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-admin';
  BEGIN
    PERFORM public.scholink_submit_head_teacher_registration(
      'ltc_school_01',
      jsonb_build_object(
        'school_id','ltc_school_01','id','reg-direct-admin','student_number','SYN-DIRECT-ADMIN',
        'name','Tampered by Head Teacher','grade_class','S1-A',
        'class_id',v_class_id,'stream_id',v_stream_id
      ),
      jsonb_build_object('guardian_name','Tampered Guardian')
    );
    RAISE EXCEPTION 'Head Teacher updated an Admin-owned student';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM='Head Teacher updated an Admin-owned student' THEN RAISE; END IF;
  END;
  IF (SELECT name FROM public.students WHERE school_id='ltc_school_01' AND id='reg-direct-admin') <> 'Synthetic Admin Student' THEN
    RAISE EXCEPTION 'Admin-owned student was changed by Head Teacher';
  END IF;
END
$ownership_boundary$;

-- Return to Admin for operational writes on the synthetic approved student.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);

-- Approved V1 registrations pass the database card, gate and meal guards.
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','card-direct-v1','reg-direct-admin','ACTIVE');
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','card-direct-ht','reg-direct-ht','ACTIVE');
INSERT INTO public.meals(
  school_id,id,student_id,student_number,student_name,grade_class,meal_type,
  meal_date,status,serving_station,timestamp_ms
) VALUES (
  'ltc_school_01','meal-direct-v1','reg-direct-admin','SYN-DIRECT-ADMIN',
  'Synthetic Admin Student','S1-A','LUNCH','2026-12-23','SERVED','TEST',1
);
INSERT INTO public.gate_logs(
  school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms
) VALUES (
  'ltc_school_01','gate-direct-v1','reg-direct-admin','SYN-DIRECT-ADMIN',
  'Synthetic Admin Student','ALLOW','TEST',1
);

RESET ROLE;
DO $append_only$
BEGIN
  BEGIN
    UPDATE public.student_registration_events SET reason='tampered'
    WHERE student_id IN ('reg-direct-ht','reg-direct-admin');
    RAISE EXCEPTION 'Registration audit event update was allowed';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM='Registration audit event update was allowed' THEN RAISE; END IF;
  END;
  BEGIN
    DELETE FROM public.student_registration_events
    WHERE student_id IN ('reg-direct-ht','reg-direct-admin');
    RAISE EXCEPTION 'Registration audit event delete was allowed';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM='Registration audit event delete was allowed' THEN RAISE; END IF;
  END;
END
$append_only$;

SELECT 'V1 direct student registration tests passed' AS result;
