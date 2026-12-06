-- Student registration approval workflow.
-- Additive only: does not alter the existing students/access_status/card lifecycle.
-- Head Teachers submit requests; Admins decide individual records in bounded chunks.
-- This migration is source-controlled only until separately reviewed and applied.

CREATE TABLE IF NOT EXISTS public.student_registration_batches (
  id uuid PRIMARY KEY,
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  submitted_by uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  submitted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  submission_type text NOT NULL CHECK (submission_type IN ('INITIAL', 'RESUBMISSION')),
  status text NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'IN_REVIEW', 'COMPLETE')),
  total_count integer NOT NULL CHECK (total_count > 0),
  payload_fingerprint text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX IF NOT EXISTS student_registration_batches_school_time_idx
  ON public.student_registration_batches (school_id, submitted_at DESC);
CREATE INDEX IF NOT EXISTS student_registration_batches_submitter_idx
  ON public.student_registration_batches (school_id, submitted_by, submitted_at DESC);

CREATE TABLE IF NOT EXISTS public.student_registration_requests (
  id uuid PRIMARY KEY,
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  student_id text NOT NULL,
  student_number text NOT NULL,
  current_batch_id uuid NOT NULL
    REFERENCES public.student_registration_batches(id) ON DELETE RESTRICT,
  submitted_by uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
  status text NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
  rejection_reason text,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE (school_id, student_id),
  UNIQUE (school_id, student_number)
);

CREATE INDEX IF NOT EXISTS student_registration_requests_batch_status_idx
  ON public.student_registration_requests (school_id, current_batch_id, status);
CREATE INDEX IF NOT EXISTS student_registration_requests_submitter_idx
  ON public.student_registration_requests (school_id, submitted_by, updated_at DESC);

-- Immutable history includes the submitted payload snapshot so corrections never
-- erase a prior submission or rejection reason. Access is restricted by RLS below.
CREATE TABLE IF NOT EXISTS public.student_registration_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  request_id uuid NOT NULL
    REFERENCES public.student_registration_requests(id) ON DELETE RESTRICT,
  batch_id uuid NOT NULL
    REFERENCES public.student_registration_batches(id) ON DELETE RESTRICT,
  actor_user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  event_type text NOT NULL
    CHECK (event_type IN ('SUBMITTED', 'RESUBMITTED', 'APPROVED', 'REJECTED')),
  reason text,
  payload_snapshot jsonb NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX IF NOT EXISTS student_registration_events_request_time_idx
  ON public.student_registration_events (school_id, request_id, occurred_at DESC);
CREATE INDEX IF NOT EXISTS student_registration_events_batch_idx
  ON public.student_registration_events (school_id, batch_id, occurred_at);

ALTER TABLE public.student_registration_batches ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.student_registration_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.student_registration_events ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON public.student_registration_batches,
  public.student_registration_requests,
  public.student_registration_events
FROM PUBLIC, anon, authenticated;

GRANT SELECT ON public.student_registration_batches,
  public.student_registration_requests,
  public.student_registration_events
TO authenticated;

CREATE POLICY "school leadership can read registration batches"
ON public.student_registration_batches
FOR SELECT TO authenticated
USING (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  OR (
    submitted_by = (SELECT auth.uid())
    AND private.is_active_staff(school_id, ARRAY['HEAD_TEACHER']::text[])
  )
);

CREATE POLICY "school leadership can read registration requests"
ON public.student_registration_requests
FOR SELECT TO authenticated
USING (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  OR (
    submitted_by = (SELECT auth.uid())
    AND private.is_active_staff(school_id, ARRAY['HEAD_TEACHER']::text[])
  )
);

CREATE POLICY "school leadership can read registration history"
ON public.student_registration_events
FOR SELECT TO authenticated
USING (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  OR EXISTS (
    SELECT 1
    FROM public.student_registration_requests r
    WHERE r.id = student_registration_events.request_id
      AND r.school_id = student_registration_events.school_id
      AND r.submitted_by = (SELECT auth.uid())
      AND private.is_active_staff(r.school_id, ARRAY['HEAD_TEACHER']::text[])
  )
);

CREATE OR REPLACE FUNCTION private.prevent_student_registration_event_mutation()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $fn$
BEGIN
  RAISE EXCEPTION 'Student registration history is append-only';
END;
$fn$;

REVOKE ALL ON FUNCTION private.prevent_student_registration_event_mutation()
  FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS student_registration_events_append_only
  ON public.student_registration_events;
CREATE TRIGGER student_registration_events_append_only
  BEFORE UPDATE OR DELETE ON public.student_registration_events
  FOR EACH ROW
  EXECUTE FUNCTION private.prevent_student_registration_event_mutation();

-- A single batch is one Admin inbox task. Individual request rows carry decisions.
-- The caller supplies a stable batch UUID so a retried submit is idempotent.
CREATE OR REPLACE FUNCTION public.scholink_submit_student_registration_batch(
  p_school_id text,
  p_batch_id uuid,
  p_records jsonb
)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $fn$
DECLARE
  v_actor uuid := auth.uid();
  v_record jsonb;
  v_student_id text;
  v_student_number text;
  v_request public.student_registration_requests%ROWTYPE;
  v_type text := 'INITIAL';
  v_count integer;
  v_existing_batch public.student_registration_batches%ROWTYPE;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication required';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Active Head Teacher membership required';
  END IF;
  IF jsonb_typeof(p_records) <> 'array' THEN
    RAISE EXCEPTION 'Records must be a JSON array';
  END IF;

  v_count := jsonb_array_length(p_records);
  IF v_count < 1 OR v_count > 1500 THEN
    RAISE EXCEPTION 'A registration batch must contain between 1 and 1500 records';
  END IF;

  -- Reject duplicate IDs or student numbers inside the submitted batch.
  IF EXISTS (
    SELECT 1
    FROM jsonb_to_recordset(p_records) AS x(student_id text, student_number text)
    GROUP BY x.student_id
    HAVING x.student_id IS NULL OR btrim(x.student_id) = '' OR count(*) > 1
  ) THEN
    RAISE EXCEPTION 'Duplicate or missing student IDs in batch';
  END IF;
  IF EXISTS (
    SELECT 1
    FROM jsonb_to_recordset(p_records) AS x(student_id text, student_number text)
    GROUP BY upper(btrim(x.student_number))
    HAVING x.student_number IS NULL OR btrim(x.student_number) = '' OR count(*) > 1
  ) THEN
    RAISE EXCEPTION 'Duplicate or missing student numbers in batch';
  END IF;

  -- Stable retry: same batch ID and actor returns the original result without
  -- duplicating requests, events, or inbox tasks.
  SELECT * INTO v_existing_batch
  FROM public.student_registration_batches
  WHERE id = p_batch_id AND school_id = p_school_id
  FOR UPDATE;

  IF FOUND THEN
    IF v_existing_batch.submitted_by <> v_actor
       OR v_existing_batch.total_count <> v_count
       OR v_existing_batch.payload_fingerprint <> md5(p_records::text) THEN
      RAISE EXCEPTION 'Batch ID already exists with different submission details';
    END IF;
    RETURN jsonb_build_object(
      'batch_id', p_batch_id,
      'total_count', v_existing_batch.total_count,
      'status', v_existing_batch.status,
      'idempotent_replay', true
    );
  END IF;

  -- Validate the entire payload before writing the batch.
  FOR v_record IN SELECT value FROM jsonb_array_elements(p_records)
  LOOP
    v_student_id := NULLIF(btrim(v_record->>'student_id'), '');
    v_student_number := upper(NULLIF(btrim(v_record->>'student_number'), ''));

    IF NOT (
      v_student_id IS NOT NULL
      AND v_student_number IS NOT NULL
      AND NULLIF(v_record->>'request_id', '') IS NOT NULL
      AND NULLIF(btrim(v_record->>'first_name'), '') IS NOT NULL
      AND NULLIF(btrim(v_record->>'last_name'), '') IS NOT NULL
      AND NULLIF(btrim(v_record->>'grade_class'), '') IS NOT NULL
    ) THEN
      RAISE EXCEPTION 'Each student requires student_id, student_number, first_name, last_name and grade_class';
    END IF;

    IF EXISTS (
      SELECT 1 FROM public.students s
      WHERE s.school_id = p_school_id
        AND upper(s.student_number) = v_student_number
        AND s.is_deleted = false
    ) THEN
      RAISE EXCEPTION 'Student number % is already registered', v_student_number;
    END IF;

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.school_id = p_school_id
      AND r.student_id = v_student_id
    FOR UPDATE;

    IF FOUND THEN
      IF v_request.submitted_by <> v_actor OR v_request.status <> 'REJECTED' THEN
        RAISE EXCEPTION 'Student % already has an active or completed registration request', v_student_id;
      END IF;
      v_type := 'RESUBMISSION';
    ELSE
      IF EXISTS (
        SELECT 1 FROM public.student_registration_requests r
        WHERE r.school_id = p_school_id
          AND r.student_number = v_student_number
      ) THEN
        RAISE EXCEPTION 'Student number % already has a registration request', v_student_number;
      END IF;
    END IF;
  END LOOP;

  INSERT INTO public.student_registration_batches (
    id, school_id, submitted_by, submission_type, total_count, payload_fingerprint
  ) VALUES (
    p_batch_id, p_school_id, v_actor, v_type, v_count, md5(p_records::text)
  );

  FOR v_record IN SELECT value FROM jsonb_array_elements(p_records)
  LOOP
    v_student_id := btrim(v_record->>'student_id');
    v_student_number := upper(btrim(v_record->>'student_number'));

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.school_id = p_school_id
      AND r.student_id = v_student_id
    FOR UPDATE;

    IF FOUND THEN
      UPDATE public.student_registration_requests
      SET student_number = v_student_number,
          current_batch_id = p_batch_id,
          payload = v_record,
          status = 'PENDING',
          rejection_reason = NULL,
          updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'RESUBMITTED', v_record
      );
    ELSE
      INSERT INTO public.student_registration_requests (
        id, school_id, student_id, student_number, current_batch_id,
        submitted_by, payload
      ) VALUES (
        (v_record->>'request_id')::uuid, p_school_id, v_student_id,
        v_student_number, p_batch_id, v_actor, v_record
      )
      RETURNING * INTO v_request;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'SUBMITTED', v_record
      );
    END IF;
  END LOOP;

  RETURN jsonb_build_object(
    'batch_id', p_batch_id,
    'total_count', v_count,
    'submission_type', v_type,
    'status', 'PENDING',
    'idempotent_replay', false
  );
END;
$fn$;

-- Admin decisions are atomic per call and intentionally capped at 50 rows.
-- The client can submit successive chunks; a retry of an already-applied
-- identical decision is harmless.
CREATE OR REPLACE FUNCTION public.scholink_decide_student_registration_batch(
  p_school_id text,
  p_batch_id uuid,
  p_decisions jsonb
)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $fn$
DECLARE
  v_actor uuid := auth.uid();
  v_item jsonb;
  v_request public.student_registration_requests%ROWTYPE;
  v_batch public.student_registration_batches%ROWTYPE;
  v_decision text;
  v_reason text;
  v_payload jsonb;
  v_fee_status text;
  v_access_status text;
  v_grade_class text;
  v_now_ms bigint;
  v_total integer := 0;
  v_approved integer := 0;
  v_rejected integer := 0;
  v_skipped integer := 0;
  v_remaining integer;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication required';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'Active Admin membership required';
  END IF;
  IF jsonb_typeof(p_decisions) <> 'array' THEN
    RAISE EXCEPTION 'Decisions must be a JSON array';
  END IF;
  IF jsonb_array_length(p_decisions) < 1 OR jsonb_array_length(p_decisions) > 50 THEN
    RAISE EXCEPTION 'Process between 1 and 50 selected records per decision call';
  END IF;

  SELECT * INTO v_batch
  FROM public.student_registration_batches b
  WHERE b.id = p_batch_id AND b.school_id = p_school_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Registration batch not found';
  END IF;
  IF v_batch.submitted_by = v_actor THEN
    RAISE EXCEPTION 'An Admin cannot approve or reject their own submission';
  END IF;

  FOR v_item IN SELECT value FROM jsonb_array_elements(p_decisions)
  LOOP
    v_total := v_total + 1;
    v_decision := upper(COALESCE(v_item->>'decision', ''));
    v_reason := NULLIF(btrim(v_item->>'reason'), '');

    IF v_decision NOT IN ('APPROVED', 'REJECTED') THEN
      RAISE EXCEPTION 'Decision must be APPROVED or REJECTED';
    END IF;
    IF v_decision = 'REJECTED' AND v_reason IS NULL THEN
      RAISE EXCEPTION 'A rejection reason is mandatory';
    END IF;

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.id = (v_item->>'request_id')::uuid
      AND r.school_id = p_school_id
      AND r.current_batch_id = p_batch_id
    FOR UPDATE;

    IF NOT FOUND THEN
      RAISE EXCEPTION 'Selected request does not belong to this batch and school';
    END IF;

    IF v_request.status = v_decision THEN
      v_skipped := v_skipped + 1;
      CONTINUE;
    END IF;
    IF v_request.status <> 'PENDING' THEN
      RAISE EXCEPTION 'Conflicting decision already exists for request %', v_request.id;
    END IF;

    v_payload := v_request.payload;
    v_now_ms := floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint;

    IF v_decision = 'APPROVED' THEN
      v_fee_status := upper(COALESCE(NULLIF(v_payload->>'fee_status', ''), 'OUTSTANDING'));
      IF v_fee_status NOT IN ('CLEARED', 'OUTSTANDING') THEN
        RAISE EXCEPTION 'Invalid fee_status in student submission';
      END IF;

      v_access_status := upper(COALESCE(
        NULLIF(v_payload->>'access_status', ''),
        CASE
          WHEN COALESCE((v_payload->>'is_day_scholar')::boolean, false) = false
            THEN 'RESTRICTED_BOARDER'
          WHEN v_fee_status = 'OUTSTANDING' THEN 'RESTRICTED_FEES'
          ELSE 'APPROVED'
        END
      ));
      IF v_access_status NOT IN (
        'APPROVED', 'RESTRICTED_FEES', 'RESTRICTED_BOARDER', 'SUSPENDED', 'INACTIVE'
      ) THEN
        RAISE EXCEPTION 'Invalid access_status in student submission';
      END IF;

      v_grade_class := btrim(v_payload->>'grade_class');

      INSERT INTO public.students (
        school_id, id, student_number, name, first_name, last_name,
        photo_path, access_status, grade_class, class_name, stream,
        is_day_scholar, day_scholar_type, transport_route, gender,
        avatar_color_seed, homeroom_teacher, academic_year, qr_token,
        updated_at_ms, is_deleted, fee_status
      ) VALUES (
        p_school_id,
        v_request.student_id,
        v_request.student_number,
        btrim(v_payload->>'first_name') || ' ' || btrim(v_payload->>'last_name'),
        btrim(v_payload->>'first_name'),
        btrim(v_payload->>'last_name'),
        NULLIF(v_payload->>'photo_path', ''),
        v_access_status,
        v_grade_class,
        NULLIF(split_part(v_grade_class, '-', 1), ''),
        NULLIF(split_part(v_grade_class, '-', 2), ''),
        COALESCE((v_payload->>'is_day_scholar')::boolean, false),
        COALESCE(NULLIF(v_payload->>'day_scholar_type', ''), 'DAY_SCHOLAR_WALK'),
        COALESCE(v_payload->>'transport_route', ''),
        COALESCE(NULLIF(v_payload->>'gender', ''), 'Unspecified'),
        COALESCE((v_payload->>'avatar_color_seed')::bigint, 42),
        COALESCE(v_payload->>'homeroom_teacher', ''),
        COALESCE(v_payload->>'academic_year', ''),
        COALESCE(v_payload->>'qr_token', ''),
        v_now_ms,
        false,
        v_fee_status
      );

      INSERT INTO public.student_private (
        school_id, student_id, guardian_name, guardian_phone,
        emergency_contact, notes, updated_at_ms
      ) VALUES (
        p_school_id,
        v_request.student_id,
        NULLIF(v_payload->>'guardian_name', ''),
        NULLIF(v_payload->>'guardian_phone', ''),
        NULLIF(v_payload->>'emergency_contact', ''),
        NULLIF(v_payload->>'notes', ''),
        v_now_ms
      );

      UPDATE public.student_registration_requests
      SET status = 'APPROVED', rejection_reason = NULL, updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, reason, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'APPROVED', v_reason, v_payload
      );
      v_approved := v_approved + 1;
    ELSE
      UPDATE public.student_registration_requests
      SET status = 'REJECTED', rejection_reason = v_reason, updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, reason, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'REJECTED', v_reason, v_payload
      );
      v_rejected := v_rejected + 1;
    END IF;
  END LOOP;

  SELECT count(*) INTO v_remaining
  FROM public.student_registration_requests r
  WHERE r.school_id = p_school_id
    AND r.current_batch_id = p_batch_id
    AND r.status = 'PENDING';

  UPDATE public.student_registration_batches
  SET status = CASE WHEN v_remaining = 0 THEN 'COMPLETE' ELSE 'IN_REVIEW' END
  WHERE id = p_batch_id AND school_id = p_school_id;

  RETURN jsonb_build_object(
    'batch_id', p_batch_id,
    'processed', v_total,
    'approved', v_approved,
    'rejected', v_rejected,
    'idempotent_skips', v_skipped,
    'remaining', v_remaining
  );
END;
$fn$;

REVOKE ALL ON FUNCTION public.scholink_submit_student_registration_batch(text, uuid, jsonb)
  FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.scholink_decide_student_registration_batch(text, uuid, jsonb)
  FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_submit_student_registration_batch(text, uuid, jsonb)
  TO authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_decide_student_registration_batch(text, uuid, jsonb)
  TO authenticated;

COMMENT ON TABLE public.student_registration_batches IS
  'One inbox task per Head Teacher registration batch; decisions remain per student request.';
COMMENT ON TABLE public.student_registration_requests IS
  'Current state and payload for one student registration; rejected records are resubmitted using the same request ID.';
COMMENT ON TABLE public.student_registration_events IS
  'Append-only submission, resubmission, approval and rejection history.';

       OR NULLIF(btrim(v_record->>'first_name'), '') IS NULL
       OR NULLIF(btrim(v_record->>'last_name'), '') IS NULL
       OR NULLIF(btrim(v_record->>'grade_class'), '') IS NULL THEN
      RAISE EXCEPTION 'Each student requires student_id, student_number, first_name, last_name and grade_class';
    END IF;

    IF EXISTS (
      SELECT 1 FROM public.students s
      WHERE s.school_id = p_school_id
        AND upper(s.student_number) = v_student_number
        AND s.is_deleted = false
    ) THEN
      RAISE EXCEPTION 'Student number % is already registered', v_student_number;
    END IF;

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.school_id = p_school_id
      AND r.student_id = v_student_id
    FOR UPDATE;

    IF FOUND THEN
      IF v_request.submitted_by <> v_actor OR v_request.status <> 'REJECTED' THEN
        RAISE EXCEPTION 'Student % already has an active or completed registration request', v_student_id;
      END IF;
      v_type := 'RESUBMISSION';
    ELSE
      IF EXISTS (
        SELECT 1 FROM public.student_registration_requests r
        WHERE r.school_id = p_school_id
          AND r.student_number = v_student_number
      ) THEN
        RAISE EXCEPTION 'Student number % already has a registration request', v_student_number;
      END IF;
    END IF;
  END LOOP;

  INSERT INTO public.student_registration_batches (
    id, school_id, submitted_by, submission_type, total_count
  ) VALUES (
    p_batch_id, p_school_id, v_actor, v_type, v_count
  );

  FOR v_record IN SELECT value FROM jsonb_array_elements(p_records)
  LOOP
    v_student_id := btrim(v_record->>'student_id');
    v_student_number := upper(btrim(v_record->>'student_number'));

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.school_id = p_school_id
      AND r.student_id = v_student_id
    FOR UPDATE;

    IF FOUND THEN
      UPDATE public.student_registration_requests
      SET student_number = v_student_number,
          current_batch_id = p_batch_id,
          payload = v_record,
          status = 'PENDING',
          rejection_reason = NULL,
          updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'RESUBMITTED', v_record
      );
    ELSE
      INSERT INTO public.student_registration_requests (
        id, school_id, student_id, student_number, current_batch_id,
        submitted_by, payload
      ) VALUES (
        (v_record->>'request_id')::uuid, p_school_id, v_student_id,
        v_student_number, p_batch_id, v_actor, v_record
      )
      RETURNING * INTO v_request;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'SUBMITTED', v_record
      );
    END IF;
  END LOOP;

  RETURN jsonb_build_object(
    'batch_id', p_batch_id,
    'total_count', v_count,
    'submission_type', v_type,
    'status', 'PENDING',
    'idempotent_replay', false
  );
END;
$fn$;

-- Admin decisions are atomic per call and intentionally capped at 50 rows.
-- The client can submit successive chunks; a retry of an already-applied
-- identical decision is harmless.
CREATE OR REPLACE FUNCTION public.scholink_decide_student_registration_batch(
  p_school_id text,
  p_batch_id uuid,
  p_decisions jsonb
)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $fn$
DECLARE
  v_actor uuid := auth.uid();
  v_item jsonb;
  v_request public.student_registration_requests%ROWTYPE;
  v_batch public.student_registration_batches%ROWTYPE;
  v_decision text;
  v_reason text;
  v_payload jsonb;
  v_fee_status text;
  v_access_status text;
  v_grade_class text;
  v_now_ms bigint;
  v_total integer := 0;
  v_approved integer := 0;
  v_rejected integer := 0;
  v_skipped integer := 0;
  v_remaining integer;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication required';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'Active Admin membership required';
  END IF;
  IF jsonb_typeof(p_decisions) <> 'array' THEN
    RAISE EXCEPTION 'Decisions must be a JSON array';
  END IF;
  IF jsonb_array_length(p_decisions) < 1 OR jsonb_array_length(p_decisions) > 50 THEN
    RAISE EXCEPTION 'Process between 1 and 50 selected records per decision call';
  END IF;

  SELECT * INTO v_batch
  FROM public.student_registration_batches b
  WHERE b.id = p_batch_id AND b.school_id = p_school_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Registration batch not found';
  END IF;
  IF v_batch.submitted_by = v_actor THEN
    RAISE EXCEPTION 'An Admin cannot approve or reject their own submission';
  END IF;

  FOR v_item IN SELECT value FROM jsonb_array_elements(p_decisions)
  LOOP
    v_total := v_total + 1;
    v_decision := upper(COALESCE(v_item->>'decision', ''));
    v_reason := NULLIF(btrim(v_item->>'reason'), '');

    IF v_decision NOT IN ('APPROVED', 'REJECTED') THEN
      RAISE EXCEPTION 'Decision must be APPROVED or REJECTED';
    END IF;
    IF v_decision = 'REJECTED' AND v_reason IS NULL THEN
      RAISE EXCEPTION 'A rejection reason is mandatory';
    END IF;

    SELECT * INTO v_request
    FROM public.student_registration_requests r
    WHERE r.id = (v_item->>'request_id')::uuid
      AND r.school_id = p_school_id
      AND r.current_batch_id = p_batch_id
    FOR UPDATE;

    IF NOT FOUND THEN
      RAISE EXCEPTION 'Selected request does not belong to this batch and school';
    END IF;

    IF v_request.status = v_decision THEN
      v_skipped := v_skipped + 1;
      CONTINUE;
    END IF;
    IF v_request.status <> 'PENDING' THEN
      RAISE EXCEPTION 'Conflicting decision already exists for request %', v_request.id;
    END IF;

    v_payload := v_request.payload;
    v_now_ms := floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint;

    IF v_decision = 'APPROVED' THEN
      v_fee_status := upper(COALESCE(NULLIF(v_payload->>'fee_status', ''), 'OUTSTANDING'));
      IF v_fee_status NOT IN ('CLEARED', 'OUTSTANDING') THEN
        RAISE EXCEPTION 'Invalid fee_status in student submission';
      END IF;

      v_access_status := upper(COALESCE(
        NULLIF(v_payload->>'access_status', ''),
        CASE
          WHEN COALESCE((v_payload->>'is_day_scholar')::boolean, false) = false
            THEN 'RESTRICTED_BOARDER'
          WHEN v_fee_status = 'OUTSTANDING' THEN 'RESTRICTED_FEES'
          ELSE 'APPROVED'
        END
      ));
      IF v_access_status NOT IN (
        'APPROVED', 'RESTRICTED_FEES', 'RESTRICTED_BOARDER', 'SUSPENDED', 'INACTIVE'
      ) THEN
        RAISE EXCEPTION 'Invalid access_status in student submission';
      END IF;

      v_grade_class := btrim(v_payload->>'grade_class');

      INSERT INTO public.students (
        school_id, id, student_number, name, first_name, last_name,
        photo_path, access_status, grade_class, class_name, stream,
        is_day_scholar, day_scholar_type, transport_route, gender,
        avatar_color_seed, homeroom_teacher, academic_year, qr_token,
        updated_at_ms, is_deleted, fee_status
      ) VALUES (
        p_school_id,
        v_request.student_id,
        v_request.student_number,
        btrim(v_payload->>'first_name') || ' ' || btrim(v_payload->>'last_name'),
        btrim(v_payload->>'first_name'),
        btrim(v_payload->>'last_name'),
        NULLIF(v_payload->>'photo_path', ''),
        v_access_status,
        v_grade_class,
        NULLIF(split_part(v_grade_class, '-', 1), ''),
        NULLIF(split_part(v_grade_class, '-', 2), ''),
        COALESCE((v_payload->>'is_day_scholar')::boolean, false),
        COALESCE(NULLIF(v_payload->>'day_scholar_type', ''), 'DAY_SCHOLAR_WALK'),
        COALESCE(v_payload->>'transport_route', ''),
        COALESCE(NULLIF(v_payload->>'gender', ''), 'Unspecified'),
        COALESCE((v_payload->>'avatar_color_seed')::bigint, 42),
        COALESCE(v_payload->>'homeroom_teacher', ''),
        COALESCE(v_payload->>'academic_year', ''),
        COALESCE(v_payload->>'qr_token', ''),
        v_now_ms,
        false,
        v_fee_status
      );

      INSERT INTO public.student_private (
        school_id, student_id, guardian_name, guardian_phone,
        emergency_contact, notes, updated_at_ms
      ) VALUES (
        p_school_id,
        v_request.student_id,
        NULLIF(v_payload->>'guardian_name', ''),
        NULLIF(v_payload->>'guardian_phone', ''),
        NULLIF(v_payload->>'emergency_contact', ''),
        NULLIF(v_payload->>'notes', ''),
        v_now_ms
      );

      UPDATE public.student_registration_requests
      SET status = 'APPROVED', rejection_reason = NULL, updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, reason, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'APPROVED', v_reason, v_payload
      );
      v_approved := v_approved + 1;
    ELSE
      UPDATE public.student_registration_requests
      SET status = 'REJECTED', rejection_reason = v_reason, updated_at = clock_timestamp()
      WHERE id = v_request.id;

      INSERT INTO public.student_registration_events (
        school_id, request_id, batch_id, actor_user_id,
        event_type, reason, payload_snapshot
      ) VALUES (
        p_school_id, v_request.id, p_batch_id, v_actor,
        'REJECTED', v_reason, v_payload
      );
      v_rejected := v_rejected + 1;
    END IF;
  END LOOP;

  SELECT count(*) INTO v_remaining
  FROM public.student_registration_requests r
  WHERE r.school_id = p_school_id
    AND r.current_batch_id = p_batch_id
    AND r.status = 'PENDING';

  UPDATE public.student_registration_batches
  SET status = CASE WHEN v_remaining = 0 THEN 'COMPLETE' ELSE 'IN_REVIEW' END
  WHERE id = p_batch_id AND school_id = p_school_id;

  RETURN jsonb_build_object(
    'batch_id', p_batch_id,
    'processed', v_total,
    'approved', v_approved,
    'rejected', v_rejected,
    'idempotent_skips', v_skipped,
    'remaining', v_remaining
  );
END;
$fn$;

REVOKE ALL ON FUNCTION public.scholink_submit_student_registration_batch(text, uuid, jsonb)
  FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.scholink_decide_student_registration_batch(text, uuid, jsonb)
  FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_submit_student_registration_batch(text, uuid, jsonb)
  TO authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_decide_student_registration_batch(text, uuid, jsonb)
  TO authenticated;

COMMENT ON TABLE public.student_registration_batches IS
  'One inbox task per Head Teacher registration batch; decisions remain per student request.';
COMMENT ON TABLE public.student_registration_requests IS
  'Current state and payload for one student registration; rejected records are resubmitted using the same request ID.';
COMMENT ON TABLE public.student_registration_events IS
  'Append-only submission, resubmission, approval and rejection history.';
