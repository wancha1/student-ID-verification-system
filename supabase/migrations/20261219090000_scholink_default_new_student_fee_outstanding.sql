-- New student records must not silently imply financial clearance.
-- Existing fee statuses are intentionally left unchanged.
ALTER TABLE public.students
  ALTER COLUMN fee_status SET DEFAULT 'OUTSTANDING';
