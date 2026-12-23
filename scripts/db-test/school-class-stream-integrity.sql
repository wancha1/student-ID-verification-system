-- Synthetic-only checks for the normalized class and stream catalogue.
-- Run after the school seed and the Scholink class/stream migration.
-- This is a structural FK test, not an authenticated registration workflow test.
-- Disable only the auth.uid()-dependent business trigger; PostgreSQL FK triggers remain active.
ALTER TABLE public.students DISABLE TRIGGER enforce_student_registration_workflow;
-- This test validates class/stream foreign keys, not authenticated fee-status writes.
ALTER TABLE public.students DISABLE TRIGGER zz_enforce_student_fee_status_permission;

DO $$
DECLARE
  school_key text := 'ltc_school_01';
  s1_id uuid;
  s2_id uuid;
  s1_stream uuid;
  s2_stream uuid;
  student_key text := 'class-stream-integrity-test-student';
BEGIN
  IF (SELECT count(*) FROM public.school_classes WHERE school_id = school_key) <> 6 THEN
    RAISE EXCEPTION 'Expected exactly six seeded classes for the school';
  END IF;
  IF (SELECT count(*) FROM public.school_streams WHERE school_id = school_key) <> 22 THEN
    RAISE EXCEPTION 'Expected 22 seeded streams (four per O-Level class, three per A-Level class)';
  END IF;
  SELECT id INTO s1_id FROM public.school_classes WHERE school_id = school_key AND name = 'S1';
  SELECT id INTO s2_id FROM public.school_classes WHERE school_id = school_key AND name = 'S2';
  SELECT id INTO s1_stream FROM public.school_streams WHERE school_id = school_key AND class_id = s1_id AND name = 'A';
  SELECT id INTO s2_stream FROM public.school_streams WHERE school_id = school_key AND class_id = s2_id AND name = 'A';
  IF s1_id IS NULL OR s2_id IS NULL OR s1_stream IS NULL OR s2_stream IS NULL THEN
    RAISE EXCEPTION 'Expected S1/S2 classes and stream A';
  END IF;
  INSERT INTO public.students (school_id,id,student_number,name,first_name,last_name,access_status,grade_class,class_id,stream_id,updated_at_ms)
  VALUES (school_key,student_key,'CLASS-STREAM-TEST-001','Synthetic Student','Synthetic','Student','APPROVED','S1-A',s1_id,s1_stream,1);
  BEGIN
    INSERT INTO public.students (school_id,id,student_number,name,first_name,last_name,access_status,grade_class,class_id,stream_id,updated_at_ms)
    VALUES (school_key,student_key || '-invalid','CLASS-STREAM-TEST-002','Synthetic Student','Synthetic','Student','APPROVED','S1-A',s1_id,s2_stream,2);
    RAISE EXCEPTION 'A stream from S2 was incorrectly accepted for S1';
  EXCEPTION WHEN foreign_key_violation THEN
    NULL;
  END;
  BEGIN
    INSERT INTO public.school_streams (school_id,class_id,name)
    VALUES (school_key,s1_id,'Science 1');
    RAISE EXCEPTION 'An A-Level stream was incorrectly accepted for O-Level';
  EXCEPTION WHEN raise_exception THEN
    IF SQLERRM = 'An A-Level stream was incorrectly accepted for O-Level' THEN RAISE; END IF;
  END;
END;
$$;

ALTER TABLE public.students ENABLE TRIGGER enforce_student_registration_workflow;
ALTER TABLE public.students ENABLE TRIGGER zz_enforce_student_fee_status_permission;

-- The direct Head Teacher RPC must persist the normalized IDs, not only legacy text labels.
SELECT set_config('request.jwt.claim.sub','00000000-0000-4000-8000-000000000001',false);
SELECT set_config('test.staff_authorized','true',false);
SELECT set_config('test.staff_role','HEAD_TEACHER',false);
DO $headteacher_class_stream$
DECLARE
  v_class uuid;
  v_stream uuid;
BEGIN
  SELECT id INTO v_class FROM public.school_classes
  WHERE school_id='ltc_school_01' AND name='S1';
  SELECT id INTO v_stream FROM public.school_streams
  WHERE school_id='ltc_school_01' AND class_id=v_class AND name='A';
  PERFORM public.scholink_submit_head_teacher_registration(
    'ltc_school_01',
    jsonb_build_object(
      'school_id','ltc_school_01','id','headteacher-class-stream-test',
      'student_number','SYN-CLASS-STREAM-HT','name','Synthetic Head Teacher Student',
      'first_name','Synthetic','last_name','Student','grade_class','S1-A',
      'class_id',v_class,'stream_id',v_stream,'updated_at_ms',2,'is_deleted',false
    ),
    jsonb_build_object(
      'school_id','ltc_school_01','student_id','headteacher-class-stream-test',
      'guardian_name','Synthetic Guardian','updated_at_ms',2
    )
  );
  IF NOT EXISTS (
    SELECT 1 FROM public.students
    WHERE id='headteacher-class-stream-test' AND class_id=v_class AND stream_id=v_stream
  ) THEN
    RAISE EXCEPTION 'Head Teacher registration did not persist normalized class and stream IDs';
  END IF;
END
$headteacher_class_stream$;
