-- Scholink: protect server-owned revisions from direct PostgREST writes.
-- Trusted SECURITY DEFINER RPCs owned by postgres may advance revisions.
-- authenticated/service_role clients cannot choose or rewind the revision.

CREATE OR REPLACE FUNCTION private.guard_scholink_server_revision()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = ''
AS $function$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.server_revision IS DISTINCT FROM 1
       AND current_user NOT IN ('postgres', 'supabase_admin') THEN
      RAISE EXCEPTION 'server_revision is server-owned'
        USING ERRCODE = '42501';
    END IF;
  ELSIF NEW.server_revision IS DISTINCT FROM OLD.server_revision
        AND current_user NOT IN ('postgres', 'supabase_admin') THEN
    RAISE EXCEPTION 'server_revision is server-owned'
      USING ERRCODE = '42501';
  END IF;

  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.guard_scholink_server_revision()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS students_server_revision_guard ON public.students;
CREATE TRIGGER students_server_revision_guard
  BEFORE INSERT OR UPDATE OF server_revision ON public.students
  FOR EACH ROW EXECUTE FUNCTION private.guard_scholink_server_revision();

DROP TRIGGER IF EXISTS student_private_server_revision_guard ON public.student_private;
CREATE TRIGGER student_private_server_revision_guard
  BEFORE INSERT OR UPDATE OF server_revision ON public.student_private
  FOR EACH ROW EXECUTE FUNCTION private.guard_scholink_server_revision();

DROP TRIGGER IF EXISTS cards_server_revision_guard ON public.cards;
CREATE TRIGGER cards_server_revision_guard
  BEFORE INSERT OR UPDATE OF server_revision ON public.cards
  FOR EACH ROW EXECUTE FUNCTION private.guard_scholink_server_revision();

DROP TRIGGER IF EXISTS student_finances_server_revision_guard ON public.student_finances;
CREATE TRIGGER student_finances_server_revision_guard
  BEFORE INSERT OR UPDATE OF server_revision ON public.student_finances
  FOR EACH ROW EXECUTE FUNCTION private.guard_scholink_server_revision();

COMMENT ON FUNCTION private.guard_scholink_server_revision() IS
  'Rejects client-controlled server_revision writes; trusted SECURITY DEFINER RPCs owned by postgres may advance it.';
