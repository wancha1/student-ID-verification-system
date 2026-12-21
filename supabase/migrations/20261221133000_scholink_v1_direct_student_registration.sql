-- Scholink V1: retire the student-registration approval workflow.
-- Admin and Head Teacher registrations become usable immediately.
-- Fees, access policy, signed-card verification, issuer proof-of-possession,
-- school membership checks, and append-only audit remain independent controls.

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
  -- Migration runners may not have an auth.uid(). Permit only the database
  -- migration owner to normalize legacy rows; API callers still require staff auth.
  IF v_actor IS NULL AND session_user IN ('postgres', 'supabase_admin') THEN
    NEW.registration_status := 'APPROVED';
    IF TG_OP = 'UPDATE' THEN
      NEW.created_by_user_id := OLD.created_by_user_id;
      NEW.created_by_role := OLD.created_by_role;
      NEW.registration_decided_by := OLD.registration_decided_by;
      NEW.registration_decided_at := OLD.registration_decided_at;
      NEW.registration_rejection_reason := OLD.registration_rejection_reason;
    END IF;
    RETURN NEW;
  END IF;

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
    NEW.registration_status := 'APPROVED';
    NEW.registration_decided_by := NULL;
    NEW.registration_decided_at := NULL;
    NEW.registration_rejection_reason := NULL;
    RETURN NEW;
  END IF;

  -- V1 has no pending/rejected registration state. Client-supplied attempts
  -- to restore the retired workflow are ignored. Creator attribution is immutable.
  NEW.registration_status := 'APPROVED';
  NEW.created_by_user_id := OLD.created_by_user_id;
  NEW.created_by_role := OLD.created_by_role;
  NEW.registration_decided_by := OLD.registration_decided_by;
  NEW.registration_decided_at := OLD.registration_decided_at;
  NEW.registration_rejection_reason := OLD.registration_rejection_reason;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.enforce_student_registration_workflow()
  FROM PUBLIC, anon, authenticated, service_role;

-- Existing pending/rejected rows are converted because V1 no longer has a
-- registration decision state. The existing AFTER trigger records the transition.
UPDATE public.students
SET registration_status = 'APPROVED',
    updated_at_ms = floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
WHERE registration_status <> 'APPROVED';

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
           (
             NEW.created_by_role = 'HEAD_TEACHER'
             AND private.is_active_staff(NEW.school_id, ARRAY['HEAD_TEACHER']::text[])
           )
           OR
           (
             NEW.created_by_role = 'ADMIN'
             AND private.is_active_staff(NEW.school_id, ARRAY['ADMIN']::text[])
           )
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

COMMENT ON FUNCTION private.guard_student_fee_status() IS
  'Permits only the normal OUTSTANDING default during direct Admin/Head Teacher registration; later fee changes still require finance permission.';

-- Replace the Head Teacher-only pending-registration RPC with a direct,
-- ownership-checked registration/edit RPC. It still cannot set fee/access status
-- or write arbitrary student_private records.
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
  v_status text;
  v_existing_owner uuid;
  v_existing_role text;
  v_existing_deleted boolean;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;

  IF NOT private.is_active_staff(p_school_id, ARRAY['HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Head Teacher may register or edit student records'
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
    grade_class, class_name, stream,
    is_day_scholar, day_scholar_type, transport_route, gender,
    avatar_color_seed, homeroom_teacher, academic_year, qr_token,
    updated_at_ms, is_deleted
  ) VALUES (
    p_school_id, v_student.id, btrim(v_student.student_number), btrim(v_student.name),
    COALESCE(v_student.first_name, ''), COALESCE(v_student.last_name, ''), v_student.photo_path,
    COALESCE(v_student.grade_class, ''),
    v_student.class_name, v_student.stream,
    COALESCE(v_student.is_day_scholar, false),
    v_student.day_scholar_type, v_student.transport_route, v_student.gender,
    v_student.avatar_color_seed, v_student.homeroom_teacher,
    v_student.academic_year, v_student.qr_token,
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
    AND students.is_deleted = false
  RETURNING registration_status INTO v_status;

  IF NOT FOUND THEN
    SELECT s.created_by_user_id, s.created_by_role, s.is_deleted
      INTO v_existing_owner, v_existing_role, v_existing_deleted
    FROM public.students s
    WHERE s.school_id = p_school_id AND s.id = v_student.id;

    IF NOT FOUND
       OR v_existing_owner IS DISTINCT FROM v_actor
       OR v_existing_role IS DISTINCT FROM 'HEAD_TEACHER'
       OR v_existing_deleted IS DISTINCT FROM false THEN
      RAISE EXCEPTION 'Student record is not owned by this Head Teacher or is deleted';
    END IF;
  END IF;

  INSERT INTO public.student_private (
    school_id, student_id, guardian_name, guardian_phone,
    emergency_contact, notes, updated_at_ms
  ) VALUES (
    p_school_id,
    v_student.id,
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
  'Direct Head Teacher registration/edit for owned student records; registration is immediately active while fee/access fields remain protected.';

-- Photos can be uploaded after the direct registration row exists. Keep the
-- school, role, creator, path and active-row checks; remove only the PENDING gate.
DROP POLICY IF EXISTS "head teachers upload own pending registration photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers update own pending registration photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers upload own registered student photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers update own registered student photos" ON storage.objects;

CREATE POLICY "head teachers upload own registered student photos"
  ON storage.objects
  FOR INSERT TO authenticated
  WITH CHECK (
    bucket_id = 'student-photos'
    AND private.is_active_staff(
      (storage.foldername(name))[1],
      ARRAY['HEAD_TEACHER']::text[]
    )
    AND (storage.foldername(name))[2] IS NOT NULL
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1
      FROM public.students s
      WHERE s.school_id = (storage.foldername(name))[1]
        AND s.id = (storage.foldername(name))[2]
        AND s.registration_status = 'APPROVED'
        AND s.created_by_user_id = (SELECT auth.uid())
        AND s.created_by_role = 'HEAD_TEACHER'
        AND s.is_deleted = false
    )
  );

CREATE POLICY "head teachers update own registered student photos"
  ON storage.objects
  FOR UPDATE TO authenticated
  USING (
    bucket_id = 'student-photos'
    AND private.is_active_staff(
      (storage.foldername(name))[1],
      ARRAY['HEAD_TEACHER']::text[]
    )
    AND (storage.foldername(name))[2] IS NOT NULL
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1
      FROM public.students s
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
    AND private.is_active_staff(
      (storage.foldername(name))[1],
      ARRAY['HEAD_TEACHER']::text[]
    )
    AND (storage.foldername(name))[2] IS NOT NULL
    AND array_length(storage.foldername(name), 1) = 2
    AND storage.filename(name) = 'photo.jpg'
    AND EXISTS (
      SELECT 1
      FROM public.students s
      WHERE s.school_id = (storage.foldername(name))[1]
        AND s.id = (storage.foldername(name))[2]
        AND s.registration_status = 'APPROVED'
        AND s.created_by_user_id = (SELECT auth.uid())
        AND s.created_by_role = 'HEAD_TEACHER'
        AND s.is_deleted = false
    )
  );

-- Remove the decision endpoint entirely; V1 has no approve/reject action.
DROP FUNCTION IF EXISTS public.scholink_decide_student_registration(text, text, text, text);

DROP INDEX IF EXISTS public.students_registration_review_idx;

COMMENT ON COLUMN public.students.registration_status IS
  'Legacy compatibility field. V1 forces every registered student to APPROVED; no registration approval workflow exists.';
COMMENT ON TABLE public.student_registration_events IS
  'Append-only historical registration audit. V1 registrations are immediately approved; prior event history is retained.';
