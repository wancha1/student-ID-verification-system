import {
  assertChallengeUsable,
  buildProofMessage,
  decodeBase64Strict,
  decodeBase64UrlStrict,
  sha256Hex,
  verifyIssuerProof,
} from "../_shared/issuer-proof.ts";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...corsHeaders, "Content-Type": "application/json" },
  });
}

function requiredEnv(name: string): string {
  const value = Deno.env.get(name);
  if (!value) throw new Error(`Missing server environment variable: ${name}`);
  return value;
}

async function supabaseFetch(path: string, serviceKey: string, init: RequestInit = {}): Promise<Response> {
  const baseUrl = requiredEnv("SUPABASE_URL").replace(/\/$/, "");
  return await fetch(`${baseUrl}${path}`, {
    ...init,
    headers: {
      apikey: serviceKey,
      Authorization: `Bearer ${serviceKey}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
}

Deno.serve(async (request: Request) => {
  if (request.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (request.method !== "POST") return json({ error: "Method not allowed" }, 405);

  try {
    const authorization = request.headers.get("Authorization") ?? "";
    if (!authorization.startsWith("Bearer ")) return json({ error: "Authentication required" }, 401);
    const accessToken = authorization.slice("Bearer ".length).trim();
    if (!accessToken) return json({ error: "Authentication required" }, 401);

    const publishableKey = Deno.env.get("SUPABASE_PUBLISHABLE_KEY") ?? requiredEnv("SUPABASE_ANON_KEY");
    const serviceKey = requiredEnv("SUPABASE_SERVICE_ROLE_KEY");
    const baseUrl = requiredEnv("SUPABASE_URL").replace(/\/$/, "");

    // Validate the bearer token against Supabase Auth; never trust caller-supplied user IDs or roles.
    const userResponse = await fetch(`${baseUrl}/auth/v1/user`, {
      headers: { apikey: publishableKey, Authorization: `Bearer ${accessToken}` },
    });
    if (!userResponse.ok) return json({ error: "Invalid or expired session" }, 401);
    const user = await userResponse.json();
    if (typeof user.id !== "string") return json({ error: "Invalid authenticated user" }, 401);

    const body = await request.json();
    const requestId = String(body.request_id ?? "");
    const challengeId = String(body.challenge_id ?? "");
    const nonceBase64 = String(body.nonce_base64 ?? "");
    const signatureBase64Url = String(body.signature_base64url ?? "");
    const publicKeyBase64 = String(body.public_key_base64 ?? "");
    const deviceLabel = String(body.device_label ?? "Scholink Authoritative Issuer").slice(0, 120);
    if (!/^[0-9a-f-]{36}$/i.test(requestId) || !/^[0-9a-f-]{36}$/i.test(challengeId)) {
      return json({ error: "Invalid request or challenge identifier" }, 400);
    }
    if (!nonceBase64 || !signatureBase64Url || !publicKeyBase64) {
      return json({ error: "Challenge nonce, signature and public key are required" }, 400);
    }

    const requestQuery = `/rest/v1/issuer_enrollment_requests?select=request_id,school_id,requester_user_id,requester_role,status,device_fingerprint_sha256,device_label,decided_at,requested_public_key_base64,requested_public_key_fingerprint_sha256&request_id=eq.${encodeURIComponent(requestId)}&requester_user_id=eq.${encodeURIComponent(user.id)}`;
    const requestResponse = await supabaseFetch(requestQuery, serviceKey);
    if (!requestResponse.ok) return json({ error: "Could not validate issuer request" }, 502);
    const requests = await requestResponse.json();
    const enrollment = requests[0];
    if (!enrollment) return json({ error: "Issuer request not found for this account" }, 404);
    if (!["APPROVED_AWAITING_PROOF", "EMERGENCY_APPROVED_AWAITING_PROOF"].includes(enrollment.status)) {
      return json({ error: "Issuer request is not approved and awaiting proof" }, 409);
    }

    // Re-check active membership from the protected table; do not trust JWT metadata.
    const membershipQuery = `/rest/v1/staff_memberships?select=role,is_active&school_id=eq.${encodeURIComponent(enrollment.school_id)}&user_id=eq.${encodeURIComponent(user.id)}&is_active=eq.true`;
    const membershipResponse = await supabaseFetch(membershipQuery, serviceKey);
    if (!membershipResponse.ok) return json({ error: "Could not validate staff membership" }, 502);
    const memberships = await membershipResponse.json();
    if (!memberships[0] || memberships[0].role !== enrollment.requester_role) {
      return json({ error: "Active requester membership is required" }, 403);
    }

    const challengeQuery = `/rest/v1/issuer_enrollment_challenges?select=challenge_id,request_id,school_id,device_fingerprint_sha256,public_key_fingerprint_sha256,public_key_base64,nonce_sha256,expires_at,consumed_at&challenge_id=eq.${encodeURIComponent(challengeId)}&request_id=eq.${encodeURIComponent(requestId)}`;
    const challengeResponse = await supabaseFetch(challengeQuery, serviceKey);
    if (!challengeResponse.ok) return json({ error: "Could not load issuer challenge" }, 502);
    const challenges = await challengeResponse.json();
    const challenge = challenges[0];
    if (!challenge) return json({ error: "Challenge not found" }, 404);
    assertChallengeUsable(challenge.expires_at, challenge.consumed_at);

    if (challenge.school_id !== enrollment.school_id ||
        challenge.device_fingerprint_sha256 !== enrollment.device_fingerprint_sha256) {
      return json({ error: "Challenge binding does not match approved device" }, 403);
    }
    if (challenge.public_key_base64 !== publicKeyBase64) {
      return json({ error: "Public key differs from the challenged key" }, 400);
    }
    if (enrollment.requested_public_key_base64 !== publicKeyBase64 ||
        enrollment.requested_public_key_fingerprint_sha256 !== challenge.public_key_fingerprint_sha256) {
      return json({ error: "Public key does not match the key approved with this request" }, 403);
    }

    const spki = decodeBase64Strict(publicKeyBase64);
    const nonce = decodeBase64Strict(nonceBase64);
    if (nonce.length !== 32 || await sha256Hex(nonce) !== challenge.nonce_sha256) {
      return json({ error: "Challenge nonce is invalid" }, 400);
    }
    if (await sha256Hex(spki) !== challenge.public_key_fingerprint_sha256) {
      return json({ error: "Public key fingerprint mismatch" }, 400);
    }
    const keyId = (await sha256Hex(spki)).slice(0, 16);
    const expiryEpoch = Math.floor(Date.parse(challenge.expires_at) / 1000);
    const message = buildProofMessage({
      challengeId,
      requestId,
      schoolId: challenge.school_id,
      deviceFingerprintSha256: challenge.device_fingerprint_sha256,
      publicKeyFingerprintSha256: challenge.public_key_fingerprint_sha256,
      nonceBase64,
      expiresAtEpochSeconds: expiryEpoch,
    });

    const signatureDer = decodeBase64UrlStrict(signatureBase64Url);
    const valid = await verifyIssuerProof({ spki, signatureDer, message });
    if (!valid) return json({ error: "Proof-of-possession signature is invalid" }, 403);

    const nonceHash = await sha256Hex(nonce);
    const completionResponse = await supabaseFetch("/rest/v1/rpc/scholink_complete_issuer_enrollment_proof", serviceKey, {
      method: "POST",
      body: JSON.stringify({
        p_challenge_id: challengeId,
        p_request_id: requestId,
        p_actor_user_id: user.id,
        p_nonce_sha256: nonceHash,
        p_key_id: keyId,
        p_public_key_base64: publicKeyBase64,
        p_device_label: deviceLabel || enrollment.device_label,
      }),
    });
    if (!completionResponse.ok) {
      const details = await completionResponse.text();
      if (details.includes("already been consumed") || details.includes("replay")) {
        return json({ error: "Challenge replay detected" }, 409);
      }
      return json({ error: "Atomic issuer registration failed" }, 409);
    }
    const enrolled = await completionResponse.json();
    const row = Array.isArray(enrolled) ? enrolled[0] : enrolled;
    return json({ enrolled: true, key_id: row?.key_id ?? keyId, enrolled_at_ms: row?.enrolled_at_ms ?? null });
  } catch (error) {
    const message = error instanceof Error ? error.message : "Issuer proof verification failed";
    if (message.includes("expired")) return json({ error: message }, 410);
    if (message.includes("consumed")) return json({ error: message }, 409);
    return json({ error: message }, 400);
  }
});
