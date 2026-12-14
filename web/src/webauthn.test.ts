import { describe, expect, it } from "vitest";
import { base64UrlToBuffer, bufferToBase64Url, toCreationOptions, toRequestOptions } from "./webauthn";

describe("webauthn helpers", () => {
  it("round-trips base64url without padding", () => {
    const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255]);
    const encoded = bufferToBase64Url(bytes);
    expect(encoded).not.toMatch(/[+/=]/);
    expect(new Uint8Array(base64UrlToBuffer(encoded))).toEqual(bytes);
    expect(bufferToBase64Url(new Uint8Array([]))).toBe("");
  });

  it("converts server creation options (Yubico JSON) to the browser shape", () => {
    const json = JSON.stringify({
      publicKey: {
        rp: { id: "elepay.com.gh", name: "ELEPAY" },
        user: { id: "AAECAw", name: "ama@elepay.gh", displayName: "Ama Mensah" },
        challenge: "q83v",
        pubKeyCredParams: [{ type: "public-key", alg: -7 }],
        excludeCredentials: [{ type: "public-key", id: "BAUG", transports: ["usb"] }],
        timeout: 300000,
        attestation: "none",
      },
    });
    const options = toCreationOptions(json);
    expect(options.rp.id).toBe("elepay.com.gh");
    expect(new Uint8Array(options.challenge as ArrayBuffer)).toEqual(new Uint8Array([0xab, 0xcd, 0xef]));
    expect(new Uint8Array(options.user.id as ArrayBuffer)).toEqual(new Uint8Array([0, 1, 2, 3]));
    expect(options.excludeCredentials?.[0].transports).toEqual(["usb"]);
    expect(new Uint8Array(options.excludeCredentials?.[0].id as ArrayBuffer)).toEqual(new Uint8Array([4, 5, 6]));
  });

  it("converts server request options to the browser shape", () => {
    const options = toRequestOptions(JSON.stringify({
      publicKey: { challenge: "AQID", rpId: "elepay.com.gh", allowCredentials: [{ type: "public-key", id: "BAUG" }] },
    }));
    expect(options.rpId).toBe("elepay.com.gh");
    expect(new Uint8Array(options.challenge as ArrayBuffer)).toEqual(new Uint8Array([1, 2, 3]));
    expect(options.allowCredentials).toHaveLength(1);
  });
});
