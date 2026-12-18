-- Scholink: idempotent, revision-checked private student profile mutation.
-- This is deliberately Admin-only. Head Teacher registration continues through
-- scholink_submit_head_teacher_registration and cannot use this general update RPC.

CREATE OR REPLACE FUNCTION public.scholink_apply_student_private_mutation(
  p_school_id text,
  p_student_id text,
  p_mutation_id uuid,
  p_expected_revision bigint,
  p_payload_version integer,
  p_private jsonb
)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_hash text;
  v_receipt public.scholink_mutation_receipts%ROWTYPE;
  v_student_revision bigint;
  v_current_revision bigint;
  v_next_revision bigint;
  v_operation text;
  v_result jsonb;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF p_school_id IS NULL OR btrim(p_school_id) = ''
     OR p_student_id IS NULL OR btrim(p_student_id) = ''
     OR p_mutation_id IS NULL OR p_payload_version <> 1
     OR jsonb_typeof(p_private) IS DISTINCT FROM 'object' THEN
    RAISE EXCEPTION 'Invalid student-private mutation envelope';
  END IF;
  IF (p_private - ARRAY['guardian_name','guardian_phone','emergency_contact','notes']) <> '{}'::jsonb THEN
    RAISE EXCEPTION 'Student-private payload contains unsupported fields';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'An active school Admin is required'
      USING ERRCODE = '42501';
  END IF;

  v_hash := encode(
    extensions.digest(convert_to(p_private::text, 'UTF8'), 'sha256'),
    'hex'
  );

  -- A repeated mutation ID returns the original result only for the same
  -- actor, target, operation, version and canonical payload.
  SELECT * INTO v_receipt
  FROM public.scholink_mutation_receipts r
  WHERE r.school_id = p_school_id
    AND r.mutation_id = p_mutation_id;

  IF FOUND THEN
    IF v_receipt.entity_type <> 'STUDENT_PROFILE'
       OR v_receipt.entity_id <> p_student_id
       OR v_receipt.operation_type <> 'PRIVATE_PROFILE_UPSERT'
       OR v_receipt.payload_version <> p_payload_version
       OR v_receipt.payload_sha256 <> v_hash
       OR v_receipt.actor_user_id <> v_actor THEN
      RAISE EXCEPTION 'Mutation ID was already used with a different request'
        USING ERRCODE = '23505';
    END IF;
    RETURN v_receipt.result;
  END IF;

  -- Lock the parent first so deletion/tenant reassignment cannot race this write.
  SELECT s.server_revision INTO v_student_revision
  FROM public.students s
  WHERE s.school_id = p_school_id
    AND s.id = p_student_id
    AND s.is_deleted = false
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Student does not exist in this school'
      USING ERRCODE = 'P0002';
  END IF;

  SELECT sp.server_revision INTO v_current_revision
  FROM public.student_private sp
  WHERE sp.school_id = p_school_id
    AND sp.student_id = p_student_id
  FOR UPDATE;

  IF NOT FOUND THEN
    IF p_expected_revision IS NOT NULL AND p_expected_revision <> 0 THEN
      RAISE EXCEPTION 'Student-private revision conflict'
        USING ERRCODE = '40001';
    END IF;
    v_operation := 'PRIVATE_PROFILE_CREATE';
    v_next_revision := 1;
    INSERT INTO public.student_private (
      school_id, student_id, guardian_name, guardian_phone,
      emergency_contact, notes, updated_at_ms, server_revision
    ) VALUES (
      p_school_id, p_student_id, p_private->>'guardian_name',
      p_private->>'guardian_phone', p_private->>'emergency_contact',
      p_private->>'notes',
      floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint,
      v_next_revision
    );
  ELSE
    IF p_expected_revision IS NULL OR p_expected_revision <> v_current_revision THEN
      RAISE EXCEPTION 'Student-private revision conflict: expected %, current %',
        p_expected_revision, v_current_revision
        USING ERRCODE = '40001';
    END IF;
    v_operation := 'PRIVATE_PROFILE_UPDATE';
    v_next_revision := v_current_revision + 1;
    UPDATE public.student_private
    SET guardian_name = p_private->>'guardian_name',
        guardian_phone = p_private->>'guardian_phone',
        emergency_contact = p_private->>'emergency_contact',
        notes = p_private->>'notes',
        updated_at_ms = floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint,
        server_revision = v_next_revision
    WHERE school_id = p_school_id
      AND student_id = p_student_id;
  END IF;

  v_result := jsonb_build_object(
    'school_id', p_school_id,
    'student_id', p_student_id,
    'server_revision', v_next_revision,
    'operation', v_operation
  );

  INSERT INTO public.scholink_mutation_receipts (
    school_id, mutation_id, entity_type, entity_id, operation_type,
    payload_version, payload_sha256, actor_user_id, result, accepted_revision
  ) VALUES (
    p_school_id, p_mutation_id, 'STUDENT_PROFILE', p_student_id,
    'PRIVATE_PROFILE_UPSERT', p_payload_version, v_hash, v_actor,
    v_result, v_next_revision
  );

  RETURN v_result;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_apply_student_private_mutation(
  text, text, uuid, bigint, integer, jsonb
) FROM PUBLIC, anon, authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_apply_student_private_mutation(
  text, text, uuid, bigint, integer, jsonb
) TO authenticated;

COMMENT ON FUNCTION public.scholink_apply_student_private_mutation(
  text, text, uuid, bigint, integer, jsonb
) IS
  'Admin-only private student profile upsert with server revision compare-and-swap and immutable school-scoped mutation receipt. Head Teacher registration uses its separate approval-gated RPC.';
