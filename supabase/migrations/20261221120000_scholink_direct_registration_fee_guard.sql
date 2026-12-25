-- Direct V1 registration immediately marks a new Head Teacher-owned student APPROVED.
-- Keep the normal OUTSTANDING fee default permitted for that insert only; all
-- later fee-status changes still require explicit finance authorization.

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
             AND NEW.registration_status = 'APPROVED'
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

COMMENT ON FUNCTION private.guard_student_fee_status() IS
  'Allows only the default OUTSTANDING fee status on immediate Admin/Head Teacher registration; subsequent fee-status changes require finance permission.';
