-- Preserve normalized class and stream IDs in Head Teacher direct registration.
-- New registrations must carry permanent school catalogue IDs; legacy edits keep
-- existing IDs if an older client omits them.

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
  IF (v_student.class_id IS NULL OR v_student.stream_id IS NULL)
     AND NOT EXISTS (
       SELECT 1
       FROM public.students existing
       WHERE existing.school_id = p_school_id
         AND existing.id = v_student.id
         AND existing.created_by_user_id = v_actor
         AND existing.created_by_role = 'HEAD_TEACHER'
         AND existing.is_deleted = false
         AND existing.class_id IS NOT NULL
         AND existing.stream_id IS NOT NULL
     ) THEN
    RAISE EXCEPTION 'A valid class and stream are required for new student registration';
  END IF;

  IF v_student.photo_path IS NOT NULL
     AND v_student.photo_path <> (p_school_id || '/' || v_student.id || '/photo.jpg') THEN
    RAISE EXCEPTION 'Student photo path is not valid for this school and student';
  END IF;

  INSERT INTO public.students (
    school_id, id, student_number, name, first_name, last_name, photo_path,
    grade_class, class_name, stream, class_id, stream_id,
    is_day_scholar, day_scholar_type, transport_route, gender,
    avatar_color_seed, homeroom_teacher, academic_year, qr_token,
    updated_at_ms, is_deleted
  ) VALUES (
    p_school_id, v_student.id, btrim(v_student.student_number), btrim(v_student.name),
    COALESCE(v_student.first_name, ''), COALESCE(v_student.last_name, ''), v_student.photo_path,
    COALESCE(v_student.grade_class, ''),
    v_student.class_name, v_student.stream, v_student.class_id, v_student.stream_id,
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
    class_id = COALESCE(EXCLUDED.class_id, students.class_id),
    stream_id = COALESCE(EXCLUDED.stream_id, students.stream_id),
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


REVOKE ALL ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb)
  TO authenticated;

CREATE OR REPLACE FUNCTION private.require_class_stream_for_new_student()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = ''
AS $function$
BEGIN
  IF TG_OP = 'INSERT' AND (NEW.class_id IS NULL OR NEW.stream_id IS NULL) THEN
    RAISE EXCEPTION 'A valid class and stream are required for new student registration'
      USING ERRCODE = '23502';
  END IF;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.require_class_stream_for_new_student()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS require_class_stream_for_new_student ON public.students;
CREATE TRIGGER require_class_stream_for_new_student
  BEFORE INSERT ON public.students
  FOR EACH ROW EXECUTE FUNCTION private.require_class_stream_for_new_student();

COMMENT ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb) IS
  'Atomically registers an active Head Teacher-owned student and private profile; requires permanent school class and stream IDs.';
