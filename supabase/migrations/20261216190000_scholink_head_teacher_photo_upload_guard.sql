-- Two-phase Head Teacher photo sync. A registration cannot be approved
-- while its selected photo is still uploading.
ALTER TABLE public.students
  ADD COLUMN IF NOT EXISTS photo_upload_pending boolean NOT NULL DEFAULT false;

DO $constraint$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'students_no_approval_with_photo_pending'
      AND conrelid = 'public.students'::regclass
  ) THEN
    ALTER TABLE public.students
      ADD CONSTRAINT students_no_approval_with_photo_pending
      CHECK (NOT (registration_status = 'APPROVED' AND photo_upload_pending));
  END IF;
END
$constraint$;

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
    updated_at_ms, is_deleted, photo_upload_pending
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
    false,
    COALESCE(v_student.photo_upload_pending, false)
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
    updated_at_ms = EXCLUDED.updated_at_ms,
    photo_upload_pending = EXCLUDED.photo_upload_pending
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


REVOKE ALL ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION private.scholink_submit_head_teacher_registration_impl(text, jsonb, jsonb)
  TO authenticated;

CREATE OR REPLACE FUNCTION public.scholink_submit_head_teacher_registration(
  p_school_id text,
  p_student jsonb,
  p_private jsonb
)
RETURNS text
LANGUAGE sql
SET search_path = ''
AS $function$
  SELECT private.scholink_submit_head_teacher_registration_impl(
    p_school_id,
    p_student,
    p_private
  );
$function$;

REVOKE ALL ON FUNCTION public.scholink_submit_head_teacher_registration(text, jsonb, jsonb)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_submit_head_teacher_registration(text, jsonb, jsonb)
  TO authenticated;


-- Only an Admin may upload or replace arbitrary student photos.
-- Head Teachers may upload/replace a photo only for their own pending registration
-- while the server-side photo_upload_pending flag is set.
DROP POLICY IF EXISTS "leadership can upload student photos" ON storage.objects;
DROP POLICY IF EXISTS "leadership can update student photos" ON storage.objects;
DROP POLICY IF EXISTS "leadership can delete student photos" ON storage.objects;
DROP POLICY IF EXISTS "administrators can upload student photos" ON storage.objects;
DROP POLICY IF EXISTS "administrators can update student photos" ON storage.objects;
DROP POLICY IF EXISTS "administrators can delete student photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers upload own pending registration photos" ON storage.objects;
DROP POLICY IF EXISTS "head teachers update own pending registration photos" ON storage.objects;

CREATE POLICY "administrators can upload student photos"
ON storage.objects FOR INSERT TO authenticated
WITH CHECK (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['ADMIN']::text[])
  AND (storage.foldername(storage.objects.name))[2] IS NOT NULL
  AND storage.filename(storage.objects.name) = 'photo.jpg'
);

CREATE POLICY "administrators can update student photos"
ON storage.objects FOR UPDATE TO authenticated
USING (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['ADMIN']::text[])
  AND (storage.foldername(storage.objects.name))[2] IS NOT NULL
  AND storage.filename(storage.objects.name) = 'photo.jpg'
)
WITH CHECK (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['ADMIN']::text[])
  AND (storage.foldername(storage.objects.name))[2] IS NOT NULL
  AND storage.filename(storage.objects.name) = 'photo.jpg'
);

CREATE POLICY "administrators can delete student photos"
ON storage.objects FOR DELETE TO authenticated
USING (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['ADMIN']::text[])
  AND (storage.foldername(storage.objects.name))[2] IS NOT NULL
  AND storage.filename(storage.objects.name) = 'photo.jpg'
);

CREATE POLICY "head teachers upload own pending registration photos"
ON storage.objects FOR INSERT TO authenticated
WITH CHECK (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['HEAD_TEACHER']::text[])
  AND array_length(storage.foldername(storage.objects.name), 1) = 2
  AND storage.filename(storage.objects.name) = 'photo.jpg'
  AND EXISTS (
    SELECT 1 FROM public.students s
    WHERE s.school_id = (storage.foldername(storage.objects.name))[1]
      AND s.id = (storage.foldername(storage.objects.name))[2]
      AND s.registration_status = 'PENDING'
      AND s.created_by_user_id = auth.uid()
      AND s.created_by_role = 'HEAD_TEACHER'
      AND s.is_deleted = false
      AND s.photo_upload_pending = true
  )
);

CREATE POLICY "head teachers update own pending registration photos"
ON storage.objects FOR UPDATE TO authenticated
USING (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['HEAD_TEACHER']::text[])
  AND array_length(storage.foldername(storage.objects.name), 1) = 2
  AND storage.filename(storage.objects.name) = 'photo.jpg'
  AND EXISTS (
    SELECT 1 FROM public.students s
    WHERE s.school_id = (storage.foldername(storage.objects.name))[1]
      AND s.id = (storage.foldername(storage.objects.name))[2]
      AND s.registration_status = 'PENDING'
      AND s.created_by_user_id = auth.uid()
      AND s.created_by_role = 'HEAD_TEACHER'
      AND s.is_deleted = false
      AND s.photo_upload_pending = true
  )
)
WITH CHECK (
  bucket_id = 'student-photos'
  AND private.is_active_staff((storage.foldername(storage.objects.name))[1], ARRAY['HEAD_TEACHER']::text[])
  AND array_length(storage.foldername(storage.objects.name), 1) = 2
  AND storage.filename(storage.objects.name) = 'photo.jpg'
  AND EXISTS (
    SELECT 1 FROM public.students s
    WHERE s.school_id = (storage.foldername(storage.objects.name))[1]
      AND s.id = (storage.foldername(storage.objects.name))[2]
      AND s.registration_status = 'PENDING'
      AND s.created_by_user_id = auth.uid()
      AND s.created_by_role = 'HEAD_TEACHER'
      AND s.is_deleted = false
      AND s.photo_upload_pending = true
  )
);

