import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError, setCodePrompt, withPaymentCheck } from "../api";

function needsCode(): ApiError {
  const e = new ApiError(403, "verification_required", "Enter the code");
  e.check = { token: "ch_1", phone: "****4567" };
  return e;
}

describe("payment check", () => {
  afterEach(() => setCodePrompt(null));

  it("asks for the code, lets the payer correct a mistake, then repeats the payment once", async () => {
    const pay = vi.fn(async (check?: string) => { if (!check) throw needsCode(); return "paid"; });
    const confirm = vi.fn(async (_: string, code: string) => { if (code !== "123456") throw new ApiError(400, "wrong_code", "That code is not right. Tries left: 2"); });
    const answers = ["111111", "123456"];
    const prompt = vi.fn(async () => answers.shift() ?? null);
    setCodePrompt(prompt);
    await expect(withPaymentCheck(pay, confirm)).resolves.toBe("paid");
    expect(pay.mock.calls).toEqual([[], ["ch_1"]]);
    expect(prompt).toHaveBeenLastCalledWith({ phone: "****4567", error: "That code is not right. Tries left: 2" });
  });

  it("does not pay when the payer cancels or runs out of tries", async () => {
    const pay = vi.fn(async () => { throw needsCode(); });
    setCodePrompt(async () => null);
    await expect(withPaymentCheck(pay, async () => {})).rejects.toMatchObject({ code: "verification_cancelled" });
    setCodePrompt(async () => "000000");
    await expect(withPaymentCheck(pay, async () => { throw new ApiError(400, "wrong_code", "Too many wrong codes. Start the payment again."); }))
      .rejects.toMatchObject({ code: "wrong_code" });
    expect(pay).toHaveBeenCalledTimes(2);
  });

  it("leaves every other error alone", async () => {
    setCodePrompt(async () => "123456");
    await expect(withPaymentCheck(async () => { throw new ApiError(409, "risk_blocked", "x"); }, async () => {})).rejects.toMatchObject({ code: "risk_blocked" });
  });
});
