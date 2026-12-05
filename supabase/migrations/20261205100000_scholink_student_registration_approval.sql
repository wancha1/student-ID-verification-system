-- Scholink: role-aware student registration approval.
-- Existing roster rows are treated as approved to preserve the current pilot roster.
-- New Head Teacher registrations require an Admin decision; Admin registrations
-- are approved immediately. Approval is independent of fees/access status.

ALTER TABLE public.students
  ADD COLUMN IF NOT EXISTS registration_status text NOT NULL DEFAULT 'APPROVED'
    CHECK (registration_status IN ('PENDING', 'APPROVED', 'REJECTED')),
  ADD COLUMN IF NOT EXISTS created_by_user_id uuid REFERENCES auth.users(id) ON DELETE RESTRICT,
  ADD COLUMN IF NOT EXISTS created_by_role text
    CHECK (created_by_role IN ('ADMIN', 'HEAD_TEACHER')),
  ADD COLUMN IF NOT EXISTS registration_decided_by uuid REFERENCES auth.users(id) ON DELETE RESTRICT,
  ADD COLUMN IF NOT EXISTS registration_decided_at timestamptz,
  ADD COLUMN IF NOT EXISTS registration_rejection_reason text;

CREATE INDEX IF NOT EXISTS students_registration_review_idx
  ON public.students (school_id, registration_status, created_at DESC);

CREATE TABLE IF NOT EXISTS public.student_registration_events (
  event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  student_id text NOT NULL,
  student_number text NOT NULL,
  event_type text NOT NULL CHECK (event_type IN ('SUBMITTED', 'APPROVED', 'REJECTED')),
  actor_user_id uuid REFERENCES auth.users(id) ON DELETE RESTRICT,
  actor_role text CHECK (actor_role IN ('ADMIN', 'HEAD_TEACHER')),
  occurred_at timestamptz NOT NULL DEFAULT now(),
  reason text,
  FOREIGN KEY (school_id, student_id)
    REFERENCES public.students(school_id, id) ON DELETE RESTRICT
);

CREATE INDEX IF NOT EXISTS student_registration_events_school_time_idx
  ON public.student_registration_events (school_id, occurred_at DESC);

ALTER TABLE public.student_registration_events ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.student_registration_events FROM PUBLIC, anon, authenticated, service_role;
GRANT SELECT ON public.student_registration_events TO authenticated;

CREATE POLICY student_registration_events_leadership_read
  ON public.student_registration_events
  FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

CREATE OR REPLACE FUNCTION private.reject_student_registration_event_mutation()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
  RAISE EXCEPTION 'Student registration events are append-only';
END;
$function$;

REVOKE ALL ON FUNCTION private.reject_student_registration_event_mutation()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS student_registration_events_append_only
  ON public.student_registration_events;
CREATE TRIGGER student_registration_events_append_only
  BEFORE UPDATE OR DELETE ON public.student_registration_events
  FOR EACH ROW EXECUTE FUNCTION private.reject_student_registration_event_mutation();

CREATE OR REPLACE FUNCTION private.enforce_student_registration_workflow()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_role text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authenticated staff identity is required' USING ERRCODE = '28000';
  END IF;

  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = NEW.school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

  IF v_role IS NULL OR v_role NOT IN ('ADMIN', 'HEAD_TEACHER') THEN
    RAISE EXCEPTION 'Only Admin or Head Teacher may register or edit student records'
      USING ERRCODE = '42501';
  END IF;

  IF TG_OP = 'INSERT' THEN
    NEW.created_by_user_id := v_actor;
    NEW.created_by_role := v_role;
    NEW.registration_decided_by := CASE WHEN v_role = 'ADMIN' THEN v_actor ELSE NULL END;
    NEW.registration_decided_at := CASE WHEN v_role = 'ADMIN' THEN now() ELSE NULL END;
    NEW.registration_rejection_reason := NULL;
    NEW.registration_status := CASE WHEN v_role = 'ADMIN' THEN 'APPROVED' ELSE 'PENDING' END;
    RETURN NEW;
  END IF;

  -- Head Teacher edits are allowed, but cannot alter registration approval.
  IF v_role = 'HEAD_TEACHER' THEN
    NEW.registration_status := OLD.registration_status;
    NEW.created_by_user_id := OLD.created_by_user_id;
    NEW.created_by_role := OLD.created_by_role;
    NEW.registration_decided_by := OLD.registration_decided_by;
    NEW.registration_decided_at := OLD.registration_decided_at;
    NEW.registration_rejection_reason := OLD.registration_rejection_reason;
  ELSE
    -- Admin may make a decision only through the approval RPC. Ordinary edits
    -- cannot silently reset an existing decision.
    IF NEW.registration_status IS DISTINCT FROM OLD.registration_status
       AND current_setting('scholink.registration_decision', true) IS DISTINCT FROM 'approved_rpc' THEN
      RAISE EXCEPTION 'Use the student registration approval action to change approval status';
    END IF;
    NEW.created_by_user_id := OLD.created_by_user_id;
    NEW.created_by_role := OLD.created_by_role;
  END IF;

  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.enforce_student_registration_workflow()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS enforce_student_registration_workflow ON public.students;
CREATE TRIGGER enforce_student_registration_workflow
  BEFORE INSERT OR UPDATE ON public.students
  FOR EACH ROW EXECUTE FUNCTION private.enforce_student_registration_workflow();

CREATE OR REPLACE FUNCTION private.audit_student_registration_change()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_role text;
  v_event text;
  v_reason text;
BEGIN
  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = NEW.school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

  IF TG_OP = 'INSERT' THEN
    v_event := 'SUBMITTED';
    IF NEW.registration_status = 'APPROVED' THEN
      v_event := 'APPROVED';
    END IF;
  ELSIF NEW.registration_status IS DISTINCT FROM OLD.registration_status THEN
    v_event := NEW.registration_status;
    v_event := CASE v_event WHEN 'APPROVED' THEN 'APPROVED' ELSE 'REJECTED' END;
    v_reason := NEW.registration_rejection_reason;
  ELSE
    RETURN NEW;
  END IF;

  INSERT INTO public.student_registration_events (
    school_id, student_id, student_number, event_type,
    actor_user_id, actor_role, reason
  ) VALUES (
    NEW.school_id, NEW.id, NEW.student_number, v_event,
    v_actor, v_role, v_reason
  );
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.audit_student_registration_change()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS audit_student_registration_change ON public.students;
CREATE TRIGGER audit_student_registration_change
  AFTER INSERT OR UPDATE OF registration_status ON public.students
  FOR EACH ROW EXECUTE FUNCTION private.audit_student_registration_change();

DROP POLICY IF EXISTS "admins can insert students" ON public.students;
CREATE POLICY "leadership can submit student registrations"
  ON public.students FOR INSERT TO authenticated
  WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

DROP POLICY IF EXISTS "admins can update students" ON public.students;
CREATE POLICY "leadership can update student profiles"
  ON public.students FOR UPDATE TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]))
  WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

CREATE OR REPLACE FUNCTION public.scholink_decide_student_registration(
  p_school_id text,
  p_student_id text,
  p_decision text,
  p_reason text DEFAULT NULL
)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_student_status text;
  v_student_number text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF p_decision NOT IN ('APPROVE', 'REJECT') THEN
    RAISE EXCEPTION 'Decision must be APPROVE or REJECT';
  END IF;
  IF p_decision = 'REJECT' AND length(btrim(coalesce(p_reason, ''))) < 10 THEN
    RAISE EXCEPTION 'A rejection reason of at least 10 characters is required';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'Only an active school Admin may decide student registrations'
      USING ERRCODE = '42501';
  END IF;

  SELECT s.registration_status, s.student_number
    INTO v_student_status, v_student_number
  FROM public.students s
  WHERE s.school_id = p_school_id AND s.id = p_student_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Student registration not found';
  END IF;
  IF v_student_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Only pending registrations can be decided';
  END IF;

  PERFORM set_config('scholink.registration_decision', 'approved_rpc', true);
  UPDATE public.students
  SET registration_status = CASE WHEN p_decision = 'APPROVE' THEN 'APPROVED' ELSE 'REJECTED' END,
      registration_decided_by = v_actor,
      registration_decided_at = now(),
      registration_rejection_reason = CASE
        WHEN p_decision = 'REJECT' THEN btrim(p_reason) ELSE NULL END,
      updated_at_ms = floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
  WHERE school_id = p_school_id AND id = p_student_id;

  RETURN CASE WHEN p_decision = 'APPROVE' THEN 'APPROVED' ELSE 'REJECTED' END;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_decide_student_registration(text, text, text, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_decide_student_registration(text, text, text, text)
  TO authenticated;

-- A pending/rejected registration cannot be issued an active card.
CREATE OR REPLACE FUNCTION private.require_approved_student_for_card()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_status text;
BEGIN
  SELECT s.registration_status INTO v_status
  FROM public.students s
  WHERE s.school_id = NEW.school_id AND s.id = NEW.student_id;

  IF v_status IS DISTINCT FROM 'APPROVED' THEN
    RAISE EXCEPTION 'A student registration must be approved before card issuance'
      USING ERRCODE = '42501';
  END IF;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.require_approved_student_for_card()
  FROM PUBLIC, anon, authenticated, service_role;
DROP TRIGGER IF EXISTS require_approved_student_for_card ON public.cards;
CREATE TRIGGER require_approved_student_for_card
  BEFORE INSERT OR UPDATE OF status, student_id ON public.cards
  FOR EACH ROW WHEN (NEW.status = 'ACTIVE')
  EXECUTE FUNCTION private.require_approved_student_for_card();

-- Block meal records for unapproved students at the database boundary.
CREATE OR REPLACE FUNCTION private.require_approved_student_for_meal()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_status text;
BEGIN
  SELECT s.registration_status INTO v_status
  FROM public.students s
  WHERE s.school_id = NEW.school_id AND s.id = NEW.student_id;

  IF v_status IS DISTINCT FROM 'APPROVED' THEN
    RAISE EXCEPTION 'A student registration must be approved before meal service'
      USING ERRCODE = '42501';
  END IF;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.require_approved_student_for_meal()
  FROM PUBLIC, anon, authenticated, service_role;
DROP TRIGGER IF EXISTS require_approved_student_for_meal ON public.meals;
CREATE TRIGGER require_approved_student_for_meal
  BEFORE INSERT ON public.meals
  FOR EACH ROW EXECUTE FUNCTION private.require_approved_student_for_meal();

-- Invalid/unknown QR scans remain loggable. If the scan identifies a roster
-- student, however, a pending/rejected student cannot be recorded as admitted.
CREATE OR REPLACE FUNCTION private.prevent_admission_of_unapproved_student()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_status text;
  v_student_id text := to_jsonb(NEW)->>'student_id';
  v_student_number text := to_jsonb(NEW)->>'student_number';
BEGIN
  IF NEW.decision IN ('ALLOW', 'ALLOWED', 'APPROVED', 'GRANTED') THEN
    SELECT s.registration_status INTO v_status
    FROM public.students s
    WHERE s.school_id = NEW.school_id
      AND (
        (v_student_id IS NOT NULL AND s.id = v_student_id)
        OR (v_student_id IS NULL AND s.student_number = v_student_number)
      )
      AND s.is_deleted = false
    LIMIT 1;

    IF v_status IS DISTINCT FROM 'APPROVED' THEN
      RAISE EXCEPTION 'A student registration must be approved before gate admission'
        USING ERRCODE = '42501';
    END IF;
  END IF;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.prevent_admission_of_unapproved_student()
  FROM PUBLIC, anon, authenticated, service_role;
DROP TRIGGER IF EXISTS prevent_admission_of_unapproved_student ON public.gate_logs;
CREATE TRIGGER prevent_admission_of_unapproved_student
  BEFORE INSERT ON public.gate_logs
  FOR EACH ROW EXECUTE FUNCTION private.prevent_admission_of_unapproved_student();

COMMENT ON COLUMN public.students.registration_status IS
  'Independent of fee/access status: PENDING registrations cannot receive active cards or gate/meal admission.';
COMMENT ON TABLE public.student_registration_events IS
  'Append-only audit trail for new student registration submission and Admin decisions.';
