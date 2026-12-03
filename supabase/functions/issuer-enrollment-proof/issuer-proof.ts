export const PROOF_DOMAIN = "SCHOLINK-ISSUER-ENROLLMENT-V1";

export function buildProofMessage(input: {
  challengeId: string;
  requestId: string;
  schoolId: string;
  deviceFingerprintSha256: string;
  publicKeyFingerprintSha256: string;
  nonceBase64: string;
  expiresAtEpochSeconds: number;
}): Uint8Array {
  return new TextEncoder().encode([
    PROOF_DOMAIN,
    input.challengeId,
    input.requestId,
    input.schoolId,
    input.deviceFingerprintSha256.toLowerCase(),
    input.publicKeyFingerprintSha256.toLowerCase(),
    input.nonceBase64,
    String(input.expiresAtEpochSeconds),
  ].join("\n"));
}

export function decodeBase64Strict(value: string): Uint8Array {
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(value) || value.length % 4 !== 0) {
    throw new Error("Malformed Base64");
  }
  const binary = atob(value);
  const bytes = Uint8Array.from(binary, (c) => c.charCodeAt(0));
  if (btoa(String.fromCharCode(...bytes)) !== value) throw new Error("Non-canonical Base64");
  return bytes;
}

export function decodeBase64UrlStrict(value: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) throw new Error("Malformed Base64URL");
  const normalized = value.replace(/-/g, "+").replace(/_/g, "/");
  return decodeBase64Strict(normalized + "=".repeat((4 - normalized.length % 4) % 4));
}

// Android JCA SHA256withECDSA returns DER; WebCrypto ECDSA verification takes
// fixed-width P1363 r||s. This parser accepts only a canonical DER sequence.
export function derEcdsaToP1363(der: Uint8Array): Uint8Array {
  let offset = 0;
  const readLength = (): number => {
    if (offset >= der.length) throw new Error("Truncated DER length");
    const first = der[offset++];
    if (first < 0x80) return first;
    const count = first & 0x7f;
    if (count === 0 || count > 2 || offset + count > der.length) throw new Error("Invalid DER length");
    if (der[offset] === 0) throw new Error("Non-canonical DER length");
    let length = 0;
    for (let i = 0; i < count; i++) length = (length << 8) | der[offset++];
    if (length < 0x80) throw new Error("Non-canonical DER length");
    return length;
  };

  if (der[offset++] !== 0x30) throw new Error("ECDSA signature must be a DER sequence");
  const sequenceLength = readLength();
  if (offset + sequenceLength !== der.length) throw new Error("DER sequence length mismatch");

  const readInteger = (): Uint8Array => {
    if (der[offset++] !== 0x02) throw new Error("ECDSA component must be an INTEGER");
    const length = readLength();
    if (length < 1 || offset + length > der.length) throw new Error("Invalid ECDSA INTEGER length");
    let value = der.slice(offset, offset + length);
    offset += length;
    if ((value[0] & 0x80) !== 0) throw new Error("Negative ECDSA INTEGER");
    if (value.length > 1 && value[0] === 0) {
      if ((value[1] & 0x80) === 0) throw new Error("Non-canonical ECDSA INTEGER");
      value = value.slice(1);
    }
    if (value.length > 32) throw new Error("ECDSA INTEGER exceeds P-256 width");
    const padded = new Uint8Array(32);
    padded.set(value, 32 - value.length);
    return padded;
  };

  const r = readInteger();
  const s = readInteger();
  if (offset !== der.length) throw new Error("Trailing DER data");
  const raw = new Uint8Array(64);
  raw.set(r, 0);
  raw.set(s, 32);
  return raw;
}

export function asArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  return copy.buffer;
}

export async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", asArrayBuffer(bytes)));
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}

export async function verifyIssuerProof(input: {
  spki: Uint8Array;
  signatureDer: Uint8Array;
  message: Uint8Array;
}): Promise<boolean> {
  const key = await crypto.subtle.importKey(
    "spki",
    asArrayBuffer(input.spki),
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["verify"],
  );
  const signature = derEcdsaToP1363(input.signatureDer);
  return await crypto.subtle.verify(
    { name: "ECDSA", hash: "SHA-256" },
    key,
    asArrayBuffer(signature),
    asArrayBuffer(input.message),
  );
}

export function assertChallengeUsable(expiresAt: string, consumedAt: string | null, nowMs = Date.now()): void {
  if (consumedAt !== null) throw new Error("Challenge has already been consumed");
  const expiry = Date.parse(expiresAt);
  if (!Number.isFinite(expiry) || expiry <= nowMs) throw new Error("Challenge has expired");
}
