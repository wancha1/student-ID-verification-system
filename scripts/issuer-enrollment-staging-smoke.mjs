import {
  createHash,
  createPrivateKey,
  createPublicKey,
  createSign,
  generateKeyPairSync,
  randomBytes,
  randomUUID,
  verify,
} from "node:crypto";

const required = [
  "SUPABASE_URL", "SUPABASE_PUBLISHABLE_KEY", "TEST_SCHOOL_ID",
  "TEST_ADMIN_EMAIL", "TEST_ADMIN_PASSWORD",
  "TEST_HEAD_TEACHER_EMAIL", "TEST_HEAD_TEACHER_PASSWORD",
  "TEST_GATE_OFFICER_EMAIL", "TEST_GATE_OFFICER_PASSWORD",
  "TEST_MEAL_STAFF_EMAIL", "TEST_MEAL_STAFF_PASSWORD",
];
for (const name of required) {
  if (!process.env[name]) throw new Error("Missing required staging secret: " + name);
}
const baseUrl = process.env.SUPABASE_URL.replace(/\/$/, "");
const apiKey = process.env.SUPABASE_PUBLISHABLE_KEY;
const schoolId = process.env.TEST_SCHOOL_ID;

// This script creates issuer-enrollment and audit records. Enforce the exact
// isolated project and tenant before the first network request.
if (baseUrl !== "https://jzsjdybruowhlqzfqoej.supabase.co") {
  throw new Error("Refusing issuer E2E: SUPABASE_URL is not the isolated Scholink staging project.");
}
if (schoolId !== "staging_school_01") {
  throw new Error("Refusing issuer E2E: TEST_SCHOOL_ID is not the isolated staging tenant.");
}
if (!/^sb_publishable_[A-Za-z0-9_-]+$/.test(apiKey)) {
  throw new Error("Refusing issuer E2E: publishable key is missing or malformed.");
}

async function request(path, token, method = "GET", body) {
  const response = await fetch(baseUrl + path, {
    method,
    headers: {
      apikey: apiKey,
      ...(token ? { Authorization: "Bearer " + token } : {}),
      "Content-Type": "application/json",
      Accept: "application/json",
      ...(method === "PATCH" ? { Prefer: "return=representation" } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const text = await response.text();
  let data;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  return { response, data, text };
}

async function signIn(email, password) {
  const { response, data, text } = await request(
    "/auth/v1/token?grant_type=password",
    "",
    "POST",
    { email, password },
  );
  if (!response.ok || !data?.access_token || !data?.user?.id) {
    throw new Error("Staging sign-in failed (" + response.status + "): " + String(text).slice(0, 300));
  }
  return { token: data.access_token, userId: data.user.id };
}

async function rpc(name, token, args) {
  const { response, data, text } = await request("/rest/v1/rpc/" + name, token, "POST", args);
  if (!response.ok) throw new Error(name + " failed (" + response.status + "): " + String(text).slice(0, 500));
  return data;
}

const roleSessions = [
  ["ADMIN", await signIn(process.env.TEST_ADMIN_EMAIL, process.env.TEST_ADMIN_PASSWORD)],
  ["HEAD_TEACHER", await signIn(process.env.TEST_HEAD_TEACHER_EMAIL, process.env.TEST_HEAD_TEACHER_PASSWORD)],
  ["GATE_OFFICER", await signIn(process.env.TEST_GATE_OFFICER_EMAIL, process.env.TEST_GATE_OFFICER_PASSWORD)],
  ["MEAL_STAFF", await signIn(process.env.TEST_MEAL_STAFF_EMAIL, process.env.TEST_MEAL_STAFF_PASSWORD)],
];
const admin = roleSessions[0][1];

const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const spki = publicKey.export({ type: "spki", format: "der" });
const publicKeyBase64 = spki.toString("base64");
const fingerprint = createHash("sha256").update(spki).digest("hex");
const deviceFingerprint = createHash("sha256")
  .update("SCHOLINK-STAGING-ISSUER-E2E|" + randomUUID())
  .digest("hex");

// Gate and Meals roles must not be able to create issuer-enrollment requests.
for (const [role, session] of roleSessions) {
  if (role !== "GATE_OFFICER" && role !== "MEAL_STAFF") continue;
  const denied = await request("/rest/v1/rpc/scholink_request_issuer_enrollment", session.token, "POST", {
    p_school_id: schoolId,
    p_device_fingerprint_sha256: deviceFingerprint,
    p_device_label: "CI unauthorized issuer request probe",
    p_public_key_base64: publicKeyBase64,
  });
  if (denied.response.status !== 403) {
    throw new Error(role + " must be denied issuer enrollment (expected HTTP 403, got " + denied.response.status + ").");
  }
}

const requestId = await rpc("scholink_request_issuer_enrollment", admin.token, {
  p_school_id: schoolId,
  p_device_fingerprint_sha256: deviceFingerprint,
  p_device_label: "CI E2E issuer proof test",
  p_public_key_base64: publicKeyBase64,
});
if (typeof requestId !== "string") throw new Error("Request RPC did not return a request UUID.");

const challengeRows = await rpc("scholink_issue_issuer_enrollment_challenge", admin.token, {
  p_request_id: requestId,
  p_public_key_base64: publicKeyBase64,
});
const challenge = Array.isArray(challengeRows) ? challengeRows[0] : null;
if (!challenge?.challenge_id || !challenge?.nonce_base64) {
  throw new Error("Challenge RPC did not return the expected challenge payload.");
}
if (challenge.public_key_fingerprint_sha256 !== fingerprint) {
  throw new Error("Challenge public-key fingerprint does not match the requested key.");
}

const expiresAtEpoch = Math.floor(Date.parse(challenge.expires_at) / 1000);
const proofMessage = [
  "SCHOLINK-ISSUER-ENROLLMENT-V1",
  challenge.challenge_id,
  requestId,
  challenge.school_id,
  challenge.device_fingerprint_sha256,
  challenge.public_key_fingerprint_sha256,
  challenge.nonce_base64,
  String(expiresAtEpoch),
].join("\n");
const signer = createSign("SHA256");
signer.update(Buffer.from(proofMessage, "utf8"));
signer.end();
const signatureBase64Url = signer.sign(privateKey).toString("base64url");

const proofBody = {
  request_id: requestId,
  challenge_id: challenge.challenge_id,
  nonce_base64: challenge.nonce_base64,
  signature_base64url: signatureBase64Url,
  public_key_base64: publicKeyBase64,
  device_label: "CI E2E issuer proof test",
};
const keyId = createHash("sha256").update(spki).digest("hex").slice(0, 16);
const issuerKeyUrl = "/rest/v1/trusted_issuers?school_id=eq." + encodeURIComponent(schoolId)
  + "&key_id=eq." + encodeURIComponent(keyId);
let cleanupAttempted = false;
async function revokeTemporaryIssuerKey() {
  if (cleanupAttempted) return;
  const result = await request(issuerKeyUrl, admin.token, "PATCH", { is_revoked: true });
  if (!result.response.ok) {
    throw new Error("Staging issuer key cleanup failed (" + result.response.status + "): " + String(result.text).slice(0, 300));
  }
  if (!Array.isArray(result.data) || result.data.length !== 1 ||
      result.data[0].key_id !== keyId || result.data[0].is_revoked !== true) {
    throw new Error("Staging issuer key cleanup did not confirm exactly one revoked key.");
  }
  cleanupAttempted = true;
}

try {
const proofResult = await request(
  "/functions/v1/issuer-enrollment-proof",
  admin.token,
  "POST",
  proofBody,
);
if (!proofResult.response.ok || proofResult.data?.enrolled !== true) {
  throw new Error("Issuer proof completion failed (" + proofResult.response.status + "): " + String(proofResult.text).slice(0, 500));
}
if (proofResult.data.key_id !== keyId) throw new Error("Server returned an unexpected issuer key ID.");

const replay = await request(
  "/functions/v1/issuer-enrollment-proof",
  admin.token,
  "POST",
  proofBody,
);
if (replay.response.status !== 409) {
  throw new Error("Replayed proof was not rejected with HTTP 409; got " + replay.response.status);
}

const issuerQuery = "/rest/v1/trusted_issuers?select=school_id,key_id,public_key_base64,is_revoked"
  + "&school_id=eq." + encodeURIComponent(schoolId)
  + "&key_id=eq." + encodeURIComponent(keyId);

async function assertIssuerVisibleToEveryRole(expectedRevoked) {
  for (const [role, session] of roleSessions) {
    const result = await request(issuerQuery, session.token);
    if (!result.response.ok || !Array.isArray(result.data) ||
        result.data.length !== 1 ||
        result.data[0].school_id !== schoolId ||
        result.data[0].key_id !== keyId ||
        result.data[0].public_key_base64 !== publicKeyBase64 ||
        result.data[0].is_revoked !== expectedRevoked) {
      throw new Error(
        role + " could not retrieve the exact school-scoped issuer trust record " +
        "(expected is_revoked=" + expectedRevoked + ", HTTP " + result.response.status + ")."
      );
    }
  }
}

// This is the exact authenticated REST query used by Android verifier terminals
// when an unknown issuer key is encountered. All four V1 roles must be able to
// refresh the trust snapshot, not merely Admin and Head Teacher.
await assertIssuerVisibleToEveryRole(false);

// Issue a real protocol-shaped V2 card and verify it with the enrolled public key.
const cardId = "CRD-" + randomBytes(16).toString("hex").toUpperCase();
const validFrom = new Date().toISOString().slice(0, 10);
const validUntilDate = new Date();
validUntilDate.setUTCFullYear(validUntilDate.getUTCFullYear() + 1);
const validUntil = validUntilDate.toISOString().slice(0, 10);
const canonical = "LTC-V2|" + keyId + "|" + cardId + "|" + validFrom + "|" + validUntil;
const cardSigner = createSign("SHA256");
cardSigner.update(Buffer.from(canonical, "utf8"));
cardSigner.end();
const cardSignature = cardSigner.sign(privateKey).toString("base64url");
const qrPayload = "LTC:V2:" + keyId + ":" + cardId + ":" + validFrom + ":" + validUntil + ":" + cardSignature;
const parts = qrPayload.split(":");
if (parts.length !== 7 || parts[0] !== "LTC" || parts[1] !== "V2") {
  throw new Error("Generated V2 QR payload does not match the card protocol.");
}
const parsedCanonical = "LTC-V2|" + parts[2] + "|" + parts[3] + "|" + parts[4] + "|" + parts[5];
const parsedPublicKey = createPublicKey({ key: spki, format: "der", type: "spki" });
if (!verify("sha256", Buffer.from(parsedCanonical, "utf8"), parsedPublicKey, Buffer.from(parts[6], "base64url"))) {
  throw new Error("Generated V2 card signature failed verifier-side verification.");
}

// Confirm that a server revocation is visible to every verifier role as a tombstone.
// This mirrors the trust snapshot consumed by the Android QR verifier after refresh.
await revokeTemporaryIssuerKey();
await assertIssuerVisibleToEveryRole(true);

// Successful completion confirms all four staff roles can refresh the active
// issuer key and then observe its revocation; the signed V2 QR vector verifies.
console.log("Issuer E2E PASS: V1 direct enrollment, four-role trust-key visibility, bound challenge, ECDSA proof, atomic registration, replay rejection, V2 card signature verification, and four-role revocation visibility.");
console.log("Staging request ID: " + requestId + "; key ID: " + keyId + "; QR card ID: " + cardId);
} finally {
  // Revoke by deterministic key ID even if a later assertion fails. If proof
  // creation never completed, the update affects zero rows and is harmless.
  await revokeTemporaryIssuerKey();
}
