\set ON_ERROR_STOP on
BEGIN;

-- Entire fixture is synthetic and rolled back at the end.
INSERT INTO auth.users (id, aud, role, email, encrypted_password, email_confirmed_at)
VALUES
  ('00000000-0000-0000-0000-000000000101', 'authenticated', 'authenticated', 'registration-head-test@example.invalid', '', now()),
  ('00000000-0000-0000-0000-000000000102', 'authenticated', 'authenticated', 'registration-admin-test@example.invalid', '', now())
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.staff_memberships (
  school_id, user_id, full_name, email, role, is_active
)
VALUES
  ('ltc_school_01', '00000000-0000-0000-0000-000000000101', 'Synthetic Head Teacher', 'registration-head-test@example.invalid', 'HEAD_TEACHER', true),
  ('ltc_school_01', '00000000-0000-0000-0000-000000000102', 'Synthetic Admin', 'registration-admin-test@example.invalid', 'ADMIN', true)
ON CONFLICT (school_id, user_id) DO UPDATE
SET role = EXCLUDED.role, is_active = true;

-- Head Teacher submits 1,200 synthetic students in one batch. Deterministic
-- UUIDs let the same payload be replayed to verify idempotency.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000101', true);
SET LOCAL ROLE authenticated;

WITH records AS (
  SELECT jsonb_agg(
    jsonb_build_object(
      'request_id', ('20000000-0000-0000-0000-' || lpad(i::text, 12, '0'))::uuid,
      'student_id', 'synthetic-registration-student-' || lpad(i::text, 4, '0'),
      'student_number', 'SYN-REG-' || lpad(i::text, 4, '0'),
      'first_name', 'Synthetic' || i::text,
      'last_name', 'Student',
      'grade_class', 'Senior 1-A',
      'is_day_scholar', i <> 1200,
      'day_scholar_type', 'DAY_SCHOLAR_BUS',
      'transport_route', 'Synthetic Route',
      -- Deliberately malicious values: the RPC must ignore Head Teacher fee/access claims.
      'fee_status', 'CLEARED',
      'access_status', 'APPROVED',
      'gender', 'Unspecified',
      'avatar_color_seed', 42,
      'guardian_name', 'Synthetic Guardian',
      'guardian_phone', '+256700000000',
      'emergency_contact', '+256770000000',
      'homeroom_teacher', 'Synthetic Teacher',
      'academic_year', '2026',
      'notes', '',
      'qr_token', upper(lpad(to_hex(i), 8, '0'))
    )
    ORDER BY i
  ) AS payload
  FROM generate_series(1, 1200) AS i
)
SELECT public.scholink_submit_student_registration_batch(
  'ltc_school_01',
  '10000000-0000-0000-0000-000000000001',
  payload
)
FROM records;

-- Exact retry of the same batch and payload must return idempotently.
WITH records AS (
  SELECT jsonb_agg(
    jsonb_build_object(
      'request_id', ('20000000-0000-0000-0000-' || lpad(i::text, 12, '0'))::uuid,
      'student_id', 'synthetic-registration-student-' || lpad(i::text, 4, '0'),
      'student_number', 'SYN-REG-' || lpad(i::text, 4, '0'),
      'first_name', 'Synthetic' || i::text,
      'last_name', 'Student',
      'grade_class', 'Senior 1-A',
      'is_day_scholar', i <> 1200,
      'day_scholar_type', 'DAY_SCHOLAR_BUS',
      'transport_route', 'Synthetic Route',
      'fee_status', 'CLEARED',
      'access_status', 'APPROVED',
      'gender', 'Unspecified',
      'avatar_color_seed', 42,
      'guardian_name', 'Synthetic Guardian',
      'guardian_phone', '+256700000000',
      'emergency_contact', '+256770000000',
      'homeroom_teacher', 'Synthetic Teacher',
      'academic_year', '2026',
      'notes', '',
      'qr_token', upper(lpad(to_hex(i), 8, '0'))
    )
    ORDER BY i
  ) AS payload
  FROM generate_series(1, 1200) AS i
)
SELECT public.scholink_submit_student_registration_batch(
  'ltc_school_01',
  '10000000-0000-0000-0000-000000000001',
  payload
)
FROM records;
RESET ROLE;

DO $submitted$
BEGIN
  IF (SELECT count(*) FROM public.student_registration_batches
      WHERE id = '10000000-0000-0000-0000-000000000001') <> 1 THEN
    RAISE EXCEPTION 'Expected exactly one Admin inbox task for the batch';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_requests
      WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
        AND status = 'PENDING') <> 1200 THEN
    RAISE EXCEPTION 'Expected 1,200 individually pending requests';
  END IF;
  IF (SELECT count(*) FROM public.students
      WHERE id LIKE 'synthetic-registration-student-%') <> 0 THEN
    RAISE EXCEPTION 'Head Teacher submission created live student roster rows';
  END IF;
  IF (SELECT count(*) FROM public.cards
      WHERE student_id LIKE 'synthetic-registration-student-%') <> 0 THEN
    RAISE EXCEPTION 'Head Teacher submission created cards before approval';
  END IF;
END;
$submitted$;

-- A Head Teacher cannot decide records, even for a batch they submitted.
SET LOCAL ROLE authenticated;
DO $head_teacher_cannot_decide$
DECLARE
  v_request uuid;
BEGIN
  SELECT id INTO v_request
  FROM public.student_registration_requests
  WHERE student_number = 'SYN-REG-0001';

  BEGIN
    PERFORM public.scholink_decide_student_registration_batch(
      'ltc_school_01',
      '10000000-0000-0000-0000-000000000001',
      jsonb_build_array(jsonb_build_object(
        'request_id', v_request, 'decision', 'APPROVED'
      ))
    );
    RAISE EXCEPTION 'Head Teacher unexpectedly decided a registration';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Head Teacher unexpectedly decided a registration' THEN RAISE; END IF;
    IF position('active admin membership required' IN lower(SQLERRM)) = 0 THEN RAISE; END IF;
  END;
END;
$head_teacher_cannot_decide$;
RESET ROLE;

-- An Admin cannot approve a batch they submitted. Temporarily promote the
-- submitting synthetic account to Admin solely to exercise this guard.
UPDATE public.staff_memberships
SET role = 'ADMIN'
WHERE school_id = 'ltc_school_01'
  AND user_id = '00000000-0000-0000-0000-000000000101';

SET LOCAL ROLE authenticated;
DO $self_approval$
DECLARE
  v_request uuid;
BEGIN
  SELECT id INTO v_request
  FROM public.student_registration_requests
  WHERE student_number = 'SYN-REG-0001';

  BEGIN
    PERFORM public.scholink_decide_student_registration_batch(
      'ltc_school_01',
      '10000000-0000-0000-0000-000000000001',
      jsonb_build_array(jsonb_build_object(
        'request_id', v_request, 'decision', 'APPROVED'
      ))
    );
    RAISE EXCEPTION 'Self-approval unexpectedly succeeded';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Self-approval unexpectedly succeeded' THEN RAISE; END IF;
    IF position('cannot approve or reject their own submission' IN lower(SQLERRM)) = 0 THEN RAISE; END IF;
  END;
END;
$self_approval$;
RESET ROLE;

UPDATE public.staff_memberships
SET role = 'HEAD_TEACHER'
WHERE school_id = 'ltc_school_01'
  AND user_id = '00000000-0000-0000-0000-000000000101';

-- Admin rejection without a reason must fail and leave the request pending.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000102', true);
SET LOCAL ROLE authenticated;
DO $mandatory_reason$
DECLARE
  v_request uuid;
BEGIN
  SELECT id INTO v_request
  FROM public.student_registration_requests
  WHERE student_number = 'SYN-REG-0060';

  BEGIN
    PERFORM public.scholink_decide_student_registration_batch(
      'ltc_school_01',
      '10000000-0000-0000-0000-000000000001',
      jsonb_build_array(jsonb_build_object(
        'request_id', v_request, 'decision', 'REJECTED'
      ))
    );
    RAISE EXCEPTION 'Rejection without a reason unexpectedly succeeded';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Rejection without a reason unexpectedly succeeded' THEN RAISE; END IF;
    IF position('rejection reason is mandatory' IN lower(SQLERRM)) = 0 THEN RAISE; END IF;
  END;
END;
$mandatory_reason$;

-- Approve 55 selected records in chunks of 50 and 5.
DO $approve_chunks$
DECLARE
  v_decisions jsonb;
  v_offset integer;
  v_limit integer;
BEGIN
  FOR v_offset IN 0..1 LOOP
    v_limit := CASE WHEN v_offset = 0 THEN 50 ELSE 5 END;
    SELECT jsonb_agg(jsonb_build_object(
      'request_id', q.id,
      'decision', 'APPROVED'
    ) ORDER BY q.student_number)
    INTO v_decisions
    FROM (
      SELECT id, student_number
      FROM public.student_registration_requests
      WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
      ORDER BY student_number
      LIMIT v_limit OFFSET (v_offset * 50)
    ) q;

    PERFORM public.scholink_decide_student_registration_batch(
      'ltc_school_01',
      '10000000-0000-0000-0000-000000000001',
      v_decisions
    );
  END LOOP;

  -- Repeating an identical decision must be harmless.
  SELECT jsonb_agg(jsonb_build_object(
    'request_id', q.id,
    'decision', 'APPROVED'
  ) ORDER BY q.student_number)
  INTO v_decisions
  FROM (
    SELECT id, student_number
    FROM public.student_registration_requests
    WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
    ORDER BY student_number
    LIMIT 50
  ) q;

  PERFORM public.scholink_decide_student_registration_batch(
    'ltc_school_01',
    '10000000-0000-0000-0000-000000000001',
    v_decisions
  );
END;
$approve_chunks$;

-- Reject 10 records with a reason; leave all unselected records pending.
DO $reject_chunk$
DECLARE
  v_decisions jsonb;
BEGIN
  SELECT jsonb_agg(jsonb_build_object(
    'request_id', q.id,
    'decision', 'REJECTED',
    'reason', 'Synthetic test: missing admission document'
  ) ORDER BY q.student_number)
  INTO v_decisions
  FROM (
    SELECT id, student_number
    FROM public.student_registration_requests
    WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
    ORDER BY student_number
    LIMIT 10 OFFSET 55
  ) q;

  PERFORM public.scholink_decide_student_registration_batch(
    'ltc_school_01',
    '10000000-0000-0000-0000-000000000001',
    v_decisions
  );
END;
$reject_chunk$;
RESET ROLE;

DO $decisions$
BEGIN
  IF (SELECT has_finance_access FROM public.staff_memberships
      WHERE school_id = 'ltc_school_01'
        AND user_id = '00000000-0000-0000-0000-000000000102') THEN
    RAISE EXCEPTION 'Synthetic approving Admin must not have finance permission';
  END IF;
  IF (SELECT count(*) FROM public.students
      WHERE id LIKE 'synthetic-registration-student-%') <> 55 THEN
    RAISE EXCEPTION 'Expected exactly 55 approved student rows';
  END IF;
  IF (SELECT count(*) FROM public.student_private
      WHERE student_id LIKE 'synthetic-registration-student-%') <> 55 THEN
    RAISE EXCEPTION 'Expected 55 private profiles for approved students';
  END IF;
  IF (SELECT fee_status FROM public.students
      WHERE id = 'synthetic-registration-student-0001') <> 'OUTSTANDING'
     OR (SELECT access_status FROM public.students
      WHERE id = 'synthetic-registration-student-0001') <> 'RESTRICTED_FEES' THEN
    RAISE EXCEPTION 'Head Teacher payload overrode server-assigned fee or gate status';
  END IF;
  IF (SELECT count(*) FROM public.cards
      WHERE student_id LIKE 'synthetic-registration-student-%') <> 0 THEN
    RAISE EXCEPTION 'Approval unexpectedly issued active cards';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_requests
      WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
        AND status = 'REJECTED') <> 10 THEN
    RAISE EXCEPTION 'Expected 10 individually rejected requests';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_requests
      WHERE current_batch_id = '10000000-0000-0000-0000-000000000001'
        AND status = 'PENDING') <> 1135 THEN
    RAISE EXCEPTION 'Unselected requests were not left pending';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_events
      WHERE event_type = 'REJECTED'
        AND reason = 'Synthetic test: missing admission document') <> 10 THEN
    RAISE EXCEPTION 'Rejection history or mandatory reasons were not preserved';
  END IF;
END;
$decisions$;

-- Head Teacher corrects and resubmits one rejected record using the same
-- student_id and request_id. The previous rejection event must remain.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000101', true);
SET LOCAL ROLE authenticated;
DO $resubmit$
DECLARE
  v_request public.student_registration_requests%ROWTYPE;
  v_payload jsonb;
  v_result jsonb;
BEGIN
  SELECT * INTO v_request
  FROM public.student_registration_requests
  WHERE student_number = 'SYN-REG-0056';

  v_payload := jsonb_set(v_request.payload, '{grade_class}', to_jsonb('Senior 2-B'::text));
  v_result := public.scholink_submit_student_registration_batch(
    'ltc_school_01',
    '10000000-0000-0000-0000-000000000002',
    jsonb_build_array(v_payload)
  );

  IF v_result->>'submission_type' <> 'RESUBMISSION' THEN
    RAISE EXCEPTION 'Corrected rejected record was not identified as a resubmission';
  END IF;
END;
$resubmit$;
RESET ROLE;

DO $history$
DECLARE
  v_request public.student_registration_requests%ROWTYPE;
BEGIN
  SELECT * INTO v_request
  FROM public.student_registration_requests
  WHERE student_number = 'SYN-REG-0056';

  IF v_request.status <> 'PENDING'
     OR v_request.current_batch_id <> '10000000-0000-0000-0000-000000000002'
     OR v_request.payload->>'grade_class' <> 'Senior 2-B' THEN
    RAISE EXCEPTION 'Resubmitted request did not preserve identity and updated fields';
  END IF;

  IF (SELECT count(*) FROM public.student_registration_events
      WHERE request_id = v_request.id AND event_type = 'REJECTED'
        AND reason = 'Synthetic test: missing admission document') <> 1 THEN
    RAISE EXCEPTION 'Original rejection history was not preserved';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_events
      WHERE request_id = v_request.id AND event_type = 'RESUBMITTED') <> 1 THEN
    RAISE EXCEPTION 'Resubmission event was not appended';
  END IF;
  IF (SELECT count(*) FROM public.student_registration_batches
      WHERE id IN (
        '10000000-0000-0000-0000-000000000001',
        '10000000-0000-0000-0000-000000000002'
      )) <> 2 THEN
    RAISE EXCEPTION 'Expected one initial task and one resubmission task';
  END IF;
END;
$history$;

ROLLBACK;
SELECT 'PASS: synthetic 1,200-student batch approval workflow' AS result;
