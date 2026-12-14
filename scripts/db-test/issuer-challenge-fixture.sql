-- Minimal issuer enrollment request/challenge fixtures for the active-membership trigger test.
-- The focused database harness does not replay the full issuer-enrollment schema.
CREATE TABLE public.issuer_enrollment_requests (
  request_id uuid PRIMARY KEY,
  school_id text NOT NULL,
  requester_user_id uuid NOT NULL
);

CREATE TABLE public.issuer_enrollment_challenges (
  challenge_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  request_id uuid NOT NULL,
  school_id text NOT NULL
);
