-- Direct database assertions for registration approval. Synthetic IDs only.
\set ON_ERROR_STOP on
-- Run as the fixture owner so these assertions exercise SECURITY DEFINER triggers
-- and RPC guards independently of the separate RLS role-boundary suite.
RESET ROLE;

DO $fee_default$
DECLARE
  v_default text;
BEGIN
  SELECT column_default INTO v_default
  FROM information_schema.columns
  WHERE table_schema='public' AND table_name='students' AND column_name='fee_status';
  IF v_default IS NULL OR v_default NOT ILIKE '%OUTSTANDING%' THEN
    RAISE EXCEPTION 'New student fee_status default must be OUTSTANDING; found %', v_default;
  END IF;
END
$fee_default$;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);

-- Replace the production membership lookup only inside this isolated database
-- test with the bootstrap's explicit synthetic actor claims. The separate
-- authenticated role-boundary suite tests real membership/RLS enforcement.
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

-- The narrow Head Teacher RPC must atomically persist the roster and private
-- profile while leaving the registration pending and auditable.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Synthetic RPC Registration','grade_class','Senior 1-A',
    'updated_at_ms',123,'is_deleted',false
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','reg-rpc',
    'guardian_name','Synthetic Guardian','guardian_phone','0700000000',
    'emergency_contact','0700000001','notes','Synthetic private profile',
    'updated_at_ms',123
  )
);
DO $test$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-rpc') <> 'PENDING' THEN
   RAISE EXCEPTION 'Head Teacher RPC registration was not pending';
 END IF;
 IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='reg-rpc') <> 'Synthetic Guardian' THEN
   RAISE EXCEPTION 'Head Teacher RPC did not persist guardian details';
 END IF;
 IF (SELECT count(*) FROM public.student_registration_events WHERE student_id='reg-rpc' AND event_type='SUBMITTED') <> 1 THEN
   RAISE EXCEPTION 'Head Teacher RPC did not create exactly one submission audit event';
 END IF;
END $test$;

-- An exact retry is idempotent.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Synthetic RPC Registration','grade_class','Senior 1-A',
    'updated_at_ms',123,'is_deleted',false
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','reg-rpc',
    'guardian_name','Synthetic Guardian','guardian_phone','0700000000',
    'emergency_contact','0700000001','notes','Synthetic private profile',
    'updated_at_ms',123
  )
);

-- A private-profile failure rolls the roster insert back too.
DO $test$
BEGIN
 BEGIN
  PERFORM public.scholink_submit_head_teacher_registration(
    'ltc_school_01',
    jsonb_build_object(
      'school_id','ltc_school_01','id','reg-atomic-fail','student_number','SYN-REG-FAIL',
      'name','Synthetic Atomic Failure','grade_class','Senior 1-A','updated_at_ms',124
    ),
    jsonb_build_object('updated_at_ms','not-a-number')
  );
  RAISE EXCEPTION 'Invalid private profile unexpectedly succeeded';
 EXCEPTION WHEN invalid_text_representation THEN NULL;
 END;
 IF EXISTS (SELECT 1 FROM public.students WHERE id='reg-atomic-fail') THEN
   RAISE EXCEPTION 'Failed private write left a partial student row';
 END IF;
END $test$;

-- Head Teacher submissions must be pending.
SELECT public.scholink_submit_head_teacher_registration(
 'ltc_school_01',
 jsonb_build_object('school_id','ltc_school_01','id','reg-pending','student_number','SYN-REG-001','name','Synthetic Pending','grade_class','Senior 1-A','is_deleted',false),
 jsonb_build_object('school_id','ltc_school_01','student_id','reg-pending','guardian_name','Pending Guardian')
);
DO $$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-pending') <> 'PENDING' THEN
   RAISE EXCEPTION 'Head Teacher registration was not PENDING';
 END IF;
END $$;

-- Head Teacher cannot decide registrations.
DO $$
BEGIN
 BEGIN
  PERFORM public.scholink_decide_student_registration('ltc_school_01','reg-pending','APPROVE',NULL);
  RAISE EXCEPTION 'Head Teacher unexpectedly approved a registration';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
END $$;

-- Head Teacher cannot alter approval state through an ordinary edit.
UPDATE public.students SET registration_status='APPROVED' WHERE id='reg-pending';
DO $$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-pending') <> 'PENDING' THEN
   RAISE EXCEPTION 'Head Teacher changed registration status through an ordinary edit';
 END IF;
END $$;

-- Exercise the database triggers as the fixture owner, bypassing table RLS.
RESET ROLE;
DO $$
BEGIN
 BEGIN
  INSERT INTO public.cards(school_id,id,student_id,status)
  VALUES ('ltc_school_01','card-pending','reg-pending','ACTIVE');
  RAISE EXCEPTION 'Pending student received an active card';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
 BEGIN
  INSERT INTO public.meals(school_id,id,student_id,student_number,student_name,grade_class,meal_type,meal_date,status,serving_station,timestamp_ms)
  VALUES ('ltc_school_01','meal-pending','reg-pending','SYN-REG-001','Synthetic Pending','Senior 1-A','LUNCH','2026-12-05','SERVED','TEST',1);
  RAISE EXCEPTION 'Pending student received a meal record';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
 BEGIN
  INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
  VALUES ('ltc_school_01','gate-pending','reg-pending','SYN-REG-001','Synthetic Pending','ALLOW','TEST',1);
  RAISE EXCEPTION 'Pending student was admitted';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
END $$;
SET ROLE authenticated;

-- Head Teacher photo uploads are a two-phase operation. Approval must
-- remain blocked until the selected photo has been stored and attached.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-photo','student_number','SYN-REG-PHOTO',
    'name','Synthetic Photo Registration','first_name','Synthetic','last_name','Photo',
    'grade_class','Senior 1-A','photo_upload_pending',true,'updated_at_ms',124
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','reg-photo',
    'guardian_name','Photo Guardian','updated_at_ms',124
  )
);
DO $test$
BEGIN
  IF NOT (SELECT photo_upload_pending FROM public.students WHERE school_id='ltc_school_01' AND id='reg-photo') THEN
    RAISE EXCEPTION 'Photo upload pending flag was not persisted';
  END IF;
END
$test$;

-- An Admin cannot approve while the chosen photo is still uploading.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
DO $test$
BEGIN
  BEGIN
    PERFORM public.scholink_decide_student_registration('ltc_school_01','reg-photo','APPROVE',NULL);
    RAISE EXCEPTION 'Admin approval succeeded while photo upload was pending';
  EXCEPTION WHEN check_violation THEN
    NULL;
  END;
  IF (SELECT registration_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-photo') <> 'PENDING' THEN
    RAISE EXCEPTION 'Photo-pending registration did not remain pending';
  END IF;
END
$test$;

-- A Head Teacher may upload only to the path of their own pending registration.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $test$
BEGIN
  BEGIN
    INSERT INTO storage.objects(bucket_id,name)
    VALUES ('student-photos','ltc_school_01/not-owned/photo.jpg');
    RAISE EXCEPTION 'Head Teacher uploaded a photo without an owned pending registration';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END
$test$;
INSERT INTO storage.objects(bucket_id,name)
VALUES ('student-photos','ltc_school_01/reg-photo/photo.jpg');

-- Storage upsert uses INSERT + SELECT + UPDATE permissions. Verify that a
-- Head Teacher can replace their own pending registration photo, while an
-- Admin-owned photo remains outside their update scope.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
INSERT INTO storage.objects(bucket_id,name)
VALUES ('student-photos','ltc_school_01/admin-owned/photo.jpg');

SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $storage_update$
DECLARE
  own_rows integer;
  other_rows integer;
BEGIN
  UPDATE storage.objects SET name=name
  WHERE bucket_id='student-photos'
    AND name='ltc_school_01/reg-photo/photo.jpg';
  GET DIAGNOSTICS own_rows = ROW_COUNT;
  IF own_rows <> 1 THEN
    RAISE EXCEPTION 'Head Teacher could not update their own pending registration photo (rows=%)', own_rows;
  END IF;

  UPDATE storage.objects SET name=name
  WHERE bucket_id='student-photos'
    AND name='ltc_school_01/admin-owned/photo.jpg';
  GET DIAGNOSTICS other_rows = ROW_COUNT;
  IF other_rows <> 0 THEN
    RAISE EXCEPTION 'Head Teacher updated a photo outside their own pending registration';
  END IF;
END
$storage_update$;

-- Attaching the uploaded path clears the pending flag; only then may Admin approve.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-photo','student_number','SYN-REG-PHOTO',
    'name','Synthetic Photo Registration','first_name','Synthetic','last_name','Photo',
    'grade_class','Senior 1-A','photo_path','ltc_school_01/reg-photo/photo.jpg',
    'photo_upload_pending',false,'updated_at_ms',125
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','reg-photo',
    'guardian_name','Photo Guardian','updated_at_ms',125
  )
);
DO $test$
BEGIN
  IF (SELECT photo_upload_pending FROM public.students WHERE school_id='ltc_school_01' AND id='reg-photo') THEN
    RAISE EXCEPTION 'Photo upload pending flag was not cleared';
  END IF;
  IF (SELECT photo_path FROM public.students WHERE school_id='ltc_school_01' AND id='reg-photo') <> 'ltc_school_01/reg-photo/photo.jpg' THEN
    RAISE EXCEPTION 'Uploaded photo path was not attached to the student';
  END IF;
END
$test$;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT public.scholink_decide_student_registration('ltc_school_01','reg-photo','APPROVE',NULL);

-- Head Teachers must not have direct write access to arbitrary private profiles.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $test$
DECLARE affected integer;
BEGIN
  BEGIN
    INSERT INTO public.student_private(school_id,student_id,guardian_name)
    VALUES ('ltc_school_01','direct-ht-private','Forbidden Guardian');
    RAISE EXCEPTION 'Head Teacher directly inserted a private profile';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;

  UPDATE public.student_private
  SET guardian_name='Forbidden Direct Update'
  WHERE school_id='ltc_school_01' AND student_id='reg-photo';
  GET DIAGNOSTICS affected = ROW_COUNT;
  IF affected <> 0 THEN
    RAISE EXCEPTION 'Head Teacher directly updated a private profile';
  END IF;
END
$test$;

-- Admin direct writes remain available for the existing Admin registration path.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
UPDATE public.student_private
SET guardian_name='Admin Updated Guardian'
WHERE school_id='ltc_school_01' AND student_id='reg-photo';
DO $test$
BEGIN
  IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='reg-photo') <> 'Admin Updated Guardian' THEN
    RAISE EXCEPTION 'Admin private-profile update failed';
  END IF;
END
$test$;

-- Admin identity: short rejection reason must fail; valid approve/reject must work.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);

-- A stale Head Teacher retry after Admin approval cannot rewrite the approved
-- roster row or private profile.
SELECT public.scholink_decide_student_registration('ltc_school_01','reg-rpc','APPROVE',NULL);
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Tampered Retry','grade_class','Senior 2-B','updated_at_ms',999,'is_deleted',false
  ),
  jsonb_build_object(
    'school_id','ltc_school_01','student_id','reg-rpc',
    'guardian_name','Tampered Guardian','updated_at_ms',999
  )
);
DO $test$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-rpc') <> 'APPROVED' THEN
   RAISE EXCEPTION 'Stale Head Teacher retry changed Admin approval';
 END IF;
 IF (SELECT name FROM public.students WHERE id='reg-rpc') <> 'Synthetic RPC Registration' THEN
   RAISE EXCEPTION 'Stale Head Teacher retry changed the approved roster row';
 END IF;
 IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='reg-rpc') <> 'Synthetic Guardian' THEN
   RAISE EXCEPTION 'Stale Head Teacher retry changed private profile data';
 END IF;
END $test$;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);

-- Admin-created synthetic student used by the card RLS retry assertions.
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES ('reg-card-approved','ltc_school_01','SYN-REG-004','Synthetic Card Owner','Senior 1-A',false);

-- Active-card sync retries must be idempotent, while revoked cards must never
-- be restored by an administrator's upsert.
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','card-retry','reg-card-approved','ACTIVE');
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','card-retry','reg-card-approved','ACTIVE')
ON CONFLICT (school_id,id) DO UPDATE SET status=EXCLUDED.status;
UPDATE public.cards SET status='REPLACED' WHERE school_id='ltc_school_01' AND id='card-retry';
-- A retry after the server applied the revocation must also be idempotent.
INSERT INTO public.cards(school_id,id,student_id,status)
VALUES ('ltc_school_01','card-retry','reg-card-approved','REPLACED')
ON CONFLICT (school_id,id) DO UPDATE SET status=EXCLUDED.status;
DO $function$
BEGIN
  BEGIN
    INSERT INTO public.cards(school_id,id,student_id,status)
    VALUES ('ltc_school_01','card-retry','reg-card-approved','ACTIVE')
    ON CONFLICT (school_id,id) DO UPDATE SET status=EXCLUDED.status;
    RAISE EXCEPTION 'A revoked card was restored by an active-card upsert';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  IF (SELECT status FROM public.cards WHERE school_id='ltc_school_01' AND id='card-retry') <> 'REPLACED' THEN
    RAISE EXCEPTION 'Rejected card reactivation changed the stored status';
  END IF;
END $function$;

DO $function$
BEGIN
 BEGIN
  PERFORM public.scholink_decide_student_registration('ltc_school_01','reg-pending','REJECT','too short');
  RAISE EXCEPTION 'Short rejection reason was accepted';
 EXCEPTION WHEN OTHERS THEN
  IF SQLERRM = 'Short rejection reason was accepted' THEN RAISE; END IF;
 END;
END $function$;
SELECT public.scholink_decide_student_registration('ltc_school_01','reg-pending','APPROVE',NULL);
DO $$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-pending') <> 'APPROVED' THEN
   RAISE EXCEPTION 'Admin approval did not persist';
 END IF;
END $$;

-- Admin-created registrations are immediately approved.
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES ('reg-admin','ltc_school_01','SYN-REG-002','Synthetic Admin','Senior 1-A',false);
DO $$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-admin') <> 'APPROVED' THEN
   RAISE EXCEPTION 'Admin registration was not auto-approved';
 END IF;
END $$;

-- Another Head Teacher submission, then Admin rejection with a valid reason.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_head_teacher_registration(
 'ltc_school_01',
 jsonb_build_object('school_id','ltc_school_01','id','reg-rejected','student_number','SYN-REG-003','name','Synthetic Rejected','grade_class','Senior 1-A','is_deleted',false),
 jsonb_build_object('school_id','ltc_school_01','student_id','reg-rejected','guardian_name','Rejected Guardian')
);
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT public.scholink_decide_student_registration('ltc_school_01','reg-rejected','REJECT','Duplicate enrollment');
DO $$
BEGIN
 IF (SELECT registration_status FROM public.students WHERE id='reg-rejected') <> 'REJECTED' THEN
   RAISE EXCEPTION 'Admin rejection did not persist';
 END IF;
END $$;

-- Rejected registrations are also blocked at all three operational boundaries.
DO $$
BEGIN
 BEGIN
  INSERT INTO public.cards(school_id,id,student_id,status) VALUES ('ltc_school_01','card-rejected','reg-rejected','ACTIVE');
  RAISE EXCEPTION 'Rejected student received an active card';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
 BEGIN
  INSERT INTO public.meals(school_id,id,student_id,student_number,student_name,grade_class,meal_type,meal_date,status,serving_station,timestamp_ms)
  VALUES ('ltc_school_01','meal-rejected','reg-rejected','SYN-REG-003','Synthetic Rejected','Senior 1-A','LUNCH','2026-12-05','SERVED','TEST',2);
  RAISE EXCEPTION 'Rejected student received a meal record';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
 BEGIN
  INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
  VALUES ('ltc_school_01','gate-rejected','reg-rejected','SYN-REG-003','Synthetic Rejected','ALLOW','TEST',2);
  RAISE EXCEPTION 'Rejected student was admitted';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
END $$;

-- Unknown QR identifiers must remain auditable even when the scanner has
-- no matching student row. The allowed result is determined by the verifier,
-- not by this trigger; the trigger must not turn an unknown scan into an error.
INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
VALUES ('ltc_school_01','gate-unknown-allowed',NULL,'UNKNOWN-QR-001','Unknown QR','ALLOW','TEST',4);

-- A known but deleted student must not be admitted.
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES ('reg-deleted','ltc_school_01','SYN-REG-005','Synthetic Deleted','Senior 1-A',true);
DO $function$
BEGIN
  BEGIN
    INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
    VALUES ('ltc_school_01','gate-deleted','reg-deleted','SYN-REG-005','Synthetic Deleted','ALLOW','TEST',5);
    RAISE EXCEPTION 'Deleted student was admitted';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $function$;

-- Denied scans for an unapproved student remain loggable.
INSERT INTO public.gate_logs(school_id,id,student_id,student_number,student_name,decision,gate_location,timestamp_ms)
VALUES ('ltc_school_01','gate-denied','reg-rejected','SYN-REG-003','Synthetic Rejected','DENY','TEST',3);

-- Audit events cannot be edited or deleted (run as table owner to exercise trigger).
RESET ROLE;
DO $$
BEGIN
 BEGIN
  UPDATE public.student_registration_events SET reason='tampered' WHERE student_id='reg-rejected';
  RAISE EXCEPTION 'Registration audit event update was allowed';
 EXCEPTION WHEN OTHERS THEN
  IF SQLERRM = 'Registration audit event update was allowed' THEN RAISE; END IF;
 END;
 BEGIN
  DELETE FROM public.student_registration_events WHERE student_id='reg-rejected';
  RAISE EXCEPTION 'Registration audit event delete was allowed';
 EXCEPTION WHEN OTHERS THEN
  IF SQLERRM = 'Registration audit event delete was allowed' THEN RAISE; END IF;
 END;
END $$;

DO $$
DECLARE n integer;
BEGIN
 SELECT count(*) INTO n FROM public.student_registration_events
 WHERE student_id IN ('reg-pending','reg-admin','reg-rejected');
 IF n <> 5 THEN RAISE EXCEPTION 'Expected 5 registration audit events, found %', n; END IF;
END $$;
SELECT 'student registration approval integration tests passed' AS result;
