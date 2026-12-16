-- Direct database assertions for registration approval. Synthetic IDs only.
\set ON_ERROR_STOP on
-- Run as the fixture owner so these assertions exercise SECURITY DEFINER triggers
-- and RPC guards independently of the separate RLS role-boundary suite.
RESET ROLE;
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
     AND (p_roles IS NULL OR COALESCE(current_setting('test.staff_role', true) = ANY(p_roles), false))
$function$;

-- Head Teacher submissions must be pending.
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES ('reg-pending','ltc_school_01','SYN-REG-001','Synthetic Pending','Senior 1-A',false);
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
INSERT INTO public.students(id,school_id,student_number,name,grade_class,is_deleted)
VALUES ('reg-rejected','ltc_school_01','SYN-REG-003','Synthetic Rejected','Senior 1-A',false);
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
-- Atomic Head Teacher submission: roster and private profile must commit together.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
SELECT public.scholink_submit_student_registration(
  'ltc_school_01',
  '{
    "id":"rpc-reg-001",
    "student_number":"SYN-RPC-001",
    "name":"Synthetic RPC Student",
    "first_name":"Synthetic",
    "last_name":"RPC Student",
    "access_status":"APPROVED",
    "fee_status":"CLEARED",
    "grade_class":"Senior 1-A",
    "class_name":"Senior 1",
    "stream":"A",
    "is_day_scholar":true,
    "day_scholar_type":"DAY_SCHOLAR_WALK",
    "transport_route":"",
    "gender":"Female",
    "avatar_color_seed":42,
    "homeroom_teacher":"Synthetic Teacher",
    "academic_year":"2026",
    "qr_token":"SYNTHETIC-RPC-QR",
    "updated_at_ms":1,
    "is_deleted":false
  }'::jsonb,
  '{
    "guardian_name":"Synthetic Guardian",
    "guardian_phone":"0700000000",
    "emergency_contact":"0700000001",
    "notes":"Synthetic registration test"
  }'::jsonb
);
DO $function$
BEGIN
  IF (SELECT registration_status FROM public.students WHERE school_id='ltc_school_01' AND id='rpc-reg-001') <> 'PENDING' THEN
    RAISE EXCEPTION 'Atomic Head Teacher submission was not PENDING';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.student_private
    WHERE school_id='ltc_school_01' AND student_id='rpc-reg-001'
      AND guardian_name='Synthetic Guardian'
      AND guardian_phone='0700000000'
      AND emergency_contact='0700000001'
  ) THEN
    RAISE EXCEPTION 'Atomic Head Teacher submission did not persist the private profile';
  END IF;
END
$function$;

-- A repeated submission is idempotent and does not duplicate the SUBMITTED event.
SELECT public.scholink_submit_student_registration(
  'ltc_school_01',
  '{
    "id":"rpc-reg-001",
    "student_number":"SYN-RPC-001",
    "name":"Synthetic RPC Student",
    "first_name":"Synthetic",
    "last_name":"RPC Student",
    "access_status":"APPROVED",
    "fee_status":"CLEARED",
    "grade_class":"Senior 1-A",
    "class_name":"Senior 1",
    "stream":"A",
    "is_day_scholar":true,
    "day_scholar_type":"DAY_SCHOLAR_WALK",
    "transport_route":"",
    "gender":"Female",
    "avatar_color_seed":42,
    "homeroom_teacher":"Synthetic Teacher",
    "academic_year":"2026",
    "qr_token":"SYNTHETIC-RPC-QR",
    "updated_at_ms":1,
    "is_deleted":false
  }'::jsonb,
  '{
    "guardian_name":"Synthetic Guardian",
    "guardian_phone":"0700000000",
    "emergency_contact":"0700000001",
    "notes":"Synthetic registration test"
  }'::jsonb
);
DO $function$
BEGIN
  IF (SELECT count(*) FROM public.student_registration_events WHERE student_id='rpc-reg-001' AND event_type='SUBMITTED') <> 1 THEN
    RAISE EXCEPTION 'Idempotent registration retry duplicated the submission audit event';
  END IF;
END
$function$;

-- After an Admin decision, a delayed Head Teacher retry must not mutate
-- either the decision or the private profile.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT public.scholink_decide_student_registration('ltc_school_01','rpc-reg-001','APPROVE',NULL);
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $function$
DECLARE outcome text;
BEGIN
  outcome := public.scholink_submit_student_registration(
    'ltc_school_01',
    '{
      "id":"rpc-reg-001",
      "student_number":"SYN-RPC-001",
      "name":"Tampered Late Retry",
      "first_name":"Tampered",
      "last_name":"Retry",
      "access_status":"APPROVED",
      "fee_status":"CLEARED",
      "grade_class":"Senior 1-A",
      "is_day_scholar":true,
      "updated_at_ms":999
    }'::jsonb,
    '{"guardian_name":"Tampered Guardian","guardian_phone":"0799999999"}'::jsonb
  );
  IF outcome <> 'ALREADY_DECIDED:APPROVED' THEN
    RAISE EXCEPTION 'Late retry returned unexpected outcome: %', outcome;
  END IF;
  IF (SELECT registration_status FROM public.students WHERE school_id='ltc_school_01' AND id='rpc-reg-001') <> 'APPROVED' THEN
    RAISE EXCEPTION 'Late retry overwrote Admin approval';
  END IF;
  IF (SELECT name FROM public.students WHERE school_id='ltc_school_01' AND id='rpc-reg-001') <> 'Synthetic RPC Student' THEN
    RAISE EXCEPTION 'Late retry overwrote the decided student row';
  END IF;
  IF (SELECT guardian_name FROM public.student_private WHERE school_id='ltc_school_01' AND student_id='rpc-reg-001') <> 'Synthetic Guardian' THEN
    RAISE EXCEPTION 'Late retry overwrote the decided private profile';
  END IF;
END
$function$;

SELECT 'student registration approval integration tests passed' AS result;
