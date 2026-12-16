-- Student guardian/emergency records remain Admin-writable only.
-- Head Teacher submissions use the narrowly scoped atomic registration RPC.
DROP POLICY IF EXISTS "leadership can create private student records" ON public.student_private;
DROP POLICY IF EXISTS "leadership can update private student records" ON public.student_private;
DROP POLICY IF EXISTS "admins can create private student records" ON public.student_private;
DROP POLICY IF EXISTS "admins can update private student records" ON public.student_private;

CREATE POLICY "admins can create private student records"
ON public.student_private FOR INSERT TO authenticated
WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));

CREATE POLICY "admins can update private student records"
ON public.student_private FOR UPDATE TO authenticated
USING (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]))
WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));
