-- Synthetic-only checks for authenticated, append-only rejected-meal resolution.
\set ON_ERROR_STOP on
RESET ROLE;
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000002',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','ADMIN',false);
SELECT set_config('test.staff_school_id','ltc_school_01',false);

-- Seed server-issued receipts as the isolated database owner.
INSERT INTO public.meal_sync_rejection_receipts (
  receipt_id, school_id, meal_event_id, actor_user_id, submitted_payload,
  payload_fingerprint, validation_code, reason
) VALUES
(
  '20000000-0000-4000-8000-000000000001','ltc_school_01','synthetic-rejected-meal-001',
  '00000000-0000-4000-8000-000000000002',
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
  md5('synthetic-001'),'TEST_REJECTION','Synthetic rejection for resolution test'
),
(
  '20000000-0000-4000-8000-000000000007','ltc_school_01','synthetic-rejected-meal-007',
  '00000000-0000-4000-8000-000000000002',
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-007','student_id','wrong-student','meal_type','LUNCH','meal_date','2026-12-10'),
  md5('synthetic-007'),'TEST_REJECTION','Synthetic rejection for correction test'
);
SET ROLE authenticated;

-- Acknowledge/void: actor, reason, snapshot and receipt link are server-audited.
SELECT public.scholink_resolve_rejected_meal(
  'ltc_school_01','10000000-0000-4000-8000-000000000001','synthetic-rejected-meal-001',
  'ACKNOWLEDGE_VOID','Reviewed and voided after server rejection',
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
  NULL,'20000000-0000-4000-8000-000000000001'
);
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.meal_resolution_events
    WHERE school_id='ltc_school_01' AND meal_record_id='synthetic-rejected-meal-001'
      AND action='ACKNOWLEDGE_VOID' AND actor_user_id=auth.uid()
      AND reason='Reviewed and voided after server rejection'
      AND occurred_at IS NOT NULL
      AND rejection_receipt_id='20000000-0000-4000-8000-000000000001'
  ) THEN RAISE EXCEPTION 'Resolution audit did not persist actor, reason and receipt'; END IF;
END $$;

-- Exact replay is idempotent.
SELECT public.scholink_resolve_rejected_meal(
  'ltc_school_01','10000000-0000-4000-8000-000000000001','synthetic-rejected-meal-001',
  'ACKNOWLEDGE_VOID','Reviewed and voided after server rejection',
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
  NULL,'20000000-0000-4000-8000-000000000001'
);
DO $$
BEGIN
  IF (SELECT count(*) FROM public.meal_resolution_events WHERE request_id='10000000-0000-4000-8000-000000000001') <> 1 THEN
    RAISE EXCEPTION 'Idempotent replay created duplicate resolution events';
  END IF;
END $$;

-- Correction preserves original and corrected snapshots; corrected ID must differ.
SELECT public.scholink_resolve_rejected_meal(
  'ltc_school_01','10000000-0000-4000-8000-000000000007','synthetic-rejected-meal-007',
  'CORRECT_AND_REQUEUE','Corrected student and meal date after review',
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-007','student_id','wrong-student','meal_type','LUNCH','meal_date','2026-12-10'),
  jsonb_build_object('school_id','ltc_school_01','id','synthetic-requeued-meal-007','student_id','synthetic-student-7','meal_type','DINNER','meal_date','2026-12-09'),
  '20000000-0000-4000-8000-000000000007'
);
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.meal_resolution_events
    WHERE request_id='10000000-0000-4000-8000-000000000007'
      AND meal_snapshot->>'student_id'='wrong-student'
      AND resolved_snapshot->>'student_id'='synthetic-student-7'
      AND resolved_snapshot->>'id'='synthetic-requeued-meal-007'
      AND rejection_receipt_id='20000000-0000-4000-8000-000000000007'
  ) THEN RAISE EXCEPTION 'Correction audit did not preserve both snapshots and receipt'; END IF;
END $$;

-- A different payload cannot reuse an existing request ID.
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000001','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','Different reason for same request key',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN unique_violation THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Conflicting request ID reuse unexpectedly succeeded'; END IF;
END $$;

-- A receipt cannot be resolved twice under another request ID.
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000008','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','Second resolution attempt for same receipt',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN unique_violation THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'One receipt was resolved more than once'; END IF;
END $$;

-- Missing receipt, mismatched snapshot and reusing original ID for correction fail closed.
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000009','synthetic-rejected-meal-009',
      'ACKNOWLEDGE_VOID','Missing receipt must fail',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-009'),NULL,NULL
    );
  EXCEPTION WHEN SQLSTATE '22023' THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Resolution without receipt unexpectedly succeeded'; END IF;
END $$;

DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000010','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','Mismatched original snapshot must fail',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','tampered','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN SQLSTATE '22023' THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Mismatched receipt snapshot unexpectedly succeeded'; END IF;
END $$;

DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000011','synthetic-rejected-meal-007',
      'CORRECT_AND_REQUEUE','Original event ID cannot be reused',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-007','student_id','wrong-student','meal_type','LUNCH','meal_date','2026-12-10'),
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-007','student_id','new-student','meal_type','DINNER','meal_date','2026-12-09'),
      '20000000-0000-4000-8000-000000000007'
    );
  EXCEPTION WHEN SQLSTATE '22023' THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Correction reused rejected event ID'; END IF;
END $$;

-- Short reasons and NULL actions must fail before an audit event is created.
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000014','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','no',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN SQLSTATE '22023' THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Short resolution reason unexpectedly succeeded'; END IF;
END $$;

DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000015','synthetic-rejected-meal-001',
      NULL,'Null action must fail',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN SQLSTATE '22023' THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'NULL resolution action unexpectedly succeeded'; END IF;
END $$;

-- Leadership history RPC returns both immutable events and server-resolved actor metadata.
DO $$
DECLARE v_count integer;
BEGIN
  SELECT count(*) INTO v_count
  FROM public.scholink_list_meal_resolution_events('ltc_school_01');
  IF v_count <> 2 THEN
    RAISE EXCEPTION 'Leadership audit RPC returned % events; expected 2', v_count;
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_list_meal_resolution_events('ltc_school_01')
    WHERE meal_record_id='synthetic-rejected-meal-001'
      AND action='ACKNOWLEDGE_VOID'
      AND actor_role IS NOT NULL
      AND actor_name IS NOT NULL
  ) THEN
    RAISE EXCEPTION 'Leadership audit RPC omitted actor identity';
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_list_meal_resolution_events('ltc_school_01')
    WHERE meal_record_id='synthetic-rejected-meal-001'
      AND rejection_receipt_id='20000000-0000-4000-8000-000000000001'::uuid
  ) THEN
    RAISE EXCEPTION 'Leadership audit RPC omitted the acknowledge/void rejection receipt ID';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_list_meal_resolution_events('ltc_school_01')
    WHERE meal_record_id='synthetic-rejected-meal-007'
      AND rejection_receipt_id='20000000-0000-4000-8000-000000000007'::uuid
  ) THEN
    RAISE EXCEPTION 'Leadership audit RPC omitted the correct/requeue rejection receipt ID';
  END IF;
END $$;

-- Actor metadata is snapshotted at decision time, not joined to mutable membership data.
DO $actor_snapshot_contract$
DECLARE v_definition text;
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.meal_resolution_events
    WHERE meal_record_id='synthetic-rejected-meal-001'
      AND actor_name_snapshot IS NOT NULL
      AND actor_role_snapshot='ADMIN'
  ) THEN
    RAISE EXCEPTION 'Resolution did not persist the actor name and role snapshot';
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_list_meal_resolution_events('ltc_school_01')
    WHERE meal_record_id='synthetic-rejected-meal-001'
      AND actor_name=(
        SELECT actor_name_snapshot FROM public.meal_resolution_events
        WHERE meal_record_id='synthetic-rejected-meal-001'
      )
      AND actor_role='ADMIN'
  ) THEN
    RAISE EXCEPTION 'Leadership history did not return the immutable actor snapshot';
  END IF;

  SELECT pg_get_functiondef(
    'public.scholink_list_meal_resolution_events(text)'::regprocedure
  ) INTO v_definition;
  IF position('actor_name_snapshot' IN v_definition)=0
     OR position('actor_role_snapshot' IN v_definition)=0
     OR position('JOIN public.staff_memberships' IN v_definition)>0 THEN
    RAISE EXCEPTION 'Leadership history still derives actor metadata from mutable membership';
  END IF;
END
$actor_snapshot_contract$;

-- A later membership rename/role change must not rewrite an existing audit actor.
RESET ROLE;
UPDATE public.staff_memberships
SET full_name='Renamed Synthetic Administrator', role='HEAD_TEACHER'
WHERE school_id='ltc_school_01'
  AND user_id='00000000-0000-4000-8000-000000000002';
SET ROLE authenticated;
DO $immutable_actor_snapshot$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_list_meal_resolution_events('ltc_school_01')
    WHERE meal_record_id='synthetic-rejected-meal-001'
      AND actor_name='Synthetic Administrator'
      AND actor_role='ADMIN'
  ) THEN
    RAISE EXCEPTION 'Historical actor metadata changed after membership rename/role change';
  END IF;
END
$immutable_actor_snapshot$;
RESET ROLE;
UPDATE public.staff_memberships
SET full_name='Synthetic Administrator', role='ADMIN'
WHERE school_id='ltc_school_01'
  AND user_id='00000000-0000-4000-8000-000000000002';
SET ROLE authenticated;

-- Head Teacher has the same leadership-only audit-history read permission as Admin.
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $$
DECLARE v_count integer;
BEGIN
  SELECT count(*) INTO v_count
  FROM public.scholink_list_meal_resolution_events('ltc_school_01');
  IF v_count <> 2 THEN
    RAISE EXCEPTION 'Head Teacher audit RPC returned % events; expected 2', v_count;
  END IF;
END $$;

-- Leadership RPC must reject Meal Staff and cross-school requests.
SELECT set_config('test.staff_role','MEAL_STAFF',false);
DO $$
BEGIN
  IF (SELECT count(*) FROM public.meal_resolution_events) <> 0 THEN
    RAISE EXCEPTION 'Meal Staff unexpectedly read leadership-only resolution events';
  END IF;
END $$;
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM count(*) FROM public.scholink_list_meal_resolution_events('ltc_school_01');
  EXCEPTION WHEN insufficient_privilege THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Meal Staff unexpectedly read leadership audit RPC'; END IF;
END $$;
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'ltc_school_01','10000000-0000-4000-8000-000000000012','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','Meal Staff must not resolve',
      jsonb_build_object('school_id','ltc_school_01','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN insufficient_privilege THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Meal Staff unexpectedly resolved a rejected meal'; END IF;
END $$;

SELECT set_config('test.staff_role','ADMIN',false);
-- Pin the synthetic session to LTC so the cross-school call must be denied.
SELECT set_config('test.staff_school_id','ltc_school_01',false);
SELECT current_setting('test.staff_school_id', true) AS synthetic_school_scope,
       private.is_active_staff('another_school', ARRAY['ADMIN']::text[]) AS helper_allows_cross_school;
SELECT pg_get_functiondef('private.is_active_staff(text,text[])'::regprocedure) AS synthetic_staff_helper_definition;
SELECT pg_get_functiondef('public.scholink_list_meal_resolution_events(text)'::regprocedure) AS meal_resolution_rpc_definition;
DO $cross_school$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM count(*) FROM public.scholink_list_meal_resolution_events('another_school');
  EXCEPTION WHEN insufficient_privilege THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Cross-school Admin unexpectedly read meal resolution audit RPC'; END IF;
END $cross_school$;
DO $$
DECLARE rejected boolean := false;
BEGIN
  BEGIN
    PERFORM public.scholink_resolve_rejected_meal(
      'another_school','10000000-0000-4000-8000-000000000013','synthetic-rejected-meal-001',
      'ACKNOWLEDGE_VOID','Cross-school resolution must fail',
      jsonb_build_object('school_id','another_school','id','synthetic-rejected-meal-001','student_id','synthetic-student-1','meal_type','LUNCH'),
      NULL,'20000000-0000-4000-8000-000000000001'
    );
  EXCEPTION WHEN insufficient_privilege THEN rejected := true;
  END;
  IF NOT rejected THEN RAISE EXCEPTION 'Cross-school resolution unexpectedly succeeded'; END IF;
END $$;

RESET ROLE;
DO $$
DECLARE v_receipt uuid;
BEGIN
  SELECT receipt_id INTO v_receipt FROM public.meal_sync_rejection_receipts
  WHERE receipt_id='20000000-0000-4000-8000-000000000001';
  BEGIN
    UPDATE public.meal_resolution_events SET reason='tampered' WHERE rejection_receipt_id=v_receipt;
    RAISE EXCEPTION 'Resolution event UPDATE unexpectedly succeeded';
  EXCEPTION WHEN SQLSTATE '42501' THEN NULL;
  END;
  BEGIN
    DELETE FROM public.meal_resolution_events WHERE rejection_receipt_id=v_receipt;
    RAISE EXCEPTION 'Resolution event DELETE unexpectedly succeeded';
  EXCEPTION WHEN SQLSTATE '42501' THEN NULL;
  END;
END $$;
RESET ROLE;
