-- Server-authoritative meal rejection receipts and structured sync outcomes.
-- The legacy SECURITY INVOKER RPC remains available for compatibility with a
-- shared event-lock order; Android uses the receipt-aware RPC after rollout.

CREATE TABLE public.meal_sync_rejection_receipts (
  receipt_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  meal_event_id text NOT NULL,
  actor_user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  submitted_payload jsonb NOT NULL CHECK (jsonb_typeof(submitted_payload) = 'object'),
  payload_fingerprint text NOT NULL CHECK (payload_fingerprint ~ '^[0-9a-f]{32}$'),
  validation_code text NOT NULL,
  reason text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE (school_id, meal_event_id)
);

ALTER TABLE public.meal_sync_rejection_receipts ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.meal_sync_rejection_receipts FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.meal_sync_rejection_receipts TO authenticated;
CREATE POLICY meal_sync_rejection_receipts_leadership_read
  ON public.meal_sync_rejection_receipts FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

-- Keep the legacy meal RPC and any privileged insert path from creating a meal
-- after the event ID has been durably reserved by a rejection receipt.
CREATE OR REPLACE FUNCTION private.prevent_meal_insert_for_rejected_event()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
  -- Serialize legacy INSERTs with the receipt-aware RPC. The RPC takes this
  -- same tenant/event lock before creating a receipt. Without the shared lock,
  -- a legacy insert could pass the EXISTS check while a rejection receipt is
  -- still uncommitted, then commit a meal for the same event ID.
  PERFORM pg_advisory_xact_lock(
    hashtextextended('meal-event|' || NEW.school_id || '|' || NEW.id, 0)
  );

  IF EXISTS (
    SELECT 1 FROM public.meal_sync_rejection_receipts r
    WHERE r.school_id = NEW.school_id AND r.meal_event_id = NEW.id
  ) THEN
    RAISE EXCEPTION 'Meal event ID is reserved by a server rejection receipt'
      USING ERRCODE = '23505';
  END IF;
  RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION private.prevent_meal_insert_for_rejected_event() FROM PUBLIC, anon, authenticated;
CREATE TRIGGER meals_rejection_receipt_event_guard
  BEFORE INSERT ON public.meals
  FOR EACH ROW EXECUTE FUNCTION private.prevent_meal_insert_for_rejected_event();

CREATE OR REPLACE FUNCTION private.block_meal_rejection_receipt_mutation()
RETURNS trigger LANGUAGE plpgsql SET search_path = '' AS $$
BEGIN
  RAISE EXCEPTION 'Meal rejection receipts are append-only' USING ERRCODE = '42501';
END;
$$;
REVOKE ALL ON FUNCTION private.block_meal_rejection_receipt_mutation() FROM PUBLIC, anon, authenticated;
CREATE TRIGGER meal_sync_rejection_receipts_immutable
  BEFORE UPDATE OR DELETE ON public.meal_sync_rejection_receipts
  FOR EACH ROW EXECUTE FUNCTION private.block_meal_rejection_receipt_mutation();

-- This helper is intentionally not executable by API roles. It is called only
-- while the SECURITY DEFINER boundary below is executing as its owner.
CREATE OR REPLACE FUNCTION private.record_meal_sync_rejection(
  p_school_id text,
  p_meal_event_id text,
  p_actor_user_id uuid,
  p_payload jsonb,
  p_fingerprint text,
  p_validation_code text,
  p_reason text
)
RETURNS jsonb
LANGUAGE plpgsql
SET search_path = ''
AS $$
DECLARE
  v_receipt_id uuid;
  v_existing_payload jsonb;
BEGIN
  INSERT INTO public.meal_sync_rejection_receipts (
    school_id, meal_event_id, actor_user_id, submitted_payload,
    payload_fingerprint, validation_code, reason
  ) VALUES (
    p_school_id, p_meal_event_id, p_actor_user_id, p_payload,
    p_fingerprint, p_validation_code, p_reason
  )
  ON CONFLICT (school_id, meal_event_id) DO NOTHING
  RETURNING receipt_id INTO v_receipt_id;

  IF v_receipt_id IS NOT NULL THEN
    RETURN jsonb_build_object(
      'status', 'REJECTED_BY_SERVER', 'receipt_id', v_receipt_id, 'reason', p_reason
    );
  END IF;

  SELECT r.receipt_id, r.submitted_payload
    INTO v_receipt_id, v_existing_payload
  FROM public.meal_sync_rejection_receipts r
  WHERE r.school_id = p_school_id AND r.meal_event_id = p_meal_event_id;

  -- Compare canonical JSONB directly. The MD5 fingerprint is diagnostic only;
  -- it is not trusted as an authorization or idempotency proof.
  IF v_existing_payload = p_payload THEN
    RETURN jsonb_build_object(
      'status', 'REJECTED_BY_SERVER', 'receipt_id', v_receipt_id, 'reason', p_reason
    );
  END IF;

  RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
END;
$$;
REVOKE ALL ON FUNCTION private.record_meal_sync_rejection(text,text,uuid,jsonb,text,text,text)
  FROM PUBLIC, anon, authenticated;

-- Preserve the legacy RPC during client rollout, with the same lock order as
-- the receipt-aware endpoint. This prevents deadlocks between a valid legacy
-- submission (natural-key lock) and a receipt-aware submission (event lock).
CREATE OR REPLACE FUNCTION public.scholink_insert_meal_once(p_row jsonb)
RETURNS text
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = ''
AS $$
DECLARE
  v_school_id text;
  v_student_id text;
  v_meal_id text;
  v_meal_type text;
  v_meal_date date;
  v_existing_id text;
  v_inserted_id text;
  v_student_number text;
  v_student_name text;
  v_grade_class text;
  v_serving_station text;
  v_notes text;
  v_timestamp_ms bigint;
  v_status text;
BEGIN
  IF p_row IS NULL OR jsonb_typeof(p_row) <> 'object' THEN
    RAISE EXCEPTION 'A meal record is required';
  END IF;

  SELECT x.school_id, x.student_id, x.id, x.meal_type,
         NULLIF(x.meal_date, '')::date, x.status,
         NULLIF(btrim(x.serving_station), ''), coalesce(x.notes, ''),
         x.timestamp_ms
    INTO v_school_id, v_student_id, v_meal_id, v_meal_type,
         v_meal_date, v_status, v_serving_station, v_notes,
         v_timestamp_ms
  FROM jsonb_to_record(p_row) AS x(
    school_id text, student_id text, id text, meal_type text,
    meal_date text, status text, serving_station text, notes text,
    timestamp_ms bigint
  );

  IF v_school_id IS NULL OR v_student_id IS NULL OR v_meal_id IS NULL
     OR length(btrim(v_meal_id)) = 0 OR v_meal_date IS NULL
     OR v_meal_type IS NULL OR v_meal_type NOT IN ('LUNCH', 'DINNER') THEN
    RAISE EXCEPTION 'Meal record has invalid school, student, event ID, date, or meal type';
  END IF;
  IF v_meal_date > private.scholink_local_date() THEN
    RAISE EXCEPTION 'Future meal dates are not allowed';
  END IF;
  IF v_status IS DISTINCT FROM 'SERVED' THEN
    RAISE EXCEPTION 'Only completed meal servings can be synchronized';
  END IF;
  IF v_serving_station IS NULL OR v_timestamp_ms IS NULL THEN
    RAISE EXCEPTION 'Meal record is missing its serving station or timestamp';
  END IF;
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]) THEN
    RAISE EXCEPTION 'Only active school Meal Staff or Administrators can record meals'
      USING ERRCODE = '42501';
  END IF;

  -- Keep lock ordering identical to the receipt-aware RPC: event ID first,
  -- then natural serving key. The trigger below takes the event lock again
  -- re-entrantly before checking for a durable rejection receipt.
  PERFORM pg_advisory_xact_lock(
    hashtextextended('meal-event|' || v_school_id || '|' || v_meal_id, 0)
  );

  PERFORM pg_advisory_xact_lock(
    hashtextextended(
      v_school_id || '|' || v_student_id || '|' || v_meal_type || '|' || v_meal_date::text,
      0
    )
  );

  SELECT s.student_number, s.name, s.grade_class
    INTO v_student_number, v_student_name, v_grade_class
  FROM public.students s
  WHERE s.school_id = v_school_id
    AND s.id = v_student_id
    AND s.is_deleted = false;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Student does not exist, is deleted, or belongs to another school'
      USING ERRCODE = '23503';
  END IF;

  SELECT m.id INTO v_existing_id
  FROM public.meals m
  WHERE m.school_id = v_school_id
    AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type
    AND m.meal_date = v_meal_date::text
  LIMIT 1;

  IF FOUND THEN
    IF v_existing_id = v_meal_id THEN
      RETURN 'ALREADY_ACCEPTED';
    END IF;
    RETURN 'DUPLICATE_CONFLICT';
  END IF;

  IF NOT EXISTS (
    SELECT 1
    FROM public.meal_entitlements e
    WHERE e.school_id = v_school_id
      AND e.student_id = v_student_id
      AND e.meal_type = v_meal_type
      AND e.is_eligible = true
      AND e.effective_from <= v_meal_date
      AND (e.effective_until IS NULL OR e.effective_until >= v_meal_date)
  ) THEN
    RAISE EXCEPTION 'Student is not eligible for this meal on the selected date';
  END IF;

  INSERT INTO public.meals (
    school_id, id, student_id, student_number, student_name, grade_class,
    meal_type, meal_date, status, notes, serving_station, timestamp_ms
  )
  VALUES (
    v_school_id, v_meal_id, v_student_id, v_student_number, v_student_name,
    v_grade_class, v_meal_type, v_meal_date::text, 'SERVED', v_notes,
    v_serving_station, v_timestamp_ms
  )
  ON CONFLICT (school_id, student_id, meal_type, meal_date) DO NOTHING
  RETURNING id INTO v_inserted_id;

  IF v_inserted_id IS NOT NULL THEN
    RETURN 'INSERTED';
  END IF;

  SELECT m.id INTO v_existing_id
  FROM public.meals m
  WHERE m.school_id = v_school_id
    AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type
    AND m.meal_date = v_meal_date::text
  LIMIT 1;

  IF v_existing_id = v_meal_id THEN
    RETURN 'ALREADY_ACCEPTED';
  END IF;
  IF v_existing_id IS NOT NULL THEN
    RETURN 'DUPLICATE_CONFLICT';
  END IF;

  RAISE EXCEPTION 'Meal serving could not be persisted; retry safely';
END;
$$;


-- SECURITY DEFINER is used only after explicitly re-establishing the tenant,
-- staff-role, student, approval, entitlement, date and duplicate invariants.
CREATE OR REPLACE FUNCTION public.scholink_insert_meal_with_receipt(p_row jsonb)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
  v_actor uuid := auth.uid();
  v_school_id text := NULLIF(btrim(p_row->>'school_id'), '');
  v_student_id text := NULLIF(btrim(p_row->>'student_id'), '');
  v_meal_id text := NULLIF(btrim(p_row->>'id'), '');
  v_meal_type text := p_row->>'meal_type';
  v_meal_date date;
  v_existing_id text;
  v_existing_payload jsonb;
  v_inserted_id text;
  v_student_number text;
  v_student_name text;
  v_grade_class text;
  v_registration_status text;
  v_notes text := COALESCE(p_row->>'notes', '');
  v_serving_station text := NULLIF(btrim(p_row->>'serving_station'), '');
  v_timestamp_ms bigint;
  v_fingerprint text;
  v_reason text;
  v_code text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authenticated staff session required' USING ERRCODE = '42501';
  END IF;
  IF p_row IS NULL OR jsonb_typeof(p_row) <> 'object'
     OR v_school_id IS NULL OR v_meal_id IS NULL THEN
    RETURN jsonb_build_object('status', 'INVALID_REQUEST');
  END IF;
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]) THEN
    RAISE EXCEPTION 'Only active school Meal Staff or Administrators can record meals'
      USING ERRCODE = '42501';
  END IF;

  -- Serialize all submissions for the same tenant-scoped event ID before
  -- checking receipts or inserting a meal. Without this lock, concurrent
  -- requests with the same event ID could race: one could create a rejection
  -- receipt while the other inserts an accepted meal (or vice versa).
  PERFORM pg_advisory_xact_lock(
    hashtextextended('meal-event|' || v_school_id || '|' || v_meal_id, 0)
  );

  v_fingerprint := md5(p_row::text);

  -- Exact invalid-event replay returns its original server receipt. Reusing an
  -- event ID with altered payload is a conflict and never overwrites evidence.
  SELECT r.receipt_id, r.submitted_payload INTO v_existing_id, v_existing_payload
  FROM public.meal_sync_rejection_receipts r
  WHERE r.school_id = v_school_id AND r.meal_event_id = v_meal_id;
  IF FOUND THEN
    IF v_existing_payload = p_row THEN
      RETURN jsonb_build_object(
        'status', 'REJECTED_BY_SERVER', 'receipt_id', v_existing_id::uuid,
        'reason', (SELECT r.reason FROM public.meal_sync_rejection_receipts r
                   WHERE r.school_id = v_school_id AND r.meal_event_id = v_meal_id)
      );
    END IF;
    RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
  END IF;

  -- An accepted event ID is also reserved permanently. Check it before any
  -- validation branch can create a rejection receipt for the same ID. This
  -- prevents one event from existing simultaneously as both a meal and a
  -- rejection receipt when a later retry reuses its ID with malformed data.
  IF EXISTS (
    SELECT 1 FROM public.meals m
    WHERE m.school_id = v_school_id AND m.id = v_meal_id
  ) THEN
    IF EXISTS (
      SELECT 1 FROM public.meals m
      WHERE m.school_id = v_school_id AND m.id = v_meal_id
        AND m.student_id = v_student_id
        AND m.meal_type = v_meal_type
        AND m.meal_date = p_row->>'meal_date'
        AND m.status = COALESCE(p_row->>'status', '')
        AND m.notes = COALESCE(p_row->>'notes', '')
        AND m.serving_station IS NOT DISTINCT FROM NULLIF(btrim(p_row->>'serving_station'), '')
        AND m.timestamp_ms::text = COALESCE(p_row->>'timestamp_ms', '')
    ) THEN
      RETURN jsonb_build_object('status', 'ALREADY_ACCEPTED');
    END IF;
    RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
  END IF;
  v_fingerprint := md5(p_row::text);

  IF v_student_id IS NULL OR v_meal_type IS NULL OR v_meal_type NOT IN ('LUNCH','DINNER') THEN
    v_code := 'INVALID_MEAL_FIELDS';
    v_reason := 'Meal record is missing a student or has an unsupported meal type.';
  ELSIF COALESCE(p_row->>'status','') <> 'SERVED' THEN
    v_code := 'MEAL_NOT_COMPLETED';
    v_reason := 'Only completed meal servings can be synchronized.';
  ELSIF v_serving_station IS NULL OR NULLIF(p_row->>'timestamp_ms','') IS NULL THEN
    v_code := 'MISSING_SERVING_METADATA';
    v_reason := 'Meal record is missing its serving station or timestamp.';
  ELSE
    BEGIN
      v_meal_date := NULLIF(p_row->>'meal_date','')::date;
      v_timestamp_ms := (p_row->>'timestamp_ms')::bigint;
    EXCEPTION WHEN invalid_datetime_format OR datetime_field_overflow
      OR invalid_text_representation OR numeric_value_out_of_range THEN
      v_code := 'INVALID_DATE_OR_TIMESTAMP';
      v_reason := 'Meal date or timestamp is invalid.';
    END;
  END IF;

  IF v_reason IS NULL AND v_meal_date IS NULL THEN
    v_code := 'INVALID_MEAL_DATE';
    v_reason := 'Meal date is required.';
  END IF;
  IF v_reason IS NULL AND v_meal_date > private.scholink_local_date() THEN
    v_code := 'FUTURE_MEAL_DATE';
    v_reason := 'Future meal dates are not allowed.';
  END IF;

  IF v_reason IS NOT NULL THEN
    RETURN private.record_meal_sync_rejection(
      v_school_id, v_meal_id, v_actor, p_row, v_fingerprint, v_code, v_reason
    );
  END IF;

  -- Lock the canonical student row while checking school ownership and approval.
  SELECT s.student_number, s.name, s.grade_class, s.registration_status
    INTO v_student_number, v_student_name, v_grade_class, v_registration_status
  FROM public.students s
  WHERE s.school_id = v_school_id AND s.id = v_student_id AND s.is_deleted = false
  FOR SHARE;

  IF NOT FOUND THEN
    RETURN private.record_meal_sync_rejection(
      v_school_id, v_meal_id, v_actor, p_row, v_fingerprint,
      'STUDENT_NOT_FOUND', 'Student does not exist, is deleted, or belongs to another school.'
    );
  END IF;
  IF v_registration_status IS DISTINCT FROM 'APPROVED' THEN
    RETURN private.record_meal_sync_rejection(
      v_school_id, v_meal_id, v_actor, p_row, v_fingerprint,
      'STUDENT_NOT_APPROVED', 'Student registration must be approved before meal service.'
    );
  END IF;

  PERFORM pg_advisory_xact_lock(
    hashtextextended(v_school_id || '|' || v_student_id || '|' || v_meal_type || '|' || v_meal_date::text, 0)
  );

  SELECT m.id INTO v_existing_id
  FROM public.meals m
  WHERE m.school_id = v_school_id AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type AND m.meal_date = v_meal_date::text
  LIMIT 1;
  IF FOUND THEN
    IF v_existing_id = v_meal_id THEN
      RETURN jsonb_build_object('status', 'ALREADY_ACCEPTED');
    END IF;
    RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM public.meal_entitlements e
    WHERE e.school_id = v_school_id AND e.student_id = v_student_id
      AND e.meal_type = v_meal_type AND e.is_eligible = true
      AND e.effective_from <= v_meal_date
      AND (e.effective_until IS NULL OR e.effective_until >= v_meal_date)
  ) THEN
    RETURN private.record_meal_sync_rejection(
      v_school_id, v_meal_id, v_actor, p_row, v_fingerprint,
      'MEAL_NOT_ELIGIBLE', 'Student is not eligible for this meal on the selected date.'
    );
  END IF;

  INSERT INTO public.meals (
    school_id, id, student_id, student_number, student_name, grade_class,
    meal_type, meal_date, status, notes, serving_station, timestamp_ms
  ) VALUES (
    v_school_id, v_meal_id, v_student_id, v_student_number, v_student_name, v_grade_class,
    v_meal_type, v_meal_date::text, 'SERVED', v_notes, v_serving_station, v_timestamp_ms
  )
  -- Catch both the event primary key and natural serving-key uniqueness. A
  -- client reusing an accepted event ID for another serving is a conflict,
  -- not an uncaught unique-violation/transport failure.
  ON CONFLICT DO NOTHING
  RETURNING id INTO v_inserted_id;

  IF v_inserted_id IS NOT NULL THEN
    RETURN jsonb_build_object('status', 'INSERTED');
  END IF;

  -- Resolve the event-ID collision first. Same event and same natural serving
  -- key is an idempotent replay; same event ID with different meal identity is
  -- a terminal conflict.
  IF EXISTS (
    SELECT 1 FROM public.meals m
    WHERE m.school_id = v_school_id AND m.id = v_meal_id
      AND m.student_id = v_student_id AND m.meal_type = v_meal_type
      AND m.meal_date = v_meal_date::text
  ) THEN
    RETURN jsonb_build_object('status', 'ALREADY_ACCEPTED');
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.meals m
    WHERE m.school_id = v_school_id AND m.id = v_meal_id
  ) THEN
    RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
  END IF;

  SELECT m.id INTO v_existing_id FROM public.meals m
  WHERE m.school_id = v_school_id AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type AND m.meal_date = v_meal_date::text LIMIT 1;
  IF v_existing_id IS NOT NULL THEN
    RETURN jsonb_build_object('status', 'DUPLICATE_CONFLICT');
  END IF;
  RAISE EXCEPTION 'Meal serving could not be persisted; retry safely';
END;
$$;
REVOKE ALL ON FUNCTION public.scholink_insert_meal_with_receipt(jsonb) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_insert_meal_with_receipt(jsonb) TO authenticated;

COMMENT ON FUNCTION public.scholink_insert_meal_with_receipt(jsonb) IS
  'Structured meal sync outcome. Only definitive business validation failures create immutable server-side rejection receipts.';
