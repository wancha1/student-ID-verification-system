-- Scholink V1: remove the student-registration approval workflow.
-- Active Admins and Head Teachers may register students directly. Role checks,
-- finance boundaries, private-profile RPC writes and append-only audit remain.
-- The registration_status column is retained only for compatibility.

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
    RAISE EXCEPTION 'Only active Admin or Head Teacher staff may register or edit student records'
      USING ERRCODE = '42501';
  END IF;

  IF TG_OP = 'INSERT' THEN
    NEW.created_by_user_id := v_actor;
    NEW.created_by_role := v_role;
  ELSE
    NEW.created_by_user_id := OLD.created_by_user_id;
    NEW.created_by_role := OLD.created_by_role;
  END IF;

  -- V1 has no pending/rejected registration state. Never trust client-supplied
  -- workflow fields; all newly saved or edited registrations are active.
  NEW.registration_status := 'APPROVED';
  NEW.registration_decided_by := NULL;
  NEW.registration_decided_at := NULL;
  NEW.registration_rejection_reason := NULL;
  RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION private.guard_student_fee_status()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.fee_status <> 'CLEARED'
       AND NOT private.has_finance_access(NEW.school_id)
       AND NOT (
         NEW.fee_status = 'OUTSTANDING'
         AND NEW.created_by_user_id = auth.uid()
         AND NEW.registration_status = 'APPROVED'
         AND (
           (NEW.created_by_role = 'HEAD_TEACHER'
             AND private.is_active_staff(NEW.school_id, ARRAY['HEAD_TEACHER']::text[]))
           OR
           (NEW.created_by_role = 'ADMIN'
             AND private.is_active_staff(NEW.school_id, ARRAY['ADMIN']::text[]))
         )
       ) THEN
      RAISE EXCEPTION 'Explicit finance permission is required to set a non-cleared fee status';
    END IF;
  ELSIF NEW.fee_status IS DISTINCT FROM OLD.fee_status
        AND NOT private.has_finance_access(NEW.school_id) THEN
    RAISE EXCEPTION 'Explicit finance permission is required to change fee status';
  END IF;
  RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION private.audit_student_registration_change()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_role text;
  v_event text := 'APPROVED';
  v_reason text;
BEGIN
  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = NEW.school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

  IF TG_OP = 'INSERT' THEN
    v_reason := 'V1 direct student registration; approval workflow disabled';
  ELSIF NEW.registration_status IS DISTINCT FROM OLD.registration_status THEN
    v_reason := 'V1 registration workflow retired; legacy registration status normalized';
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

-- The Head Teacher RPC remains narrowly scoped: it writes only the student
-- profile and private details, never finance or role fields.
CREATE OR REPLACE FUNCTION private.scholink_submit_head_teacher_registration_impl(
  p_school_id text,
  p_student jsonb,
  p_private jsonb
)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_student public.students;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Head Teacher may submit a registration'
      USING ERRCODE = '42501';
  END IF;
  IF jsonb_typeof(p_student) IS DISTINCT FROM 'object'
     OR jsonb_typeof(p_private) IS DISTINCT FROM 'object' THEN
    RAISE EXCEPTION 'Student and private profile payloads must be JSON objects';
  END IF;

  v_student := jsonb_populate_record(NULL::public.students, p_student);
  IF v_student.id IS NULL OR length(btrim(v_student.id)) = 0
     OR v_student.student_number IS NULL OR length(btrim(v_student.student_number)) = 0
     OR v_student.name IS NULL OR length(btrim(v_student.name)) = 0 THEN
    RAISE EXCEPTION 'Student ID, student number and name are required';
  END IF;
  IF v_student.photo_path IS NOT NULL
     AND v_student.photo_path <> (p_school_id || '/' || v_student.id || '/photo.jpg') THEN
    RAISE EXCEPTION 'Student photo path is not valid for this school and student';
  END IF;

  INSERT INTO public.students (
    school_id, id, student_number, name, first_name, last_name, photo_path,
    grade_class, class_name, stream, is_day_scholar, day_scholar_type,
    transport_route, gender, avatar_color_seed, homeroom_teacher,
    academic_year, qr_token, updated_at_ms, is_deleted
  ) VALUES (
    p_school_id, v_student.id, btrim(v_student.student_number), btrim(v_student.name),
    COALESCE(v_student.first_name, ''), COALESCE(v_student.last_name, ''), v_student.photo_path,
    COALESCE(v_student.grade_class, ''), v_student.class_name, v_student.stream,
    COALESCE(v_student.is_day_scholar, false), v_student.day_scholar_type,
    v_student.transport_route, v_student.gender, v_student.avatar_color_seed,
    v_student.homeroom_teacher, v_student.academic_year, v_student.qr_token,
    COALESCE(v_student.updated_at_ms, floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint),
    false
  )
  ON CONFLICT (school_id, id) DO UPDATE SET
    student_number = EXCLUDED.student_number,
    name = EXCLUDED.name,
    first_name = EXCLUDED.first_name,
    last_name = EXCLUDED.last_name,
    photo_path = COALESCE(EXCLUDED.photo_path, students.photo_path),
    grade_class = EXCLUDED.grade_class,
    class_name = EXCLUDED.class_name,
    stream = EXCLUDED.stream,
    is_day_scholar = EXCLUDED.is_day_scholar,
    day_scholar_type = EXCLUDED.day_scholar_type,
    transport_route = EXCLUDED.transport_route,
    gender = EXCLUDED.gender,
    avatar_color_seed = EXCLUDED.avatar_color_seed,
    homeroom_teacher = EXCLUDED.homeroom_teacher,
    academic_year = EXCLUDED.academic_year,
    qr_token = EXCLUDED.qr_token,
    updated_at_ms = EXCLUDED.updated_at_ms
  WHERE students.created_by_user_id = v_actor
    AND students.created_by_role = 'HEAD_TEACHER'
    AND students.is_deleted = false;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Student record is not owned by this active Head Teacher';
  END IF;

  INSERT INTO public.student_private (
    school_id, student_id, guardian_name, guardian_phone,
    emergency_contact, notes, updated_at_ms
  ) VALUES (
    p_school_id, v_student.id,
    NULLIF(btrim(p_private->>'guardian_name'), ''),
    NULLIF(btrim(p_private->>'guardian_phone'), ''),
    NULLIF(btrim(p_private->>'emergency_contact'), ''),
    NULLIF(btrim(p_private->>'notes'), ''),
    COALESCE(
      NULLIF(p_private->>'updated_at_ms', '')::bigint,
      v_student.updated_at_ms,
      floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
    )
  )
  ON CONFLICT (school_id, student_id) DO UPDATE SET
    guardian_name = EXCLUDED.guardian_name,
    guardian_phone = EXCLUDED.guardian_phone,
    emergency_contact = EXCLUDED.emergency_contact,
    notes = EXCLUDED.notes,
    updated_at_ms = EXCLUDED.updated_at_ms;

  RETURN 'APPROVED';
END;
$function$;

COMMENT ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb) IS
  'V1 direct Head Teacher registration; requires active membership and writes private profile through a narrow transaction.';

-- Head Teacher photo policies now attach to the immediately active record.
DROP POLICY IF EXISTS "head teachers upload own pending registration photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers update own pending registration photos" ON storage.objects;

CREATE POLICY "head teachers upload own student photos"
  ON storage.objects FOR INSERT TO authenticated
  WITH CHECK (
    bucket_id = 'student-photos'
    AND private.is_active_staff((storage.foldername(name))[1], ARRAY['HEAD_TEACHER']::text[])
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1 FROM public.students s
      WHERE s.school_id = (storage.foldername(name))[1]
        AND s.id = (storage.foldername(name))[2]
        AND s.registration_status = 'APPROVED'
        AND s.created_by_user_id = (SELECT auth.uid())
        AND s.created_by_role = 'HEAD_TEACHER'
        AND s.is_deleted = false
    )
  );

CREATE POLICY "head teachers update own student photos"
  ON storage.objects FOR UPDATE TO authenticated
  USING (
    bucket_id = 'student-photos'
    AND private.is_active_staff((storage.foldername(name))[1], ARRAY['HEAD_TEACHER']::text[])
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1 FROM public.students s
      WHERE s.school_id = (storage.foldername(name))[1]
        AND s.id = (storage.foldername(name))[2]
        AND s.registration_status = 'APPROVED'
        AND s.created_by_user_id = (SELECT auth.uid())
        AND s.created_by_role = 'HEAD_TEACHER'
        AND s.is_deleted = false
    )
  )
  WITH CHECK (
    bucket_id = 'student-photos'
    AND private.is_active_staff((storage.foldername(name))[1], ARRAY['HEAD_TEACHER']::text[])
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1 FROM public.students s
      WHERE s.school_id = (storage.foldername(name))[1]
        AND s.id = (storage.foldername(name))[2]
        AND s.registration_status = 'APPROVED'
        AND s.created_by_user_id = (SELECT auth.uid())
        AND s.created_by_role = 'HEAD_TEACHER'
        AND s.is_deleted = false
    )
  );

-- Approval is no longer a V1 capability. Keep the legacy RPC present for
-- compatibility, with no client-executable grants.
REVOKE ALL ON FUNCTION public.scholink_decide_student_registration(text, text, text, text)
  FROM PUBLIC, anon, authenticated, service_role;

-- These triggers enforced the retired approval state at card, meal and gate
-- write time. Role, card-signature, active-card and audit checks remain intact.
DROP TRIGGER IF EXISTS require_approved_student_for_card ON public.cards;
DROP TRIGGER IF EXISTS require_approved_student_for_meal ON public.meals;
DROP TRIGGER IF EXISTS prevent_admission_of_unapproved_student ON public.gate_logs;

-- Normalize legacy PENDING/REJECTED rows so no existing student remains blocked
-- by a workflow that V1 no longer supports. The trigger records an audit event.
UPDATE public.students
SET registration_status = 'APPROVED',
    registration_decided_by = NULL,
    registration_decided_at = NULL,
    registration_rejection_reason = NULL
WHERE registration_status IS DISTINCT FROM 'APPROVED';
