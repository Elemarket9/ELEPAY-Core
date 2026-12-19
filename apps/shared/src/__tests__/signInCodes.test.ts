import { afterEach, describe, expect, it, vi } from "vitest";
import { ElepayClient } from "../api";
import { pendingSignInCodes, pendingSignInNotice, unverifiedCodes } from "../signInCodes";

describe("mobile sequential sign-in", () => {
  afterEach(() => vi.unstubAllGlobals());

  it.each(["email", "sms"] as const)("keeps %s progress without opening a session before the second code", async (first) => {
    const emailFirst = first === "email";
    const partial = { verified: false, emailVerified: emailFirst, smsVerified: !emailFirst, accessToken: null };
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(partial))
      .mockResolvedValueOnce(Response.json({ verified: true, emailVerified: true, smsVerified: true, accessToken: "test-session" }));
    vi.stubGlobal("fetch", fetch);
    const client = new ElepayClient("https://test.invalid");
    const code = pendingSignInCodes(emailFirst ? "123456" : "", emailFirst ? "" : "654321", unverifiedCodes);
    const progress = await client.verifyEmailAndSms("test-challenge", code.email, code.sms);
    expect(client.getToken()).toBeNull();
    expect(pendingSignInNotice(progress)).toContain(emailFirst ? "Email verified." : "SMS verified.");

    const next = pendingSignInCodes("123456", "654321", progress);
    await client.verifyEmailAndSms("test-challenge", next.email, next.sms);
    expect(client.getToken()).toBe("test-session");
    expect(fetch.mock.calls.map(([, init]) => JSON.parse(init.body))).toEqual([
      { challengeId: "test-challenge", emailCode: emailFirst ? "123456" : "", smsCode: emailFirst ? "" : "654321" },
      { challengeId: "test-challenge", emailCode: emailFirst ? "" : "123456", smsCode: emailFirst ? "654321" : "" },
    ]);
  });

  it("keeps sign-in incomplete when the server requires a security key", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(Response.json({
      verified: false, emailVerified: true, smsVerified: true, accessToken: null, securityKeyRequired: true,
    })));
    const client = new ElepayClient("https://test.invalid");
    const res = await client.verifyEmailAndSms("test-challenge", "123456", "654321");
    expect(client.getToken()).toBeNull();
    expect(pendingSignInNotice(res)).toContain("requires a security key");
  });

  it("validates only pending inputs and accepts both new codes after the server resets progress", () => {
    expect(() => pendingSignInCodes("", "12a456", unverifiedCodes)).toThrow("6-digit SMS code");
    expect(() => pendingSignInCodes("123456", "", { emailVerified: true, smsVerified: false })).toThrow("6-digit SMS code");
    expect(pendingSignInCodes(" 123456 ", "654321", unverifiedCodes)).toEqual({ email: "123456", sms: "654321" });
  });
});
