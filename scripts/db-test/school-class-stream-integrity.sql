-- Synthetic-only checks for the normalized class and stream catalogue.
-- Run after the school seed and all class/stream migrations.
-- This is a structural FK test, not an authenticated registration workflow test.
-- Disable only auth.uid()-dependent business triggers; PostgreSQL FK triggers remain active.
ALTER TABLE public.students DISABLE TRIGGER enforce_student_registration_workflow;
ALTER TABLE public.students DISABLE TRIGGER zz_enforce_student_fee_status_permission;

DO $$
DECLARE
  school_key text := 'ltc_school_01';
  s1_id uuid;
  s2_id uuid;
  p1_id uuid;
  p7_id uuid;
  s1_stream uuid;
  s2_stream uuid;
  p1_stream uuid;
  student_key text := 'class-stream-integrity-test-student';
BEGIN
  IF (SELECT count(*) FROM public.school_classes WHERE school_id = school_key) <> 13 THEN
    RAISE EXCEPTION 'Expected seven primary and six secondary classes for the school';
  END IF;
  IF (SELECT count(*) FROM public.school_streams WHERE school_id = school_key) <> 50 THEN
    RAISE EXCEPTION 'Expected 50 seeded streams (28 primary, 22 secondary)';
  END IF;

  SELECT id INTO s1_id FROM public.school_classes WHERE school_id = school_key AND name = 'S1';
  SELECT id INTO s2_id FROM public.school_classes WHERE school_id = school_key AND name = 'S2';
  SELECT id INTO p1_id FROM public.school_classes WHERE school_id = school_key AND name = 'P1';
  SELECT id INTO p7_id FROM public.school_classes WHERE school_id = school_key AND name = 'P7';
  SELECT id INTO s1_stream FROM public.school_streams WHERE school_id = school_key AND class_id = s1_id AND name = 'A';
  SELECT id INTO s2_stream FROM public.school_streams WHERE school_id = school_key AND class_id = s2_id AND name = 'A';
  SELECT id INTO p1_stream FROM public.school_streams WHERE school_id = school_key AND class_id = p1_id AND name = 'A';

  IF s1_id IS NULL OR s2_id IS NULL OR s1_stream IS NULL OR s2_stream IS NULL THEN
    RAISE EXCEPTION 'Expected S1/S2 classes and stream A';
  END IF;
  IF p1_id IS NULL OR p7_id IS NULL OR p1_stream IS NULL THEN
    RAISE EXCEPTION 'Expected P1/P7 classes and primary stream A';
  END IF;

  INSERT INTO public.students (school_id,id,student_number,name,first_name,last_name,access_status,grade_class,class_id,stream_id,updated_at_ms)
  VALUES (school_key,student_key,'CLASS-STREAM-TEST-001','Synthetic Student','Synthetic','Student','APPROVED','S1-A',s1_id,s1_stream,1);
  INSERT INTO public.students (school_id,id,student_number,name,first_name,last_name,access_status,grade_class,class_id,stream_id,updated_at_ms)
  VALUES (school_key,student_key || '-primary','CLASS-STREAM-TEST-003','Synthetic Primary','Synthetic','Primary','APPROVED','P1-A',p1_id,p1_stream,3);

  -- A primary school may use a locally meaningful stream label.
  INSERT INTO public.school_streams (school_id,class_id,name)
  VALUES (school_key,p1_id,'Blue');

  BEGIN
    INSERT INTO public.students (school_id,id,student_number,name,first_name,last_name,access_status,grade_class,class_id,stream_id,updated_at_ms)
    VALUES (school_key,student_key || '-invalid','CLASS-STREAM-TEST-002','Synthetic Student','Synthetic','Student','APPROVED','S1-A',s1_id,s2_stream,2);
    RAISE EXCEPTION 'A stream from S2 was incorrectly accepted for S1';
  EXCEPTION WHEN foreign_key_violation THEN
    NULL;
  END;

  BEGIN
    INSERT INTO public.school_streams (school_id,class_id,name)
    VALUES (school_key,p1_id,'   ');
    RAISE EXCEPTION 'A blank primary stream name was incorrectly accepted';
  EXCEPTION WHEN raise_exception THEN
    IF SQLERRM = 'A blank primary stream name was incorrectly accepted' THEN RAISE; END IF;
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
