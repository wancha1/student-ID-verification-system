-- Keep the finance permission helper available on fresh canonical installs as
-- well as existing staging databases that already have the column/function.
ALTER TABLE public.staff_memberships
  ADD COLUMN IF NOT EXISTS has_finance_access boolean NOT NULL DEFAULT false;

CREATE OR REPLACE FUNCTION private.has_finance_access(p_school_id text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $function$
  SELECT EXISTS (
    SELECT 1
    FROM public.staff_memberships m
    WHERE m.school_id = p_school_id
      AND m.user_id = auth.uid()
      AND m.role = 'ADMIN'
      AND m.is_active = true
      AND m.has_finance_access = true
  );
$function$;

REVOKE ALL ON FUNCTION private.has_finance_access(text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION private.has_finance_access(text) TO authenticated, service_role;

-- Preserve the normal outstanding-fee default for new registrations while
-- keeping fee-status changes restricted to finance-authorized staff.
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
         AND (
           (
             NEW.created_by_role = 'HEAD_TEACHER'
             AND NEW.registration_status = 'PENDING'
             AND private.is_active_staff(NEW.school_id, ARRAY['HEAD_TEACHER']::text[])
           )
           OR
           (
             NEW.created_by_role = 'ADMIN'
             AND NEW.registration_status = 'APPROVED'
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

-- The registration workflow trigger must populate created_by_user_id,
-- created_by_role and registration_status before the fee-status guard runs.
DROP TRIGGER IF EXISTS enforce_student_fee_status_permission ON public.students;
DROP TRIGGER IF EXISTS zz_enforce_student_fee_status_permission ON public.students;
CREATE TRIGGER zz_enforce_student_fee_status_permission
  BEFORE INSERT OR UPDATE OF fee_status
  ON public.students
  FOR EACH ROW
  EXECUTE FUNCTION private.guard_student_fee_status();

COMMENT ON TRIGGER zz_enforce_student_fee_status_permission ON public.students IS
  'Allows only the normal OUTSTANDING default on an Admin/Head Teacher registration; fee-status changes still require finance permission.';

-- Head Teachers submit through the ownership-checked private RPC only.
DROP POLICY IF EXISTS "leadership can submit student registrations" ON public.students;
DROP POLICY IF EXISTS "leadership can update student profiles" ON public.students;
DROP POLICY IF EXISTS "administrators can submit student registrations" ON public.students;
DROP POLICY IF EXISTS "administrators can update student profiles" ON public.students;

CREATE POLICY "administrators can submit student registrations"
  ON public.students
  FOR INSERT TO authenticated
  WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));

CREATE POLICY "administrators can update student profiles"
  ON public.students
  FOR UPDATE TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]))
  WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));

-- Rebuild the narrow Head Teacher RPC so the caller cannot set finance or
-- access-control status fields. Database defaults remain OUTSTANDING and
-- RESTRICTED_FEES; fee and access status are not included in UPDATE either.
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
  WHERE students.registration_status = 'PENDING'
    AND students.created_by_user_id = v_actor
    AND students.created_by_role = 'HEAD_TEACHER'
  RETURNING registration_status INTO v_status;

  IF NOT FOUND THEN
    SELECT s.registration_status, s.created_by_user_id, s.created_by_role
      INTO v_status, v_existing_owner, v_existing_role
    FROM public.students s
    WHERE s.school_id = p_school_id AND s.id = v_student.id;

    IF NOT FOUND
       OR v_existing_owner IS DISTINCT FROM v_actor
       OR v_existing_role IS DISTINCT FROM 'HEAD_TEACHER' THEN
      RAISE EXCEPTION 'Registration is not owned by this Head Teacher';
    END IF;

    IF NOT EXISTS (
      SELECT 1 FROM public.student_private sp
      WHERE sp.school_id = p_school_id AND sp.student_id = v_student.id
    ) THEN
      RAISE EXCEPTION 'Registration was already decided before its private profile was saved; Admin review is required';
    END IF;

    RETURN 'ALREADY_DECIDED';
  END IF;

  IF v_status IS DISTINCT FROM 'PENDING' THEN
    RAISE EXCEPTION 'Head Teacher registrations must remain pending Admin approval';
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

  RETURN 'PENDING';
END;
$function$;

COMMENT ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb) IS
  'Atomically submits a Head Teacher-owned pending registration and private profile; preserves finance and access-control defaults.';
