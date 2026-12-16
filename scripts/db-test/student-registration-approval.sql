-- Direct database assertions for registration approval. Synthetic IDs only.
\set ON_ERROR_STOP on
-- Run as the fixture owner so these assertions exercise SECURITY DEFINER triggers
-- and RPC guards independently of the separate RLS role-boundary suite.
RESET ROLE;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);

-- Replace the production membership lookup only inside this isolated database
-- test with the bootstrap's explicit synthetic actor claims. The separate
-- authenticated role-boundary suite tests real membership/RLS enforcement.
CREATE OR REPLACE FUNCTION private.is_active_staff(p_school_id text, p_roles text[])
RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER
SET search_path = ''
AS $function$
  SELECT COALESCE(current_setting('test.staff_authorized', true) = 'true', false)
     AND p_school_id = COALESCE(NULLIF(current_setting('test.staff_school_id', true), ''), 'ltc_school_01')
     AND (p_roles IS NULL OR COALESCE(current_setting('test.staff_role', true) = ANY(p_roles), false))
$function$;

-- The narrow Head Teacher RPC atomically persists a pending registration
-- and its private profile without granting direct student_private writes.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Synthetic RPC Registration','first_name','Synthetic','last_name','Registration','photo_path','ltc_school_01/reg-rpc/photo.jpg','fee_status','CLEARED','access_status','APPROVED','grade_class','Senior 1-A',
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
 IF (SELECT fee_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'OUTSTANDING' THEN
   RAISE EXCEPTION 'Head Teacher RPC did not preserve the outstanding-fee default';
 END IF;
 IF (SELECT access_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'RESTRICTED_FEES' THEN
   RAISE EXCEPTION 'Head Teacher RPC changed the access-status default';
 END IF;
 IF (SELECT photo_path FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'ltc_school_01/reg-rpc/photo.jpg' THEN
   RAISE EXCEPTION 'Head Teacher RPC did not preserve the registration photo path';
 END IF;
 IF (SELECT count(*) FROM public.student_registration_events WHERE student_id='reg-rpc' AND event_type='SUBMITTED') <> 1 THEN
   RAISE EXCEPTION 'Head Teacher RPC did not create exactly one submission audit event';
 END IF;
END $test$;

-- An exact retry is idempotent and does not duplicate submission events.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Synthetic RPC Registration','first_name','Synthetic','last_name','Registration','photo_path','ltc_school_01/reg-rpc/photo.jpg','fee_status','CLEARED','access_status','APPROVED','grade_class','Senior 1-A',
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
 IF (SELECT count(*) FROM public.student_registration_events WHERE student_id='reg-rpc' AND event_type='SUBMITTED') <> 1 THEN
   RAISE EXCEPTION 'Idempotent retry duplicated the submission audit event';
 END IF;
END $test$;

-- A private-profile failure rolls back the roster insert in the same transaction.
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

-- Head Teachers still cannot directly mutate arbitrary private profiles.
SET ROLE authenticated;
DO $test$
DECLARE
  v_rows integer;
  v_insert_denied boolean := false;
BEGIN
  BEGIN
    UPDATE public.student_private
    SET guardian_name='Unauthorized overwrite'
    WHERE school_id='ltc_school_01' AND student_id='reg-rpc';
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    IF v_rows > 0 THEN
      RAISE EXCEPTION 'Head Teacher directly updated student_private';
    END IF;
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;

  BEGIN
    UPDATE public.students SET name='Unauthorized roster overwrite'
    WHERE school_id='ltc_school_01' AND id='reg-rpc';
    GET DIAGNOSTICS v_rows = ROW_COUNT;
    IF v_rows > 0 THEN
      RAISE EXCEPTION 'Head Teacher directly updated students';
    END IF;
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;

  BEGIN
    INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
    VALUES ('direct-ht','ltc_school_01','SYN-DIRECT-HT','Direct HT Insert','Senior 1-A',false);
  EXCEPTION WHEN insufficient_privilege THEN
    v_insert_denied := true;
  END;
  IF NOT v_insert_denied THEN
    RAISE EXCEPTION 'Head Teacher directly inserted a student outside the registration RPC';
  END IF;
END $test$;
RESET ROLE;

-- The fee-status trigger still blocks an ordinary Head Teacher fee change.
DO $test$
DECLARE
  v_denied boolean := false;
BEGIN
  BEGIN
    UPDATE public.students SET fee_status='CLEARED'
    WHERE school_id='ltc_school_01' AND id='reg-rpc';
  EXCEPTION WHEN raise_exception THEN
    IF SQLERRM = 'Explicit finance permission is required to change fee status' THEN
      v_denied := true;
    ELSE
      RAISE;
    END IF;
  END;
  IF NOT v_denied THEN
    RAISE EXCEPTION 'Head Teacher changed fee status without finance permission';
  END IF;
END $test$;


DO $test$
BEGIN
 IF has_function_privilege('anon', 'public.scholink_submit_head_teacher_registration(text,jsonb,jsonb)', 'EXECUTE') THEN
   RAISE EXCEPTION 'Anonymous role can execute Head Teacher registration RPC';
 END IF;
 IF NOT has_function_privilege('authenticated', 'public.scholink_submit_head_teacher_registration(text,jsonb,jsonb)', 'EXECUTE') THEN
   RAISE EXCEPTION 'Authenticated role cannot execute Head Teacher registration RPC';
 END IF;
 IF has_function_privilege('anon', 'private.scholink_submit_head_teacher_registration_impl(text,jsonb,jsonb)', 'EXECUTE') THEN
   RAISE EXCEPTION 'Anonymous role can execute the private registration implementation';
 END IF;
 IF NOT has_function_privilege('authenticated', 'private.scholink_submit_head_teacher_registration_impl(text,jsonb,jsonb)', 'EXECUTE') THEN
   RAISE EXCEPTION 'Authenticated role cannot execute the private registration implementation';
 END IF;
 IF (SELECT prosecdef FROM pg_proc WHERE oid='public.scholink_submit_head_teacher_registration(text,jsonb,jsonb)'::regprocedure) THEN
   RAISE EXCEPTION 'Public PostgREST wrapper must not be SECURITY DEFINER';
 END IF;
 IF NOT (SELECT prosecdef FROM pg_proc WHERE oid='private.scholink_submit_head_teacher_registration_impl(text,jsonb,jsonb)'::regprocedure) THEN
   RAISE EXCEPTION 'Private transaction implementation must be SECURITY DEFINER';
 END IF;
END $test$;

DO $test$
BEGIN
  IF EXISTS (
    SELECT 1 FROM pg_policies
    WHERE schemaname='public' AND tablename='students'
      AND policyname IN ('leadership can submit student registrations','leadership can update student profiles')
  ) THEN
    RAISE EXCEPTION 'Broad Head Teacher student INSERT/UPDATE policies remain';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_policies
    WHERE schemaname='public' AND tablename='students'
      AND policyname='administrators can submit student registrations'
      AND position('ADMIN' IN with_check) > 0
  ) THEN
    RAISE EXCEPTION 'Admin-only student INSERT policy is missing';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_policies
    WHERE schemaname='public' AND tablename='students'
      AND policyname='administrators can update student profiles'
      AND position('ADMIN' IN qual) > 0
      AND position('ADMIN' IN with_check) > 0
  ) THEN
    RAISE EXCEPTION 'Admin-only student UPDATE policy is missing';
  END IF;
END $test$;

DO $test$
DECLARE
  v_insert_check text;
  v_update_check text;
BEGIN
  SELECT with_check INTO v_insert_check
  FROM pg_policies
  WHERE schemaname='storage'
    AND tablename='objects'
    AND policyname='head teachers upload own pending registration photos';
  SELECT with_check INTO v_update_check
  FROM pg_policies
  WHERE schemaname='storage'
    AND tablename='objects'
    AND policyname='head teachers update own pending registration photos';

  IF v_insert_check IS NULL
     OR position('registration_status' IN v_insert_check) = 0
     OR position('created_by_user_id' IN v_insert_check) = 0
     OR position('array_length' IN v_insert_check) = 0 THEN
    RAISE EXCEPTION 'Head Teacher photo INSERT policy is missing its pending-registration ownership boundary';
  END IF;
  IF v_update_check IS NULL
     OR position('registration_status' IN v_update_check) = 0
     OR position('created_by_user_id' IN v_update_check) = 0
     OR position('array_length' IN v_update_check) = 0 THEN
    RAISE EXCEPTION 'Head Teacher photo UPDATE policy is missing its pending-registration ownership boundary';
  END IF;
END $test$;

-- Head Teacher submissions must use the narrow registration RPC.
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-pending','student_number','SYN-REG-001',
    'name','Synthetic Pending','first_name','Synthetic','last_name','Pending',
    'grade_class','Senior 1-A','updated_at_ms',124,'is_deleted',false
  ),
  jsonb_build_object(
    'guardian_name','Synthetic Guardian','updated_at_ms',124
  )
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

-- Admin identity: short rejection reason must fail; valid approve/reject must work.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);

-- Admin approval is final: a stale Head Teacher retry cannot overwrite it.
SELECT public.scholink_decide_student_registration('ltc_school_01','reg-rpc','APPROVE',NULL);
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rpc','student_number','SYN-REG-RPC',
    'name','Tampered Retry','first_name','Tampered','last_name','Retry','fee_status','CLEARED','access_status','APPROVED','grade_class','Senior 2-B','updated_at_ms',999,'is_deleted',false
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
 IF (SELECT fee_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'OUTSTANDING' THEN
   RAISE EXCEPTION 'Stale Head Teacher retry changed fee status';
 END IF;
 IF (SELECT access_status FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'RESTRICTED_FEES' THEN
   RAISE EXCEPTION 'Stale Head Teacher retry changed access status';
 END IF;
 IF (SELECT photo_path FROM public.students WHERE school_id='ltc_school_01' AND id='reg-rpc') <> 'ltc_school_01/reg-rpc/photo.jpg' THEN
   RAISE EXCEPTION 'Stale retry cleared the existing student photo path';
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
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SELECT public.scholink_submit_head_teacher_registration(
  'ltc_school_01',
  jsonb_build_object(
    'school_id','ltc_school_01','id','reg-rejected','student_number','SYN-REG-003',
    'name','Synthetic Rejected','first_name','Synthetic','last_name','Rejected',
    'grade_class','Senior 1-A','updated_at_ms',126,'is_deleted',false
  ),
  jsonb_build_object('guardian_name','Synthetic Guardian','updated_at_ms',126)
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
