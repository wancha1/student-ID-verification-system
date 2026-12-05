-- Preserve denied/unknown QR scan audit records without allowing a known
-- pending, rejected, or deleted student to be admitted.
CREATE OR REPLACE FUNCTION private.prevent_admission_of_unapproved_student()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_status text;
  v_is_deleted boolean;
  v_student_id text := to_jsonb(NEW)->>'student_id';
  v_student_number text := to_jsonb(NEW)->>'student_number';
BEGIN
  IF NEW.decision IN ('ALLOW', 'ALLOWED', 'APPROVED', 'GRANTED') THEN
    SELECT s.registration_status, s.is_deleted
      INTO v_status, v_is_deleted
    FROM public.students s
    WHERE s.school_id = NEW.school_id
      AND (
        (v_student_id IS NOT NULL AND s.id = v_student_id)
        OR (v_student_id IS NULL AND s.student_number = v_student_number)
      )
    LIMIT 1;

    -- An unknown identifier must remain loggable. If it resolves to a roster
    -- record, however, only an approved and non-deleted student may be admitted.
    IF FOUND AND (
      v_status IS DISTINCT FROM 'APPROVED'
      OR v_is_deleted IS DISTINCT FROM false
    ) THEN
      RAISE EXCEPTION 'A student registration must be approved before gate admission'
        USING ERRCODE = '42501';
    END IF;
  END IF;
  RETURN NEW;
END;
$function$;
