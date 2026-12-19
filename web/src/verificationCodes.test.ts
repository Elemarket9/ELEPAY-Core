import { describe, expect, it } from "vitest";
import { verificationCodeSubmission } from "./verificationCodes";

describe("verification code submission", () => {
  it("accepts either delivered code, or both, without inventing the missing code", () => {
    expect(verificationCodeSubmission("123456", "", false, false)).toEqual({ email: "123456", sms: "" });
    expect(verificationCodeSubmission("", "654321", false, false)).toEqual({ email: "", sms: "654321" });
    expect(verificationCodeSubmission("123456", "654321", false, false)).toEqual({ email: "123456", sms: "654321" });
  });

  it("sends only the remaining code after the server confirms the first", () => {
    expect(verificationCodeSubmission("123456", " 654321 ", true, false)).toEqual({ email: "", sms: "654321" });
    expect(verificationCodeSubmission("123456", "654321", false, true)).toEqual({ email: "123456", sms: "" });
  });

  it("asks for a valid pending code instead of sending empty or malformed values", () => {
    expect(verificationCodeSubmission("", "", false, false)).toMatchObject({ error: expect.any(String) });
    expect(verificationCodeSubmission("123456", "", true, false)).toEqual({ error: "Enter the 6-digit SMS code." });
    expect(verificationCodeSubmission("12345", "", false, false)).toMatchObject({ error: expect.any(String) });
    expect(verificationCodeSubmission("", "12a456", false, false)).toMatchObject({ error: expect.any(String) });
  });
});
