-- Scholink: atomic Head Teacher registration submission.
-- Head Teachers must not receive general write access to student_private.
-- This narrowly scoped RPC writes the roster row and private profile in one
-- transaction, while preserving Admin-only approval decisions.

CREATE OR REPLACE FUNCTION public.scholink_submit_student_registration(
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
  v_role text;
  v_status text;
  v_created_by uuid;
  v_created_role text;
  v_student_id text := nullif(btrim(p_student->>'id'), '');
  v_student_number text := nullif(btrim(p_student->>'student_number'), '');
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;

  IF jsonb_typeof(p_student) IS DISTINCT FROM 'object'
     OR jsonb_typeof(p_private) IS DISTINCT FROM 'object' THEN
    RAISE EXCEPTION 'Student and private profile payloads must be JSON objects';
  END IF;

  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  JOIN public.schools s ON s.id = sm.school_id
  WHERE sm.school_id = p_school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true
    AND s.is_active = true;

  IF v_role IS DISTINCT FROM 'HEAD_TEACHER' THEN
    RAISE EXCEPTION 'Only an active Head Teacher may submit a registration'
      USING ERRCODE = '42501';
  END IF;

  IF v_student_id IS NULL OR v_student_number IS NULL
     OR nullif(btrim(p_student->>'name'), '') IS NULL
     OR nullif(btrim(p_student->>'first_name'), '') IS NULL
     OR nullif(btrim(p_student->>'last_name'), '') IS NULL
     OR nullif(btrim(p_student->>'grade_class'), '') IS NULL THEN
    RAISE EXCEPTION 'Student identity, name and class fields are required';
  END IF;

  SELECT s.registration_status, s.created_by_user_id, s.created_by_role
    INTO v_status, v_created_by, v_created_role
  FROM public.students s
  WHERE s.school_id = p_school_id AND s.id = v_student_id
  FOR UPDATE;

  IF FOUND THEN
    IF v_created_by IS DISTINCT FROM v_actor
       OR v_created_role IS DISTINCT FROM 'HEAD_TEACHER' THEN
      RAISE EXCEPTION 'This registration is not owned by the submitting Head Teacher'
        USING ERRCODE = '42501';
    END IF;

    -- A delayed retry must never overwrite an Admin's final decision or
    -- rewrite the private profile after that decision.
    IF v_status IS DISTINCT FROM 'PENDING' THEN
      RETURN 'ALREADY_DECIDED:' || coalesce(v_status, 'UNKNOWN');
    END IF;

    UPDATE public.students
    SET student_number = v_student_number,
        name = btrim(p_student->>'name'),
        first_name = btrim(p_student->>'first_name'),
        last_name = btrim(p_student->>'last_name'),
        photo_path = nullif(p_student->>'photo_path', ''),
        access_status = coalesce(nullif(p_student->>'access_status', ''), 'APPROVED'),
        fee_status = coalesce(nullif(p_student->>'fee_status', ''), 'CLEARED'),
        grade_class = btrim(p_student->>'grade_class'),
        class_name = nullif(p_student->>'class_name', ''),
        stream = nullif(p_student->>'stream', ''),
        is_day_scholar = coalesce((p_student->>'is_day_scholar')::boolean, false),
        day_scholar_type = nullif(p_student->>'day_scholar_type', ''),
        transport_route = nullif(p_student->>'transport_route', ''),
        gender = nullif(p_student->>'gender', ''),
        avatar_color_seed = nullif(p_student->>'avatar_color_seed', '')::bigint,
        homeroom_teacher = nullif(p_student->>'homeroom_teacher', ''),
        academic_year = nullif(p_student->>'academic_year', ''),
        qr_token = nullif(p_student->>'qr_token', ''),
        is_deleted = coalesce((p_student->>'is_deleted')::boolean, false),
        updated_at_ms = floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
    WHERE school_id = p_school_id AND id = v_student_id;
  ELSE
    INSERT INTO public.students (
      school_id, id, student_number, name, first_name, last_name, photo_path,
      access_status, fee_status, grade_class, class_name, stream, is_day_scholar,
      day_scholar_type, transport_route, gender, avatar_color_seed,
      homeroom_teacher, academic_year, qr_token, updated_at_ms, is_deleted
    ) VALUES (
      p_school_id, v_student_id, v_student_number, btrim(p_student->>'name'),
      btrim(p_student->>'first_name'), btrim(p_student->>'last_name'),
      nullif(p_student->>'photo_path', ''),
      coalesce(nullif(p_student->>'access_status', ''), 'APPROVED'),
      coalesce(nullif(p_student->>'fee_status', ''), 'CLEARED'),
      btrim(p_student->>'grade_class'), nullif(p_student->>'class_name', ''),
      nullif(p_student->>'stream', ''),
      coalesce((p_student->>'is_day_scholar')::boolean, false),
      nullif(p_student->>'day_scholar_type', ''),
      nullif(p_student->>'transport_route', ''),
      nullif(p_student->>'gender', ''),
      nullif(p_student->>'avatar_color_seed', '')::bigint,
      nullif(p_student->>'homeroom_teacher', ''),
      nullif(p_student->>'academic_year', ''),
      nullif(p_student->>'qr_token', ''),
      floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint,
      coalesce((p_student->>'is_deleted')::boolean, false)
    );
  END IF;

  INSERT INTO public.student_private (
    school_id, student_id, guardian_name, guardian_phone,
    emergency_contact, notes, updated_at_ms
  ) VALUES (
    p_school_id, v_student_id,
    nullif(btrim(p_private->>'guardian_name'), ''),
    nullif(btrim(p_private->>'guardian_phone'), ''),
    nullif(btrim(p_private->>'emergency_contact'), ''),
    nullif(btrim(p_private->>'notes'), ''),
    floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
  )
  ON CONFLICT (school_id, student_id) DO UPDATE
  SET guardian_name = EXCLUDED.guardian_name,
      guardian_phone = EXCLUDED.guardian_phone,
      emergency_contact = EXCLUDED.emergency_contact,
      notes = EXCLUDED.notes,
      updated_at_ms = EXCLUDED.updated_at_ms;

  RETURN 'PENDING';
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_submit_student_registration(text, jsonb, jsonb)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_submit_student_registration(text, jsonb, jsonb)
  TO authenticated;

COMMENT ON FUNCTION public.scholink_submit_student_registration(text, jsonb, jsonb) IS
  'Atomically submits or retries a Head Teacher-owned pending registration and its private profile; cannot approve or overwrite a decided registration.';
