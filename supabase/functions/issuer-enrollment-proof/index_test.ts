import {
  asArrayBuffer,
  assertChallengeUsable,
  buildProofMessage,
  derEcdsaToP1363,
  sha256Hex,
  verifyIssuerProof,
} from "./issuer-proof.ts";

function derInteger(value: Uint8Array): Uint8Array {
  let firstSignificant = 0;
  while (firstSignificant < value.length - 1 && value[firstSignificant] === 0) {
    firstSignificant++;
  }
  let v = value.slice(firstSignificant);
  if ((v[0] & 0x80) !== 0) {
    const prefixed = new Uint8Array(v.length + 1);
    prefixed.set(v, 1);
    v = prefixed;
  }
  return new Uint8Array([0x02, v.length, ...v]);
}

function webCryptoSignatureToDer(signature: Uint8Array): Uint8Array {
  // WebCrypto implementations may expose ECDSA signatures as fixed-width
  // P1363 (64 bytes for P-256) or DER. Normalize both to the Android/JCA form.
  if (signature.length === 64) return p1363ToDer(signature);
  if (signature.length >= 8 && signature[0] === 0x30) return signature;
  throw new Error("Unexpected P-256 ECDSA signature encoding");
}

function p1363ToDer(raw: Uint8Array): Uint8Array {
  const r = derInteger(raw.slice(0, 32));
  const s = derInteger(raw.slice(32));
  const body = new Uint8Array([...r, ...s]);
  return new Uint8Array([0x30, body.length, ...body]);
}

Deno.test("valid P-256 proof verifies with DER Android signature", async () => {
  const pair = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"],
  );
  const spki = new Uint8Array(await crypto.subtle.exportKey("spki", pair.publicKey));
  const message = buildProofMessage({
    challengeId: "00000000-0000-4000-8000-000000000001",
    requestId: "00000000-0000-4000-8000-000000000002",
    schoolId: "ltc_school_01",
    deviceFingerprintSha256: "a".repeat(64),
    publicKeyFingerprintSha256: await sha256Hex(spki),
    nonceBase64: btoa("01234567890123456789012345678901"),
    expiresAtEpochSeconds: 1900000000,
  });
  const raw = new Uint8Array(await crypto.subtle.sign(
    { name: "ECDSA", hash: "SHA-256" }, pair.privateKey, asArrayBuffer(message),
  ));
  const der = webCryptoSignatureToDer(raw);
  if (derEcdsaToP1363(der).length !== 64) throw new Error("P-256 signature must decode to 64 bytes");
  if (!(await verifyIssuerProof({ spki, signatureDer: der, message }))) throw new Error("Valid proof did not verify");
});

Deno.test("malformed and non-canonical DER signatures are rejected", () => {
  for (const malformed of [
    new Uint8Array([]),
    new Uint8Array([0x30, 0x00]),
    new Uint8Array([0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01]),
    new Uint8Array([0x30, 0x07, 0x02, 0x02, 0x00, 0x01, 0x02, 0x01, 0x01]),
    new Uint8Array([0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01, 0x00]),
  ]) {
    let threw = false;
    try { derEcdsaToP1363(malformed); } catch { threw = true; }
    if (!threw) throw new Error("Expected malformed/expired/replayed challenge to throw");
  }
});

Deno.test("signature from a different key is rejected", async () => {
  const good = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const wrong = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const spki = new Uint8Array(await crypto.subtle.exportKey("spki", good.publicKey));
  const message = new TextEncoder().encode("Scholink issuer enrollment proof test");
  const raw = new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, wrong.privateKey, asArrayBuffer(message)));
  if (await verifyIssuerProof({ spki, signatureDer: webCryptoSignatureToDer(raw), message })) throw new Error("Wrong-key signature was accepted");
});

Deno.test("expired challenge is rejected", () => {
  let threw = false;
  try { assertChallengeUsable("2020-01-01T00:00:00.000Z", null, Date.now()); } catch { threw = true; }
  if (!threw) throw new Error("Expected expired or consumed challenge to be rejected");
});

Deno.test("consumed challenge replay is rejected", () => {
  let threw = false;
  try { assertChallengeUsable("2099-01-01T00:00:00.000Z", "2098-01-01T00:00:00.000Z"); } catch { threw = true; }
  if (!threw) throw new Error("Expected expired or consumed challenge to be rejected");
});

Deno.test("challenge proof message is domain-separated and binding-sensitive", () => {
  const base = {
    challengeId: "challenge",
    requestId: "request",
    schoolId: "school",
    deviceFingerprintSha256: "a".repeat(64),
    publicKeyFingerprintSha256: "b".repeat(64),
    nonceBase64: "nonce",
    expiresAtEpochSeconds: 1900000000,
  };
  const first = buildProofMessage(base);
  const changed = buildProofMessage({ ...base, schoolId: "other-school" });
  if (!new TextDecoder().decode(first).startsWith("SCHOLINK-ISSUER-ENROLLMENT-V1")) throw new Error("Proof domain separator missing");
  if (new TextDecoder().decode(first) === new TextDecoder().decode(changed)) throw new Error("School binding was not included");
});
