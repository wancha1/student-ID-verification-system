-- Synthetic-only integration tests for durable server-side meal rejection receipts.
-- Requires bootstrap, student registration approval fixtures/migration, and the
-- rejected-meal receipt migration. No production records are used.
\set ON_ERROR_STOP on

RESET ROLE;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SET ROLE authenticated;

-- Same-event submissions are serialized before checking meals or receipts.
DO $event_lock_contract$
DECLARE v_definition text;
BEGIN
  SELECT pg_get_functiondef('public.scholink_insert_meal_with_receipt(jsonb)'::regprocedure) INTO v_definition;
  IF position('meal-event|' IN v_definition) = 0 OR position('pg_advisory_xact_lock' IN v_definition) = 0 THEN
    RAISE EXCEPTION 'Meal RPC is missing the tenant-scoped event idempotency lock';
  END IF;
  SELECT pg_get_functiondef('public.scholink_insert_meal_once(jsonb)'::regprocedure) INTO v_definition;
  IF position('meal-event|' IN v_definition) = 0 OR position('pg_advisory_xact_lock' IN v_definition) = 0
     OR position('meal-event|' IN v_definition) > position('v_school_id || ''|'' || v_student_id' IN v_definition) THEN
    RAISE EXCEPTION 'Legacy RPC does not take the event lock before its natural-serving lock';
  END IF;
  SELECT pg_get_functiondef('private.prevent_meal_insert_for_rejected_event()'::regprocedure) INTO v_definition;
  IF position('meal-event|' IN v_definition) = 0 OR position('pg_advisory_xact_lock' IN v_definition) = 0 THEN
    RAISE EXCEPTION 'Legacy meal insert guard does not share the event idempotency lock';
  END IF;
END
$event_lock_contract$;

DO $receipt_actor_semantics$
BEGIN
  IF position('synchronized' IN lower(coalesce(col_description('public.meal_sync_rejection_receipts'::regclass, 4), ''))) = 0
     OR position('not proof' IN lower(coalesce(col_description('public.meal_sync_rejection_receipts'::regclass, 4), ''))) = 0 THEN
    RAISE EXCEPTION 'Receipt actor column does not document sync-submitter semantics';
  END IF;
  IF position('server timestamp' IN lower(coalesce(col_description('public.meal_sync_rejection_receipts'::regclass, 9), ''))) = 0 THEN
    RAISE EXCEPTION 'Receipt created_at does not document server-time semantics';
  END IF;
END
$receipt_actor_semantics$;

DO $rejection$
DECLARE
  v_result jsonb;
  v_receipt uuid;
  v_payload jsonb := jsonb_build_object(
    'school_id','ltc_school_01','id','receipt-meal-not-eligible-001',
    'student_id','reg-card-approved','student_number','CLIENT-FORGED',
    'student_name','Client Forged Name','grade_class','Forged Class',
    'meal_type','LUNCH','meal_date',private.scholink_local_date()::text,
    'status','SERVED','notes','synthetic receipt test',
    'serving_station','Test Kitchen','timestamp_ms',1700000000000
  );
BEGIN
  v_result := public.scholink_insert_meal_with_receipt(v_payload);
  IF v_result->>'status' <> 'REJECTED_BY_SERVER' OR v_result->>'receipt_id' IS NULL THEN
    RAISE EXCEPTION 'Expected REJECTED_BY_SERVER with receipt_id; got %', v_result;
  END IF;
  v_receipt := (v_result->>'receipt_id')::uuid;
  IF NOT EXISTS (
    SELECT 1 FROM public.meal_sync_rejection_receipts r
    WHERE r.receipt_id=v_receipt AND r.school_id='ltc_school_01'
      AND r.meal_event_id='receipt-meal-not-eligible-001' AND r.actor_user_id=auth.uid()
      AND r.submitted_payload=v_payload AND r.validation_code='MEAL_NOT_ELIGIBLE'
  ) THEN RAISE EXCEPTION 'Receipt did not preserve server actor, payload, and validation code'; END IF;
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'receipt_id' <> v_receipt::text THEN
    RAISE EXCEPTION 'Exact replay did not return the original receipt';
  END IF;
  IF (SELECT count(*) FROM public.meal_sync_rejection_receipts WHERE school_id='ltc_school_01' AND meal_event_id='receipt-meal-not-eligible-001') <> 1 THEN
    RAISE EXCEPTION 'Exact replay created duplicate receipts';
  END IF;
  v_payload := jsonb_set(v_payload, '{notes}', '"tampered retry"'::jsonb);
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'status' <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Changed-payload replay was not rejected as DUPLICATE_CONFLICT';
  END IF;
  IF (SELECT submitted_payload->>'notes' FROM public.meal_sync_rejection_receipts WHERE receipt_id=v_receipt) <> 'synthetic receipt test' THEN
    RAISE EXCEPTION 'Conflicting replay overwrote original receipt payload';
  END IF;
END
$rejection$;

DO $invalid_timestamp$
DECLARE v_result jsonb;
BEGIN
  v_result := public.scholink_insert_meal_with_receipt(jsonb_build_object(
    'school_id','ltc_school_01','id','receipt-invalid-timestamp-001',
    'student_id','reg-card-approved','meal_type','LUNCH',
    'meal_date',private.scholink_local_date()::text,'status','SERVED',
    'serving_station','Test Kitchen','timestamp_ms','999999999999999999999999999999'
  ));
  IF v_result->>'status' <> 'REJECTED_BY_SERVER' OR v_result->>'receipt_id' IS NULL THEN
    RAISE EXCEPTION 'Out-of-range timestamp did not produce a rejection receipt: %', v_result;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM public.meal_sync_rejection_receipts WHERE receipt_id=(v_result->>'receipt_id')::uuid AND validation_code='INVALID_DATE_OR_TIMESTAMP') THEN
    RAISE EXCEPTION 'Out-of-range timestamp receipt has incorrect validation code';
  END IF;
END
$invalid_timestamp$;

DO $cross_school$
DECLARE v_payload jsonb;
BEGIN
  v_payload := jsonb_build_object('school_id','another_school','id','receipt-cross-school-001',
    'student_id','reg-card-approved','meal_type','LUNCH','meal_date',private.scholink_local_date()::text,
    'status','SERVED','serving_station','Test Kitchen','timestamp_ms',1700000000000);
  BEGIN
    PERFORM public.scholink_insert_meal_with_receipt(v_payload);
    RAISE EXCEPTION 'Cross-school meal submission unexpectedly succeeded';
  EXCEPTION WHEN SQLSTATE '42501' THEN NULL;
  END;
  IF EXISTS (SELECT 1 FROM public.meal_sync_rejection_receipts WHERE meal_event_id='receipt-cross-school-001') THEN
    RAISE EXCEPTION 'Unauthorized cross-school attempt created a receipt';
  END IF;
END
$cross_school$;

DO $not_a_meal$
BEGIN
  IF EXISTS (SELECT 1 FROM public.meals WHERE school_id='ltc_school_01' AND id='receipt-meal-not-eligible-001') THEN
    RAISE EXCEPTION 'Rejected meal unexpectedly appeared in meals';
  END IF;
END
$not_a_meal$;

SELECT public.scholink_set_meal_eligibility('ltc_school_01', ARRAY['reg-card-approved']::text[], 'DINNER', true, private.scholink_local_date(), NULL);
SELECT public.scholink_set_meal_eligibility('ltc_school_01', ARRAY['reg-card-approved']::text[], 'LUNCH', true, private.scholink_local_date(), NULL);

DO $legacy_receipt_guard$
BEGIN
  BEGIN
    PERFORM public.scholink_insert_meal_once(jsonb_build_object(
      'school_id','ltc_school_01','id','receipt-meal-not-eligible-001',
      'student_id','reg-card-approved','meal_type','LUNCH',
      'meal_date',private.scholink_local_date()::text,'status','SERVED',
      'notes','legacy bypass attempt','serving_station','Legacy RPC Test','timestamp_ms',1700000000002
    ));
    RAISE EXCEPTION 'Legacy meal RPC bypassed an existing rejection receipt';
  EXCEPTION WHEN unique_violation THEN NULL;
  END;
  IF EXISTS (SELECT 1 FROM public.meals WHERE school_id='ltc_school_01' AND id='receipt-meal-not-eligible-001') THEN
    RAISE EXCEPTION 'Legacy meal RPC persisted an event reserved by a rejection receipt';
  END IF;
END
$legacy_receipt_guard$;

DO $accepted$
DECLARE
  v_payload jsonb := jsonb_build_object(
    'school_id','ltc_school_01','id','receipt-meal-accepted-001',
    'student_id','reg-card-approved','student_number','CLIENT-FORGED',
    'student_name','Client Forged Name','grade_class','Forged Class',
    'meal_type','DINNER','meal_date',private.scholink_local_date()::text,
    'status','SERVED','notes','accepted receipt test',
    'serving_station','Test Kitchen','timestamp_ms',1700000000001
  );
  v_result jsonb;
BEGIN
  v_result := public.scholink_insert_meal_with_receipt(v_payload);
  IF v_result->>'status' <> 'INSERTED' THEN RAISE EXCEPTION 'Expected INSERTED, got %', v_result; END IF;
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'status' <> 'ALREADY_ACCEPTED' THEN
    RAISE EXCEPTION 'Exact accepted meal replay was not idempotent';
  END IF;
  v_payload := jsonb_set(v_payload, '{meal_type}', '"BREAKFAST"'::jsonb);
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'status' <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Accepted event ID reused with invalid meal type was not a conflict';
  END IF;
  IF EXISTS (SELECT 1 FROM public.meal_sync_rejection_receipts WHERE school_id='ltc_school_01' AND meal_event_id='receipt-meal-accepted-001') THEN
    RAISE EXCEPTION 'Malformed retry created a receipt for an accepted event';
  END IF;
  v_payload := jsonb_set(v_payload, '{meal_type}', '"DINNER"'::jsonb);
  v_payload := jsonb_set(v_payload, '{id}', '"receipt-meal-accepted-002"'::jsonb);
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'status' <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Second event for the same natural serving key was not a conflict';
  END IF;
  -- Restore the already accepted event ID, then alter its natural serving key.
  v_payload := jsonb_set(v_payload, '{id}', '"receipt-meal-accepted-001"'::jsonb);
  v_payload := jsonb_set(v_payload, '{meal_type}', '"LUNCH"'::jsonb);
  IF public.scholink_insert_meal_with_receipt(v_payload)->>'status' <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Accepted event ID reused for another serving was not a conflict';
  END IF;
  IF (SELECT count(*) FROM public.meals WHERE school_id='ltc_school_01' AND student_id='reg-card-approved' AND meal_type='DINNER' AND meal_date=private.scholink_local_date()::text) <> 1 THEN
    RAISE EXCEPTION 'Accepted meal path violated one-serving uniqueness';
  END IF;
END
$accepted$;

DO $direct_insert$
BEGIN
  BEGIN
    INSERT INTO public.meal_sync_rejection_receipts(school_id,meal_event_id,actor_user_id,submitted_payload,payload_fingerprint,validation_code,reason)
    VALUES ('ltc_school_01','receipt-direct-insert-001',auth.uid(),'{}',md5('{}'),'FAKE','fake receipt');
    RAISE EXCEPTION 'Direct receipt INSERT unexpectedly succeeded';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END
$direct_insert$;

SELECT set_config('test.staff_role','MEAL_STAFF',false);
DO $receipt_read_isolation$
BEGIN
  IF (SELECT count(*) FROM public.meal_sync_rejection_receipts) <> 0 THEN
    RAISE EXCEPTION 'Meal Staff unexpectedly read leadership-only rejection receipts';
  END IF;
END
$receipt_read_isolation$;

RESET ROLE;
DO $immutable_trigger$
DECLARE v_receipt uuid;
BEGIN
  SELECT receipt_id INTO v_receipt FROM public.meal_sync_rejection_receipts WHERE school_id='ltc_school_01' AND meal_event_id='receipt-meal-not-eligible-001';
  BEGIN
    UPDATE public.meal_sync_rejection_receipts SET reason='tampered' WHERE receipt_id=v_receipt;
    RAISE EXCEPTION 'Receipt UPDATE trigger unexpectedly allowed mutation';
  EXCEPTION WHEN SQLSTATE '42501' THEN NULL;
  END;
  BEGIN
    DELETE FROM public.meal_sync_rejection_receipts WHERE receipt_id=v_receipt;
    RAISE EXCEPTION 'Receipt DELETE trigger unexpectedly allowed mutation';
  EXCEPTION WHEN SQLSTATE '42501' THEN NULL;
  END;
END
$immutable_trigger$;

RESET ROLE;
